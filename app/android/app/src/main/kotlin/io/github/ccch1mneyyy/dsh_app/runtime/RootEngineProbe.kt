package io.github.ccch1mneyyy.dsh_app.runtime

import java.net.InetSocketAddress
import java.net.Socket

/**
 * Loopback probes against a running root engine, kept as a standalone object (no Android / no other
 * app dependency) so it can be exercised on a plain JVM.
 *
 * [tokenAccepted] is the fix for the "can't connect to the engine" bug: after an engine restart a
 * stale `root-engine.token` file no longer authenticates (the fresh engine minted a new token and
 * printed it into its log), so `GET /?token=<stale>` 401s and the WebView refuses to enter the
 * session. Probing the live engine lets the attach path pick the token it actually honors instead of
 * trusting a possibly-stale file.
 */
object RootEngineProbe {

    /** True when something accepts a TCP connection on 127.0.0.1:[port]. */
    fun canConnect(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500); true }
    } catch (_: Exception) {
        false
    }

    /**
     * Whether the running engine accepts [token] — a `GET /?token=<token>` answers 200/303 rather
     * than 401. On success the engine replies 303 with a `Set-Cookie`; 200 is an already-authenticated
     * pass-through. Any I/O failure (refused, timeout, malformed reply) returns false.
     *
     * Raw HTTP over a socket: avoids URL-encoding pitfalls in the token and needs no HTTP client.
     */
    fun tokenAccepted(port: Int, token: String): Boolean {
        if (token.isEmpty()) return false
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), 800)
                s.soTimeout = 1500
                val req = "GET /?token=$token HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                    "Connection: close\r\n\r\n"
                s.getOutputStream().apply { write(req.toByteArray(Charsets.US_ASCII)); flush() }
                val buf = ByteArray(64)
                val n = s.getInputStream().read(buf)
                if (n <= 0) return false
                val statusLine = String(buf, 0, n, Charsets.US_ASCII)
                statusLine.contains(" 200 ") || statusLine.contains(" 303 ")
            }
        } catch (_: Exception) {
            false
        }
    }
}
