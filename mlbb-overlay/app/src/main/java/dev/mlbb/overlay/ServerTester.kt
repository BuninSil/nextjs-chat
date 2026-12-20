package dev.mlbb.overlay

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Подбор сервера.
 *
 * Пинг — время TCP-рукопожатия напрямую до VPN-сервера, в обход туннеля
 * (через «настоящую» сеть телефона): один круг туда-обратно, как в Karing.
 * Три замера на сервер: лучший — пинг, разница — разброс.
 *
 * Работоспособность проверяется отдельно через ядро (запрос сквозь сервер),
 * только у лучших кандидатов — чтобы не выбрать живой по пингу, но мёртвый сервер.
 */
object ServerTester {
    private const val CHECK_URL = "http://www.gstatic.com/generate_204"
    private const val RU_BONUS = 10
    private const val UDP_BONUS = 8

    data class Result(val medianMs: Int, val jitterMs: Int, val score: Int, val lossPercent: Int = 0)

    /**
     * Результаты замеров. results[tag] == null и containsKey(tag) — сервер не ответил.
     * ConcurrentHashMap не хранит null, поэтому неответившие лежат отдельным множеством.
     */
    class Results {
        private val ok = ConcurrentHashMap<String, Result>()
        private val failed = ConcurrentHashMap.newKeySet<String>()

        operator fun get(tag: String): Result? = ok[tag]
        fun containsKey(tag: String) = ok.containsKey(tag) || failed.contains(tag)
        @Synchronized fun clear() { ok.clear(); failed.clear() }
        @Synchronized fun put(tag: String, r: Result?) {
            if (r == null) { ok.remove(tag); failed.add(tag) } else { failed.remove(tag); ok[tag] = r }
        }
        /** Снимок для сортировки UI: результат и признак «не ответил» читаются атомарно. */
        @Synchronized fun snapshot(): Map<String, Result?> = LinkedHashMap<String, Result?>().apply {
            ok.forEach { (tag, result) -> put(tag, result) }
            failed.forEach { tag -> put(tag, null) }
        }
        fun ranked(): List<String> = ok.entries.sortedBy { it.value.score }.map { it.key }
    }

    val results = Results()
    private val measuring = AtomicBoolean(false)
    private val measurementGeneration = AtomicLong(0L)

    /** Отменить результаты текущего замера после смены сети или перезапуска VPN. */
    fun invalidateMeasurements() {
        measurementGeneration.incrementAndGet()
        results.clear()
    }

    /** Сериализация изменений proxy/probe и отдельная блокировка изолированного route-check. */
    private val selectorLock = Any()
    private val routeCheckLock = Any()

    /** Проверяемый сервер — только для замеров приложения, трафик пользователя не трогаем. */
    fun probe(p: BoxConfig.Ports, tag: String): Boolean = synchronized(selectorLock) {
        ClashApi.select(p.api, p.secret, "probe", tag)
    }

    /** Сервер для всего трафика (и для замеров — тоже он). */
    fun selectMain(p: BoxConfig.Ports, tag: String): Boolean = synchronized(selectorLock) {
        val ok = ClashApi.select(p.api, p.secret, "proxy", tag)
        ClashApi.select(p.api, p.secret, "probe", tag)
        ok
    }

    /** Звонки, игры и прочий UDP — через этот сервер (самый низкий пинг из рабочих); null — как «abroad» */
    @Volatile var lowTag: String? = null

    /** Горячий запасной: второй рабочий сервер, уже проверенный, — на него переключаемся за секунду */
    @Volatile var standby: String? = null

    /** Пинг до интернета через сервер (мс) или null — не отвечает. Трафик пользователя не трогает. */
    fun delayMs(tag: String, timeoutMs: Int = 3000): Int? {
        val p = BoxVpnService.ports ?: return null
        return ClashApi.delay(p.api, p.secret, tag, CHECK_URL, timeoutMs)
    }

    /**
     * Проверяет не только outbound через Clash API, но и локальный SOCKS-вход, которым пользуются
     * собственные проверки приложения. Вход mixed-in направляет запрос через selector probe.
     * Это ловит случаи, когда /proxies/{tag}/delay отвечает, а рабочий путь клиента не проходит.
     */
    private val ROUTE_CHECK_URLS = listOf(
        CHECK_URL,
        "https://cp.cloudflare.com/generate_204"
    )

    private fun mixedHttpCheck(port: Int, url: String): Boolean {
        var connection: java.net.HttpURLConnection? = null
        return try {
            val proxy = java.net.Proxy(java.net.Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
            connection = java.net.URL(url).openConnection(proxy) as java.net.HttpURLConnection
            connection.connectTimeout = 2500
            connection.readTimeout = 2500
            // Редиректы и любые 200-ответы могут быть captive portal оператора.
            // Для generate_204 принимаем только настоящий пустой HTTP 204.
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Connection", "close")
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.responseCode == 204
        } catch (_: Exception) {
            false
        } finally {
            try { connection?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Проверяет конкретный outbound через локальный SOCKS-вход. Проверка и временное переключение
     * probe выполняются атомарно относительно остальных замеров; основной proxy пользователя не трогаем.
     */
    fun verifyRoute(ctx: Context, tag: String): Boolean = synchronized(routeCheckLock) {
        val p = BoxVpnService.ports ?: return@synchronized false
        val previous = ClashApi.now(p.api, p.secret, "route-check")
            ?: AppSettings.selectedTag.takeIf { it.isNotBlank() }
            ?: return@synchronized false
        if (!ClashApi.select(p.api, p.secret, "route-check", tag)) {
            AppLog.srv("проверка маршрута: не удалось выбрать «${AppLog.name(ctx, tag)}» в изолированном route-check")
            return@synchronized false
        }
        try {
            val ok = ROUTE_CHECK_URLS.any { mixedHttpCheck(p.routeCheck, it) }
            AppLog.srv("проверка маршрута «${AppLog.name(ctx, tag)}» через отдельный SOCKS route-check: ${if (ok) "HTTP 204 получен" else "нет корректного HTTP 204"}")
            ok
        } finally {
            if (previous != tag) ClashApi.select(p.api, p.secret, "route-check", previous)
        }
    }

    /** Полная проверка кандидата: Clash delay плюс реальный HTTP 204 через локальный SOCKS. */
    fun healthy(ctx: Context, tag: String, timeoutMs: Int = 3000): Boolean {
        val p = BoxVpnService.ports ?: return false
        if (ClashApi.delay(p.api, p.secret, tag, CHECK_URL, timeoutMs) == null) return false
        return verifyRoute(ctx, tag)
    }

    /**
     * Честная задержка через туннель: несколько запросов к generate_204 ЧЕРЕЗ этот сервер (а не
     * TCP до фронта CDN — тот у всех ~30 мс и ничего не говорит). Возвращает медиану, разброс и
     * число потерь; null — сервер не ответил ни разу. Трафик пользователя не трогает (Clash API
     * тестирует конкретный outbound, не переключая селектор).
     */
    private fun realDelay(p: BoxConfig.Ports, tag: String, samples: Int = 3, timeoutMs: Int = 2200): Triple<Int, Int, Int>? {
        val ms = ArrayList<Int>(samples)
        repeat(samples) { if (BoxVpnService.isRunning) ClashApi.delay(p.api, p.secret, tag, CHECK_URL, timeoutMs)?.let { ms.add(it) } }
        if (ms.isEmpty()) return null
        ms.sort()
        return Triple(ms[ms.size / 2], ms.last() - ms.first(), samples - ms.size)
    }

    /**
     * Найти горячий запасной: первый живой из лучших по пингу (кроме выбранного; в обычном
     * режиме — с выходом за границей). Проверка идёт прямо через сервер, без переключений.
     */
    /** Тот же физический сервер (один хост:порт) — чтобы запасной не оказался копией текущего */
    private fun sameHost(a: Subscription.Node?, b: Subscription.Node?) =
        a != null && b != null && a.server == b.server && a.port == b.port

    fun refreshStandby(ctx: Context) {
        val sel = AppSettings.selectedTag
        val byTag = Subscription.usable(ctx).filterNot { isSeparator(it) }.associateBy { it.tag }
        val selNode = byTag[sel]
        val ranked = results.ranked().ifEmpty { byTag.keys.toList() }
        for (t in (ranked + byTag.keys).distinct()) {
            if (t == sel) continue
            val n = byTag[t] ?: continue
            if (sameHost(n, selNode)) continue // тот же хост, что и текущий — не запасной
            if (!AppSettings.gameMode && exitsRussia(n)) continue
            if (!healthy(ctx, t)) { results.put(t, null); continue }
            if (standby != t) AppLog.srv("запасной сервер: «${Ui.cleanName(n)}»")
            standby = t
            return
        }
        standby = null
    }

    /**
     * Звонки и игры — через сервер с самым низким пингом из живых (с выходом за границей);
     * скачивание и видео — через выбранный, самый быстрый по скорости.
     */
    fun pickLowPing(ctx: Context, alive: Collection<String>) {
        if (AppSettings.gameMode || !AppSettings.autoSelect || AppSettings.selectedTag == XrayCore.BYPASS) return
        val p = BoxVpnService.ports ?: return
        val byTag = Subscription.usable(ctx).associateBy { it.tag }
        val best = alive.filter { t -> byTag[t]?.let { !exitsRussia(it) && it.xrayLink == null } == true }
            .sortedBy { results[it]?.medianMs ?: Int.MAX_VALUE }
            .firstOrNull { healthy(ctx, it) } ?: return
        if (ClashApi.select(p.api, p.secret, "lowping", best)) {
            if (lowTag != best) AppLog.srv("звонки и игры: через «${AppLog.name(ctx, best)}» — самый низкий пинг (${results[best]?.medianMs} ms)")
            lowTag = best
        }
    }

    /** Скорость загрузки через сервер (tag -> Мбит/с), из короткого замера. */
    val speed = ConcurrentHashMap<String, Double>()

    /**
     * Обычный режим: среди лучших по пингу рабочих серверов выбирает самый быстрый по загрузке.
     * Замеры идут через «probe» — трафик пользователя всё это время на текущем сервере.
     * Текущий сервер меряется тоже и меняется, только если другой заметно быстрее: короткий
     * замер шумный, и без этого сервер прыгал бы туда-сюда.
     */
    // Гистерезис: не дёргаем сервер из-за одного удачного замера соседа — переключаемся, только
    // когда кандидат заметно быстрее два замера подряд.
    @Volatile private var switchCandidate: String? = null
    @Volatile private var switchCount = 0

    /**
     * Выбор по честной задержке. Среди текущего и топ-кандидатов (ranked — уже по задержке) берём
     * самый быстрый по реальному RTT. Текущий меняем, только если другой стабильно (два замера)
     * быстрее на 20%+ И не дохлый по скорости (порог 5 Мбит/с). Скорость — только порог «живой»,
     * выбор идёт по задержке: раньше выбирали по скорости, а она упиралась в потолок канала и все
     * серверы казались одинаковыми.
     */
    fun pickFastest(ctx: Context, ranked: List<String>, candidates: Int = Int.MAX_VALUE, firstWins: Boolean = false, progress: (Int, Int) -> Unit = { _, _ -> }): String? {
        val p = BoxVpnService.ports ?: return null
        val current = AppSettings.selectedTag
        val nodeOf = Subscription.usable(ctx).associateBy { it.tag }
        // В обычном режиме не выбираем российский выход: он не решает задачу разблокировки.
        val eligible = nodeOf.filter { (_, node) ->
            !isSeparator(node) && !Subscription.isReserve(node) &&
                (AppSettings.gameMode || !exitsRussia(node))
        }.keys
        // Исторический порядок Autopilot не должен скрывать новый быстрый узел.
        val measured = ranked.filter { it in eligible && results[it] != null }
            .sortedBy { results[it]?.score ?: Int.MAX_VALUE }
        val cand = (listOf(current).filter { it in eligible && results[it] != null } +
            measured.filter { it != current }).distinct().take(candidates.coerceAtLeast(1))
        // Свежая реальная задержка текущего и кандидатов — разом
        val delay = ConcurrentHashMap<String, Int>()
        val pool = Executors.newFixedThreadPool(cand.size.coerceIn(1, 8))
        val n = AtomicInteger()
        for (tag in cand) pool.execute {
            // HTTP-проверка через конкретный outbound подтверждает прохождение трафика.
            // Не подменяем ею прямой TCP RTT, который показываем пользователю как пинг сервера.
            val routeOk = realDelay(p, tag, samples = 2) != null
            if (routeOk) delay[tag] = results[tag]?.medianMs ?: Int.MAX_VALUE
            else nodeOf[tag]?.let { Autopilot.record(ctx, it, ok = false) }
            progress(n.incrementAndGet(), cand.size)
        }
        pool.shutdown()
        pool.awaitTermination(15, TimeUnit.SECONDS)
        if (!BoxVpnService.isRunning) return null
        val alive = delay.keys
        // Запасной и сервер для звонков/игр — из живых, по задержке
        pickLowPing(ctx, alive)
        ranked.firstOrNull { t -> t != current && t in alive && nodeOf[t]?.let { !exitsRussia(it) && !sameHost(it, nodeOf[current]) } == true && healthy(ctx, t) }?.let {
            if (it != standby) AppLog.srv("запасной сервер: «${AppLog.name(ctx, it)}» (${delay[it]} мс)")
            standby = it
        }
        if (alive.isEmpty()) { AppLog.srv("подбор: ни один сервер не ответил через туннель"); return pickWorking(ctx, ranked) }
        // Комбинированный скор: скорость (главное) × пинг × стабильность. По одному пингу выбирался
        // сервер с низкой задержкой, но 1 Мбит/с (как в логе); по одной скорости — упиралось в потолок
        // канала. Свежий тест скорости гоняем только для текущего и 3 лучших по пингу (мобильный трафик),
        // остальным берём запомненную скорость.
        val byDelay = alive.sortedBy { delay[it] ?: Int.MAX_VALUE }
        for (t in (listOf(current).filter { it in alive } + byDelay).distinct().take(3)) {
            if (!BoxVpnService.isRunning) break
            if (probe(p, t)) {
                val mb = SpeedTest.quickDownload()
                if (mb != null) speed[t] = mb
                nodeOf[t]?.let { Autopilot.record(ctx, it, ok = mb != null, mbps = mb) }
            }
        }
        probe(p, current)
        fun latencyScore(t: String): Int = results[t]?.score ?: delay[t] ?: Int.MAX_VALUE
        fun reliability(t: String): Double =
            nodeOf[t]?.let { Autopilot.confidence(ctx, it)?.first } ?: 0.5
        // Карантин: сервер, падавший 2+ раза за 6 ч, в автовыборе не берём (текущий — исключение).
        val selectable = alive.filter { it == current || nodeOf[it]?.let { n -> !Autopilot.quarantined(ctx, n) } ?: true }
            .ifEmpty { alive.toList() }
        // Скорость — только фильтр явно непригодного канала, а не множитель,
        // способный перебить большую разницу в задержке и удерживать старый сервер.
        val aboveFloor = selectable.filter { speed[it]?.let { mb -> mb >= 3.0 } ?: true }.ifEmpty { selectable }
        // Не даём delay API маскировать сломанный маршрут и у текущего сервера тоже:
        // если текущий не проходит SOCKS, его нельзя оставить из-за гистерезиса по пингу.
        val verifiedRoutes = HashMap<String, Boolean>()
        fun routeVerified(tag: String): Boolean {
            verifiedRoutes[tag]?.let { return it }
            val ok = verifyRoute(ctx, tag)
            verifiedRoutes[tag] = ok
            if (!ok) {
                delay.remove(tag)
                results.put(tag, null)
                nodeOf[tag]?.let { Autopilot.record(ctx, it, ok = false) }
                AppLog.srv("подбор: «${AppLog.name(ctx, tag)}» отвечает на delay, но SOCKS-маршрут не работает")
            }
            return ok
        }
        if (current in alive) routeVerified(current)
        val best = aboveFloor
            .sortedWith(compareBy<String> { latencyScore(it) }.thenByDescending { reliability(it) })
            .firstOrNull { routeVerified(it) } ?: run {
                probe(p, current)
                AppLog.srv("подбор: кандидаты отвечают на delay, но ни один не прошёл проверку SOCKS")
                return pickWorking(ctx, ranked)
            }
        fun mb(t: String) = speed[t]?.let { String.format(java.util.Locale.US, "%.0f Мбит/с", it) } ?: "—"
        // Автопереключение: новый узел должен быть быстрее минимум на 20%.
        val currentScore = latencyScore(current)
        val bestScore = latencyScore(best)
        if (current in alive && bestScore >= (currentScore * 0.8).toInt()) {
            switchCandidate = null; switchCount = 0
            nodeOf[current]?.let { Autopilot.record(ctx, it, ok = true) }
            if (best == current) AppLog.srv("текущий сервер «${AppLog.name(ctx, current)}» — лучший (${delay[current]} мс, ${mb(current)})")
            else AppLog.srv("оставляю «${AppLog.name(ctx, current)}» — ${delay[current]} мс, ${mb(current)} (лучший «${AppLog.name(ctx, best)}» не выгоднее)")
            return current
        }
        // Лучший заметно выгоднее. Ручное подключение (firstWins) — сразу; фоновая плановая проверка —
        // только после подтверждения во втором замере подряд, чтобы не дёргаться из-за спайка.
        if (!firstWins && current in alive) {
            if (best != switchCandidate) { switchCandidate = best; switchCount = 1 } else switchCount++
            if (switchCount < 2) {
                AppLog.srv("«${AppLog.name(ctx, best)}» выгоднее (${delay[best]} мс, ${mb(best)}) — подтверждаю в следующий замер")
                return current
            }
        }
        if (!selectMain(p, best)) {
            AppLog.srv("подбор: не удалось применить «${AppLog.name(ctx, best)}» в основной proxy selector")
            return current
        }
        AppSettings.selectedTag = best
        AppSettings.save(ctx)
        switchCandidate = null; switchCount = 0
        if (standby == best) standby = null
        applyAbroad(ctx)
        AppLog.srv("переключаю на «${AppLog.name(ctx, best)}» — ${delay[best]} мс, ${mb(best)}")
        return best
    }

    @Volatile
    var testing = false
        private set

    private val ruWords = listOf("🇷🇺", "москва", "moscow", "россия", "russia", "санкт", "петербург", "spb", "msk")

    fun isRussian(n: Subscription.Node): Boolean {
        exitCountry[n.tag]?.let { return it == "RU" }
        val name = n.name.lowercase()
        if (ruWords.any { name.contains(it) }) return true
        // По базе — только для IP: домен пришлось бы резолвить (нельзя на главном потоке)
        if (!n.server.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) return false
        return GeoDb.lookup(n.server)?.countryCode.equals("RU", true)
    }

    /** Строки-разделители в подписках («Локации под обход ⬇️») — не серверы. */
    fun isSeparator(n: Subscription.Node) = n.name.contains("⬇") || n.name.contains("⬆")

    /**
     * «Настоящая» сеть телефона (Wi-Fi/мобильная), не VPN — та, через которую реально идёт трафик.
     * Не первая попавшаяся: Xiaomi и др. держат мобильный интернет поднятым рядом с Wi-Fi, и пинг
     * уходил через мобильную сеть (с её белыми списками) — у серверов были кресты, хотя Wi-Fi работал.
     */
    fun underlying(ctx: Context): Network? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        fun real(n: Network?) = n?.let { cm.getNetworkCapabilities(it) }?.let {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        } == true
        // VPN включён — та же сеть, что у ядра
        BoxVpnService.coreNetwork?.takeIf { BoxVpnService.isRunning && real(it) }?.let { return it }
        // VPN выключен — сеть по умолчанию
        cm.activeNetwork?.takeIf { real(it) }?.let { return it }
        // Иначе лучшая из настоящих: рабочая (проверенная Android), Wi-Fi > кабель > мобильная
        @Suppress("DEPRECATION")
        return cm.allNetworks.filter { real(it) }.maxByOrNull { n ->
            val c = cm.getNetworkCapabilities(n) ?: return@maxByOrNull 0
            (if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 10 else 0) + when {
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 3
                c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 2
                c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                else -> 0
            }
        }
    }

    /**
     * Работает чужой VPN (не наш). Пока он включён, Android не пускает приложение мимо него,
     * и прямой замер пинга до серверов не проходит — мерить надо после подключения своего VPN.
     */
    fun otherVpnActive(ctx: Context): Boolean {
        if (BoxVpnService.isRunning || CaptureVpnService.isRunning) return false
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    }

    private fun tcpRtt(net: Network?, addr: InetAddress, port: Int, timeoutMs: Int = 1500): Int? = try {
        Socket().use { s ->
            // Если Android не смог привязать сокет к физической сети, нельзя продолжать
            // через default route: при активном VPN проверка иначе уйдёт в сам туннель
            // и ложно подтвердит наличие интернета.
            if (net != null) net.bindSocket(s)
            val t = System.nanoTime()
            s.connect(InetSocketAddress(addr, port), timeoutMs)
            ((System.nanoTime() - t) / 1_000_000).toInt().coerceAtLeast(1)
        }
    } catch (_: Exception) {
        null
    }

    /** Достучаться ли напрямую (мимо туннеля) до host:port — для диагностики маршрутов (7844 и т.п.) */
    fun directReach(ctx: Context, host: String, port: Int, timeoutMs: Int = 2500): Boolean =
        tcpRtt(underlying(ctx), InetAddress.getByName(host), port, timeoutMs) != null

    /** Медиана трёх свежих замеров задержки через туннель — устойчивая база для сторожа (не один «удачный») */
    fun baseline3(tag: String): Int? {
        val p = BoxVpnService.ports ?: return null
        return realDelay(p, tag, samples = 3)?.first
    }

    /**
     * Есть ли вообще интернет (мимо VPN): Android подтверждает сеть и хоть один из DNS-серверов
     * (Яндекс, Google) отвечает. Нужно, чтобы не принять «пропала связь» (дорога, лифт, за городом)
     * за «сломался обход/сервер» — и не гонять зря подборы и уведомления.
     */
    /** Российские эталоны: если ни один не открывается напрямую — проблема в сети, а не в сервере */
    private val RU_REFS = listOf("ya.ru", "vk.com", "gosuslugi.ru", "dzen.ru")

    fun internetUp(ctx: Context): Boolean {
        val net = underlying(ctx) ?: return false
        // Пробуем реально открыть российские сайты мимо туннеля: резолвим через саму сеть (её DNS,
        // не fakeip) и коннектимся на 443. Хоть один открылся — интернет есть, и «сервер не ответил»
        // значит сервер мёртв. Утром в логе было «0 из 70» и vk.ru не резолвился — тогда это проблема
        // сети, и дёргать серверы бессмысленно. Коннект до DNS-портов (8.8.8.8:53) как «интернет есть»
        // больше не считаем: он проходил сквозь ТСПУ даже когда реальные сайты лежали.
        // Требуем именно РЕЗОЛВ + коннект: если DNS сети лёг (name error на vk.ru, как в логе), то и
        // наши серверы по именам не резолвятся — это «сети нет», а не «серверы мертвы». Голого коннекта
        // по IP (77.88.8.8:443) для «интернет есть» уже недостаточно: он проходил, когда DNS не работал.
        for (host in RU_REFS) {
            val addr = try {
                (net.getAllByName(host)).firstOrNull { it is Inet4Address }
            } catch (_: Exception) { null } ?: continue
            if (tcpRtt(net, addr, 443, 2500) != null) return true
        }
        return false
    }

    /**
     * Меряет задержку до всех серверов. Если VPN поднят — честно, через туннель до generate_204
     * (реальный RTT), иначе — приблизительно, по TCP до сервера (VPN ещё не запущен). Возвращает
     * теги от лучшего к худшему.
     */
    fun measure(ctx: Context, progress: (Int, Int) -> Unit): List<String> {
        // Не допускаем параллельные прогоны: старый результат не должен перезаписать новый.
        if (!measuring.compareAndSet(false, true)) return results.ranked()
        val generation = measurementGeneration.get()
        val networkAtStart = netKey(ctx)
        val vpnStartedAt = BoxVpnService.upAt
        try {
        // Резервные бесплатные серверы в обычный перебор не берём — они подключаются только
        // как крайний вариант, через [pickReserve]; иначе каждый замер пинговал бы их зря
        val nodes = Subscription.usable(ctx).filterNot { isSeparator(it) || Subscription.isReserve(it) }
        val net = underlying(ctx)
        val game = AppSettings.gameMode
        val p = BoxVpnService.ports
        loadExits(ctx)
        testing = true
        results.clear()
        val done = AtomicInteger()
        val pool = Executors.newFixedThreadPool(if (p != null) 20 else 16)
        for (n in nodes) {
            pool.execute {
                if (generation != measurementGeneration.get()) {
                    progress(done.incrementAndGet(), nodes.size)
                    return@execute
                }
                // Единая методика при включённом и выключенном VPN: TCP connect к самому
                // серверу через физическую сеть (Network.bindSocket обходит наш VPN).
                // Это RTT транспортного узла, а не HTTP-задержка до случайного CDN.
                val addr = try {
                    (net?.getAllByName(n.server) ?: InetAddress.getAllByName(n.server))
                        .firstOrNull { it is Inet4Address }
                } catch (_: Exception) { null }
                val samples = if (addr == null) emptyList() else
                    (1..5).mapNotNull { tcpRtt(net, addr, n.port, 1800) }
                val r: Result? = if (samples.isEmpty()) null else {
                    val sorted = samples.sorted()
                    val median = sorted[sorted.size / 2]
                    val jitter = sorted.last() - sorted.first()
                    val lost = 5 - samples.size
                    var score = median + jitter / 2 + lost * 400
                    if (game && isRussian(n)) score -= RU_BONUS
                    if (game && n.nativeUdp) score -= UDP_BONUS
                    Result(median, jitter, score, lost * 100 / 5)
                }
                if (generation == measurementGeneration.get()) results.put(n.tag, r)
                progress(done.incrementAndGet(), nodes.size)
            }
        }
        pool.shutdown()
        val completed = pool.awaitTermination(80, TimeUnit.SECONDS)
        if (!completed) {
            // Поздние ответы зависших задач не должны попасть в рейтинг после возврата из функции.
            measurementGeneration.compareAndSet(generation, generation + 1L)
            pool.shutdownNow()
        }
        val networkChanged = generation != measurementGeneration.get() || networkAtStart != netKey(ctx)
        val vpnChanged = p != null && (!BoxVpnService.isRunning || BoxVpnService.upAt != vpnStartedAt)
        if (!completed || networkChanged || vpnChanged) {
            results.clear()
            AppLog.srv("замер отменён: сеть или VPN изменились либо проверка превысила лимит времени")
            return emptyList()
        }
        val byTag = nodes.associateBy { it.tag }
        var ranked = results.ranked()
        AppLog.srv("пинг до серверов: ответили ${ranked.size} из ${nodes.size} (сеть ${netKey(ctx)}); лучшие: " +
            ranked.take(5).joinToString { t ->
                val r = results[t]
                "${byTag[t]?.let { Ui.cleanName(it) }} ${r?.medianMs} ms · jitter ${r?.jitterMs} ms · потери ${r?.lossPercent}%"
            })
        if (game) {
            // Игровой режим: российские серверы всегда первыми (ближе к серверам MLBB в РФ),
            // зарубежные — только запасным вариантом
            val (ru, other) = ranked.partition { tag -> byTag[tag]?.let { isRussian(it) } == true }
            ranked = ru + other
        } else {
            // Обычный режим: VPN с выходом в России ничего не разблокирует (Telegram, YouTube…) —
            // такие серверы только запасным вариантом
            val (ru, other) = ranked.partition { tag -> byTag[tag]?.let { exitsRussia(it) } == true }
            // Автопилот: сначала то, что уже работало в этой сети, с учётом скорости
            ranked = Autopilot.order(ctx, other, byTag) { results[it]?.medianMs } + ru
        }
        for (n in nodes) {
            if (generation != measurementGeneration.get() || networkAtStart != netKey(ctx)) {
                results.clear()
                AppLog.srv("замер отменён: сеть изменилась во время сохранения результатов")
                return emptyList()
            }
            Autopilot.recordPing(ctx, n, results[n.tag]?.medianMs)
        }
        // Избранные пользователем — в начало, порядок внутри сохраняется
        val (fav, rest) = ranked.partition { tag -> byTag[tag]?.let { Subscription.isFavorite(it) } == true }
        return fav + rest
        } finally {
            testing = false
            measuring.set(false)
        }
    }

    /**
     * Нужен запущенный VPN: идёт по списку от лучшего и берёт первый сервер,
     * через который реально проходит запрос. Мёртвые помечает ✖.
     */
    fun pickWorking(ctx: Context, ranked: List<String>, maxTries: Int = Int.MAX_VALUE): String? {
        val p = BoxVpnService.ports ?: return null
        val game = AppSettings.gameMode
        loadExits(ctx)
        val nodes = Subscription.usable(ctx)
            .filterNot { isSeparator(it) || Subscription.isReserve(it) }
        val nodeOf = nodes.associateBy { it.tag }
        // Не ограничиваемся первыми 8/20 тегами: сортировка по истории может поставить
        // единственный рабочий узел далеко в хвосте подписки.
        val order = (ranked + nodes.map { it.tag }).distinct().filter { it in nodeOf }
        val live = ConcurrentHashMap.newKeySet<String>()
        val pool = Executors.newFixedThreadPool(order.size.coerceIn(1, 12))
        for (tag in order) pool.execute {
            if (delayMs(tag, 3000) != null) live.add(tag)
        }
        pool.shutdown()
        if (!pool.awaitTermination(15, TimeUnit.SECONDS)) {
            pool.shutdownNow()
            AppLog.srv("подбор: проверка delay не завершилась за 15 секунд; использую уже полученные ответы")
        }

        var fallback: String? = null
        var chosen: String? = null
        for (tag in order) {
            if (tag !in live) {
                results.put(tag, null)
                nodeOf[tag]?.let { Autopilot.record(ctx, it, ok = false) }
                continue
            }
            if (!verifyRoute(ctx, tag)) {
                results.put(tag, null)
                nodeOf[tag]?.let { Autopilot.record(ctx, it, ok = false) }
                AppLog.srv("подбор: «${AppLog.name(ctx, tag)}» отвечает на delay, но SOCKS не получил HTTP 204 — следующий")
                continue
            }
            nodeOf[tag]?.let { Autopilot.record(ctx, it, ok = true) }
            if (!game) {
                chosen = tag
                break
            }
            if (fallback == null) fallback = tag
            // Страну проверяем под тем же selectorLock, чтобы параллельный probe-тест
            // не успел переключить outbound между выбором узла и запросом Cloudflare.
            val loc = exitCountry[tag] ?: synchronized(selectorLock) {
                if (probe(p, tag)) traceExit(p.mixed) else null
            }?.also { exitCountry[tag] = it }
            AppLog.srv("подбор: «${AppLog.name(ctx, tag)}» — выход ${loc ?: "не определён"}")
            if (loc == "RU") { chosen = tag; break }
        }
        saveExits(ctx)
        val best = chosen ?: fallback ?: run {
            AppLog.srv("подбор: рабочих маршрутов не нашлось (delay ответил у ${live.size} из ${order.size})")
            probe(p, AppSettings.selectedTag)
            return null
        }
        AppLog.srv("подбор: выбран «${AppLog.name(ctx, best)}»" + if (game && chosen == null) " (запасной — с выходом в России не нашлось)" else "")
        if (!selectMain(p, best)) {
            AppLog.srv("подбор: не удалось применить «${AppLog.name(ctx, best)}» в основном proxy selector")
            return null
        }
        AppSettings.selectedTag = best
        AppSettings.save(ctx)
        lowTag = null
        if (standby == best) standby = null
        applyAbroad(ctx)
        return best
    }

    /**
     * Крайний случай: ни один сервер подписки не работает, а пользователь включил резерв.
     * Берём бесплатные публичные серверы ([Subscription.reserveNodes]), проверяем их разом и
     * подключаемся к первому живому. Возвращает тег резервного сервера или null.
     */
    fun pickReserve(ctx: Context): String? {
        if (!AppSettings.freeReserve || !Subscription.featureAllowed(ctx, "free-reserve")) return null
        val p = BoxVpnService.ports ?: return null
        Subscription.refreshReserve(ctx) // обновит список, если устарел; свежий не трогает
        val reserve = Subscription.usable(ctx).filter { Subscription.isReserve(it) }
        if (reserve.isEmpty()) { AppLog.srv("резерв: список бесплатных серверов пуст"); return null }
        AppLog.srv("резерв: проверяю ${reserve.size} бесплатных серверов")
        val live = ConcurrentHashMap.newKeySet<String>()
        val pool = Executors.newFixedThreadPool(reserve.size.coerceIn(1, 12))
        for (n in reserve) pool.execute { if (delayMs(n.tag, 4000) != null) live.add(n.tag) }
        pool.shutdown(); pool.awaitTermination(12, TimeUnit.SECONDS)
        // Из ответивших на delay выбираем первый, который проходит через локальный SOCKS-вход.
        val ordered = live.sortedBy { delayMs(it, 3000) ?: Int.MAX_VALUE }
        val best = ordered.firstOrNull { verifyRoute(ctx, it) } ?: run {
            AppLog.srv("резерв: delay отвечал, но ни один рабочий маршрут через SOCKS не прошёл")
            probe(p, AppSettings.selectedTag)
            return null
        }
        if (!selectMain(p, best)) {
            AppLog.srv("резерв: не удалось применить выбранный сервер")
            return null
        }
        AppSettings.selectedTag = best
        AppSettings.save(ctx)
        lowTag = null
        applyAbroad(ctx)
        AppLog.srv("резерв: подключил бесплатный сервер «${AppLog.name(ctx, best)}»")
        return best
    }

    /** Ключ кэша стран выхода. v2: старые записи были неверными (проверка шла через один сервер). */
    const val EXITS_KEY = "exits_v2"

    /** Реальная страна выхода в интернет (tag -> код страны), по ответу Cloudflare через сервер. */
    val exitCountry = ConcurrentHashMap<String, String>()
    private var exitsLoaded = false

    fun loadExits(ctx: Context) {
        if (exitsLoaded) return
        exitsLoaded = true
        val raw = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getString(EXITS_KEY, null) ?: return
        try {
            val o = org.json.JSONObject(raw)
            for (k in o.keys()) exitCountry[k] = o.getString(k)
        } catch (_: Exception) {
        }
    }

    /** Сбросить замеры и перечитать страны выхода (после загрузки настроек из файла). */
    fun reload(ctx: Context) {
        results.clear()
        speed.clear()
        exitCountry.clear()
        exitsLoaded = false
        loadExits(ctx)
    }

    private fun saveExits(ctx: Context) {
        val o = org.json.JSONObject()
        for ((k, v) in exitCountry) o.put(k, v)
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(EXITS_KEY, o.toString()).apply()
    }

    /**
     * Проверяет страну выхода у всех серверов заново (кнопка «Выходы»). Нужен запущенный VPN.
     * В конце возвращает ядро на выбранный сервер.
     */
    /** Остановить проверку выходов (кнопка «Стоп»). */
    @Volatile var cancelExits = false

    /**
     * Проверяет страну выхода у всех серверов заново (кнопка «Выходы»). Нужен запущенный VPN.
     * Неотвечающие серверы пропускаются быстро. В конце ядро возвращается на выбранный сервер.
     * Возвращает (определено, в России, не ответили).
     */
    fun checkAllExits(ctx: Context, progress: (Int, Int, String) -> Unit): Triple<Int, Int, Int> {
        val p = BoxVpnService.ports ?: return Triple(0, 0, 0)
        loadExits(ctx)
        cancelExits = false
        val nodes = Subscription.usable(ctx).filterNot { isSeparator(it) }
        val keep = AppSettings.selectedTag
        var found = 0
        var ru = 0
        var dead = 0
        try {
            for ((i, n) in nodes.withIndex()) {
                if (cancelExits || BoxVpnService.ports == null) break
                progress(i + 1, nodes.size, Ui.cleanName(n))
                if (!probe(p, n.tag)) continue
                // Мёртвый сервер — сразу дальше, не ждём таймаутов проверки выхода
                if (ClashApi.delay(p.api, p.secret, n.tag, CHECK_URL, 2500) == null) {
                    AppLog.srv("выход: «${Ui.cleanName(n)}» — не отвечает")
                    dead++
                    continue
                }
                val loc = traceExit(p.mixed)
                AppLog.srv("выход: «${Ui.cleanName(n)}» — ${loc ?: "не определён"}")
                if (loc == null) continue
                exitCountry[n.tag] = loc
                found++
                if (loc == "RU") ru++
            }
        } finally {
            saveExits(ctx)
            if (keep.isNotEmpty() && BoxVpnService.ports != null) probe(p, keep)
        }
        return Triple(found, ru, dead)
    }

    /** Адреса, где Cloudflare отвечает, с какого IP и из какой страны пришёл запрос (только https — с http редирект). */
    private val TRACE_URLS = listOf(
        "https://speed.cloudflare.com/cdn-cgi/trace",
        "https://www.cloudflare.com/cdn-cgi/trace",
        "https://1.1.1.1/cdn-cgi/trace",
    )

    /**
     * Через текущий сервер (SOCKS-вход ядра) спрашивает у Cloudflare, из какой страны пришёл запрос.
     * Если страны в ответе нет — определяет её по IP выхода через базу DB-IP.
     */
    private fun traceExit(mixedPort: Int): String? {
        for (url in TRACE_URLS) {
            val fields = trace(url, mixedPort) ?: continue
            fields["loc"]?.uppercase()?.takeIf { it.length == 2 && it != "XX" }?.let { return it }
            fields["ip"]?.let { ip -> GeoDb.lookup(ip)?.countryCode?.uppercase()?.let { return it } }
        }
        return null
    }

    /** Внешний IP и страна (ip, код страны): через VPN (mixedPort) или напрямую (null). */
    fun whoAmI(mixedPort: Int?): Pair<String, String?>? {
        for (url in TRACE_URLS) {
            val f = trace(url, mixedPort) ?: continue
            val ip = f["ip"] ?: continue
            val cc = f["loc"]?.uppercase()?.takeIf { it.length == 2 && it != "XX" } ?: GeoDb.lookup(ip)?.countryCode?.uppercase()
            return ip to cc
        }
        return null
    }

    /** Ответ Cloudflare /cdn-cgi/trace полями (ip, loc…). mixedPort — через VPN, null — напрямую. */
    private fun trace(url: String, mixedPort: Int?): Map<String, String>? = try {
        val proxy = if (mixedPort != null) java.net.Proxy(java.net.Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", mixedPort))
        else java.net.Proxy.NO_PROXY
        val c = java.net.URL(url).openConnection(proxy) as java.net.HttpURLConnection
        c.connectTimeout = 3000
        c.readTimeout = 3000
        c.instanceFollowRedirects = true
        // Новое соединение на каждую проверку: иначе Android переиспользует открытое
        // через предыдущий сервер, и у всех серверов «выход» оказывается одинаковым
        c.setRequestProperty("Connection", "close")
        c.inputStream.bufferedReader().use { r ->
            r.readLines().mapNotNull { line ->
                val i = line.indexOf('=')
                if (i > 0) line.substring(0, i) to line.substring(i + 1).trim() else null
            }.toMap()
        }
    } catch (_: Exception) {
        null
    }

    // ------------------- нужен ли полный подбор при подключении -------------------

    /** Полный подбор (пинг до всех + скорость) не чаще, чем раз в столько, если сеть не менялась. */
    private const val RANK_TTL_MS = 6 * 60 * 60 * 1000L

    /** Тип текущей сети: Wi-Fi или мобильная — при смене лучший сервер обычно другой. */
    fun netKey(ctx: Context): String {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val c = underlying(ctx)?.let { cm.getNetworkCapabilities(it) } ?: return "none"
        return when {
            c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
            else -> "other"
        }
    }

    /** Подбор устарел: давно не делали, сменилась сеть или режим. */
    fun rankingStale(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val at = p.getLong("rankAt", 0)
        return System.currentTimeMillis() - at > RANK_TTL_MS ||
            p.getString("rankNet", "") != netKey(ctx) ||
            p.getBoolean("rankGame", false) != AppSettings.gameMode
    }

    fun markRanked(ctx: Context) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putLong("rankAt", System.currentTimeMillis())
            .putString("rankNet", netKey(ctx))
            .putBoolean("rankGame", AppSettings.gameMode)
            .apply()
    }

    /** Сбросить подбор — например, после обновления подписки. */
    fun resetRanking(ctx: Context) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().remove("rankAt").apply()
    }

    /** Быстрая проверка: ходит ли трафик через выбранный сервер прямо сейчас. */
    fun alive(tag: String): Boolean {
        val p = BoxVpnService.ports ?: return false
        return ClashApi.delay(p.api, p.secret, tag, CHECK_URL, 3000) != null
    }

    /** Подходит ли сервер для игры: выход в России (если уже проверяли) — иначе проверяем сейчас. */
    fun exitOkForGame(ctx: Context, tag: String): Boolean {
        loadExits(ctx)
        exitCountry[tag]?.let { return it == "RU" }
        val p = BoxVpnService.ports ?: return false
        val loc = traceExit(p.mixed) ?: return false
        exitCountry[tag] = loc
        saveExits(ctx)
        return loc == "RU"
    }

    /**
     * «Сменить сервер» (кнопка в уведомлении): следующий по рейтингу рабочий сервер после текущего.
     * Избранные — первыми; в игровом режиме — только с выходом в России (если страна уже известна).
     * Возвращает новый сервер или null, если переключиться не на что.
     */
    fun switchNext(ctx: Context): Subscription.Node? {
        loadExits(ctx)
        val nodes = Subscription.usable(ctx).filterNot { isSeparator(it) }
        if (nodes.size < 2) return null
        val rank = results.ranked().withIndex().associate { it.value to it.index }
        // Не исключаем узлы по старому результату замера: они могли восстановиться.
        // Каждый кандидат всё равно проверяется alive() непосредственно перед переключением.
        val ordered = nodes
            .filter { !AppSettings.gameMode || (exitCountry[it.tag] ?: "RU") == "RU" }
            .sortedWith(compareBy({ !Subscription.isFavorite(it) }, { rank[it.tag] ?: Int.MAX_VALUE }))
        if (ordered.isEmpty()) return null
        val cur = ordered.indexOfFirst { it.tag == AppSettings.selectedTag }
        // По кругу от текущего; до 5 попыток — пропускаем те, что сейчас не отвечают
        for (step in 1..minOf(5, ordered.size)) {
            val n = ordered[(cur + step).mod(ordered.size)]
            if (n.tag == AppSettings.selectedTag) continue
            // Сначала проверяем кандидата через группу probe, не меняя основной маршрут.
            // Иначе при отказе всех следующих серверов можно было оставить пользователя
            // подключённым к последнему мёртвому кандидату.
            if (BoxVpnService.ports != null && !healthy(ctx, n.tag)) {
                AppLog.srv("«${AppLog.name(ctx, n.tag)}» не отвечает — следующий")
                continue
            }
            if (use(ctx, n.tag)) return n
        }
        return null
    }

    /** Переключает ядро на сервер и запоминает выбор. */
    fun use(ctx: Context, tag: String): Boolean {
        AppLog.srv("переключаю на «${AppLog.name(ctx, tag)}»")
        val p = BoxVpnService.ports
        val ok = p == null || selectMain(p, tag)
        if (ok) {
            AppSettings.selectedTag = tag
            AppSettings.save(ctx)
            applyAbroad(ctx)
        }
        return ok
    }

    // ------------------- заблокированные сервисы — через зарубежный сервер -------------------

    /**
     * Выход в интернет в России: по проверенной стране выхода, а пока она не известна — по названию.
     * Без базы IP: серверы «для белых списков» стоят в России, но выходят за границей.
     */
    fun exitsRussia(n: Subscription.Node): Boolean {
        exitCountry[n.tag]?.let { return it == "RU" }
        val name = n.name.lowercase()
        return ruWords.any { name.contains(it) }
    }

    /** Страна выхода выбранного сервера узнана из «Моего IP» — запоминаем. */
    fun rememberExit(ctx: Context, tag: String, country: String) {
        if (tag.isEmpty() || country.length != 2 || exitCountry[tag] == country) return
        loadExits(ctx)
        exitCountry[tag] = country
        saveExits(ctx)
        applyAbroad(ctx)
    }

    /**
     * Через какой сервер пускать Telegram, YouTube и прочее заблокированное: через выбранный,
     * если он выходит за границей, иначе — через лучший зарубежный.
     */
    fun abroadFor(ctx: Context, selected: String): String {
        loadExits(ctx)
        val nodes = Subscription.usable(ctx).filterNot { isSeparator(it) }
        val sel = nodes.firstOrNull { it.tag == selected }
        if (sel != null && !exitsRussia(sel)) return selected
        val byTag = nodes.associateBy { it.tag }
        return results.ranked().firstOrNull { t -> byTag[t]?.let { !exitsRussia(it) } == true }
            ?: nodes.firstOrNull { !exitsRussia(it) && !(results.containsKey(it.tag) && results[it.tag] == null) }?.tag
            ?: selected
    }

    /** Переключить группу «abroad» в ядре под текущий выбранный сервер. */
    fun applyAbroad(ctx: Context) {
        if (AppSettings.gameMode) return // игровой режим не трогаем
        val p = BoxVpnService.ports ?: return
        val sel = AppSettings.selectedTag
        val tag = abroadFor(ctx, sel)
        if (tag.isEmpty()) return
        // Сервер выбран вручную (или автовыбор ещё не мерил) — звонки и игры через него же
        if (!AppSettings.autoSelect || lowTag == null) { lowTag = null; ClashApi.select(p.api, p.secret, "lowping", tag) }
        if (ClashApi.select(p.api, p.secret, "abroad", tag) && tag != sel) {
            AppLog.srv(if (sel == XrayCore.BYPASS) "обход: Telegram и другое, что обход не пробивает, — через «${AppLog.name(ctx, tag)}»"
                else "выбран сервер с выходом в России — Telegram, YouTube и др. пойдут через «${AppLog.name(ctx, tag)}»")
        }
        // Telegram, когда он не напрямую, идёт через тот же заграничный сервер
        if (ClashApi.now(p.api, p.secret, "tg") != "direct") ClashApi.select(p.api, p.secret, "tg", tag)
    }

    /**
     * Жив ли сервер, через который идут Telegram, YouTube и прочее заблокированное (группа «abroad»).
     * Если умер — переключаем на живой зарубежный, иначе эти сервисы лежат, а никто не проверяет
     * (в обычном режиме abroad раньше не отслеживался — телега могла висеть мёртвой).
     */
    fun ensureAbroadAlive(ctx: Context) {
        if (AppSettings.gameMode) return
        val p = BoxVpnService.ports ?: return
        val cur = ClashApi.now(p.api, p.secret, "abroad") ?: return
        if (healthy(ctx, cur)) return
        val byTag = Subscription.usable(ctx).filterNot { isSeparator(it) }.associateBy { it.tag }
        val repl = (results.ranked() + byTag.keys).distinct().firstOrNull { t ->
            t != cur && byTag[t]?.let { !exitsRussia(it) } == true && healthy(ctx, t)
        } ?: return
        ClashApi.select(p.api, p.secret, "abroad", repl)
        if (ClashApi.now(p.api, p.secret, "tg") != "direct") ClashApi.select(p.api, p.secret, "tg", repl)
        AppLog.srv("сервер для Telegram/YouTube «${AppLog.name(ctx, cur)}» не отвечает — переключил на «${AppLog.name(ctx, repl)}»")
    }

    /**
     * Обход без сервера (гибрид): подобрать рабочий зарубежный сервер для того, что обход не
     * пробивает (Telegram, Instagram…). Выбранный «сервер» (обход) не меняется.
     */
    fun pickAbroadForBypass(ctx: Context) {
        val p = BoxVpnService.ports ?: return
        if (!internetUp(ctx)) { AppLog.srv("обход: интернета нет — сервер для Telegram подберу позже"); return }
        val nodes = Subscription.usable(ctx).filterNot { isSeparator(it) }
        if (nodes.isEmpty()) return
        val ranked = measure(ctx) { _, _ -> }
        val byTag = nodes.associateBy { it.tag }
        for (tag in (ranked + byTag.keys).distinct()) {
            val n = byTag[tag] ?: continue
            if (exitsRussia(n)) continue
            val ok = healthy(ctx, tag, 4000)
            Autopilot.record(ctx, n, ok)
            if (!ok) { results.put(tag, null); continue }
            if (ClashApi.select(p.api, p.secret, "abroad", tag)) {
                AppLog.srv("обход: Telegram и другое, что обход не пробивает, — через «${Ui.cleanName(n)}»")
            }
            return
        }
        AppLog.srv("обход: рабочего зарубежного сервера для Telegram и др. не нашлось")
    }
}
