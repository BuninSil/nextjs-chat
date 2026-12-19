package dev.mlbb.overlay

import android.content.Context

object AppSettings {
    /** Только игра через наш VPN, без стороннего VPN */
    const val MODE_DIRECT = 0
    /** Свой VPN не поднимаем: читаем соединения у VPN-клиента через его Clash API */
    const val MODE_API = 1
    /** Старый режим: наш VPN + SOCKS5 клиента */
    const val MODE_CHAIN = 2
    /** Встроенный VPN-клиент по подписке (основной режим) */
    const val MODE_BOX = 3

    @Volatile var subUrl = ""
    @Volatile var selectedTag = ""
    @Volatile var autoSelect = true
    /** Через VPN только игра (весь канал — ей) */
    @Volatile var onlyGame = false
    /** Матч (UDP игры) напрямую, мимо туннеля */
    @Volatile var battleDirect = false
    /** Режим низкой задержки Wi-Fi во время игры */
    @Volatile var wifiBoost = true
    /** ИГРАТЬ сразу запускает MLBB; если выключено — кнопка просто подключает VPN */
    @Volatile var autoLaunch = true
    /** Игровой режим: оверлей, лог, приоритет серверов для MLBB, игровой Wi-Fi */
    @Volatile var gameMode = true

    /**
     * Для чего приложение: "game" — для Mobile Legends (оверлей, игровой режим, лог боёв),
     * "simple" — Fast VPN без игры, всё про игру скрыто; "" — ещё не выбрано (спросим при запуске).
     */
    @Volatile var profile = ""
    val simple get() = profile == PROFILE_SIMPLE
    const val PROFILE_GAME = "game"
    const val PROFILE_SIMPLE = "simple"

    @Volatile var mode = MODE_DIRECT
    val chainEnabled get() = mode == MODE_CHAIN

    @Volatile var apiPort = 0
    @Volatile var apiSecret = ""
    @Volatile var socksHost = "127.0.0.1"
    @Volatile var socksPort = 10808
    @Volatile var socksUser = ""
    @Volatile var socksPass = ""
    @Volatile var clientPackage = ""

    /** Вибро-предупреждение, если боевой сервер не из разрешённых стран. */
    @Volatile var alertEnabled = false
    @Volatile var allowedCountries: Set<String> = setOf("RU")

    @Volatile var autoCheckUpdates = true

    /** Режим маршрутизации в простом VPN-профиле. */
    const val ROUTE_RULE = 0
    const val ROUTE_GLOBAL = 1
    const val ROUTE_DIRECT = 2
    @Volatile var routingMode = ROUTE_RULE
    /** DNS-профиль: Cloudflare, Google, Quad9 или системный DNS. */
    const val DNS_CLOUDFLARE = 0
    const val DNS_GOOGLE = 1
    const val DNS_QUAD9 = 2
    const val DNS_SYSTEM = 3
    @Volatile var dnsMode = DNS_CLOUDFLARE
    /** Пользовательские исключения: DIRECT / PROXY / BLOCK + домен или CIDR, по одной строке. */
    @Volatile var customRules = ""
    /** Российские сайты (банки, Госуслуги, маркетплейсы…) — напрямую в режиме Rule. */
    @Volatile var ruDirect = true
    /** Блокировать рекламу и трекеры */
    @Volatile var adBlock = false
    /** Резерв: бесплатные публичные серверы, когда ничего другого не работает */
    @Volatile var freeReserve = false
    /**
     * Режим совместимости: весь трафик через стек gVisor вместо системного. Для прошивок,
     * где ядру не дают привязать обработчик TCP к VPN-интерфейсу (через VPN ничего не грузится).
     */
    @Volatile var compatStack = false
    /** «Не беспокоить» на время матча MLBB */
    @Volatile var battleDnd = true
    /** Способ обхода блокировок без сервера (номер в XrayCore.BYPASS_PRESETS) — подбирается сам */
    @Volatile var bypassPreset = 0

    /** Какие приложения через VPN: все / только выбранные / все, кроме выбранных */
    const val APPS_ALL = 0
    const val APPS_ONLY = 1
    const val APPS_EXCEPT = 2
    @Volatile var appsMode = APPS_ALL
    @Volatile var appsList: Set<String> = emptySet()

    /** Автоподключение: включать VPN на мобильном интернете / выключать на Wi-Fi */
    @Volatile var autoOnMobile = false
    @Volatile var autoOffWifi = true

    /** Тема оформления: dark (по умолчанию), light, neon, amoled */
    @Volatile var theme = "dark"

    /**
     * Экспериментальный новый дизайн (бета). Включён по умолчанию — применяется сам после
     * обновления. Если что-то выглядит криво, можно вернуть прежний вид в «Оформлении».
     * Влияет только на тёмную тему по умолчанию; свои темы (светлая/неон/amoled) не трогает.
     */
    @Volatile var newDesign = true

    /** Анимация подключения: гиперпрыжок (по умолчанию), спидометр, радар */
    const val ANIM_WARP = "warp"
    const val ANIM_GAUGE = "gauge"
    const val ANIM_RADAR = "radar"
    const val ANIM_GLOBE = "globe"
    @Volatile var anim = ANIM_WARP

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun load(ctx: Context) {
        val p = prefs(ctx)
        mode = p.getInt("mode", MODE_BOX)
        subUrl = p.getString("subUrl", "") ?: ""
        selectedTag = p.getString("selectedTag", "") ?: ""
        autoSelect = p.getBoolean("autoSelect", true)
        onlyGame = p.getBoolean("onlyGame", false)
        battleDirect = p.getBoolean("battleDirect", false)
        wifiBoost = p.getBoolean("wifiBoost", true)
        autoLaunch = p.getBoolean("autoLaunch", true)
        gameMode = p.getBoolean("gameMode", true)
        // Режим цепочки убран из интерфейса: он включал наш VPN и выбивал VPN пользователя
        if (mode == MODE_CHAIN) mode = MODE_API
        // Версия 2.0: основной режим — встроенный VPN
        if (!p.getBoolean("v2", false)) {
            mode = MODE_BOX
            p.edit().putBoolean("v2", true).putInt("mode", MODE_BOX).apply()
        }
        apiPort = p.getInt("apiPort", 0)
        apiSecret = p.getString("apiSecret", "") ?: ""
        socksHost = p.getString("socksHost", "127.0.0.1") ?: "127.0.0.1"
        socksPort = p.getInt("socksPort", 10808)
        socksUser = p.getString("socksUser", "") ?: ""
        socksPass = p.getString("socksPass", "") ?: ""
        clientPackage = p.getString("clientPkg", "") ?: ""
        alertEnabled = p.getBoolean("alert", false)
        allowedCountries = parseCountries(p.getString("allowed", "RU") ?: "RU")
        // Автообновления теперь бесшовные — включаем всем (новый ключ, старый «проверять при запуске» не учитываем)
        autoCheckUpdates = p.getBoolean("updAuto2", true)
        theme = p.getString("theme", "dark") ?: "dark"
        newDesign = p.getBoolean("newDesign", true)
        anim = p.getString("anim", ANIM_WARP)?.takeIf { it in setOf(ANIM_WARP, ANIM_GAUGE, ANIM_RADAR, ANIM_GLOBE) } ?: ANIM_WARP
        ruDirect = p.getBoolean("ruDirect", true)
        routingMode = p.getInt("routingMode", ROUTE_RULE).takeIf { it in ROUTE_RULE..ROUTE_DIRECT } ?: ROUTE_RULE
        dnsMode = p.getInt("dnsMode", DNS_CLOUDFLARE).takeIf { it in DNS_CLOUDFLARE..DNS_SYSTEM } ?: DNS_CLOUDFLARE
        customRules = p.getString("customRules", "") ?: ""
        autoOnMobile = p.getBoolean("autoOnMobile", false)
        autoOffWifi = p.getBoolean("autoOffWifi", true)
        appsMode = p.getInt("appsMode", APPS_ALL)
        appsList = p.getStringSet("appsList", emptySet())?.toSet() ?: emptySet()
        adBlock = p.getBoolean("adBlock", false)
        freeReserve = p.getBoolean("freeReserve", false)
        compatStack = p.getBoolean("compatStack", false)
        battleDnd = p.getBoolean("battleDnd", true)
        bypassPreset = p.getInt("bypassPreset", 0)
        // Кто ставил приложение до появления выбора — уже пользуется им для игры
        profile = p.getString("profile", null) ?: if (p.contains("gameMode") || subUrl.isNotEmpty()) PROFILE_GAME else ""
        if (simple) applySimple()
    }

    /** Простой режим: только VPN, никаких игровых функций. */
    private fun applySimple() {
        mode = MODE_BOX
        gameMode = false
        onlyGame = false
        battleDirect = false
        alertEnabled = false
    }

    fun setProfile(ctx: Context, value: String) {
        profile = value
        if (simple) applySimple() else gameMode = true
        save(ctx)
    }

    fun save(ctx: Context) {
        prefs(ctx).edit()
            .putInt("mode", mode)
            .putString("subUrl", subUrl)
            .putString("selectedTag", selectedTag)
            .putBoolean("autoSelect", autoSelect)
            .putBoolean("onlyGame", onlyGame)
            .putBoolean("battleDirect", battleDirect)
            .putBoolean("wifiBoost", wifiBoost)
            .putBoolean("autoLaunch", autoLaunch)
            .putBoolean("gameMode", gameMode)
            .putInt("apiPort", apiPort)
            .putString("apiSecret", apiSecret)
            .putString("socksHost", socksHost)
            .putInt("socksPort", socksPort)
            .putString("socksUser", socksUser)
            .putString("socksPass", socksPass)
            .putString("clientPkg", clientPackage)
            .putBoolean("alert", alertEnabled)
            .putString("allowed", allowedCountries.joinToString(","))
            .putBoolean("updAuto2", autoCheckUpdates)
            .putString("profile", profile)
            .putString("theme", theme)
            .putBoolean("newDesign", newDesign)
            .putString("anim", anim)
            .putBoolean("ruDirect", ruDirect)
            .putInt("routingMode", routingMode)
            .putInt("dnsMode", dnsMode)
            .putString("customRules", customRules)
            .putBoolean("autoOnMobile", autoOnMobile)
            .putBoolean("autoOffWifi", autoOffWifi)
            .putInt("appsMode", appsMode)
            .putStringSet("appsList", HashSet(appsList))
            .putBoolean("adBlock", adBlock)
            .putBoolean("freeReserve", freeReserve)
            .putBoolean("compatStack", compatStack)
            .putBoolean("battleDnd", battleDnd)
            .putInt("bypassPreset", bypassPreset)
            .apply()
    }

    fun parseCountries(s: String): Set<String> =
        s.split(',', ' ', ';').map { it.trim().uppercase() }.filter { it.length == 2 }.toSet()
            .ifEmpty { setOf("RU") }
}
