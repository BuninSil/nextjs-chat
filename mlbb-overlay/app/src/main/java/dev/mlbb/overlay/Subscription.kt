package dev.mlbb.overlay

import android.content.Context
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder

/**
 * Подписка: скачивание по ссылке и разбор ссылок серверов
 * (vless, trojan, vmess, ss, hysteria2, tuic) в outbound'ы sing-box.
 */
object Subscription {
    data class Node(
        val tag: String,
        val name: String,
        val type: String,
        val server: String,
        val port: Int,
        /** true — протокол с настоящим UDP (лучше для игры), false — UDP поверх TCP */
        val nativeUdp: Boolean,
        val outbound: JSONObject,
        /** Ссылка для ядра Xray (XHTTP), если sing-box такой транспорт не умеет */
        val xrayLink: String? = null,
        /** Из какой подписки: "" — основная, иначе ссылка дополнительной */
        val sub: String = "",
        /** Исходная ссылка сервера (vless://…) — нужна, чтобы пересохранить серверы в файл */
        val raw: String = "",
    )

    data class Info(val upload: Long, val download: Long, val total: Long, val expireSec: Long)

    /** Необязательные метаданные провайдера из HTTP-заголовков подписки. */
    data class ProviderProfile(
        val title: String,
        val website: String?,
        val supportUrl: String?,
        val logoUrl: String?,
        val updateIntervalHours: Int,
        val forcedRouteMode: Int?,
        val recommendedRouteMode: Int?,
        val allowedRouteModes: Set<Int>?,
        val allowedFeatures: Set<String>?,
    ) {
        fun toJson() = JSONObject()
            .put("title", title).put("website", website).put("supportUrl", supportUrl).put("logoUrl", logoUrl)
            .put("updateIntervalHours", updateIntervalHours)
            .put("forcedRouteMode", forcedRouteMode ?: JSONObject.NULL)
            .put("recommendedRouteMode", recommendedRouteMode ?: JSONObject.NULL)
            .put("allowedRouteModes", allowedRouteModes?.let { JSONArray(it.toList()) } ?: JSONObject.NULL)
            .put("allowedFeatures", allowedFeatures?.let { JSONArray(it.toList()) } ?: JSONObject.NULL)

        companion object {
            private fun route(value: String?): Int? = when (value?.trim()?.lowercase()) {
                "rule" -> AppSettings.ROUTE_RULE
                "global" -> AppSettings.ROUTE_GLOBAL
                "direct" -> AppSettings.ROUTE_DIRECT
                else -> null
            }
            private fun safeHttpUrl(value: String?) = value?.trim()?.takeIf {
                it.startsWith("https://", true) || it.startsWith("http://", true)
            }?.take(512)
            private fun words(value: String?): Set<String>? = value?.takeIf { it.isNotBlank() }
                ?.split(",", ";", " ")?.map { it.trim().lowercase() }
                ?.filter { it.matches(Regex("[a-z0-9-]{1,32}")) }?.toSet()?.takeIf { it.isNotEmpty() }

            fun fromHeaders(url: String, header: (String) -> String?): ProviderProfile {
                val allowedRaw = header("x-fastvpn-allowed-routes")
                val featuresRaw = header("x-fastvpn-features")
                return ProviderProfile(
                    title = (header("profile-title") ?: header("x-fastvpn-provider-name"))
                        ?.trim()?.replace(Regex("[\\r\\n\\t]"), " ")?.take(100)?.takeIf { it.isNotEmpty() } ?: AppLog.host(url),
                    website = safeHttpUrl(header("profile-web-page-url")),
                    supportUrl = safeHttpUrl(header("x-fastvpn-support-url")),
                    logoUrl = safeHttpUrl(header("x-fastvpn-logo")),
                    updateIntervalHours = (header("profile-update-interval")?.toIntOrNull() ?: 20).coerceIn(6, 168),
                    forcedRouteMode = route(header("x-fastvpn-route-mode")),
                    recommendedRouteMode = route(header("x-fastvpn-recommended-route")),
                    allowedRouteModes = allowedRaw?.takeIf { it.isNotBlank() }?.split(",", ";")
                        ?.mapNotNull { route(it) }?.toSet()?.takeIf { it.isNotEmpty() },
                    allowedFeatures = words(featuresRaw),
                )
            }

            fun fromJson(o: JSONObject) = ProviderProfile(
                title = o.optString("title").ifBlank { "Провайдер" },
                website = o.optString("website").takeIf { it.startsWith("http") },
                supportUrl = o.optString("supportUrl").takeIf { it.startsWith("http") },
                logoUrl = o.optString("logoUrl").takeIf { it.startsWith("http") },
                updateIntervalHours = o.optInt("updateIntervalHours", 20).coerceIn(6, 168),
                forcedRouteMode = o.optInt("forcedRouteMode", -1).takeIf { it in AppSettings.ROUTE_RULE..AppSettings.ROUTE_DIRECT },
                recommendedRouteMode = o.optInt("recommendedRouteMode", -1).takeIf { it in AppSettings.ROUTE_RULE..AppSettings.ROUTE_DIRECT },
                allowedRouteModes = o.optJSONArray("allowedRouteModes")?.let { a -> (0 until a.length()).map { a.getInt(it) }.filter { it in AppSettings.ROUTE_RULE..AppSettings.ROUTE_DIRECT }.toSet() },
                allowedFeatures = o.optJSONArray("allowedFeatures")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() },
            )
        }
    }

    @Volatile
    var nodes: List<Node> = emptyList()
        private set

    @Volatile
    var info: Info? = null
        private set

    /** Серверы, которые работают на этом устройстве: XHTTP — только если есть ядро Xray (64 бита). */
    /**
     * Серверы, которыми можно пользоваться. Скрытые пользователем — только если includeHidden.
     * Если приложение ещё не открывали (виджет, плитка), подписка подгружается из файла.
     */
    fun usable(ctx: Context, includeHidden: Boolean = false): List<Node> {
        if (nodes.isEmpty()) load(ctx)
        loadMarks(ctx)
        val xray = XrayCore.available(ctx)
        return nodes.filter { (it.xrayLink == null || xray) && (includeHidden || it.name !in hidden) }
    }

    // ------------------------- избранные и скрытые -------------------------
    // Храним по названию сервера: номера (n0, n1…) меняются при обновлении подписки.

    val favorites: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    val hidden: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var marksLoaded = false

    private fun loadMarks(ctx: Context) {
        if (marksLoaded) return
        marksLoaded = true
        val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        favorites.addAll(p.getStringSet("favorites", emptySet()) ?: emptySet())
        hidden.addAll(p.getStringSet("hidden", emptySet()) ?: emptySet())
    }

    private fun saveMarks(ctx: Context) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putStringSet("favorites", HashSet(favorites))
            .putStringSet("hidden", HashSet(hidden))
            .apply()
    }

    fun isFavorite(n: Node) = n.name in favorites
    fun isHidden(n: Node) = n.name in hidden

    fun toggleFavorite(ctx: Context, n: Node) {
        loadMarks(ctx)
        if (!favorites.remove(n.name)) { favorites.add(n.name); hidden.remove(n.name) }
        saveMarks(ctx)
    }

    fun toggleHidden(ctx: Context, n: Node) {
        loadMarks(ctx)
        if (!hidden.remove(n.name)) { hidden.add(n.name); favorites.remove(n.name) }
        saveMarks(ctx)
    }

    private fun file(ctx: Context) = File(ctx.filesDir, "subscription.txt")
    private fun infoFile(ctx: Context) = File(ctx.filesDir, "subscription-info.txt")

    /** Перечитать всё с диска (после загрузки настроек из файла). */
    fun reload(ctx: Context) {
        nodes = emptyList()
        info = null
        favorites.clear()
        hidden.clear()
        marksLoaded = false
        load(ctx)
        loadMarks(ctx)
    }

    fun load(ctx: Context) {
        nodes = combined(ctx)
        infoFile(ctx).takeIf { it.exists() }?.readText()?.let { info = parseUserInfo(it) }
    }

    // ------------------------- дополнительные подписки -------------------------
    // Основная — как раньше (subscription.txt, AppSettings.subUrl): номера её серверов не меняются,
    // избранное, выходы и выбранный сервер не слетают. Дополнительные — своими файлами, их серверы
    // идут в общий список после основной.

    private const val EXTRA_KEY = "extraSubs"

    /** Ссылки дополнительных подписок, по порядку добавления */
    fun extras(ctx: Context): List<String> {
        val raw = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getString(EXTRA_KEY, null) ?: return emptyList()
        return try { JSONArray(raw).let { a -> (0 until a.length()).map { a.getString(it) } } } catch (_: Exception) { emptyList() }
    }

    private fun saveExtras(ctx: Context, list: List<String>) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putString(EXTRA_KEY, JSONArray(list).toString()).apply()
    }

    private fun key(url: String) = java.security.MessageDigest.getInstance("SHA-1")
        .digest(url.trim().toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    fun extraFile(ctx: Context, url: String) = File(ctx.filesDir, "subscription-${key(url)}.txt")
    private fun extraInfoFile(ctx: Context, url: String) = File(ctx.filesDir, "subscription-${key(url)}-info.txt")
    private fun providerFile(ctx: Context, url: String) = File(ctx.filesDir, "subscription-${key(url)}-provider.json")

    fun providerProfile(ctx: Context, url: String): ProviderProfile? = try {
        providerFile(ctx, url).takeIf { it.exists() }?.readText()?.let { ProviderProfile.fromJson(JSONObject(it)) }
    } catch (_: Exception) { null }

    fun saveProviderProfile(ctx: Context, url: String, json: String) {
        try { providerFile(ctx, url).writeText(ProviderProfile.fromJson(JSONObject(json)).toJson().toString()) }
        catch (e: Exception) { AppLog.err("не удалось восстановить профиль провайдера", e) }
    }

    fun clearProviderProfiles(ctx: Context) {
        ctx.filesDir.listFiles()?.filter { it.name.startsWith("subscription-") && it.name.endsWith("-provider.json") }
            ?.forEach { it.delete() }
    }

    fun activeProviderProfile(ctx: Context): ProviderProfile? {
        val url = nodes.firstOrNull { it.tag == AppSettings.selectedTag }?.let { urlOf(it) }
            ?.takeIf { it.startsWith("http") } ?: AppSettings.subUrl
        return url.takeIf { it.startsWith("http") }?.let { providerProfile(ctx, it) }
    }

    fun effectiveRoutingMode(ctx: Context, requested: Int): Int {
        val profile = activeProviderProfile(ctx) ?: return requested
        profile.forcedRouteMode?.let { return it }
        val allowed = profile.allowedRouteModes ?: return requested
        if (allowed.isEmpty() || requested in allowed) return requested
        return profile.recommendedRouteMode?.takeIf { it in allowed }
            ?: allowed.minOrNull() ?: AppSettings.ROUTE_RULE
    }

    fun routeModeAllowed(ctx: Context, mode: Int): Boolean {
        val profile = activeProviderProfile(ctx) ?: return true
        if (profile.forcedRouteMode != null) return profile.forcedRouteMode == mode
        return profile.allowedRouteModes?.let { it.isEmpty() || mode in it } ?: true
    }

    fun featureAllowed(ctx: Context, feature: String): Boolean =
        activeProviderProfile(ctx)?.allowedFeatures?.let { "all" in it || feature.lowercase() in it } ?: true

    private fun isPrimary(url: String) = url.trim() == AppSettings.subUrl.trim()

    /** Основная + все дополнительные; номера (n0, n1…) — сквозные, основная первой. */
    private fun combined(ctx: Context): List<Node> {
        val out = ArrayList<Node>()
        file(ctx).takeIf { it.exists() }?.let { out += parseAll(it.readText()) }
        for (u in extras(ctx)) {
            val f = extraFile(ctx, u)
            if (!f.exists()) continue
            val parsed = try { parseAll(f.readText()) } catch (_: Exception) { emptyList() }
            for (n in parsed) {
                val tag = "n${out.size}"
                out += n.copy(tag = tag, outbound = JSONObject(n.outbound.toString()).put("tag", tag), sub = u)
            }
        }
        // Резервные бесплатные серверы (если включены) — в конец, со своими тегами r0, r1…
        out += reserveNodes(ctx)
        return out
    }

    /**
     * Добавить подписку откуда угодно: основной ещё нет — станет основной, иначе дополнительной.
     * Бросает исключение с понятным текстом.
     */
    fun add(ctx: Context, url: String): Int {
        val u = url.trim()
        if (!u.startsWith("http")) throw RuntimeException("нужна ссылка подписки (https://…)")
        if (!AppSettings.subUrl.startsWith("http") && !file(ctx).exists()) {
            AppSettings.subUrl = u
            AppSettings.save(ctx)
            return update(ctx, u)
        }
        return addExtra(ctx, u)
    }

    /** Ссылка подписки сервера: для основной — AppSettings.subUrl */
    fun urlOf(n: Node) = n.sub.ifEmpty { AppSettings.subUrl }

    // ------------------------- резерв: бесплатные публичные серверы -------------------------

    /** Пометка резервного сервера в поле [Node.sub] */
    const val RESERVE = "reserve"
    private const val RESERVE_MAX = 25

    fun isReserve(n: Node) = n.sub == RESERVE
    private fun reserveFile(ctx: Context) = File(ctx.filesDir, "subscription-reserve.txt")

    /** Открытые списки бесплатных серверов (строки vless://, trojan://… или base64) */
    private val RESERVE_SOURCES = listOf(
        "https://raw.githubusercontent.com/Epodonios/v2ray-configs/main/All_Configs_Sub.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-Configs/main/All_Configs_Sub.txt",
        "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/sub/sub_merge.txt",
    )

    /** Давно ли обновляли резерв (чтобы не дёргать GitHub на каждое подключение) */
    private fun reserveFresh(ctx: Context): Boolean {
        val f = reserveFile(ctx)
        return f.exists() && System.currentTimeMillis() - f.lastModified() < 12 * 3600_000L
    }

    /**
     * Обновить список резервных серверов (если устарел). Берём несколько открытых списков,
     * оставляем серверы, которые понимает это устройство, и не больше [RESERVE_MAX] штук.
     * Сами серверы в общий пул не лезут — они подключаются только через [ServerTester.pickReserve].
     */
    fun refreshReserve(ctx: Context, force: Boolean = false): Int {
        if (!force && reserveFresh(ctx)) return reserveNodes(ctx).size
        val xray = XrayCore.available(ctx)
        val seen = LinkedHashSet<String>()
        val picked = ArrayList<Node>()
        // Списки качаем НАПРЯМУ, мимо туннеля: если текущий сервер мёртв, запрос через него валится
        // пачками SSLHandshakeException — а резерв как раз и нужен, когда серверы не работают
        val net = ServerTester.underlying(ctx)
        for (url in RESERVE_SOURCES) {
            try {
                val c = (net?.openConnection(java.net.URL(url.trim())) ?: java.net.URL(url.trim()).openConnection()) as java.net.HttpURLConnection
                c.connectTimeout = 10_000
                c.readTimeout = 20_000
                c.setRequestProperty("User-Agent", "v2rayNG/1.9.0")
                c.setRequestProperty("Accept-Encoding", "identity")
                if (c.responseCode != 200) continue
                // Публичные агрегаторы бесплатных серверов — это 1-2 МБ base64; 512 КБ не хватало
                // (и из-за целочисленного деления лимит показывался как «0 МБ»)
                val body = readLimited(c.inputStream, 3 * 1024 * 1024)
                for (n in parseAll(body)) {
                    if (n.xrayLink != null && !xray) continue
                    val id = n.server + ":" + n.port
                    if (seen.add(id)) picked += n
                    if (picked.size >= RESERVE_MAX * 3) break
                }
            } catch (e: Exception) {
                AppLog.err("резерв: список ${AppLog.host(url)} не загрузился", e)
            }
            if (picked.size >= RESERVE_MAX * 3) break
        }
        if (picked.isEmpty()) {
            AppLog.sub("резерв: не удалось загрузить ни один список")
            return reserveNodes(ctx).size
        }
        // Перемешиваем и берём часть: списки огромные, проверять тысячи серверов незачем
        val chosen = picked.shuffled().take(RESERVE_MAX)
        reserveFile(ctx).writeText(chosen.joinToString("\n") { it.raw }.ifEmpty { "" })
        AppLog.sub("резерв: обновлён, серверов ${chosen.size}")
        setNodes(ctx, combined(ctx))
        return chosen.size
    }

    /** Резервные серверы из файла (с меткой [RESERVE]); пусто, если резерв выключен или не загружен */
    fun reserveNodes(ctx: Context): List<Node> {
        if (!AppSettings.freeReserve) return emptyList()
        val f = reserveFile(ctx)
        if (!f.exists()) return emptyList()
        val parsed = try { parseAll(f.readText()) } catch (_: Exception) { return emptyList() }
        return parsed.mapIndexed { i, n ->
            val tag = "r$i"
            n.copy(tag = tag, outbound = JSONObject(n.outbound.toString()).put("tag", tag), sub = RESERVE)
        }
    }

    /** Сколько серверов в подписке (для списка в окне «Подписки») */
    fun countFor(ctx: Context, url: String): Int {
        val f = if (isPrimary(url)) file(ctx) else extraFile(ctx, url)
        return try { if (f.exists()) parseAll(f.readText()).size else 0 } catch (_: Exception) { 0 }
    }

    fun infoFor(ctx: Context, url: String): Info? {
        val f = if (isPrimary(url)) infoFile(ctx) else extraInfoFile(ctx, url)
        return try { f.takeIf { it.exists() }?.readText()?.let { parseUserInfo(it) } } catch (_: Exception) { null }
    }

    /** Добавить дополнительную подписку и скачать её. Не скачалась — не добавляется. */
    fun addExtra(ctx: Context, url: String): Int {
        val u = url.trim()
        if (!u.startsWith("http")) throw RuntimeException("нужна ссылка подписки (https://…)")
        if (isPrimary(u) || u in extras(ctx)) throw RuntimeException("эта подписка уже добавлена")
        AppLog.sub("добавляю дополнительную подписку: ${AppLog.host(u)}")
        saveExtras(ctx, extras(ctx) + u)
        return try {
            update(ctx, u)
        } catch (e: Exception) {
            saveExtras(ctx, extras(ctx) - u)
            extraFile(ctx, u).delete()
            extraInfoFile(ctx, u).delete()
            throw e
        }
    }

    /** Удалить подписку (основную или дополнительную) вместе с её серверами. */
    fun remove(ctx: Context, url: String) {
        val u = url.trim()
        AppLog.sub("удаляю подписку ${AppLog.host(u)}")
        if (isPrimary(u)) {
            // Основная уходит — первая дополнительная становится основной
            val next = extras(ctx).firstOrNull()
            file(ctx).delete()
            infoFile(ctx).delete()
            providerFile(ctx, u).delete()
            info = null
            if (next != null) {
                extraFile(ctx, next).takeIf { it.exists() }?.renameTo(file(ctx))
                extraInfoFile(ctx, next).takeIf { it.exists() }?.renameTo(infoFile(ctx))
                info = infoFile(ctx).takeIf { it.exists() }?.readText()?.let { parseUserInfo(it) }
                saveExtras(ctx, extras(ctx) - next)
            }
            AppSettings.subUrl = next ?: ""
            AppSettings.save(ctx)
        } else {
            extraFile(ctx, u).delete()
            extraInfoFile(ctx, u).delete()
            providerFile(ctx, u).delete()
            saveExtras(ctx, extras(ctx) - u)
        }
        setNodes(ctx, combined(ctx))
    }

    /**
     * Панели (Remnawave, Marzban, 3x-ui) отдают подписку только знакомым клиентам
     * и часто требуют идентификатор устройства (HWID). Пробуем представиться
     * популярными клиентами по очереди, пока панель не отдаст серверы.
     */
    private val userAgents = listOf(
        "v2rayNG/1.9.16", "Happ/3.6.0", "Hiddify/2.5.7", "Karing/1.1.2.606", "sing-box/1.11.4", "v2RayTun/5.1",
        "ClashMetaForAndroid/2.11.1.Meta", "clash-verge/v2.0.3", "Streisand", "FoXray",
        // Неизвестный панели клиент — многие тогда отдают обычный список ссылок
        "curl/8.5.0",
    )

    /** Новый список серверов. Проверки (страна выхода, подбор) сбрасываются, только если он поменялся. */
    private fun setNodes(ctx: Context, parsed: List<Node>) {
        AppLog.sub("подписка обновлена: ${parsed.size} серверов" + extras(ctx).size.let { if (it > 0) " (подписок: ${it + 1})" else "" })
        val old = nodes.map { it.name + "|" + it.server + ":" + it.port }
        val new = parsed.map { it.name + "|" + it.server + ":" + it.port }
        // Добавились серверы в конец (новая дополнительная подписка) — старые номера на месте,
        // проверки выходов не сбрасываем. Иначе номера сдвинулись — проверяем заново
        val kept = new.size >= old.size && new.take(old.size) == old
        // Выбранный сервер (и «сервер до обхода») — по сути (имя и адрес), а не по номеру: номера
        // могли сдвинуться. Сервера больше нет — выбор сбрасывается (возьмём первый рабочий)
        val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        fun remap(tag: String?): String? {
            if (tag == null || tag == XrayCore.BYPASS) return tag
            val id = nodes.firstOrNull { it.tag == tag }?.let { Autopilot.id(it) } ?: return tag
            return parsed.firstOrNull { Autopilot.id(it) == id }?.tag ?: ""
        }
        val newSel = remap(AppSettings.selectedTag)
        val newBefore = remap(prefs.getString("beforeBypass", null))
        nodes = parsed
        if (newSel != null && newSel != AppSettings.selectedTag) {
            AppLog.sub("выбранный сервер теперь «${if (newSel.isEmpty()) "—" else AppLog.name(ctx, newSel)}» ($newSel)")
            AppSettings.selectedTag = newSel
            AppSettings.save(ctx)
        }
        if (newBefore != null && newBefore != prefs.getString("beforeBypass", null)) prefs.edit().putString("beforeBypass", newBefore).apply()
        // VPN включён, а список поменялся — ядро перезапускается с новым списком (иначе номера
        // в ядре и в приложении разойдутся, а новые серверы будут недоступны)
        // Посреди матча MLBB ядро не трогаем — применится при следующем подключении
        if (old != new && BoxVpnService.isRunning && !MatchTracker.inMatch) BoxVpnService.requestRestart(ctx, "список серверов обновился")
        if (!kept) resetExits(ctx)
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putLong("subAt", System.currentTimeMillis()).apply()
    }

    /**
     * Скачать подписку через сервер с выходом в России (нужен работающий встроенный VPN):
     * для панелей, которые пускают только российские адреса. Выбранный сервер потом возвращается.
     */
    fun updateViaRuExit(ctx: Context, url: String, progress: (String) -> Unit = {}): Int {
        val p = BoxVpnService.ports ?: throw RuntimeException("VPN не подключён")
        ServerTester.loadExits(ctx)
        val keep = AppSettings.selectedTag
        // Сначала с уже известным выходом в России, потом российские по названию, потом остальные
        val candidates = usable(ctx).filterNot { ServerTester.isSeparator(it) }.sortedBy {
            when {
                ServerTester.exitCountry[it.tag] == "RU" -> 0
                ServerTester.exitCountry[it.tag] == null && ServerTester.isRussian(it) -> 1
                ServerTester.exitCountry[it.tag] == null -> 2
                else -> 3
            }
        }.take(12)
        var last: Exception = RuntimeException("не нашёл сервер с выходом в России")
        try {
            for ((i, n) in candidates.withIndex()) {
                if (ServerTester.exitCountry[n.tag]?.let { it != "RU" } == true) break
                progress("Ищу сервер с выходом в России: ${i + 1} из ${candidates.size}…")
                if (!ServerTester.probe(p, n.tag)) continue
                if (!ServerTester.exitOkForGame(ctx, n.tag)) continue
                progress("Скачиваю подписку через «${Ui.cleanName(n)}»…")
                AppLog.sub("пробую скачать через «${Ui.cleanName(n)}» (выход в России)")
                try {
                    return updateOnRoute(ctx, url, underlying = false)
                } catch (e: Exception) {
                    last = e
                }
            }
        } finally {
            if (keep.isNotEmpty()) ServerTester.probe(p, keep)
        }
        throw last
    }

    /** Фоновое обновление подписки — не чаще раза в ~сутки. Ошибки молча пропускаем. */
    fun refreshInBackground(ctx: Context) {
        AppSettings.load(ctx)
        val urls = (listOf(AppSettings.subUrl) + extras(ctx)).filter { it.startsWith("http") }
        if (urls.isEmpty()) return
        val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val due = urls.filter { url ->
            val intervalHours = providerProfile(ctx, url)?.updateIntervalHours ?: 20
            val legacyLast = if (url == AppSettings.subUrl) prefs.getLong("subAt", 0) else 0L
            val last = prefs.getLong("subAt:${key(url)}", legacyLast)
            now - last >= intervalHours * 60L * 60L * 1000L
        }
        if (due.isEmpty()) return
        AppLog.sub("фоновое обновление подписок: ${due.size} из ${urls.size} по интервалам провайдеров")
        if (nodes.isEmpty()) load(ctx)
        for (url in due) {
            try {
                update(ctx, url)
            } catch (_: GeoBlocked) {
                // Панель пускает только российские адреса — через сервер с выходом в России,
                // но не в игровом режиме: там сервер посреди сессии не трогаем
                if (BoxVpnService.isRunning && !AppSettings.gameMode) try { updateViaRuExit(ctx, url) } catch (_: Exception) {}
            } catch (_: Exception) {
            }
        }
    }

    /** Что сказать про подписку: скоро кончится срок или трафик. null — всё в порядке. */
    fun warning(): Pair<String, String>? {
        val i = info ?: return null
        if (i.expireSec > 0) {
            val days = (i.expireSec * 1000 - System.currentTimeMillis()) / 86_400_000.0
            if (days <= 0) return "Подписка закончилась" to "Продли её у своего VPN-сервиса, иначе серверы перестанут работать"
            if (days <= 3) {
                val d = kotlin.math.ceil(days).toInt()
                return "Подписка заканчивается через $d " + (if (d == 1) "день" else "дня") to
                    "Продли её заранее, чтобы VPN не отключился"
            }
        }
        if (i.total > 0) {
            val used = i.upload + i.download
            if (used >= i.total * 0.9) {
                val left = (i.total - used).coerceAtLeast(0) / 1_073_741_824.0
                return "Трафик подписки почти кончился" to
                    String.format(java.util.Locale.US, "Осталось %.1f ГБ из %.0f ГБ", left, i.total / 1_073_741_824.0)
            }
        }
        return null
    }

    private fun resetExits(ctx: Context) {
        ServerTester.exitCountry.clear()
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().remove(ServerTester.EXITS_KEY).apply()
        // Серверы новые — при следующем подключении подберём заново
        ServerTester.resetRanking(ctx)
    }

    /** Больше этого подписка не бывает (сотни серверов — десятки КБ); больше — мусор или атака */
    private const val MAX_BODY = 5 * 1024 * 1024

    /** Читает не больше [MAX_BODY] байт: огромный ответ не повесит приложение и не съест память. */
    private fun readLimited(raw: java.io.InputStream, limit: Int = MAX_BODY): String {
        // Сжатие сами: панель может заявить gzip и прислать обычный текст (или наоборот) —
        // встроенная распаковка Android на этом падала («ID1ID2: actual … != expected 0x1f8b»)
        val peek = java.io.BufferedInputStream(raw, 64 * 1024)
        peek.mark(2)
        val gz = peek.read() == 0x1f && peek.read() == 0x8b
        peek.reset()
        val input: java.io.InputStream = if (gz) java.util.zip.GZIPInputStream(peek, 64 * 1024) else peek
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        input.use {
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > limit) throw RuntimeException("подписка слишком большая (больше ${if (limit >= 1_048_576) "${limit / 1_048_576} МБ" else "${limit / 1024} КБ"}) — это не похоже на подписку")
            }
        }
        return out.toString("UTF-8")
    }

    /** Что прислала панель, если серверов не нашлось — для журнала (без содержимого: там ключи). */
    private fun formatOf(body: String): String {
        val t = body.trimStart().take(200).lowercase()
        return when {
            t.startsWith("<") || t.contains("<html") -> "веб-страница (HTML)"
            t.startsWith("[") -> "JSON-массив (конфиги Xray)"
            t.startsWith("{") -> "JSON (без серверов sing-box)"
            body.contains("proxies:") -> "Clash YAML"
            t.isEmpty() -> "пусто"
            else -> "текст, не похожий на ссылки серверов"
        }
    }

    /** Подписка, вставленная текстом (ссылки серверов или base64), а не URL. */
    fun importText(ctx: Context, text: String): Int {
        if (text.length > MAX_BODY) throw RuntimeException("текст слишком большой — это не похоже на подписку")
        val parsed = parseAll(text)
        if (parsed.isEmpty()) throw RuntimeException("в тексте не нашлось ссылок серверов (vless://, trojan://, ss://…)")
        file(ctx).writeText(text)
        infoFile(ctx).delete()
        info = null
        setNodes(ctx, combined(ctx))
        return parsed.size
    }

    private fun hwid(ctx: Context): String {
        val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        p.getString("hwid", null)?.let { return it }
        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        p.edit().putString("hwid", id).apply()
        return id
    }

    /** Сервер подписки пускает только с российских адресов, а запрос пришёл из другой страны. */
    class GeoBlocked(val country: String) : RuntimeException(
        "Сервер подписки пускает только с российских адресов, а запрос пришёл из $country — " +
            "скорее всего, через включённый VPN с зарубежным сервером.\n\n" +
            "Что сделать: выключи сторонний VPN или переключи его на российский сервер и обнови ещё раз. " +
            "Если в Fast VPN уже есть серверы — он сам скачает подписку через сервер с выходом в России."
    )

    /**
     * Скачать подписку. Если встроенный VPN включён, а TLS/сокет через его сервер
     * оборвался на транспортном уровне, повторяем загрузку через физическую сеть.
     * HTTP-отказы и ошибки формата таким способом не маскируем.
     */
    fun update(ctx: Context, url: String): Int {
        // Состояние фиксируем до запроса: пользователь может выключить VPN,
        // пока HTTPS handshake ещё выполняется. Проверка только в catch потеряет fallback.
        val vpnWasRunning = BoxVpnService.isRunning
        try {
            return updateOnRoute(ctx, url, underlying = false)
        } catch (e: GeoBlocked) {
            throw e
        } catch (e: Exception) {
            if (!vpnWasRunning || !isTransportFailure(e)) throw e
            AppLog.sub("подписка: VPN-маршрут оборвался, повторяю через физическую сеть")
            return try {
                updateOnRoute(ctx, url, underlying = true)
            } catch (fallback: Exception) {
                fallback.addSuppressed(e)
                throw fallback
            }
        }
    }

    /** Загрузка по выбранному маршруту. Для updateViaRuExit прямой fallback запрещён. */
    private fun updateOnRoute(ctx: Context, url: String, underlying: Boolean): Int {
        val route = if (underlying) "через физическую сеть" else if (BoxVpnService.ports != null) "через VPN" else "напрямую"
        AppLog.sub("обновляю подписку с ${AppLog.host(url)} $route")
        var lastProblem = "сервер подписки не ответил"
        var lastError: Exception? = null
        // User-Agent, который в прошлый раз дал серверы для этой подписки — первым (панель могла отдавать
        // гигантский JSON-массив конфигов Xray на v2rayNG/Happ и нормальный список — на Hiddify; не качаем всё зря)
        val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val okUa = prefs.getString("ua:${key(url)}", null)
        val order = (listOfNotNull(okUa) + userAgents).distinct()
        for (ua in order) {
            try {
                val c = if (underlying) Net.openUnderlying(ctx, url.trim()) else Net.open(url.trim())
                c.setRequestProperty("User-Agent", ua)
                c.setRequestProperty("Accept", "*/*")
                // Без автоматической распаковки: сжатый ответ распознаём и распаковываем сами
                c.setRequestProperty("Accept-Encoding", "identity")
                c.setRequestProperty("x-hwid", hwid(ctx))
                c.setRequestProperty("x-device-os", "Android")
                c.setRequestProperty("x-ver-os", android.os.Build.VERSION.RELEASE)
                c.setRequestProperty("x-device-model", android.os.Build.MODEL)
                val code = c.responseCode
                AppLog.sub("ответ сервера подписки: HTTP $code")
                if (code != 200) {
                    // Панели обычно объясняют отказ текстом — показываем его
                    val why = try {
                        c.errorStream?.let { readLimited(it, 64 * 1024) }
                            ?.replace(Regex("<[^>]+>"), " ")?.replace(Regex("\\s+"), " ")?.trim()?.take(160)
                    } catch (_: Exception) { null }
                    // Панель режет не российские адреса — смена User-Agent тут не поможет
                    val country = why?.let { Regex("country code:\\s*([A-Z]{2})").find(it)?.groupValues?.get(1) }
                    if (code == 403 && country != null && country != "RU") {
                        AppLog.sub("сервер подписки пускает только российские адреса, запрос пришёл из $country")
                        throw GeoBlocked(country)
                    }
                    lastProblem = "сервер подписки ответил HTTP $code" + (why?.takeIf { it.isNotEmpty() }?.let { " («$it»)" } ?: "")
                    lastError = null
                    continue
                }
                val body = readLimited(c.inputStream)
                val parsed = parseAll(body)
                AppLog.sub("получено ${body.length} байт (${ua.substringBefore('/')}), серверов распознано ${parsed.size}" +
                    if (parsed.isEmpty()) ", формат: ${formatOf(body)}" else "")
                if (parsed.isEmpty()) {
                    lastProblem = "панель отдала подписку в формате, который я не понял"
                    lastError = null
                    continue
                }
                prefs.edit().putString("ua:${key(url)}", ua).apply() // этот клиент сработал — в следующий раз первым
                val primary = isPrimary(url)
                (if (primary) file(ctx) else extraFile(ctx, url)).writeText(body)
                val provider = ProviderProfile.fromHeaders(url) { name -> c.getHeaderField(name) }
                providerFile(ctx, url).writeText(provider.toJson().toString())
                prefs.edit().putLong("subAt:${key(url)}", System.currentTimeMillis()).apply()
                if (primary) prefs.edit().putLong("subAt", System.currentTimeMillis()).apply()
                AppLog.sub("профиль провайдера: ${provider.title} · обновление раз в ${provider.updateIntervalHours} ч" +
                    (provider.forcedRouteMode?.let { " · режим принудительно ${listOf("Rule", "Global", "Direct")[it]}" } ?: ""))
                c.getHeaderField("subscription-userinfo")?.let {
                    (if (primary) infoFile(ctx) else extraInfoFile(ctx, url)).writeText(it)
                    if (primary) info = parseUserInfo(it)
                }
                setNodes(ctx, combined(ctx))
                return parsed.size
            } catch (e: GeoBlocked) {
                throw e
            } catch (e: Exception) {
                AppLog.err("подписка: попытка не удалась", e)
                lastProblem = e.message ?: lastProblem
                lastError = e
                // Смена User-Agent не исправит оборванный TCP/TLS handshake.
                if (isTransportFailure(e)) break
            }
        }
        throw RuntimeException(
            "$lastProblem.\n\nЕсли там про устройства (device / HWID / limit) — в боте или кабинете VPN " +
                "удали старое устройство или увеличь лимит. Обходной путь: открой «Подписка» и вставь " +
                "вместо ссылки сами серверы (строки vless://, trojan://… или base64-блок).",
            lastError
        )
    }

    /** Только ошибки транспорта. HTTP-отказы, ошибки разбора и проверки сертификатов не маскируем. */
    private fun isTransportFailure(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is java.net.SocketException ||
                current is java.net.SocketTimeoutException ||
                current is java.net.ConnectException ||
                current is java.net.UnknownHostException ||
                current is java.io.EOFException
            ) return true
            current = current.cause
        }
        return false
    }

    private fun parseUserInfo(s: String): Info {
        val m = s.split(';').mapNotNull {
            val kv = it.trim().split('=', limit = 2)
            if (kv.size == 2) kv[0].trim() to (kv[1].trim().toLongOrNull() ?: 0L) else null
        }.toMap()
        return Info(m["upload"] ?: 0, m["download"] ?: 0, m["total"] ?: 0, m["expire"] ?: 0)
    }

    private fun b64(s: String): String {
        val clean = s.trim().replace("\n", "").replace("\r", "")
        for (flags in listOf(Base64.DEFAULT, Base64.URL_SAFE)) {
            try {
                return String(Base64.decode(clean, flags or Base64.NO_WRAP), Charsets.UTF_8)
            } catch (_: Exception) {
            }
        }
        throw IllegalArgumentException("not base64")
    }

    /** Формат sing-box (JSON): берём outbound'ы поддерживаемых типов как есть. */
    private fun parseSingBox(body: String): List<Node> {
        val arr = try { JSONObject(body).optJSONArray("outbounds") } catch (_: Exception) { null } ?: return emptyList()
        val out = ArrayList<Node>()
        val types = mapOf(
            "vless" to false, "trojan" to false, "vmess" to false,
            "shadowsocks" to true, "hysteria2" to true, "tuic" to true,
        )
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val type = o.optString("type")
            val udp = types[type] ?: continue
            val tag = "n${out.size}"
            val name = o.optString("tag").ifEmpty { tag }
            // Sing-box 1.11.4 принимает только семейные имена uTLS. В подписках от Xray
            // часто приходят точные ClientHello ID (hellofirefox_120 и т.п.).
            o.optJSONObject("tls")?.optJSONObject("utls")?.let { utls ->
                val fingerprint = utls.optString("fingerprint")
                if (fingerprint.isNotBlank()) utls.put("fingerprint", singBoxFingerprint(fingerprint))
            }
            o.remove("multiplex") // mux для игры вреден
            o.remove("detour")
            o.put("tag", tag)
            out.add(Node(tag, name, if (type == "shadowsocks") "ss" else type, o.optString("server"), o.optInt("server_port"), udp, o))
        }
        return out
    }

    /** JSON-массив полных конфигов Xray (v2rayNG/Happ): из каждого берём рабочий outbound → ссылку → узел */
    private fun parseXrayArray(body: String): List<Node> {
        val arr = try { JSONArray(body) } catch (_: Exception) { return emptyList() }
        val out = ArrayList<Node>()
        for (i in 0 until arr.length()) {
            val el = arr.optJSONObject(i) ?: continue
            // Элемент — либо полный конфиг Xray (с outbounds), либо один outbound
            val ob = el.optJSONArray("outbounds")?.let { obs ->
                (0 until obs.length()).mapNotNull { obs.optJSONObject(it) }
                    .firstOrNull { it.optString("protocol") in setOf("vless", "trojan", "vmess", "shadowsocks") }
            } ?: el.takeIf { it.has("protocol") }
            if (ob == null) continue
            val name = el.optString("remarks").ifEmpty { ob.optString("tag").ifEmpty { "сервер ${out.size + 1}" } }
            val link = try { xrayOutboundToLink(ob, name) } catch (_: Exception) { null } ?: continue
            try { parse(link, "n${out.size}")?.let { out.add(it.copy(raw = link)) } } catch (_: Exception) {}
        }
        return out
    }

    /** Outbound Xray (JSON) → ссылка vless://… для общего парсера [parse] */
    private fun xrayOutboundToLink(o: JSONObject, name: String): String? {
        val proto = o.optString("protocol")
        val ss = o.optJSONObject("streamSettings") ?: JSONObject()
        val net = ss.optString("network", "tcp").ifEmpty { "tcp" }
        val sec = ss.optString("security", "none").ifEmpty { "none" }
        val frag = "#" + java.net.URLEncoder.encode(name, "UTF-8")
        fun q(): String {
            val p = linkedMapOf<String, String>()
            p["type"] = net
            if (sec != "none") p["security"] = sec
            when (net) {
                "ws", "httpupgrade" -> ss.optJSONObject("wsSettings")?.let { w ->
                    w.optString("path").takeIf { it.isNotEmpty() }?.let { p["path"] = it }
                    w.optJSONObject("headers")?.optString("Host")?.takeIf { it.isNotEmpty() }?.let { p["host"] = it }
                }
                "grpc" -> ss.optJSONObject("grpcSettings")?.optString("serviceName")?.takeIf { it.isNotEmpty() }?.let { p["serviceName"] = it }
                "xhttp", "splithttp" -> ss.optJSONObject("xhttpSettings")?.let { x ->
                    x.optString("path").takeIf { it.isNotEmpty() }?.let { p["path"] = it }
                    x.optString("host").takeIf { it.isNotEmpty() }?.let { p["host"] = it }
                    x.optString("mode").takeIf { it.isNotEmpty() }?.let { p["mode"] = it }
                }
            }
            val tls = ss.optJSONObject(if (sec == "reality") "realitySettings" else "tlsSettings")
            tls?.optString("serverName")?.takeIf { it.isNotEmpty() }?.let { p["sni"] = it }
            tls?.optString("fingerprint")?.takeIf { it.isNotEmpty() }?.let { p["fp"] = it }
            if (sec == "reality") {
                tls?.optString("publicKey")?.takeIf { it.isNotEmpty() }?.let { p["pbk"] = it }
                tls?.optString("shortId")?.let { p["sid"] = it }
            }
            return p.entries.joinToString("&") { "${it.key}=${java.net.URLEncoder.encode(it.value, "UTF-8")}" }
        }
        return when (proto) {
            "vless" -> {
                val v = o.optJSONObject("settings")?.optJSONArray("vnext")?.optJSONObject(0) ?: return null
                val u = v.optJSONArray("users")?.optJSONObject(0) ?: return null
                val flow = u.optString("flow").takeIf { it.isNotEmpty() }?.let { "&flow=$it" } ?: ""
                "vless://${u.optString("id")}@${v.optString("address")}:${v.optInt("port")}?${q()}$flow$frag"
            }
            "trojan" -> {
                val s = o.optJSONObject("settings")?.optJSONArray("servers")?.optJSONObject(0) ?: return null
                "trojan://${s.optString("password")}@${s.optString("address")}:${s.optInt("port")}?${q()}$frag"
            }
            "shadowsocks" -> {
                val s = o.optJSONObject("settings")?.optJSONArray("servers")?.optJSONObject(0) ?: return null
                val userinfo = android.util.Base64.encodeToString("${s.optString("method")}:${s.optString("password")}".toByteArray(),
                    android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE)
                "ss://$userinfo@${s.optString("address")}:${s.optInt("port")}$frag"
            }
            else -> null // vmess в этих списках редок — пропускаем
        }
    }

    fun parseAll(body: String): List<Node> {
        if (body.trimStart().startsWith("[")) return parseXrayArray(body)
        if (body.trimStart().startsWith("{")) return parseSingBox(body)
        val text = if (body.contains("://")) body else try {
            b64(body)
        } catch (_: Exception) {
            body
        }
        val out = ArrayList<Node>()
        for (line in text.lines()) {
            val l = line.trim()
            if (l.isEmpty()) continue
            try {
                parse(l, "n${out.size}")?.let { out.add(it.copy(raw = l)) }
            } catch (_: Exception) {
                // кривые строки пропускаем, остальные серверы важнее
            }
        }
        return out
    }

    private fun dec(s: String?): String = if (s == null) "" else URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")

    /**
     * Приводит имена uTLS из Xray/v2rayNG к набору, который понимает sing-box 1.11.4.
     * Для XHTTP-серверов исходная ссылка уходит напрямую в Xray и здесь не меняется.
     */
    private fun singBoxFingerprint(value: String): String {
        val fp = value.trim().lowercase()
        return when {
            fp in setOf(
                "chrome", "chrome_psk", "chrome_psk_shuffle", "chrome_padding_psk_shuffle",
                "chrome_pq", "firefox", "edge", "safari", "360", "qq", "ios", "android",
                "random", "randomized",
            ) -> fp
            fp.startsWith("hellofirefox_") -> "firefox"
            fp.startsWith("hellochrome_") -> when {
                fp.contains("padding_psk") -> "chrome_padding_psk_shuffle"
                fp.contains("psk") -> "chrome_psk_shuffle"
                fp.endsWith("_pq") || fp.endsWith("_pq_psk") -> "chrome_pq"
                else -> "chrome"
            }
            fp.startsWith("helloios_") -> "ios"
            fp.startsWith("helloedge_") -> "edge"
            fp.startsWith("hellosafari_") -> "safari"
            fp.startsWith("hello360_") -> "360"
            fp.startsWith("helloqq_") -> "qq"
            fp.startsWith("helloandroid_") -> "android"
            fp.startsWith("hellorandomized") -> "randomized"
            // У sing-box нет отдельного профиля Go TLS и неизвестных ClientHello ID.
            // Лучше использовать стандартный Chrome, чем валить запуск всего VPN.
            else -> "chrome"
        }
    }

    private fun tls(q: (String) -> String?, server: String, defaultOn: Boolean): JSONObject? {
        val security = q("security") ?: if (defaultOn) "tls" else "none"
        if (security == "none" || security.isEmpty()) return null
        val t = JSONObject().put("enabled", true)
        t.put("server_name", q("sni")?.takeIf { it.isNotEmpty() } ?: q("peer") ?: server)
        if (q("allowInsecure") == "1" || q("insecure") == "1") t.put("insecure", true)
        q("alpn")?.takeIf { it.isNotEmpty() }?.let { t.put("alpn", JSONArray(it.split(','))) }
        val fp = q("fp")?.takeIf { it.isNotEmpty() }
        if (security == "reality") {
            t.put("reality", JSONObject().put("enabled", true)
                .put("public_key", q("pbk") ?: "")
                .put("short_id", q("sid") ?: ""))
            t.put("utls", JSONObject().put("enabled", true).put("fingerprint", singBoxFingerprint(fp ?: "chrome")))
        } else if (fp != null) {
            t.put("utls", JSONObject().put("enabled", true).put("fingerprint", singBoxFingerprint(fp)))
        }
        return t
    }

    private fun transport(type: String?, q: (String) -> String?): JSONObject? = when (type) {
        "grpc" -> JSONObject().put("type", "grpc").put("service_name", q("serviceName") ?: "")
        "ws" -> JSONObject().put("type", "ws").put("path", q("path") ?: "/").apply {
            q("host")?.takeIf { it.isNotEmpty() }?.let { put("headers", JSONObject().put("Host", it)) }
        }
        "http", "h2" -> JSONObject().put("type", "http").put("path", q("path") ?: "/").apply {
            q("host")?.takeIf { it.isNotEmpty() }?.let { put("host", JSONArray(it.split(','))) }
        }
        "httpupgrade" -> JSONObject().put("type", "httpupgrade").put("path", q("path") ?: "/").apply {
            q("host")?.takeIf { it.isNotEmpty() }?.let { put("host", it) }
        }
        else -> null // tcp
    }

    private fun parse(link: String, tag: String): Node? {
        val scheme = link.substringBefore("://").lowercase()
        if (scheme == "vmess") return parseVmess(link, tag)
        if (scheme == "ss") return parseSs(link, tag)

        val uri = Uri.parse(link)
        // Транспорты только из xray (xhttp, kcp и т.п.) ядро sing-box не умеет — такие серверы
        // подключались бы как обычный TCP и не работали; пропускаем их
        val transportType = uri.getQueryParameter("type")?.lowercase()
        val name = dec(uri.fragment ?: uri.encodedFragment).ifEmpty { uri.host ?: tag }
        val server = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else 443
        // XHTTP — через второе ядро Xray; outbound sing-box для него подставится при запуске (SOCKS к Xray)
        if (transportType in XrayCore.TRANSPORTS && (scheme == "vless" || scheme == "trojan")) {
            val placeholder = JSONObject().put("tag", tag).put("type", "socks")
                .put("server", "127.0.0.1").put("server_port", 1).put("version", "5")
            return Node(tag, name, "xhttp", server, port, false, placeholder, xrayLink = link)
        }
        // Прочие транспорты только из xray (kcp и т.п.) не поддерживаем
        if (transportType != null && transportType !in setOf("tcp", "grpc", "ws", "http", "h2", "httpupgrade", "")) return null
        val user = dec(uri.encodedUserInfo)
        val q: (String) -> String? = { uri.getQueryParameter(it) }
        val o = JSONObject().put("tag", tag).put("server", server).put("server_port", port)

        return when (scheme) {
            "vless" -> {
                o.put("type", "vless").put("uuid", user)
                q("flow")?.takeIf { it.isNotEmpty() }?.let { o.put("flow", it) }
                tls(q, server, false)?.let { o.put("tls", it) }
                transport(q("type"), q)?.let { o.put("transport", it) }
                o.put("packet_encoding", "xudp")
                Node(tag, name, "vless", server, port, false, o)
            }
            "trojan" -> {
                o.put("type", "trojan").put("password", user)
                tls(q, server, true)?.let { o.put("tls", it) }
                transport(q("type"), q)?.let { o.put("transport", it) }
                Node(tag, name, "trojan", server, port, false, o)
            }
            "hysteria2", "hy2" -> {
                o.put("type", "hysteria2").put("password", user)
                val t = JSONObject().put("enabled", true).put("server_name", q("sni") ?: server)
                if (q("insecure") == "1") t.put("insecure", true)
                o.put("tls", t)
                q("obfs")?.takeIf { it.isNotEmpty() }?.let {
                    o.put("obfs", JSONObject().put("type", it).put("password", q("obfs-password") ?: ""))
                }
                Node(tag, name, "hysteria2", server, port, true, o)
            }
            "tuic" -> {
                o.put("type", "tuic").put("uuid", user.substringBefore(':')).put("password", user.substringAfter(':', ""))
                q("congestion_control")?.let { o.put("congestion_control", it) }
                val t = JSONObject().put("enabled", true).put("server_name", q("sni") ?: server)
                q("alpn")?.let { t.put("alpn", JSONArray(it.split(','))) }
                if (q("allow_insecure") == "1" || q("insecure") == "1") t.put("insecure", true)
                o.put("tls", t)
                Node(tag, name, "tuic", server, port, true, o)
            }
            else -> null
        }
    }

    private fun parseVmess(link: String, tag: String): Node? {
        val j = JSONObject(b64(link.substringAfter("://")))
        val server = j.optString("add").ifEmpty { return null }
        val port = j.optString("port").toIntOrNull() ?: 443
        val params = mapOf(
            "security" to (if (j.optString("tls") == "tls") "tls" else "none"),
            "sni" to j.optString("sni"), "fp" to j.optString("fp"), "alpn" to j.optString("alpn"),
            "serviceName" to j.optString("path"), "path" to j.optString("path"), "host" to j.optString("host"),
        )
        val q: (String) -> String? = { params[it]?.takeIf { v -> v.isNotEmpty() } }
        val o = JSONObject().put("tag", tag).put("type", "vmess").put("server", server).put("server_port", port)
            .put("uuid", j.optString("id")).put("alter_id", j.optString("aid").toIntOrNull() ?: 0)
            .put("security", j.optString("scy").ifEmpty { "auto" })
        tls(q, server, false)?.let { o.put("tls", it) }
        transport(j.optString("net"), q)?.let { o.put("transport", it) }
        o.put("packet_encoding", "xudp")
        return Node(tag, j.optString("ps").ifEmpty { server }, "vmess", server, port, false, o)
    }

    private fun parseSs(link: String, tag: String): Node? {
        val body = link.substringAfter("://")
        val name = dec(body.substringAfter('#', "")).ifEmpty { tag }
        val main = body.substringBefore('#').substringBefore('?')
        val userInfo: String
        val hostPort: String
        if (main.contains('@')) {
            val raw = main.substringBeforeLast('@')
            userInfo = try { b64(raw) } catch (_: Exception) { dec(raw) }
            hostPort = main.substringAfterLast('@')
        } else {
            val full = b64(main)
            userInfo = full.substringBeforeLast('@')
            hostPort = full.substringAfterLast('@')
        }
        val server = hostPort.substringBeforeLast(':').trim('[', ']')
        val port = hostPort.substringAfterLast(':').toIntOrNull() ?: return null
        val o = JSONObject().put("tag", tag).put("type", "shadowsocks").put("server", server).put("server_port", port)
            .put("method", userInfo.substringBefore(':')).put("password", userInfo.substringAfter(':'))
        return Node(tag, name, "ss", server, port, true, o)
    }
}
