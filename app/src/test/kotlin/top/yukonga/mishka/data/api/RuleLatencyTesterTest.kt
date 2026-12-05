package top.yukonga.mishka.data.api

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RuleLatencyTesterTest {
    @Test
    fun measuresHeadersWithoutWaitingForBody() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 3_000
            val release = CompletableDeferred<Unit>()
            val request = async(Dispatchers.IO) {
                listener.accept().use { socket ->
                    socket.soTimeout = 3_000
                    val input = socket.getInputStream().bufferedReader()
                    val requestLine = input.readLine()
                    while (!input.readLine().isNullOrEmpty()) continue
                    val output = socket.getOutputStream()
                    output.write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\n".toByteArray())
                    output.flush()
                    release.await()
                    requestLine
                }
            }
            try {
                val delay = RuleLatencyTester().measure(listener.localPort, "http://probe.invalid/", 1_500)
                assertTrue(delay > 0, "expected a measured delay while the body was still pending, got $delay")
            } finally {
                release.complete(Unit)
            }
            assertEquals("GET http://probe.invalid/ HTTP/1.1", request.await())
        }
    }
}
