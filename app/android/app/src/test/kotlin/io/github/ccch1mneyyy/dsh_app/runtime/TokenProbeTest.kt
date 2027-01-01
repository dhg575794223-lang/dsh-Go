package io.github.ccch1mneyyy.dsh_app.runtime

import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The re-attach token picker hinges on [RootEngineProbe.tokenAccepted]: a stale on-disk token 401s and
 * makes the WebView show "can't connect to the engine", so we must probe the *live* engine and use
 * whichever token it actually accepts. These tests pin that probe against a real loopback server
 * that answers like the dsh web auth endpoint: 303 (with Set-Cookie) on a good token, 401 otherwise.
 */
class TokenProbeTest {

    /** Start a fake engine that accepts [good] and 303s, refusing everything else with 401. */
    private fun fakeEngine(good: String): Pair<ServerSocket, Thread> {
        val server = ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        val seen = AtomicReference<String>()
        val t = thread(isDaemon = true) {
            try {
                while (!server.isClosed) {
                    val s = server.accept()
                    s.use {
                        val reader = it.getInputStream().bufferedReader()
                        val requestLine = reader.readLine() ?: continue
                        // Drain headers.
                        while (true) { val l = reader.readLine() ?: break; if (l.isEmpty()) break }
                        seen.set(requestLine)
                        val ok = requestLine.contains("token=$good")
                        val resp = if (ok) {
                            "HTTP/1.1 303 See Other\r\nLocation: ./\r\nSet-Cookie: dsh-auth=x; Path=/\r\nContent-Length: 0\r\n\r\n"
                        } else {
                            "HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n"
                        }
                        it.getOutputStream().apply { write(resp.toByteArray()); flush() }
                    }
                }
            } catch (_: Exception) {}
        }
        return server to t
    }

    @Test fun acceptsTheLiveEngineToken() {
        val (server, _) = fakeEngine("GOODTOKEN123")
        try {
            assertTrue(RootEngineProbe.tokenAccepted(server.localPort, "GOODTOKEN123"))
        } finally { server.close() }
    }

    @Test fun rejectsAStaleToken() {
        val (server, _) = fakeEngine("GOODTOKEN123")
        try {
            // This is the exact bug: a stale on-disk token that the fresh engine no longer honors.
            assertFalse(RootEngineProbe.tokenAccepted(server.localPort, "STALETOKEN999"))
        } finally { server.close() }
    }

    @Test fun rejectsWhenNothingListens() {
        // Grab then release a port so we know it is closed.
        val free = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).let {
            val p = it.localPort; it.close(); p
        }
        assertFalse(RootEngineProbe.tokenAccepted(free, "anything"))
    }

    @Test fun emptyTokenIsNeverAccepted() {
        val (server, _) = fakeEngine("GOOD")
        try {
            assertFalse(RootEngineProbe.tokenAccepted(server.localPort, ""))
        } finally { server.close() }
    }
}
