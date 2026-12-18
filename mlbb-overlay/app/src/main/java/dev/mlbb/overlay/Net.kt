package dev.mlbb.overlay

import android.content.Context
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLConnection

/**
 * HTTP для самого приложения (база DB-IP, обновления). Наше приложение в VPN
 * не входит, поэтому в режиме цепочки ходим через SOCKS5 клиента явно —
 * иначе на мобильном интернете с блокировками запрос не пройдёт.
 */
object Net {
    fun open(url: String): HttpURLConnection {
        val u = URL(url)
        val boxSocks = BoxVpnService.ports?.mixed
        val conn = if (boxSocks != null) {
            // Встроенный VPN: приложение вне туннеля, поэтому свои запросы шлём через него явно
            u.openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", boxSocks)))
        } else if (AppSettings.chainEnabled && CaptureVpnService.isRunning) {
            u.openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress(AppSettings.socksHost, AppSettings.socksPort)))
        } else {
            u.openConnection()
        }
        return configure(conn)
    }

    /**
     * Открыть соединение через физическую сеть Android, минуя локальный SOCKS-вход VPN.
     * Нужен как запасной маршрут, когда TLS-соединение через выбранный VPN-сервер
     * закрывается ещё до ответа. Проверка TLS остаётся штатной.
     */
    fun openUnderlying(ctx: Context, url: String): HttpURLConnection {
        val u = URL(url)
        val network = ServerTester.underlying(ctx)
        val conn = network?.openConnection(u) ?: u.openConnection()
        return configure(conn)
    }

    private fun configure(conn: URLConnection): HttpURLConnection =
        (conn as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
        }
}
