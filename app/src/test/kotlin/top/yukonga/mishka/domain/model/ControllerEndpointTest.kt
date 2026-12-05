package top.yukonga.mishka.domain.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ControllerEndpointTest {
    @Test
    fun acceptsNumericLoopbackAndLocalhost() {
        val cases = mapOf(
            "127.23.45.67:1" to "127.23.45.67:1",
            " localhost:65535 " to "127.0.0.1:65535",
            "LOCALHOST:9090" to "127.0.0.1:9090",
            "[::1]:9999" to "[::1]:9999",
            "[0:0:0:0:0:0:0:1]:9999" to "[::1]:9999",
        )
        for ((input, expected) in cases) {
            assertEquals(expected, parseLoopbackController(input), input)
            assertEquals(expected, ConfigurationOverride(externalController = input).resolveExternalController(), input)
        }
    }

    @Test
    fun rejectsMalformedOrNonLoopbackEndpoints() {
        for (input in listOf(
            "", "localhost", "localhost:", "localhost:0", "localhost:65536", "localhost:+80", "localhost:-1",
            "localhost:８０", "127.1:80", "127.0.0.256:80", "127.000.0.1:80", "2130706433:80",
            "192.168.1.1:80", "0.0.0.0:80", "[::]:80", "[::2]:80", "::1:80", "[::1%25lo]:80",
            "127.evil.test:80", "example.org:80", "http://localhost:80", "user@localhost:80",
            "localhost:80/", "localhost:80?query", "localhost:80#fragment",
        )) {
            assertNull(parseLoopbackController(input), input)
        }
    }

    @Test
    fun unsupportedStoredEndpointsUseTheEffectiveDefault() {
        for (stored in listOf(null, "", "0.0.0.0:8123", "example.org:8123")) {
            assertEquals("127.0.0.1:9090", ConfigurationOverride(externalController = stored).resolveExternalController())
        }
    }
}
