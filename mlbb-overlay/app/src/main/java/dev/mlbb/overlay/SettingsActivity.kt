package dev.mlbb.overlay

import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat

/** Настройки в стиле приложения: карточки, переключатели, всё сохраняется сразу. */
class SettingsActivity : AppCompatActivity() {
    private lateinit var dbStatus: TextView
    private lateinit var updStatus: TextView
    private lateinit var apiCard: LinearLayout
    private val modeCards = HashMap<Int, LinearLayout>()
    @Volatile private var dbBusy = false
    private var vpnChanged = false

    private val importDb = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importDatabase(uri)
    }

    private val saveBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            Backup.saveTo(this, uri)
            Toast.makeText(this, "Сохранено. Перекинь файл на новый телефон и загрузи его там", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            AppLog.err("сохранение настроек: ${e.message}")
            Toast.makeText(this, "Не удалось сохранить: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private val loadBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) confirmRestore(uri)
    }

    private fun d(v: Float) = Ui.dp(this, v)

    private var appsRow: LinearLayout? = null
    private var appsSub: TextView? = null
    private var routingSub: TextView? = null
    private var dnsSub: TextView? = null
    private var customRulesSub: TextView? = null
    private var lookSub: TextView? = null
    private var builtTheme = ""

    private fun appearanceSummary() =
        "${Ui.theme.title} · ${AppearanceActivity.animTitle(AppSettings.anim)}"

    private fun appsSummary() = when (AppSettings.appsMode) {
        AppSettings.APPS_ONLY -> "Только выбранные (${AppSettings.appsList.size})"
        AppSettings.APPS_EXCEPT -> "Все, кроме выбранных (${AppSettings.appsList.size})"
        else -> "Все приложения"
    }

    private fun routeName(mode: Int) = when (mode) {
        AppSettings.ROUTE_GLOBAL -> "Global"
        AppSettings.ROUTE_DIRECT -> "Direct"
        else -> "Rule"
    }

    private fun routingSummary(): String {
        val profile = Subscription.activeProviderProfile(this)
        val effective = Subscription.effectiveRoutingMode(this, AppSettings.routingMode)
        return when {
            profile?.forcedRouteMode != null -> "${routeName(effective)} · задано провайдером"
            profile?.allowedRouteModes != null -> "${routeName(effective)} · ограничения провайдера"
            else -> when (effective) {
                AppSettings.ROUTE_GLOBAL -> "Global · весь трафик через VPN"
                AppSettings.ROUTE_DIRECT -> "Direct · напрямую, без прокси"
                else -> "Rule · российские сайты напрямую, остальные по правилам"
            }
        }
    }

    private fun customRulesSummary(): String {
        if (!Subscription.featureAllowed(this, "custom-rules")) return "Отключено политикой провайдера"
        val count = AppSettings.customRules.lineSequence().count { it.substringBefore('#').isNotBlank() }
        return if (count == 0) "Нет пользовательских исключений" else "Правил: $count"
    }

    private fun editCustomRules() {
        if (!Subscription.featureAllowed(this, "custom-rules")) {
            Toast.makeText(this, "Провайдер не разрешает пользовательские правила", Toast.LENGTH_LONG).show()
            return
        }
        val input = EditText(this).apply {
            setText(AppSettings.customRules)
            hint = "DIRECT example.com\nPROXY 203.0.113.0/24\nBLOCK ads.example.org"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 8
            maxLines = 15
            setSingleLine(false)
            gravity = Gravity.TOP or Gravity.START
            setPadding(d(14f), d(12f), d(14f), d(12f))
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Исключения маршрутизации")
            .setMessage("По одной записи на строку. DIRECT — напрямую, PROXY — через VPN, BLOCK — запретить. Поддерживаются домены и IP/CIDR. Строки с # считаются комментариями.")
            .setView(input)
            .setPositiveButton("Сохранить") { _, _ ->
                AppSettings.customRules = input.text.toString().lineSequence().take(500)
                    .map { it.take(260) }.joinToString("\n")
                AppSettings.save(this)
                vpnChanged = true
                customRulesSub?.text = customRulesSummary()
                val count = AppSettings.customRules.lineSequence().count { it.substringBefore('#').isNotBlank() }
                AppLog.set("пользовательские правила", "сохранено записей: $count")
            }
            .setNeutralButton("Очистить") { _, _ ->
                AppSettings.customRules = ""
                AppSettings.save(this)
                vpnChanged = true
                customRulesSub?.text = customRulesSummary()
                AppLog.set("пользовательские правила", "список очищен")
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun dnsSummary() = when (AppSettings.dnsMode) {
        AppSettings.DNS_GOOGLE -> "Google DNS · 8.8.8.8"
        AppSettings.DNS_QUAD9 -> "Quad9 · 9.9.9.9"
        AppSettings.DNS_SYSTEM -> "Системный DNS · запросы видны оператору"
        else -> "Cloudflare · 1.1.1.1"
    }

    private fun chooseDnsProfile() {
        val options = arrayOf(
            "Cloudflare · 1.1.1.1",
            "Google · 8.8.8.8",
            "Quad9 · 9.9.9.9",
            "Системный DNS · без DoH"
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("DNS-профиль")
            .setSingleChoiceItems(options, AppSettings.dnsMode) { dialog, which ->
                AppSettings.dnsMode = which
                AppSettings.save(this)
                vpnChanged = true
                dnsSub?.text = dnsSummary()
                AppLog.set("DNS-профиль", dnsSummary())
                dialog.dismiss()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun isXiaomiDevice(): Boolean {
        val vendor = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
        return listOf("xiaomi", "redmi", "poco").any { vendor.contains(it) }
    }

    private fun showXiaomiHelp() {
        val items = arrayOf(
            "Автозапуск Fast VPN",
            "Контроль активности · без ограничений",
            "Постоянный VPN",
            "Показать инструкцию"
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("Настройки Xiaomi / HyperOS")
            .setItems(items) { _, which ->
                val intent = when (which) {
                    0 -> android.content.Intent("miui.intent.action.OP_AUTO_START")
                    1 -> android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    2 -> android.content.Intent(android.provider.Settings.ACTION_VPN_SETTINGS)
                    else -> null
                }
                if (which == 3) {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Чтобы VPN не засыпал")
                        .setMessage("1. Разреши Fast VPN автозапуск.\n2. В «Контроль активности» выбери «Нет ограничений».\n3. В системных настройках VPN включи «Постоянный VPN».\n4. Если нужна защита от утечек, включи «Блокировать соединения без VPN».\n\nНазвания пунктов могут отличаться в разных версиях MIUI/HyperOS.")
                        .setPositiveButton("Понятно", null)
                        .show()
                    return@setItems
                }
                if (intent != null) {
                    try {
                        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(intent)
                        AppLog.ui("открыты настройки Xiaomi: ${items[which]}")
                    } catch (e: Exception) {
                        AppLog.err("не удалось открыть настройки Xiaomi: ${items[which]}", e)
                        try {
                            startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.parse("package:$packageName")))
                        } catch (_: Exception) {}
                    }
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun chooseRoutingMode() {
        val profile = Subscription.activeProviderProfile(this)
        if (profile?.forcedRouteMode != null) {
            android.app.AlertDialog.Builder(this)
                .setTitle("Режим задан провайдером")
                .setMessage("Провайдер «${profile.title}» принудительно установил режим ${routeName(profile.forcedRouteMode)}.")
                .setPositiveButton("Понятно", null)
                .show()
            return
        }
        val allowed = profile?.allowedRouteModes?.takeIf { it.isNotEmpty() }?.sorted()
            ?: listOf(AppSettings.ROUTE_RULE, AppSettings.ROUTE_GLOBAL, AppSettings.ROUTE_DIRECT)
        val options = allowed.map { mode ->
            when (mode) {
                AppSettings.ROUTE_GLOBAL -> "Global · весь интернет через выбранный сервер"
                AppSettings.ROUTE_DIRECT -> "Direct · весь трафик напрямую, без прокси"
                else -> "Rule · российские сайты напрямую, остальные через VPN"
            }
        }.toTypedArray()
        val selected = allowed.indexOf(Subscription.effectiveRoutingMode(this, AppSettings.routingMode)).coerceAtLeast(0)
        android.app.AlertDialog.Builder(this)
            .setTitle("Режим маршрутизации")
            .setSingleChoiceItems(options, selected) { dialog, which ->
                AppSettings.routingMode = allowed[which]
                AppSettings.save(this)
                vpnChanged = true
                routingSub?.text = routingSummary()
                AppLog.set("режим маршрутизации", routingSummary())
                dialog.dismiss()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /** Строка-ссылка на отдельный экран: заголовок, текущее значение и стрелка. */
    private fun linkRow(title: String, sub: String, onSub: (TextView) -> Unit = {}, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(Ui.text(this, title, 15f))
        val s = Ui.text(this, sub, 12f, Ui.GREEN).apply { setPadding(0, d(2f), d(12f), 0) }
        onSub(s)
        col.addView(s)
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(Ui.text(this, "›", 22f, Ui.MUTED))
        row.setOnClickListener { AppLog.ui("нажал «$title»"); onClick() }
        return row
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Тема — до создания экрана, чтобы системные окна были в её цветах
        AppSettings.load(this)
        setTheme(Ui.themeRes())
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        Ui.applyWindow(this)
        AppSettings.load(this)
        Subscription.load(this)
        builtTheme = AppSettings.theme

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16f), d(20f), d(16f), d(24f))
        }

        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(Ui.backButton(this) { finish() })
        top.addView(Ui.text(this, "Настройки", 22f, bold = true))
        root.addView(top)
        root.addView(Ui.text(this, "Параметры подключения и работы приложения", 13f, Ui.MUTED).apply {
            setPadding(d(4f), d(4f), 0, d(8f))
        })
        val simple = AppSettings.simple

        // ---------- Для чего приложение ----------
        root.addView(section("Приложение"))
        root.addView(profileCard(AppSettings.PROFILE_GAME, R.drawable.ic_game, "Fast VPN + MLBB",
            "VPN + плашка с сервером матча, игровой режим, лог боёв, запуск игры"))
        root.addView(Ui.space(this, 8f))
        root.addView(profileCard(AppSettings.PROFILE_SIMPLE, R.drawable.ic_bolt, "Fast VPN",
            "Только быстрый VPN по подписке, всё про игру скрыто"))

        // ---------- Оформление ----------
        root.addView(section("Оформление"))
        root.addView(Ui.card(this).apply {
            addView(linkRow("Оформление интерфейса", appearanceSummary(), { lookSub = it }) {
                startActivity(android.content.Intent(this@SettingsActivity, AppearanceActivity::class.java))
            })
        })

        // ---------- Режим (только для игры) ----------
        if (!simple) {
            root.addView(section("Режим"))
            root.addView(modeCard(AppSettings.MODE_BOX, R.drawable.ic_shield, "Встроенный VPN",
                "Подключение по твоей подписке, автовыбор сервера. Рекомендую."))
            root.addView(Ui.space(this, 8f))
            root.addView(modeCard(AppSettings.MODE_DIRECT, R.drawable.ic_wifi, "Без VPN",
                "Игра напрямую. Плашка с сервером работает, пинг не меняется."))
            root.addView(Ui.space(this, 8f))
            root.addView(modeCard(AppSettings.MODE_API, R.drawable.ic_plug, "Внешний VPN-клиент",
                "Твой клиент (FlClash, Clash Meta) остаётся включённым, мы только читаем соединения."))
            highlightMode()
        }

        // ---------- Встроенный VPN ----------
        root.addView(section(if (simple) "VPN" else "Встроенный VPN"))
        root.addView(Ui.card(this).apply {
            addView(switchRow("Автовыбор сервера", "Самый быстрый рабочий сервер при подключении", AppSettings.autoSelect) {
                AppSettings.autoSelect = it
            })
            addView(divider())
            if (simple) {
                addView(linkRow("Маршрутизация", routingSummary(), { routingSub = it }) {
                    chooseRoutingMode()
                })
            } else {
                addView(switchRow("Российские сайты напрямую",
                    "Банки, Госуслуги, маркетплейсы, Яндекс и VK — мимо VPN: работают как без него, VPN можно не выключать",
                    AppSettings.ruDirect) {
                    AppSettings.ruDirect = it; vpnChanged = true
                })
            }
            addView(divider())
            addView(linkRow("DNS-профиль", dnsSummary(), { dnsSub = it }) {
                chooseDnsProfile()
            })
            if (simple) {
                addView(divider())
                addView(linkRow("Исключения маршрутизации", customRulesSummary(), { customRulesSub = it }) {
                    editCustomRules()
                })
            }
            addView(divider())
            val adBlockAllowed = Subscription.featureAllowed(this@SettingsActivity, "adblock")
            addView(switchRow("Блокировать рекламу и трекеры",
                if (adBlockAllowed) "Рекламные и следящие домены не загружаются" else "Отключено политикой провайдера",
                AppSettings.adBlock && adBlockAllowed) {
                if (!adBlockAllowed) {
                    Toast.makeText(this@SettingsActivity, "Провайдер не разрешает эту функцию", Toast.LENGTH_LONG).show()
                    return@switchRow
                }
                AppSettings.adBlock = it; vpnChanged = true
            })
            addView(divider())
            addView(switchRow("Режим совместимости",
                "Если VPN подключается, но в приложениях ничего не грузится. Чуть медленнее, зато работает на любых прошивках. Включается и сам, если нужно",
                AppSettings.compatStack) {
                AppSettings.compatStack = it; vpnChanged = true
            })
            addView(divider())
            val reserveAllowed = Subscription.featureAllowed(this@SettingsActivity, "free-reserve")
            addView(switchRow("Резерв: бесплатные публичные серверы",
                if (reserveAllowed) "Когда ничего другого не работает. Их держат посторонние люди — используется в последнюю очередь"
                else "Отключено политикой провайдера",
                AppSettings.freeReserve && reserveAllowed) {
                if (!reserveAllowed) {
                    Toast.makeText(this@SettingsActivity, "Провайдер не разрешает резервные серверы", Toast.LENGTH_LONG).show()
                    return@switchRow
                }
                AppSettings.freeReserve = it; vpnChanged = true
                if (it) Thread { try { Subscription.refreshReserve(applicationContext, force = true) } catch (_: Exception) {} }.start()
            })
            addView(divider())
            addView(linkRow("Прокси для Telegram",
                "Если Telegram не открывается ни напрямую, ни через сервер — подобрать рабочий публичный прокси") {
                tgProxy()
            })
            addView(divider())
            val perAppAllowed = Subscription.featureAllowed(this@SettingsActivity, "per-app")
            appsRow = linkRow("Приложения через VPN",
                if (perAppAllowed) appsSummary() else "Отключено политикой провайдера",
                { appsSub = it }) {
                if (!perAppAllowed) {
                    Toast.makeText(this@SettingsActivity, "Провайдер не разрешает выбор приложений", Toast.LENGTH_LONG).show()
                    return@linkRow
                }
                vpnChanged = true
                startActivity(android.content.Intent(this@SettingsActivity, AppsActivity::class.java))
            }
            addView(appsRow)
            addView(divider())
            // Полностью закрыть трафик без VPN может только сам Android — ведём туда
            addView(linkRow("Защита от утечек", "Ни байта мимо VPN, даже при переподключении") {
                android.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("Защита от утечек")
                    .setMessage("Пока VPN переподключается или меняется сеть, Android может на секунду пустить " +
                        "трафик напрямую — с твоим настоящим IP. Запретить это может только сам Android:\n\n" +
                        "1. Открой настройки VPN (кнопка ниже)\n" +
                        "2. Нажми шестерёнку у Fast VPN\n" +
                        "3. Включи «Постоянный VPN» и «Блокировать соединения без VPN»\n\n" +
                        "Минус: пока VPN выключен, интернета не будет совсем. При включённом VPN всё работает как обычно, " +
                        "включая «Российские сайты напрямую».")
                    .setPositiveButton("Открыть настройки VPN") { _, _ ->
                        AppLog.ui("защита от утечек: открыл системные настройки VPN")
                        try { startActivity(android.content.Intent(android.provider.Settings.ACTION_VPN_SETTINGS)) }
                        catch (_: Exception) { Toast.makeText(this@SettingsActivity, "Не открылось — найди VPN в настройках телефона", Toast.LENGTH_LONG).show() }
                    }
                    .setNegativeButton("Закрыть", null)
                    .show()
            })
            if (simple) return@apply
            addView(divider())
            addView(switchRow("Через VPN только игра", "Весь канал — игре, остальные приложения без VPN", AppSettings.onlyGame) {
                AppSettings.onlyGame = it; vpnChanged = true
            })
            addView(divider())
            addView(switchRow("Матч напрямую", "UDP матча мимо VPN — минимальный пинг, если оператор пускает", AppSettings.battleDirect) {
                AppSettings.battleDirect = it; vpnChanged = true
            })
            addView(divider())
            addView(switchRow("«Не беспокоить» в бою",
                "Матч начался — уведомления не всплывают поверх игры (будильники и звонки избранных проходят). Закончился — всё как было",
                AppSettings.battleDnd) {
                AppSettings.battleDnd = it
                AppSettings.save(this@SettingsActivity)
                // Android пускает менять «Не беспокоить» только с разрешения — открываем его экран
                if (it && !MatchTracker.dndAllowed(this@SettingsActivity)) {
                    Toast.makeText(this@SettingsActivity, "Разреши Fast VPN доступ к режиму «Не беспокоить»", Toast.LENGTH_LONG).show()
                    try {
                        startActivity(android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                    } catch (_: Exception) {
                    }
                }
            })
        })

        if (isXiaomiDevice()) {
            root.addView(section("Совместимость устройства"))
            root.addView(Ui.card(this).apply {
                addView(linkRow("Настройки Xiaomi / HyperOS",
                    "Автозапуск, ограничения батареи и постоянный VPN") {
                    showXiaomiHelp()
                })
            })
        }

        // ---------- Автоподключение ----------
        root.addView(section("Автоподключение"))
        root.addView(Ui.card(this).apply {
            addView(switchRow("Включать на мобильном интернете",
                "Ушёл с Wi-Fi — VPN включится сам. Если телефон не даст, придёт уведомление с кнопкой",
                AppSettings.autoOnMobile) {
                AppSettings.autoOnMobile = it
                AppSettings.save(this@SettingsActivity)
                AutoConnect.arm(applicationContext)
            })
            addView(divider())
            addView(switchRow("Выключать на Wi-Fi", "Если VPN включился сам — на Wi-Fi он выключится", AppSettings.autoOffWifi) {
                AppSettings.autoOffWifi = it
            })
        })

        // ---------- Wi-Fi ----------
        root.addView(section("Wi-Fi"))
        root.addView(Ui.card(this).apply {
            addView(switchRow(if (simple) "Ускорение Wi-Fi" else "Игровой режим Wi-Fi",
                "Wi-Fi не засыпает между пакетами — меньше скачков пинга. Работает и без VPN", AppSettings.wifiBoost) {
                AppSettings.wifiBoost = it
                if (!it) WifiBoost.release()
            })
        })

        // ---------- Предупреждение (только для игры) ----------
        if (!simple) root.addView(section("Предупреждение"))
        if (!simple) root.addView(Ui.card(this).apply {
            addView(switchRow("Вибрация на чужой сервер", "Если матч попал на сервер не из списка стран", AppSettings.alertEnabled) {
                AppSettings.alertEnabled = it
            })
            addView(Ui.space(this@SettingsActivity, 10f))
            addView(Ui.text(this@SettingsActivity, "Свои страны (коды через запятую)", 12f, Ui.MUTED))
            addView(input(AppSettings.allowedCountries.joinToString(","), "RU,BY,KZ") {
                AppSettings.allowedCountries = AppSettings.parseCountries(it)
            })
        })

        // ---------- База стран ----------
        root.addView(section("База стран"))
        root.addView(Ui.card(this).apply {
            dbStatus = Ui.text(this@SettingsActivity, "DB-IP: ${GeoDb.description()}", 13f, Ui.MUTED)
            addView(dbStatus)
            addView(Ui.space(this@SettingsActivity, 10f))
            addView(primary(Ui.iconText(this@SettingsActivity, R.drawable.ic_download_w, "Скачать базу", 18f)) { downloadDatabase() })
            addView(Ui.space(this@SettingsActivity, 8f))
            addView(secondary(Ui.iconText(this@SettingsActivity, R.drawable.ic_folder_w, "Импорт файла .mmdb", 18f)) { importDb.launch(arrayOf("*/*")) })
        })

        // ---------- Обновления ----------
        root.addView(section("Обновления"))
        root.addView(Ui.card(this).apply {
            addView(switchRow("Обновлять автоматически",
                "Сам скачивает новую версию в фоне и присылает уведомление — останется нажать «Установить»",
                AppSettings.autoCheckUpdates) {
                AppSettings.autoCheckUpdates = it
                AppSettings.save(this@SettingsActivity)
                AutoUpdate.schedule(applicationContext)
            })
            addView(Ui.space(this@SettingsActivity, 10f))
            addView(secondary(Ui.iconText(this@SettingsActivity, R.drawable.ic_refresh_w, "Проверить обновления", 18f)) {
                UpdateFlow.check(this@SettingsActivity, true) { msg -> updStatus.text = msg }
            })
            updStatus = Ui.text(this@SettingsActivity, "", 12f, Ui.MUTED).apply { setPadding(0, d(6f), 0, 0) }
            addView(updStatus)
        })

        // ---------- Внешний VPN-клиент ----------
        apiCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(section("Внешний VPN-клиент"))
            addView(Ui.card(this@SettingsActivity).apply {
                addView(Ui.text(this@SettingsActivity, "Порт Clash API (пусто — найти самому)", 12f, Ui.MUTED))
                addView(input(if (AppSettings.apiPort > 0) AppSettings.apiPort.toString() else "", "9090", number = true) {
                    AppSettings.apiPort = it.toIntOrNull()?.takeIf { p -> p in 1..65535 } ?: 0
                })
                addView(Ui.space(this@SettingsActivity, 10f))
                addView(Ui.text(this@SettingsActivity, "Секрет (если клиент просит)", 12f, Ui.MUTED))
                addView(input(AppSettings.apiSecret, "secret", sensitive = true) { AppSettings.apiSecret = it.trim() })
            })
        }
        root.addView(apiCard)
        apiCard.visibility = if (AppSettings.mode == AppSettings.MODE_API) View.VISIBLE else View.GONE

        // ---------- Перенос на другой телефон ----------
        root.addView(section("Перенос на другой телефон"))
        root.addView(Ui.card(this).apply {
            addView(Ui.text(this@SettingsActivity,
                "Все настройки, подписка, избранные и скрытые серверы — одним файлом. На новом телефоне поставь Fast VPN и нажми «Загрузить из файла».",
                12f, Ui.MUTED))
            addView(Ui.space(this@SettingsActivity, 10f))
            val row = LinearLayout(this@SettingsActivity)
            row.addView(secondary(Ui.iconText(this@SettingsActivity, R.drawable.ic_download_w, "В файл", 18f)) {
                saveBackup.launch(Backup.suggestedName())
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = d(8f) })
            row.addView(secondary(Ui.iconText(this@SettingsActivity, R.drawable.ic_share_w, "Отправить", 18f)) {
                // Внутри — ссылка подписки и ключи серверов открытым текстом: предупреждаем до отправки
                android.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("Отправить бэкап?")
                    .setMessage("В файле твоя ссылка подписки и ключи серверов — открытым текстом. " +
                        "Кто получит файл, сможет пользоваться твоей подпиской и тратить её трафик.\n\n" +
                        "Отправляй только себе — например, в «Избранное» Telegram.")
                    .setPositiveButton("Отправить себе") { _, _ ->
                        AppLog.ui("бэкап: отправка подтверждена")
                        try { Backup.share(this@SettingsActivity) } catch (e: Exception) {
                            Toast.makeText(this@SettingsActivity, "Не удалось: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton("Отмена", null)
                    .show()
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(row, LinearLayout.LayoutParams(-1, -2))
            addView(Ui.space(this@SettingsActivity, 8f))
            addView(secondary(Ui.iconText(this@SettingsActivity, R.drawable.ic_folder_w, "Загрузить из файла", 18f)) {
                loadBackup.launch(arrayOf("*/*"))
            })
            addView(Ui.text(this@SettingsActivity,
                "В файле ссылка на твою подписку — не отправляй его другим людям.", 11f, Ui.MUTED).apply {
                setPadding(0, d(8f), 0, 0)
            })
        })

        // ---------- Помощь ----------
        root.addView(section("Помощь"))
        root.addView(Ui.card(this).apply {
            addView(Ui.text(this@SettingsActivity, "Что-то не работает? Приложение само соберёт безопасную диагностику и отправит её разработчику. Описание можно не заполнять.", 12f, Ui.MUTED))
            addView(Ui.space(this@SettingsActivity, 10f))
            addView(secondary("Сообщить о проблеме") { Report.show(this@SettingsActivity) })
            addView(Ui.space(this@SettingsActivity, 8f))
            addView(secondary("Полная диагностика · история и экспорт") {
                startActivity(android.content.Intent(this@SettingsActivity, DiagnosticsActivity::class.java))
            })
        })

        root.addView(Ui.slogan(this, 13f, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, d(28f), 0, d(2f))
        }, LinearLayout.LayoutParams(-1, -2))
        root.addView(Ui.text(this, "Fast VPN · ${BuildConfig.AUTHOR} · версия ${BuildConfig.VERSION_NAME}", 11f, Ui.MUTED).apply {
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2))

        setContentView(ScrollView(this).apply { addView(root) })
    }

    /** Проверить файл настроек, показать что в нём и спросить, заменять ли текущие. */
    private fun confirmRestore(uri: Uri) {
        val b = try { Backup.read(this, uri) } catch (e: Exception) {
            AppLog.err("загрузка настроек: ${e.message}")
            android.app.AlertDialog.Builder(this).setTitle("Не получилось")
                .setMessage(e.message ?: "Файл не читается").setPositiveButton("Ок", null).show()
            return
        }
        val info = buildString {
            if (b.created.isNotBlank()) append("Сохранены: ${b.created}\n")
            if (b.app.isNotBlank()) append("Версия: ${b.app}\n")
            append(if (b.servers > 0) "Серверов в подписке: ${b.servers}" else "Подписки в файле нет")
            append("\n\nТекущие настройки и подписка заменятся")
            if (BoxVpnService.isRunning) append(", VPN отключится")
            append(".")
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Загрузить настройки?")
            .setMessage(info)
            .setPositiveButton("Загрузить") { _, _ ->
                try {
                    Backup.apply(applicationContext, b)
                } catch (e: Exception) {
                    AppLog.err("применение настроек: ${e.message}")
                    Toast.makeText(this, "Не удалось загрузить: ${e.message}", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                Toast.makeText(this, "Настройки перенесены", Toast.LENGTH_LONG).show()
                // Главный экран заново — с новой темой, режимом и подпиской
                startActivity(android.content.Intent(this, MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Показывает ход обновления, даже если его запустили до того, как зашли сюда. */
    private val updRefresher = object : Runnable {
        override fun run() {
            if (updStatus.text.toString() != UpdateFlow.statusText) updStatus.text = UpdateFlow.statusText
            handler.postDelayed(this, 500)
        }
    }

    override fun onResume() {
        super.onResume()
        appsSub?.text = appsSummary()
        lookSub?.text = appearanceSummary()
        // Тему поменяли на экране «Оформление» — перекрашиваемся
        if (builtTheme.isNotEmpty() && builtTheme != AppSettings.theme) { recreate(); return }
        handler.post(updRefresher)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(updRefresher)
        AppSettings.save(this)
        if (vpnChanged && (BoxVpnService.isRunning || CaptureVpnService.isRunning || MonitorService.isRunning)) {
            Toast.makeText(this, "Применится после переподключения: Отключить → ИГРАТЬ", Toast.LENGTH_LONG).show()
            vpnChanged = false
        }
    }

    // ------------------------------ элементы ------------------------------

    /** Подобрать живой MTProto-прокси и открыть его в Telegram (крайний случай, см. [TgProxy]). */
    private fun tgProxy() {
        val dlg = android.app.AlertDialog.Builder(this)
            .setTitle("Прокси для Telegram")
            .setMessage("Прокси держат посторонние люди — это резерв на случай, когда Telegram не открывается иначе. Переписку они не видят.\n\nПодобрать рабочий?")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Подобрать") { _, _ ->
                val progress = android.app.AlertDialog.Builder(this)
                    .setTitle("Прокси для Telegram").setMessage("Беру список прокси…").setCancelable(false).show()
                TgProxy.findAndOpen(applicationContext,
                    progress = { msg -> runOnUiThread { if (msg.isNotEmpty() && progress.isShowing) progress.setMessage(msg) } },
                    onDone = { ok -> runOnUiThread {
                        try { if (progress.isShowing) progress.dismiss() } catch (_: Exception) {}
                        if (ok) Toast.makeText(this, "Нашёл прокси — подтверди подключение в Telegram", Toast.LENGTH_LONG).show()
                        else Toast.makeText(this, "Рабочий прокси не нашёлся — попробуй позже или поменяй сеть", Toast.LENGTH_LONG).show()
                    } })
            }
            .create()
        dlg.show()
    }

    private fun section(title: String) = Ui.sectionLabel(this, title)

    private fun divider() = View(this).apply {
        setBackgroundColor(Ui.DIVIDER)
        layoutParams = LinearLayout.LayoutParams(-1, d(1f)).apply { topMargin = d(12f); bottomMargin = d(12f) }
    }

    private fun switchRow(title: String, sub: String, value: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(Ui.text(this, title, 15f))
        col.addView(Ui.text(this, sub, 12f, Ui.MUTED).apply { setPadding(0, d(2f), d(12f), 0) })
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        val sw = SwitchCompat(this).apply {
            isChecked = value
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(0xFFFFFFFF.toInt(), 0xFFB0B4BA.toInt()))
            trackTintList = ColorStateList(states, intArrayOf(Ui.GREEN, Ui.SWITCH_OFF))
            setOnCheckedChangeListener { _, v -> AppLog.set(title, v); onChange(v) }
        }
        row.addView(sw)
        row.setOnClickListener { sw.toggle() }
        return row
    }

    /** sensitive — пароль/секрет: значение не пишется в журнал и скрыто точками */
    private fun input(value: String, hint: String, number: Boolean = false, sensitive: Boolean = false, onChange: (String) -> Unit) =
        EditText(this).apply {
            setText(value)
            this.hint = hint
            setTextColor(Ui.TEXT)
            setHintTextColor(Ui.HINT)
            textSize = 15f
            background = if (AppSettings.newDesign) Ui.surface(this@SettingsActivity, Ui.INPUT, 14f) else Ui.rounded(Ui.INPUT, d(12f).toFloat())
            setPadding(d(12f), d(10f), d(12f), d(10f))
            if (number) inputType = InputType.TYPE_CLASS_NUMBER
            if (sensitive) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = d(6f) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    AppLog.set("поле «$hint»", if (sensitive) "(изменено, значение не пишем)" else s?.toString())
                    onChange(s?.toString() ?: "")
                }
            })
        }

    private fun primary(text: CharSequence, onClick: () -> Unit) = TextView(this).apply {
        val label = text.toString().trim()
        this.text = text
        gravity = Gravity.CENTER
        setTextColor(Ui.ON_BUTTON)
        textSize = 15f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        background = Ui.rounded(Ui.BUTTON, d(14f).toFloat())
        setPadding(d(14f), d(13f), d(14f), d(13f))
        setOnClickListener { AppLog.ui("нажал «$label»"); onClick() }
    }

    private fun secondary(text: CharSequence, onClick: () -> Unit) = TextView(this).apply {
        val label = text.toString().trim()
        this.text = text
        gravity = Gravity.CENTER
        setTextColor(Ui.TEXT)
        textSize = 15f
        background = Ui.rounded(Ui.CARD2, d(14f).toFloat())
        setPadding(d(14f), d(12f), d(14f), d(12f))
        setOnClickListener { AppLog.ui("нажал «$label»"); onClick() }
    }

    /** Карточка «для чего приложение»; выбор сразу перестраивает приложение. */
    private fun profileCard(value: String, iconRes: Int, title: String, sub: String): LinearLayout {
        val c = Ui.card(this)
        c.addView(Ui.text(this, "", 15f, bold = true).apply { text = Ui.iconText(this@SettingsActivity, iconRes, title, 20f, under = if (AppSettings.profile == value) Ui.SEL else Ui.CARD) })
        c.addView(Ui.text(this, sub, 12f, Ui.MUTED).apply { setPadding(0, d(4f), 0, 0) })
        val selected = AppSettings.profile == value
        c.background = if (AppSettings.newDesign) Ui.surface(this, Ui.CARD, 20f, selected) else Ui.rounded(if (selected) Ui.SEL else Ui.CARD, d(18f).toFloat()).apply {
            if (selected) setStroke(d(2f), Ui.GREEN)
        }
        c.setOnClickListener {
            if (AppSettings.profile == value) return@setOnClickListener
            AppLog.set("Приложение", title)
            AppSettings.setProfile(this, value)
            vpnChanged = true
            Toast.makeText(this, if (AppSettings.simple) "Включён режим Fast VPN" else "Включён режим Fast VPN + MLBB", Toast.LENGTH_SHORT).show()
            recreate()
        }
        return c
    }

    private fun modeCard(mode: Int, iconRes: Int, title: String, sub: String): LinearLayout {
        val c = Ui.card(this)
        c.addView(Ui.text(this, "", 15f, bold = true).apply { text = Ui.iconText(this@SettingsActivity, iconRes, title, 20f) })
        c.addView(Ui.text(this, sub, 12f, Ui.MUTED).apply { setPadding(0, d(4f), 0, 0) })
        c.setOnClickListener {
            AppLog.set("Режим подключения", title)
            if (AppSettings.mode != mode) vpnChanged = true
            AppSettings.mode = mode
            highlightMode()
            apiCard.visibility = if (mode == AppSettings.MODE_API) View.VISIBLE else View.GONE
        }
        modeCards[mode] = c
        return c
    }

    private fun highlightMode() {
        for ((mode, card) in modeCards) {
            val selected = mode == AppSettings.mode
            card.background = if (AppSettings.newDesign) Ui.surface(this, Ui.CARD, 20f, selected) else Ui.rounded(if (selected) Ui.SEL else Ui.CARD, d(18f).toFloat()).apply {
                if (selected) setStroke(d(2f), Ui.GREEN)
            }
        }
    }

    // ------------------------------ база стран ------------------------------

    private fun downloadDatabase() {
        if (dbBusy) return
        dbBusy = true
        Thread {
            try {
                GeoDb.download(applicationContext) { msg -> runOnUiThread { dbStatus.text = msg } }
            } catch (e: Exception) {
                runOnUiThread { dbStatus.text = "Не скачалось: ${e.message}" }
            } finally {
                dbBusy = false
            }
        }.start()
    }

    private fun importDatabase(uri: Uri) {
        if (dbBusy) return
        dbBusy = true
        Thread {
            try {
                contentResolver.openInputStream(uri)!!.use { input ->
                    GeoDb.install(applicationContext, input) { msg -> runOnUiThread { dbStatus.text = msg } }
                }
            } catch (e: Throwable) {
                // Throwable, а не Exception: битый файл может дать и StackOverflowError/OutOfMemoryError
                AppLog.err("импорт базы", e)
                runOnUiThread { dbStatus.text = "Файл повреждён или это не база IP — импорт не удался" }
            } finally {
                dbBusy = false
            }
        }.start()
    }

    /** Сторонние компоненты и их лицензии — атрибуция (в том числе обязательная для DB-IP, CC BY 4.0). */
    private fun showLicenses() {
        AppLog.ui("открыл «Лицензии»")
        val text = """
            Fast VPN построен на открытых проектах:

            • sing-box (SagerNet) — VPN-ядро. GPL-3.0. github.com/SagerNet/sing-box
            • Xray-core (XTLS) — XHTTP и обход блокировок. MPL-2.0. github.com/XTLS/Xray-core
            • zdtun (emanuele-f) — захват трафика игры. LGPL-3.0. github.com/emanuele-f/zdtun
            • Shizuku (RikkaApps) — режим без своего VPN. Apache-2.0. github.com/RikkaApps/Shizuku

            База IP-адресов: IP Geolocation by DB-IP (db-ip.com) — CC BY 4.0.
            Карта для анимации «Глобус»: world-atlas (Mike Bostock) — ISC; центры стран — world-countries, ODbL.
            Списки сайтов: v2fly/domain-list-community — MIT.

            Исходники компонентов под GPL/LGPL доступны по ссылкам выше; исходники самого приложения —
            по запросу у разработчика.
        """.trimIndent()
        android.app.AlertDialog.Builder(this)
            .setTitle("Лицензии и благодарности")
            .setMessage(text)
            .setPositiveButton("Закрыть", null)
            .show()
    }
}
