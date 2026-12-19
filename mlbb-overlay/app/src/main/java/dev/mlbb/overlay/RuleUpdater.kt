package dev.mlbb.overlay

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.InflaterInputStream

/**
 * Downloads rule sets outside sing-box startup. sing-box 1.11.x cannot use initial_path,
 * so a cold remote rule-set fetch can prevent the whole core from starting. Keep local
 * files in the config and replace them atomically after validating the SRS container.
 */
object RuleUpdater {
    private data class Source(val file: String, val url: String)

    private val sources = listOf(
        Source("geosite-category-ru.srs", "https://raw.githubusercontent.com/yularzhi/geosite_russia/release/sing-box/category-ru.srs"),
        Source("geosite-category-ads-all.srs", "https://raw.githubusercontent.com/yularzhi/geosite_russia/release/sing-box/category-ads-all.srs"),
        Source("telegram.srs", "https://raw.githubusercontent.com/yularzhi/geosite_russia/release/sing-box/telegram.srs"),
        Source("ru-blocked.srs", "https://raw.githubusercontent.com/yularzhi/geosite_russia/release/sing-box/ru-blocked.srs"),
        Source("geoip_proxy.srs", "https://github.com/Aligotr/rule-set-ru/releases/latest/download/geoip_proxy.srs"),
    )
    private const val UPDATE_INTERVAL = 24L * 60L * 60L * 1000L
    private const val RETRY_INTERVAL = 6L * 60L * 60L * 1000L
    private const val MAX_COMPRESSED = 40 * 1024 * 1024
    private const val MAX_EXPANDED = 160L * 1024L * 1024L
    private val running = AtomicBoolean(false)
    private val fileLock = Any()
    private val updateLock = Any()

    /** Active path: bundled files are copied once, then remote updates replace these local files. */
    fun prepare(ctx: Context): String {
        val bundled = File(BoxConfig.rulesDir(ctx))
        val active = File(ctx.filesDir, "rules-active").apply { mkdirs() }
        synchronized(fileLock) {
            bundled.listFiles()?.filter { it.isFile && it.extension == "srs" }?.forEach { source ->
                val target = File(active, source.name)
                if (!target.exists()) {
                    try { source.copyTo(target, overwrite = false) }
                    catch (e: Exception) { AppLog.add("RULE", "не удалось подготовить локальный набор ${source.name}: ${e.message}") }
                }
            }
            // Пустые локальные SRS v3 гарантируют, что опциональные rule-set уже есть в конфиге.
            // Когда загрузка завершится, атомарная замена файла автоматически активирует watcher sing-box.
            val emptySrsV3 = byteArrayOf(0x53, 0x52, 0x53, 0x03, 0x78, 0x9c.toByte(), 0x63, 0, 0, 0, 1, 0, 1)
            listOf("telegram.srs", "ru-blocked.srs", "geoip_proxy.srs").forEach { name ->
                val target = File(active, name)
                if (!target.exists()) target.writeBytes(emptySrsV3)
            }
        }
        return active.path
    }

    fun updateInBackground(ctx: Context, force: Boolean = false) {
        if (!running.compareAndSet(false, true)) return
        Thread({
            try { updateNow(ctx.applicationContext, force) }
            catch (e: Exception) { AppLog.err("обновление наборов правил завершилось ошибкой", e) }
            finally { running.set(false) }
        }, "FastVPN-RuleUpdater").apply { isDaemon = true; start() }
    }

    /** Синхронный вариант для JobService, чтобы система не завершила фоновую задачу раньше загрузки. */
    fun updateNow(ctx: Context, force: Boolean = false) {
        synchronized(updateLock) { update(ctx.applicationContext, force) }
    }

    private fun update(ctx: Context, force: Boolean) {
        val dir = File(prepare(ctx))
        val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        AppLog.add("RULE", "проверка обновлений правил · force=$force · наборов=${sources.size}")
        for (source in sources) {
            val target = File(dir, source.file)
            val now = System.currentTimeMillis()
            val last = prefs.getLong("ruleAt:${source.file}", 0L)
            val failedAt = prefs.getLong("ruleFailAt:${source.file}", 0L)
            if (!force && target.exists() &&
                (now - last < UPDATE_INTERVAL || now - failedAt < RETRY_INTERVAL)) continue
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(source.url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000
                    readTimeout = 12_000
                    instanceFollowRedirects = true
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "FastVPN/${BuildConfig.VERSION_NAME}")
                    // Пустая заглушка SRS (13 байт) ещё не является загруженной версией: для неё ETag не отправляем.
                    if (target.length() > 13L) prefs.getString("ruleEtag:${source.file}", null)?.let { setRequestProperty("If-None-Match", it) }
                }
                val status = connection.responseCode
                if (status == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    prefs.edit().putLong("ruleAt:${source.file}", System.currentTimeMillis())
                        .putLong("ruleFailAt:${source.file}", 0L).apply()
                    AppLog.add("RULE", "набор актуален · ${source.file} · HTTP 304")
                    continue
                }
                if (status != HttpURLConnection.HTTP_OK) throw IOException("HTTP $status")
                val bytes = connection.inputStream.use { readBounded(it, MAX_COMPRESSED) }
                val version = validateSrs(bytes)
                val temp = File(dir, "${source.file}.tmp")
                val backup = File(dir, "${source.file}.bak")
                temp.delete()
                temp.writeBytes(bytes)
                synchronized(fileLock) {
                    if (target.exists()) target.copyTo(backup, overwrite = true)
                    val pending = File(dir, "${source.file}.pending")
                    pending.writeText(System.currentTimeMillis().toString())
                    if (!temp.renameTo(target)) {
                        pending.delete()
                        throw IOException("не удалось атомарно заменить файл")
                    }
                }
                val edit = prefs.edit().putLong("ruleAt:${source.file}", System.currentTimeMillis())
                    .putLong("ruleFailAt:${source.file}", 0L)
                connection.getHeaderField("ETag")?.let { edit.putString("ruleEtag:${source.file}", it) }
                edit.apply()
                AppLog.add("RULE", "набор обновлён · ${source.file} · bytes=${bytes.size} · SRS v$version · backup=${backup.exists()}")
            } catch (e: Exception) {
                prefs.edit().putLong("ruleFailAt:${source.file}", System.currentTimeMillis()).apply()
                AppLog.add("RULE", "обновление не удалось · ${source.file} · fallback=${target.exists()} · ${e.javaClass.simpleName}: ${e.message?.take(180)}")
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IOException("rule-set слишком большой")
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    /** Проверяем magic SRS, версию, zlib-поток и его целостность до замены активного файла. */
    private fun validateSrs(bytes: ByteArray): Int {
        if (bytes.size < 8 || bytes[0] != 0x53.toByte() || bytes[1] != 0x52.toByte() || bytes[2] != 0x53.toByte()) {
            throw IOException("неверная сигнатура SRS")
        }
        val version = bytes[3].toInt() and 0xff
        // Встроенное ядро приложения — sing-box 1.11.x, который поддерживает rule-set версии 1–3.
        if (version !in 1..3) throw IOException("неподдерживаемая версия SRS: $version")
        var expanded = 0L
        var firstByte = false
        InflaterInputStream(ByteArrayInputStream(bytes, 4, bytes.size - 4)).use { input ->
            val buffer = ByteArray(8_192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) firstByte = true
                expanded += n
                if (expanded > MAX_EXPANDED) throw IOException("распакованный rule-set слишком большой")
            }
        }
        if (!firstByte) throw IOException("пустой или повреждённый SRS")
        return version
    }

    /** Краткий статус файлов для диагностического журнала; содержимое правил не экспортируется. */
    fun status(ctx: Context): String {
        val dir = File(prepare(ctx))
        val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        return sources.joinToString(" | ") { source ->
            val file = File(dir, source.file)
            val version = try {
                file.inputStream().use { input ->
                    val header = ByteArray(4)
                    if (input.read(header) == 4 && header[0] == 0x53.toByte() &&
                        header[1] == 0x52.toByte() && header[2] == 0x53.toByte()) header[3].toInt() and 0xff
                    else 0
                }
            } catch (_: Exception) { 0 }
            "${source.file}:exists=${file.exists()},bytes=${file.length()},srs=$version,updated=${prefs.getLong("ruleAt:${source.file}", 0L)},pending=${File(dir, source.file + ".pending").exists()},backup=${File(dir, source.file + ".bak").exists()}"
        }
    }

    /** Вызывается после успешного старта ядра: новые правила приняты, pending-маркеры больше не нужны. */
    fun markCoreStarted(ctx: Context) {
        synchronized(updateLock) {
            synchronized(fileLock) {
                File(prepare(ctx)).listFiles()?.filter { it.name.endsWith(".pending") }?.forEach { it.delete() }
            }
        }
    }

    /** Если ядро не стартовало после обновления, вернуть последнюю рабочую версию и повторить запуск. */
    fun rollbackPending(ctx: Context): Boolean = synchronized(updateLock) {
        var rolledBack = false
        synchronized(fileLock) {
            val dir = File(prepare(ctx))
            dir.listFiles()?.filter { it.name.endsWith(".pending") }?.forEach { marker ->
                val name = marker.name.removeSuffix(".pending")
                val target = File(dir, name)
                val backup = File(dir, "$name.bak")
                try {
                    if (backup.exists()) backup.copyTo(target, overwrite = true) else target.delete()
                    marker.delete()
                    rolledBack = true
                    AppLog.add("RULE", "откат набора после ошибки старта ядра · $name · backup=${backup.exists()}")
                } catch (e: Exception) {
                    AppLog.err("не удалось откатить набор правил $name", e)
                }
            }
        }
        rolledBack
    }
}
