package dev.mlbb.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import io.nekohasekai.libbox.BoxService
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.RoutePrefixIterator
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import io.nekohasekai.libbox.NetworkInterface as BoxInterface
import java.net.NetworkInterface as JavaInterface

/**
 * Встроенный VPN-клиент на ядре sing-box: сам подключается к серверу из
 * подписки, а через Clash API ядра оверлей видит соединения игры.
 */
class BoxVpnService : VpnService(), PlatformInterface {

    companion object {
        private const val TAG = "BoxVpn"
        private const val CHANNEL_ID = "box"
        private const val NOTIF_ID = 3
        private const val ACTION_STOP = "dev.mlbb.overlay.BOX_STOP"
        /** Включение из уведомления автоподключения */
        const val ACTION_AUTO = "dev.mlbb.overlay.BOX_AUTO"
        /** Сеть, через которую сейчас ходит ядро (лучшая без VPN, как её выбрал Android) */
        @Volatile var coreNetwork: Network? = null
        /** «Сменить сервер» из уведомления */
        private const val ACTION_NEXT = "dev.mlbb.overlay.BOX_NEXT"
        private const val ACTION_RESTART = "dev.mlbb.overlay.BOX_RESTART"

        /** Перезапустить ядро с новым конфигом, не выключая VPN (например, обновился список серверов). */
        fun requestRestart(ctx: Context, reason: String) {
            if (!isRunning && !isStarting) return
            // Несколько изменений подряд (основная и дополнительные подписки) — один перезапуск
            synchronized(this) {
                restartAt = System.currentTimeMillis() + 3000
                if (restartPending) return
                restartPending = true
            }
            val app = ctx.applicationContext
            Thread {
                while (System.currentTimeMillis() < restartAt) Thread.sleep(300)
                synchronized(this) { restartPending = false }
                app.startService(Intent(app, BoxVpnService::class.java).setAction(ACTION_RESTART).putExtra("reason", reason))
            }.start()
        }

        @Volatile private var restartPending = false
        @Volatile private var restartAt = 0L

        @Volatile var isRunning = false
            private set
        @Volatile var isStarting = false
            private set
        @Volatile var lastError: String? = null
        /** Скорость загрузки сейчас, байт/с (обновляется раз в 2 секунды) — для спидометра на главном. */
        @Volatile var downBps = 0.0
        /** Скорость отдачи сейчас, байт/с. */
        @Volatile var upBps = 0.0
        @Volatile var ports: BoxConfig.Ports? = null
        /** Когда ядро последний раз поднялось — первые секунды после запуска обход ещё «прогревается» */
        @Volatile var upAt = 0L
            private set

        private var setupDone = false

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, BoxVpnService::class.java))
        }

        /** manual — выключил пользователь (тогда автоподключение в этой сети больше не включает). */
        fun stop(ctx: Context, manual: Boolean = true) {
            ctx.startService(Intent(ctx, BoxVpnService::class.java).setAction(ACTION_STOP).putExtra("manual", manual))
        }
    }

    private val startLock = Any()
    @Volatile private var stopRequested = false
    /**
     * Все операции жизненного цикла ядра выполняются последовательно. Это не даёт STOP,
     * RESTART и START одновременно закрывать/создавать TUN и экземпляры sing-box/Xray.
     * Сам STOP помечает запуск отменённым сразу, не ожидая очереди.
     */
    private val lifecycleExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "FastVpnLifecycle").apply { isDaemon = true }
    }
    private val runGeneration = AtomicLong(0L)
    private class StartCancelledException : Exception("запуск VPN отменён пользователем")

    private var box: BoxService? = null
    private var tunPfd: ParcelFileDescriptor? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val cm by lazy { getSystemService(ConnectivityManager::class.java) }

    /** Есть ли у текущей (не-VPN) сети глобальный IPv6-адрес — тогда поднимаем v6-маршрут в туннель */
    private fun hasNetworkV6(): Boolean {
        return try {
            val net = ServerTester.underlying(this) ?: return false
            cm.getLinkProperties(net)?.linkAddresses?.any {
                val a = it.address
                a is java.net.Inet6Address && !a.isLinkLocalAddress && !a.isLoopbackAddress && !a.isAnyLocalAddress
            } == true
        } catch (_: Exception) { false }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val manual = intent.getBooleanExtra("manual", true)
            synchronized(startLock) {
                stopRequested = true
                runGeneration.incrementAndGet()
            }
            AppLog.vpn("стоп: " + if (manual) "выключил пользователь" else "выключено автоматически")
            lifecycleExecutor.execute {
                stopBox()
                if (manual) AutoConnect.onManualStop(applicationContext) else AutoConnect.arm(applicationContext)
                // Если после STOP уже пришёл новый START, не уничтожаем сервис под ним.
                stopSelfResult(startId)
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RESTART) {
            val reason = intent.getStringExtra("reason") ?: "перезапуск"
            // Очередь дождётся завершения текущего запуска. Если пользователь успел нажать STOP,
            // флаг отмены не позволит устаревшему RESTART поднять VPN обратно.
            lifecycleExecutor.execute {
                val token = synchronized(startLock) {
                    if (stopRequested || !isRunning) null
                    else runGeneration.incrementAndGet().also { isStarting = true }
                }
                if (token != null) restartCore(reason, token)
            }
            return START_STICKY
        }
        if (intent?.action == ACTION_NEXT) {
            if (isRunning) switchServer()
            else if (!isStarting) stopSelf() // уведомление осталось от прошлого запуска
            return START_STICKY
        }
        if (intent?.action == ACTION_AUTO) AutoConnect.onNotificationStart(applicationContext)
        startForegroundCompat()
        registerDeviceStateMonitor()
        if (intent == null) AppLog.vpn("сервис перезапущен системой (постоянный VPN или после выгрузки)")
        val startToken = synchronized(startLock) {
            // Быстрый STOP → START: STOP уже стоит в очереди, поэтому ставим новый запуск
            // следом за очисткой старого ядра, а не теряем нажатие из-за isRunning=true.
            if ((isRunning || isStarting) && !stopRequested) null
            else {
                stopRequested = false
                isStarting = true
                runGeneration.incrementAndGet()
            }
        }
        if (startToken != null) {
            AppLog.vpn("старт VPN-ядра")
            lifecycleExecutor.execute { startBox(startToken) }
        }
        return START_STICKY
    }

    /** Экран и Doze — отдельные источники пробуждения сторожа. На Xiaomi таймеры во сне
     * могут задерживаться, поэтому после разблокировки проверяем сервер немедленно. */
    private fun registerDeviceStateMonitor() {
        if (deviceStateRegistered) return
        val pm = getSystemService(PowerManager::class.java)
        screenInteractive = try { pm.isInteractive } catch (_: Exception) { true }
        deviceIdle = try { Build.VERSION.SDK_INT >= 23 && pm.isDeviceIdleMode } catch (_: Exception) { false }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        screenInteractive = false
                        AppLog.net("экран выключен · interactive=false · doze=$deviceIdle")
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        screenInteractive = true
                        AppLog.net("экран включён · interactive=true · doze=$deviceIdle")
                        requestWakeRecovery("экран включён")
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        screenInteractive = true
                        AppLog.net("устройство разблокировано · doze=$deviceIdle")
                        requestWakeRecovery("устройство разблокировано")
                    }
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                        val idle = try { Build.VERSION.SDK_INT >= 23 && pm.isDeviceIdleMode } catch (_: Exception) { false }
                        if (idle != deviceIdle) AppLog.net(if (idle) "система вошла в Doze" else "система вышла из Doze")
                        deviceIdle = idle
                        if (!idle) requestWakeRecovery("выход из Doze")
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(receiver, filter)
            deviceStateReceiver = receiver
            deviceStateRegistered = true
            AppLog.net("монитор состояния устройства включён · экран=$screenInteractive · doze=$deviceIdle · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.SDK_INT}")
        } catch (e: Exception) {
            AppLog.err("не удалось зарегистрировать монитор экрана/Doze", e)
        }
    }

    private fun requestWakeRecovery(reason: String) {
        if (!isRunning) return
        wakeRecoveryPending = true
        try {
            val pm = getSystemService(PowerManager::class.java)
            val lock = recoveryWakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:FastVpnRecovery").also {
                it.setReferenceCounted(false)
                recoveryWakeLock = it
            }
            if (!lock.isHeld) lock.acquire(8_000L)
        } catch (e: Exception) {
            AppLog.err("не удалось кратко удержать CPU для проверки после пробуждения", e)
        }
        AppLog.net("запрошена немедленная проверка VPN после события устройства: $reason")
        healthWake.drainPermits()
        healthWake.release()
        try { Connector.onDeviceInteractive(applicationContext, reason) } catch (e: Exception) {
            AppLog.err("передача события пробуждения сторожу", e)
        }
    }

    private fun unregisterDeviceStateMonitor() {
        val receiver = deviceStateReceiver ?: return
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
        deviceStateReceiver = null
        deviceStateRegistered = false
        try { recoveryWakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        recoveryWakeLock = null
    }

    private fun startForegroundCompat() {
        val n = buildNotification(
            if (AppSettings.gameMode) "Подключено, оверлей следит за сервером игры" else "Подключаюсь…", null
        )
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIF_ID, n)
    }

    @Volatile private var switching = false
    /** Последние строки уведомления — чтобы перерисовать его с новым сервером, не дожидаясь тикера */
    @Volatile private var lastText = "Подключено"
    @Volatile private var lastSub: String? = null

    /** Ручное или автоматическое переключение на проверенный резервный узел. */
    private fun switchServer(automatic: Boolean = false) {
        if (switching || !isRunning) return
        switching = true
        AppLog.vpn(if (automatic) "автовосстановление: ищу рабочий сервер" else "нажали «Сменить сервер» в уведомлении")
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(
            if (automatic) "Восстанавливаю соединение…" else "Переключаю сервер…", lastSub))
        Thread {
            try {
                val n = try { ServerTester.switchNext(applicationContext) }
                    catch (e: Exception) { AppLog.err("смена сервера", e); null }
                if (n != null && !automatic) {
                    // Ручной выбор отключает автоподбор; автоматический отказ узла — нет.
                    AppSettings.autoSelect = false
                    AppSettings.save(applicationContext)
                }
                if (isRunning) nm.notify(NOTIF_ID, buildNotification(
                    when {
                        n != null && automatic -> "Соединение восстановлено"
                        n != null -> "Сервер сменён"
                        automatic -> "Нет рабочего резерва · проверяю сеть"
                        else -> "Других рабочих серверов нет"
                    }, lastSub))
                try { Widget.update(applicationContext) } catch (_: Exception) {}
            } finally {
                switching = false
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * Следит только за выбранным узлом. Два последовательных отказа + подтверждённый интернет
     * вне VPN нужны, чтобы не переключать сервер из-за краткого скачка сети или DNS телефона.
     */
    private fun startHealthMonitor() {
        if (healthMonitor?.isAlive == true) return
        healthMonitor = Thread {
            var failed = 0
            var failedTag = ""
            var retryAfter = 0L
            var observedNetworkChange = networkChangedAt
            while (isRunning) {
                try {
                    healthWake.tryAcquire(25, TimeUnit.SECONDS)
                } catch (_: InterruptedException) { break }
                if (!isRunning) break
                val networkChanged = networkChangedAt != observedNetworkChange
                val wakeTriggered = wakeRecoveryPending
                if (wakeTriggered) wakeRecoveryPending = false
                if (networkChanged) {
                    observedNetworkChange = networkChangedAt
                    // Даём Android и оператору несколько секунд завершить DHCP/DNS-переход.
                    try { Thread.sleep(3500) } catch (_: InterruptedException) { break }
                } else if (wakeTriggered) {
                    // После разблокировки короткая стабилизация, но не полный 30-секундный интервал.
                    try { Thread.sleep(800) } catch (_: InterruptedException) { break }
                }
                if (!isRunning || (!wakeTriggered && System.currentTimeMillis() - upAt < 30_000L) || switching) continue
                val tag = AppSettings.selectedTag
                if (tag.isBlank()) continue
                if (tag != failedTag) { failed = 0; failedTag = tag }
                val internet = try { ServerTester.internetUp(applicationContext) } catch (_: Exception) { false }
                if (!isRunning) break
                if (!internet) {
                    if (failed > 0) AppLog.net("автовосстановление: нет подтверждённого интернета вне VPN — серверы не переключаю")
                    failed = 0
                    continue
                }
                val alive = try { ServerTester.alive(tag) } catch (_: Exception) { false }
                AppLog.net("проверка после события: причина=" + (if (wakeTriggered) "пробуждение/Doze" else if (networkChanged) "смена сети" else "плановая") + " · экран=$screenInteractive · doze=$deviceIdle · интернет=$internet · сервер=$tag")
                if (alive) {
                    if (failed > 0) AppLog.srv("сервер «" + AppLog.name(applicationContext, tag) + "» снова отвечает")
                    failed = 0
                    continue
                }
                failed++
                AppLog.srv("проверка сервера «" + AppLog.name(applicationContext, tag) + "»: нет ответа (" + failed + "/2)")
                if ((wakeTriggered || failed >= 2) && System.currentTimeMillis() >= retryAfter && !switching) {
                    failed = 0
                    retryAfter = System.currentTimeMillis() + 90_000L
                    AppLog.srv(if (wakeTriggered) "после пробуждения подтверждён отказ сервера — переключаю без второго ожидания" else "два отказа подряд — запускаю автовосстановление")
                    switchServer(automatic = true)
                }
            }
        }.apply { name = "FastVpnHealth"; isDaemon = true; start() }
    }

    /** Название выбранного сервера для заголовка уведомления. */
    private fun serverTitle(): String {
        val n = try { Subscription.usable(this).firstOrNull { it.tag == AppSettings.selectedTag } } catch (_: Exception) { null }
        return if (n != null) "Fast VPN · ${Ui.cleanName(n)}" else "Fast VPN"
    }

    private fun buildNotification(text: String, sub: String?): Notification {
        if (text != "Переключаю сервер…") { lastText = text; lastSub = sub }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "VPN", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 3, Intent(this, BoxVpnService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val next = PendingIntent.getService(
            this, 4, Intent(this, BoxVpnService::class.java).setAction(ACTION_NEXT), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_mono)
            .setContentTitle(if (isRunning) serverTitle() else "Fast VPN")
            .setContentText(text)
            .apply { if (sub != null) setSubText(sub) }
            .setContentIntent(open)
            .apply { if (isRunning) addAction(Notification.Action.Builder(null, "Сменить сервер", next).build()) }
            .addAction(Notification.Action.Builder(null, "Стоп", stop).build())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
    }

    // --------------------- скорость и трафик в уведомлении ---------------------

    @Volatile private var ticker: Thread? = null
    @Volatile private var trafficReader: Thread? = null
    @Volatile private var healthMonitor: Thread? = null
    private val healthWake = Semaphore(0)
    @Volatile private var networkChangedAt = 0L
    @Volatile private var deviceStateReceiver: BroadcastReceiver? = null
    @Volatile private var deviceStateRegistered = false
    @Volatile private var wakeRecoveryPending = false
    @Volatile private var screenInteractive = true
    @Volatile private var deviceIdle = false
    @Volatile private var recoveryWakeLock: PowerManager.WakeLock? = null
    @Volatile private var tickerGeneration = 0

    /** Будит проверку здоровья сразу после смены сети, не ожидая полного интервала сторожа. */
    private fun signalNetworkChange() {
        networkChangedAt = System.currentTimeMillis()
        // Результаты замеров, начатых на предыдущей сети, больше не участвуют в автоподборе.
        ServerTester.invalidateMeasurements()
        Autopilot.invalidate()
        healthWake.release()
    }

    private fun fmtBytes(b: Double) = when {
        b >= 1_073_741_824 -> String.format(java.util.Locale.US, "%.2f ГБ", b / 1_073_741_824)
        b >= 1_048_576 -> String.format(java.util.Locale.US, "%.1f МБ", b / 1_048_576)
        else -> String.format(java.util.Locale.US, "%.0f КБ", b / 1024)
    }

    /**
     * Скорость ↓↑ и трафик за сессию и за сегодня — в уведомлении VPN (раз в 2 секунды).
     * Скорость берём из потока ядра /traffic (раз в секунду, лёгкий), а не из списка всех соединений:
     * тот растёт с каждым соединением, и опрос раз в 2 секунды со временем тормозил телефон.
     * Трафик за день пишем на диск раз в полминуты, а не каждые 2 секунды.
     */
    private fun startTicker() {
        if (ticker?.isAlive == true) return
        val generation = ++tickerGeneration
        val accDown = java.util.concurrent.atomic.AtomicLong()
        val accUp = java.util.concurrent.atomic.AtomicLong()
        // Читатель потока скорости; при обрыве переподключается, пока VPN работает
        trafficReader = Thread {
            var fails = 0
            while (isRunning && generation == tickerGeneration) {
                val p = ports ?: break
                try {
                    ClashApi.streamTraffic(p.api, p.secret) { up, down ->
                        if (isRunning && generation == tickerGeneration) {
                            accUp.addAndGet(up)
                            accDown.addAndGet(down)
                        }
                    }
                } catch (_: Exception) {
                }
                if (!isRunning || generation != tickerGeneration) break
                if (++fails == 5) AppLog.err("уведомление: ядро не отдаёт скорость")
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
            }
        }.apply { isDaemon = true; start() }

        ticker = Thread {
            val prefs = getSharedPreferences("settings", MODE_PRIVATE)
            val nm = getSystemService(NotificationManager::class.java)
            val dayFmt = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
            var day = dayFmt.format(java.util.Date())
            var dayBytes = if (prefs.getString("trafDay", "") == day) prefs.getLong("trafBytes", 0) else 0L
            var session = 0L
            var lastAt = System.nanoTime()
            var lastText = ""
            var ticks = 0
            fun flush() = prefs.edit().putString("trafDay", day).putLong("trafBytes", dayBytes).apply()
            // Сразу после подключения — «Подключено», дальше каждые 2 секунды скорость и трафик
            if (isRunning) nm.notify(NOTIF_ID, buildNotification(
                if (AppSettings.gameMode) "Подключено, оверлей следит за сервером игры" else "Подключено", null))
            while (isRunning && generation == tickerGeneration) {
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                val t = System.nanoTime()
                val sec = ((t - lastAt) / 1e9).coerceAtLeast(0.5)
                lastAt = t
                val dDown = accDown.getAndSet(0)
                val dUp = accUp.getAndSet(0)
                session += dDown + dUp
                // Трафик за сегодня — копится между сессиями, в полночь начинается заново
                val today = dayFmt.format(java.util.Date())
                if (today != day) { day = today; dayBytes = 0 }
                dayBytes += dDown + dUp
                if (++ticks % 15 == 0) flush()
                downBps = dDown / sec
                upBps = dUp / sec
                val text = "↓ ${fmtBytes(dDown / sec)}/с · ↑ ${fmtBytes(dUp / sec)}/с"
                val sub = "за сессию ${fmtBytes(session.toDouble())} · сегодня ${fmtBytes(dayBytes.toDouble())}"
                // Уведомление перерисовываем, только если что-то поменялось
                if (isRunning && text + sub != lastText) {
                    lastText = text + sub
                    nm.notify(NOTIF_ID, buildNotification(text, sub))
                }
            }
            flush()
        }.apply { isDaemon = true; start() }
    }

    private fun freePort(): Int = ServerSocket().use {
        it.bind(InetSocketAddress("127.0.0.1", 0))
        it.localPort
    }

    private fun ensureStartAllowed(token: Long) {
        if (stopRequested || token != runGeneration.get()) throw StartCancelledException()
    }

    private fun startBox(token: Long) {
        val startElapsed = android.os.SystemClock.elapsedRealtime()
        try {
            AppLog.vpn("этап=start_begin · generation=$token · сеть=${ServerTester.netKey(this)} · экран=$screenInteractive · doze=$deviceIdle")
            ensureStartAllowed(token)
            lastError = null
            VpnLog.clear()
            AppSettings.load(this)
            Subscription.load(this)
            val nodes = Subscription.usable(this)
            // Обход блокировок без сервера — через Xray (есть только на 64-битных телефонах)
            val bypassPort = if (XrayCore.available(this)) freePort() else null
            val bypass = bypassPort != null && AppSettings.selectedTag == XrayCore.BYPASS
            if (nodes.isEmpty() && !bypass) throw RuntimeException("Нет серверов: добавь ссылку подписки или включи «Обход блокировок» в «Серверах»")
            // Серверы XHTTP — через ядро Xray, каждому свой локальный порт
            val xrayNodes = if (XrayCore.available(this)) nodes.filter { node ->
                val link = node.xrayLink
                link != null && runCatching { XrayCore.outbound(link, node.tag) }.getOrNull() != null
            } else emptyList()
            val unsupportedXray = nodes.count { it.xrayLink != null } - xrayNodes.size
            if (unsupportedXray > 0) AppLog.err("Xray: пропущено неподдерживаемых XHTTP-серверов: $unsupportedXray")
            val xrayPorts = xrayNodes.associate { it.tag to freePort() }
            // Обход: сразу способ, найденный лабораторией для этой сети
            XrayCore.presetBypassParams(Autopilot.bypassBest(this)?.params())
            val xrayStartAt = android.os.SystemClock.elapsedRealtime()
            AppLog.vpn("этап=xray_start · узлов=${xrayPorts.size} · обход=${bypassPort != null}")
            XrayCore.start(this, nodes.filter { it.tag in xrayPorts }.associate { it.tag to (it.xrayLink!! to xrayPorts.getValue(it.tag)) }, bypassPort)
            AppLog.vpn("этап=xray_ready · заняло ${android.os.SystemClock.elapsedRealtime() - xrayStartAt} мс")
            ensureStartAllowed(token)

            if (!setupDone) {
                val setupAt = android.os.SystemClock.elapsedRealtime()
                AppLog.vpn("этап=libbox_setup_begin")
                val work = File(filesDir, "box").apply { mkdirs() }
                Libbox.setup(SetupOptions().apply {
                    basePath = filesDir.path
                    workingPath = work.path
                    tempPath = cacheDir.path
                })
                // Паники ядра (Go) пишутся в stderr — сохраняем, чтобы показать при следующем запуске
                try {
                    Libbox.redirectStderr(File(filesDir, CrashReport.GO).path)
                } catch (_: Exception) {
                }
                setupDone = true
                AppLog.vpn("этап=libbox_setup_ready · заняло ${android.os.SystemClock.elapsedRealtime() - setupAt} мс")
            }

            val secret = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            val p = BoxConfig.Ports(freePort(), secret, freePort(), freePort())
            // Выбранный сервер должен попасть в конфиг (XHTTP без Xray туда не попадает)
            val usable = nodes.filter { it.xrayLink == null || it.tag in xrayPorts }
            if (usable.isEmpty() && !bypass) throw RuntimeException("Нет серверов, которые поддерживает это устройство")
            val selected = if (bypass) XrayCore.BYPASS
                else AppSettings.selectedTag.takeIf { t -> usable.any { it.tag == t } } ?: usable.first().tag
            if (selected != AppSettings.selectedTag) {
                AppSettings.selectedTag = selected
                AppSettings.save(this)
            }
            // Только обычный режим: в игровом всё через выбранный сервер, как и было
            // Обход без сервера — гибрид: YouTube и всё прочее через обход, а Telegram и другое,
            // что обход не пробивает, — через зарубежный сервер подписки (если она есть)
            val abroad = if (AppSettings.gameMode) null
                else ServerTester.abroadFor(this, selected).takeIf { !bypass || it != XrayCore.BYPASS }
            val lowPing = if (AppSettings.autoSelect) ServerTester.lowTag else null
            val cacheFile = File(filesDir, "box-cache.db")
            val customRulesForConfig = if (!AppSettings.gameMode && Subscription.featureAllowed(this, "custom-rules")) AppSettings.customRules else ""
            fun config(cachePath: String) = BoxConfig.build(
                nodes, selected, p, packageName,
                onlyGame = AppSettings.onlyGame, battleDirect = AppSettings.battleDirect,
                gameMode = AppSettings.gameMode,
                xrayPorts = xrayPorts,
                ruDirect = AppSettings.ruDirect,
                adBlock = AppSettings.adBlock && Subscription.featureAllowed(this, "adblock"),
                rulesPath = try { RuleUpdater.prepare(this) } catch (e: Exception) {
                    AppLog.err("не удалось подготовить локальные наборы правил", e)
                    try { BoxConfig.rulesDir(this) } catch (_: Exception) { "" }
                },
                appsMode = if (Subscription.featureAllowed(this, "per-app")) AppSettings.appsMode else AppSettings.APPS_ALL,
                appsList = if (Subscription.featureAllowed(this, "per-app")) AppSettings.appsList else emptySet(),
                compatStack = AppSettings.compatStack,
                abroad = abroad,
                bypassPort = bypassPort,
                lowPing = lowPing,
                cachePath = cachePath,
                hasV6 = hasNetworkV6(),
                routingMode = if (AppSettings.gameMode) AppSettings.ROUTE_RULE
                    else Subscription.effectiveRoutingMode(this, AppSettings.routingMode),
                dnsMode = AppSettings.dnsMode,
                customRules = customRulesForConfig,
            )
            AppLog.vpn("конфиг: сервер «${AppLog.name(this, selected)}», серверов ${usable.size} (XHTTP через Xray: ${xrayPorts.size}), " +
                "игровой ${AppSettings.gameMode}, только игра ${AppSettings.onlyGame}, матч напрямую ${AppSettings.battleDirect}, " +
                "маршрутизация ${if (AppSettings.gameMode) "игровые правила" else when (Subscription.effectiveRoutingMode(this, AppSettings.routingMode)) { AppSettings.ROUTE_GLOBAL -> "Global"; AppSettings.ROUTE_DIRECT -> "Direct"; else -> "Rule" }}, " +
                "DNS ${when (AppSettings.dnsMode) { AppSettings.DNS_GOOGLE -> "Google"; AppSettings.DNS_QUAD9 -> "Quad9"; AppSettings.DNS_SYSTEM -> "системный"; else -> "Cloudflare" }}, " +
                "adblock разрешён провайдером=${Subscription.featureAllowed(this, "adblock")}, пользовательских правил=${customRulesForConfig.lineSequence().count { it.substringBefore('#').isNotBlank() }}, " +
                "РФ напрямую ${AppSettings.ruDirect}, реклама ${AppSettings.adBlock}, приложения режим ${AppSettings.appsMode} (${AppSettings.appsList.size}), " +
                "стек ${if (AppSettings.compatStack) "gvisor (совместимость)" else "mixed"}")
            var first: BoxService? = null
            ensureStartAllowed(token)
            val coreStartAt = android.os.SystemClock.elapsedRealtime()
            AppLog.vpn("этап=sing_box_start_begin · cache=true · узлов=${usable.size}")
            val service = try {
                Libbox.newService(config(cacheFile.path), this).also { first = it; it.start() }
            } catch (e: Exception) {
                val rolledBack = try { RuleUpdater.rollbackPending(this) } catch (rollbackError: Exception) {
                    AppLog.err("ошибка отката локальных наборов правил", rollbackError)
                    false
                }
                AppLog.err(if (rolledBack) "ядро не запустилось с новыми правилами — откатываю rule-set и повторяю запуск"
                    else "ядро не запустилось с кэшем — пробую без него", e)
                try { first?.close() } catch (_: Exception) {}
                try { tunPfd?.close() } catch (_: Exception) {}
                tunPfd = null
                ensureStartAllowed(token)
                if (rolledBack) {
                    try {
                        AppLog.vpn("этап=sing_box_start_retry · rules=rollback · cache=true")
                        Libbox.newService(config(cacheFile.path), this).also { first = it; it.start() }
                    } catch (retryError: Exception) {
                        AppLog.err("повторный запуск после отката правил не удался — пробую без кэша", retryError)
                        try { first?.close() } catch (_: Exception) {}
                        try { tunPfd?.close() } catch (_: Exception) {}
                        tunPfd = null
                        cacheFile.delete()
                        ensureStartAllowed(token)
                        Libbox.newService(config(""), this).also { it.start() }
                    }
                } else {
                    cacheFile.delete()
                    AppLog.vpn("этап=sing_box_start_retry · cache=false")
                    Libbox.newService(config(""), this).also { it.start() }
                }
            }
            AppLog.vpn("этап=sing_box_started · заняло ${android.os.SystemClock.elapsedRealtime() - coreStartAt} мс")
            synchronized(startLock) {
                if (stopRequested) {
                    try { service.close() } catch (_: Exception) {}
                    try { tunPfd?.close() } catch (_: Exception) {}
                    tunPfd = null
                    XrayCore.stop()
                    throw StartCancelledException()
                }
                box = service
                ports = p
                isRunning = true
                upAt = System.currentTimeMillis()
            }
            try { RuleUpdater.markCoreStarted(this) }
            catch (e: Exception) { AppLog.err("не удалось подтвердить локальные наборы после старта ядра", e) }
            try { AppLog.add("RULE", "активные наборы: ${RuleUpdater.status(this)}") }
            catch (e: Exception) { AppLog.err("не удалось записать статус rule-set", e) }
            AppLog.vpn("VPN работает · полное время запуска ${android.os.SystemClock.elapsedRealtime() - startElapsed} мс · TUN=${tunPfd != null} · порты API/SOCKS назначены")
            try { RuleUpdater.updateInBackground(applicationContext) }
            catch (e: Exception) { AppLog.err("не удалось запустить фоновое обновление rule-set", e) }
            // Ядро помнит выбор серверов с прошлого запуска (кэш) — ставим нынешний явно:
            // номера серверов после обновления подписки могли сменить смысл
            Thread {
                val mainSelected = ClashApi.select(p.api, p.secret, "proxy", selected)
                val probeSelected = ClashApi.select(p.api, p.secret, "probe", selected)
                AppLog.vpn("селекторы после запуска: proxy=$mainSelected probe=$probeSelected")
                if (abroad != null) {
                    ClashApi.select(p.api, p.secret, "abroad", abroad)
                    ClashApi.select(p.api, p.secret, "lowping", lowPing?.takeIf { t -> usable.any { it.tag == t } } ?: abroad)
                }
            }.start()
            Widget.update(this)
            startTicker()
            startHealthMonitor()
            // Оверлей и лог: читаем соединения игры у своего же ядра
            if (AppSettings.gameMode) MonitorService.start(this, p.api, p.secret, p.mixed)
        } catch (e: Exception) {
            AppLog.err("этап запуска VPN завершился ошибкой · elapsed=${android.os.SystemClock.elapsedRealtime() - startElapsed} мс · generation=$token", e)
            if (stopRequested || e is StartCancelledException) {
                AppLog.vpn("запуск VPN отменён до завершения")
                stopBox()
            } else {
                Log.e(TAG, "start failed", e)
                AppLog.err("VPN не запустился", e)
                val tail = VpnLog.tail(8)
                lastError = "Не удалось подключить VPN: ${e.message}" + if (tail.isNotEmpty()) "\n\nЖурнал ядра:\n$tail" else ""
                stopBox()
                stopSelf()
            }
        } finally {
            synchronized(startLock) { isStarting = false }
        }
    }

    /**
     * Перезапуск ядра без выключения VPN-сервиса: уведомление и сервис остаются, ядро сразу
     * поднимается заново. Окно без туннеля — доли секунды, а не «выключить, ждать, включить».
     */
    /** Запросить перезапуск из любого потока; фактическая операция всё равно идёт через очередь. */
    private fun requestCoreRestart(reason: String) {
        lifecycleExecutor.execute {
            val token = synchronized(startLock) {
                if (stopRequested || !isRunning) null
                else runGeneration.incrementAndGet().also { isStarting = true }
            }
            if (token != null) restartCore(reason, token)
        }
    }

    private fun restartCore(reason: String, token: Long) {
        AppLog.vpn("перезапуск ядра без выключения VPN: $reason")
        stopBox(keepForeground = true)
        try {
            ensureStartAllowed(token)
            startBox(token)
        } catch (_: StartCancelledException) {
            AppLog.vpn("перезапуск отменён более новой командой")
            synchronized(startLock) { isStarting = false }
        }
    }

    private fun stopBox(keepForeground: Boolean = false) {
        val oldBox: BoxService?
        val oldTun: ParcelFileDescriptor?
        val sessionStarted = upAt
        if (isRunning && sessionStarted > 0L) {
            val duration = (System.currentTimeMillis() - sessionStarted).coerceAtLeast(0L)
            val hours = duration / 3_600_000L
            val minutes = (duration / 60_000L) % 60L
            val seconds = (duration / 1000L) % 60L
            AppLog.vpn("сессия завершена · сервер «${AppLog.name(this, AppSettings.selectedTag)}» · время работы ${hours}ч ${minutes}м ${seconds}с" +
                if (keepForeground) " · перезапуск ядра" else "")
        }
        synchronized(startLock) {
            isRunning = false
            upAt = 0L
            downBps = 0.0
            upBps = 0.0
            ports = null
            oldBox = box
            box = null
            oldTun = tunPfd
            tunPfd = null
        }
        try { Widget.update(this) } catch (_: Exception) {}
        // Старые читатели не должны переживать быстрый restart и цепляться к новому ядру.
        tickerGeneration++
        ticker?.interrupt()
        ticker = null
        trafficReader?.interrupt()
        trafficReader = null
        healthMonitor?.interrupt()
        healthMonitor = null
        ClashApi.stopTraffic()
        XrayCore.stop()
        MonitorService.stop(this)
        try { oldBox?.close() } catch (_: Exception) {}
        try { oldTun?.close() } catch (_: Exception) {}
        if (!keepForeground) stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onRevoke() {
        synchronized(startLock) {
            stopRequested = true
            runGeneration.incrementAndGet()
        }
        AppLog.vpn("Android отозвал VPN (включили другое VPN-приложение или выключили в настройках)")
        // Отзыв разрешения может произойти и посреди запуска, до isRunning = true.
        if (isRunning || isStarting) lastError = "VPN отключился: его забрало другое VPN-приложение. Если оно включается само — " +
            "выключи у него автоподключение и «Постоянный VPN» (Настройки → Сеть и интернет → VPN)."
        lifecycleExecutor.execute { stopBox(); stopSelf() }
    }

    override fun onDestroy() {
        unregisterDeviceStateMonitor()
        synchronized(startLock) {
            stopRequested = true
            runGeneration.incrementAndGet()
        }
        // Очередь гарантирует, что частично поднятые Xray/TUN закроются после завершения START.
        lifecycleExecutor.execute { stopBox() }
        lifecycleExecutor.shutdown()
        super.onDestroy()
    }

    // ------------------------- PlatformInterface -------------------------

    override fun autoDetectInterfaceControl(fd: Int) {
        if (!protect(fd)) throw Exception("protect($fd) failed")
    }

    override fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) throw Exception("нет разрешения на VPN")
        val b = Builder().setSession("Fast VPN").setMtu(options.mtu)
        if (Build.VERSION.SDK_INT >= 29) b.setMetered(false)

        val v4 = options.inet4Address
        while (v4.hasNext()) v4.next().let { b.addAddress(it.address(), it.prefix()) }
        var hasV6 = false
        val v6 = options.inet6Address
        while (v6.hasNext()) v6.next().let { b.addAddress(it.address(), it.prefix()); hasV6 = true }

        if (options.autoRoute) {
            b.addDnsServer(options.dnsServerAddress.value)
            if (!addRoutes(b, options.inet4RouteAddress)) b.addRoute("0.0.0.0", 0)
            if (hasV6 && !addRoutes(b, options.inet6RouteAddress)) b.addRoute("::", 0)

            val include = options.includePackage
            while (include.hasNext()) {
                try { b.addAllowedApplication(include.next()) } catch (_: PackageManager.NameNotFoundException) {}
            }
            val exclude = options.excludePackage
            while (exclude.hasNext()) {
                try { b.addDisallowedApplication(exclude.next()) } catch (_: PackageManager.NameNotFoundException) {}
            }
        }

        val pfd = b.establish() ?: throw Exception(
            "Android не дал поднять VPN. Скорее всего, у другого VPN-приложения включён «Постоянный VPN»: " +
                "Настройки → Сеть и интернет → VPN → шестерёнка у того приложения → выключи «Постоянный VPN» " +
                "и «Блокировать соединения без VPN»."
        )
        synchronized(startLock) {
            if (stopRequested) {
                pfd.close()
                throw StartCancelledException()
            }
            tunPfd = pfd
        }
        AppLog.vpn("этап=tun_established · mtu=${options.mtu} · ipv6=${hasV6} · auto_route=${options.autoRoute}")
        return pfd.fd
    }

    private fun addRoutes(b: Builder, it: RoutePrefixIterator): Boolean {
        var any = false
        while (it.hasNext()) {
            val r = it.next()
            b.addRoute(r.address(), r.prefix())
            any = true
        }
        return any
    }

    override fun usePlatformAutoDetectInterfaceControl() = true
    override fun useProcFS() = Build.VERSION.SDK_INT < 29

    override fun findConnectionOwner(ipProtocol: Int, srcIp: String, srcPort: Int, dstIp: String, dstPort: Int): Int {
        if (Build.VERSION.SDK_INT < 29) return -1
        return cm.getConnectionOwnerUid(
            ipProtocol, InetSocketAddress(srcIp, srcPort), InetSocketAddress(dstIp, dstPort)
        )
    }

    /** uid → пакет: ядро спрашивает на каждое новое соединение, а запрос к системе не бесплатный */
    private val uidPackages = java.util.concurrent.ConcurrentHashMap<Int, String>()

    override fun packageNameByUid(uid: Int): String =
        uidPackages[uid] ?: (packageManager.getPackagesForUid(uid)?.firstOrNull()
            ?: throw Exception("нет пакета для uid $uid")).also { uidPackages[uid] = it }

    override fun uidByPackageName(packageName: String): Int =
        packageManager.getPackageUid(packageName, 0)

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        val cb = object : ConnectivityManager.NetworkCallback() {
            // Ядру сообщаем только о реальной смене сети (интерфейса): каждое такое сообщение
            // может сбросить соединения, а мобильная сеть дёргает свойства постоянно.
            private var lastKey: String? = null
            private var lastAddrs: String? = null
            private var lastDns: String? = null
            private var current: Network? = null
            private val main = android.os.Handler(android.os.Looper.getMainLooper())

            private fun update(network: Network?) {
                val lp: LinkProperties? = network?.let { cm.getLinkProperties(it) }
                val name = lp?.interfaceName
                coreNetwork = if (name != null) network else null
                if (name == null) {
                    if (!lastKey.isNullOrEmpty()) {
                        val lostInterface = lastKey
                        lastKey = ""
                        lastDns = null
                        signalNetworkChange()
                        AppLog.net("сеть пропала · интерфейс=$lostInterface")
                        listener.updateDefaultInterface("", -1, false, false)
                    }
                    return
                }
                val idx = try { JavaInterface.getByName(name)?.index ?: -1 } catch (_: Exception) { -1 }
                val key = "$name/$idx"
                // Тот же интерфейс, но новый адрес: мобильная переподключилась (в дороге — часто,
                // и уже в другом регионе). Ядру сообщать нечего, а сторожу — проверить связь
                val addrs = lp.linkAddresses.joinToString(",") { it.address.hostAddress ?: "" }
                val addrsChanged = lastAddrs != null && addrs != lastAddrs
                lastAddrs = addrs
                val dns = lp.dnsServers.joinToString(",") { it.hostAddress ?: "" }
                val dnsChanged = lastDns != null && dns != lastDns
                lastDns = dns
                if (key == lastKey) {
                    if (dnsChanged) {
                        val caps = cm.getNetworkCapabilities(network)
                        val expensive = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
                        // Тот же интерфейс, но новые DNS: сообщаем ядру об обновлении интерфейса,
                        // чтобы оно не продолжало использовать устаревшие сетевые параметры.
                        try { listener.updateDefaultInterface(name, idx, expensive, false) } catch (_: Exception) {}
                    }
                    if (addrsChanged || dnsChanged) {
                        val caps = cm.getNetworkCapabilities(network)
                        val transport = when {
                            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
                            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
                            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
                            else -> "other"
                        }
                        AppLog.net("параметры сети изменились · интерфейс=$name/$idx · transport=$transport · validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} · адреса=${lp.linkAddresses.size} · DNS-серверов=${lp.dnsServers.size} · адрес изменился=$addrsChanged · DNS изменился=$dnsChanged")
                        signalNetworkChange()
                        try {
                            Connector.onNetworkChanged(
                                this@BoxVpnService,
                                if (dnsChanged) "изменились DNS-серверы" else "сменился адрес в сети"
                            )
                        } catch (_: Exception) {}
                    }
                    return
                }
                val first = lastKey == null
                lastKey = key
                val caps = cm.getNetworkCapabilities(network)
                val expensive = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
                val transport = when {
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
                    else -> "other"
                }
                listener.updateDefaultInterface(name, idx, expensive, false)
                AppLog.net("сеть сменилась: $name/$idx · transport=$transport · validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} · адресов=${lp.linkAddresses.size} · DNS-серверов=${lp.dnsServers.size} · ${ServerTester.netKey(this@BoxVpnService)}${if (expensive) ", платная" else ""}")
                // Автоподключение: на Wi-Fi выключить VPN, если он включался сам
                try { AutoConnect.onNetworkChanged(this@BoxVpnService) } catch (_: Exception) {}
                if (!first) {
                    signalNetworkChange()
                    try { Connector.onNetworkChanged(this@BoxVpnService, "сменилась сеть") } catch (_: Exception) {}
                }
            }

            override fun onAvailable(network: Network) {
                current = network
                update(network)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                current = network
                update(network)
            }
            override fun onLost(network: Network) {
                if (current == network) current = null
                // При переключении сетей новая обычно приходит следом — не дёргаем ядро зря
                main.postDelayed({ if (current == null) update(null) }, 1500)
            }
        }
        networkCallback = cb
        // Важно: не «сеть по умолчанию» — после подъёма VPN ею для нас станет сам туннель,
        // ядро привяжется к нему и уйдёт в петлю. Берём лучшую сеть БЕЗ VPN, как официальный клиент.
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        if (Build.VERSION.SDK_INT >= 31) {
            cm.registerBestMatchingNetworkCallback(request, cb, android.os.Handler(android.os.Looper.getMainLooper()))
        } else {
            cm.requestNetwork(request, cb)
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        networkCallback?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        networkCallback = null
        coreNetwork = null
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val list = ArrayList<BoxInterface>()
        for (network in cm.allNetworks) {
            val lp = cm.getLinkProperties(network) ?: continue
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val name = lp.interfaceName ?: continue
            val ji = try { JavaInterface.getByName(name) } catch (_: Exception) { null } ?: continue
            val bi = BoxInterface()
            bi.name = name
            bi.index = ji.index
            bi.mtu = try { ji.mtu } catch (_: Exception) { 1500 }
            bi.addresses = StrIter(lp.linkAddresses.map { "${it.address.hostAddress}/${it.prefixLength}" })
            bi.dnsServer = StrIter(lp.dnsServers.mapNotNull { it.hostAddress })
            var flags = 0
            if (ji.isUp) flags = flags or 1
            if (ji.isLoopback) flags = flags or 8
            if (ji.isPointToPoint) flags = flags or 16
            if (ji.supportsMulticast()) flags = flags or 4096
            bi.flags = flags
            bi.type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
            bi.metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            list.add(bi)
        }
        val it = list.iterator()
        return object : NetworkInterfaceIterator {
            override fun hasNext() = it.hasNext()
            override fun next(): BoxInterface = it.next()
        }
    }

    override fun underNetworkExtension() = false
    override fun includeAllNetworks() = false
    override fun readWIFIState(): WIFIState = WIFIState("", "")
    override fun clearDNSCache() {}
    override fun sendNotification(notification: io.nekohasekai.libbox.Notification) {}
    /** id соединения ядра → «куда, через что»: чтобы в ошибке было видно адрес, а не только номер */
    private val connDest = object : LinkedHashMap<String, String>(256, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 3000
    }
    private val ansi = Regex("\u001B\\[[0-9;]*m")
    private val connId = Regex("""\[(\d+) [^\]]*\]""")
    private val outTo = Regex("""outbound/([\w-]+)\[([^\]]*)\]: outbound (?:packet )?connection to (\S+)""")

    private fun routeName(type: String, tag: String) =
        if (type == "direct") "напрямую" else "$type «${AppLog.name(this, tag)}»"

    override fun writeLog(message: String) {
        val plain = message.replace(ansi, "")
        if (plain.startsWith("INFO") || plain.startsWith("DEBUG")) {
            // Обычный ход соединений в журнал не пишем — только запоминаем, куда шло соединение
            val m = outTo.find(plain) ?: return
            val id = connId.find(plain)?.groupValues?.get(1) ?: return
            val (type, tag, dest) = m.destructured
            // Название сервера — только когда понадобится (ошибка): на каждое соединение дорого
            synchronized(connDest) { connDest[id] = "$type\u0000$tag\u0000$dest" }
            return
        }
        Log.i("sing-box", message)
        // Штатный шум ядра в журнал отчёта не пишем (из-за него лог и раздувался до 1 МБ):
        // нормальное закрытие WS (код 1000), «endpoint not connected» на fake-IP 198.18.x.x
        if (plain.contains("ws closed: 1000") || plain.contains("ws closed: 1001") ||
            (plain.contains("endpoint not connected") && plain.contains("198.18."))
        ) return
        val severity = when {
            plain.startsWith("FATAL") || plain.startsWith("PANIC") -> "fatal"
            plain.startsWith("ERROR") -> "error"
            plain.startsWith("WARN") -> "warning"
            else -> "notice"
        }
        val subsystem = when {
            plain.contains("dns", true) || plain.contains("resolve", true) -> "dns"
            plain.contains("tls", true) || plain.contains("handshake", true) -> "tls"
            plain.contains("tun", true) || plain.contains("route", true) -> "tun-routing"
            plain.contains("dial", true) || plain.contains("connect", true) -> "connection"
            plain.contains("outbound", true) || plain.contains("proxy", true) -> "outbound"
            else -> "core"
        }
        AppLog.add("CORE", "severity=$severity subsystem=$subsystem message=${plain.take(1800)}")
        val id = connId.find(plain)?.groupValues?.get(1)
        val dest = id?.let { synchronized(connDest) { connDest[it] } }?.split('\u0000')?.takeIf { it.size == 3 }
        VpnLog.add(if (dest != null) "$message  ⟶ ${dest[2]} через ${routeName(dest[0], dest[1])}" else message)
        // Прошивка не дала ядру привязать обработчик TCP к VPN — трафик приложений не идёт.
        // Один раз сами включаем режим совместимости (стек gVisor) и переподключаемся.
        if (message.contains("bind forwarder to interface") && !AppSettings.compatStack && !compatSwitching) {
            compatSwitching = true
            AppSettings.compatStack = true
            AppSettings.save(this)
            AppLog.vpn("ядру не дали привязать TCP к VPN-интерфейсу — включаю режим совместимости и переподключаюсь")
            val ctx = applicationContext
            Thread {
                try {
                    // Ждём, пока подключение доделается, чтобы не перебить его на полпути
                    var waited = 0
                    while ((isStarting || Connector.busy) && waited < 30_000) { Thread.sleep(300); waited += 300 }
                    if (isRunning) requestCoreRestart("режим совместимости") else Connector.connect(ctx)
                } finally {
                    compatSwitching = false
                }
            }.start()
        }
    }

    @Volatile private var compatSwitching = false

    private class StrIter(items: List<String>) : StringIterator {
        private val it = items.iterator()
        private val size = items.size
        override fun hasNext() = it.hasNext()
        override fun next(): String = it.next()
        override fun len() = size
    }
}
