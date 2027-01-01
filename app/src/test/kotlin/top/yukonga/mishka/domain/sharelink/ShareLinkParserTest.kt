package top.yukonga.mishka.domain.sharelink

import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ShareLinkParserTest {
    @Test
    fun parsesVlessRealityVisionAndGeneratesMihomoFields() {
        val result = ShareLinkParser.parse(
            "vless://11111111-1111-1111-1111-111111111111@edge.invalid:443?security=reality&sni=www.example.invalid&fp=chrome&pbk=fake-public-key&sid=abcd&type=tcp&flow=xtls-rprx-vision#Reality",
        )
        assertEquals(1, result.succeeded)
        val yaml = result.yaml()
        assertContains(yaml, "type: \"vless\"")
        assertContains(yaml, "flow: \"xtls-rprx-vision\"")
        assertContains(yaml, "reality-opts:")
        assertContains(yaml, "public-key: \"fake-public-key\"")
        assertContains(yaml, "MATCH,Share links")
    }

    @Test
    fun parsesVmessWebSocketTls() {
        val payload = """{"v":"2","ps":"Vmess WS","add":"vmess.invalid","port":"443","id":"22222222-2222-2222-2222-222222222222","aid":"0","scy":"auto","net":"ws","type":"none","host":"cdn.invalid","path":"/ws","tls":"tls","sni":"cdn.invalid"}"""
        val link = "vmess://${base64(payload)}"
        val yaml = ShareLinkParser.parse(link).yaml()
        assertContains(yaml, "type: \"vmess\"")
        assertContains(yaml, "network: \"ws\"")
        assertContains(yaml, "ws-opts:")
        assertContains(yaml, "path: \"/ws\"")
        assertContains(yaml, "tls: true")
    }

    @Test
    fun parsesSip002WithPlugin() {
        val userInfo = base64("aes-256-gcm:fake-password")
        val yaml = ShareLinkParser.parse("ss://$userInfo@ss.invalid:8388/?plugin=v2ray-plugin%3Bmode%3Dwebsocket%3Bhost%3Dcdn.invalid#SS").yaml()
        assertContains(yaml, "cipher: \"aes-256-gcm\"")
        assertContains(yaml, "plugin: \"v2ray-plugin\"")
        assertContains(yaml, "mode: \"websocket\"")
    }

    @Test
    fun parsesHysteria2Obfs() {
        val yaml = ShareLinkParser.parse("hy2://fake-password@hy2.invalid:443?sni=cdn.invalid&obfs=salamander&obfs-password=fake-obfs&upmbps=20&downmbps=100#HY2").yaml()
        assertContains(yaml, "type: \"hysteria2\"")
        assertContains(yaml, "obfs: \"salamander\"")
        assertContains(yaml, "obfs-password: \"fake-obfs\"")
        assertContains(yaml, "up: 20")
    }

    @Test
    fun parsesTuicAndOtherSupportedSchemes() {
        val tuic = ShareLinkParser.parse("tuic://33333333-3333-3333-3333-333333333333:fake-password@tuic.invalid:443?congestion_control=bbr&udp_relay_mode=native&alpn=h3&sni=tuic.invalid&insecure=1#TUIC")
        val anyTls = ShareLinkParser.parse("anytls://fake-password@anytls.invalid:443?sni=anytls.invalid&insecure=1&alpn=h2#AnyTLS")
        val socks = ShareLinkParser.parse("socks5://fake-user:fake-password@socks.invalid:1080#SOCKS")
        assertEquals(1, tuic.succeeded)
        assertContains(tuic.yaml(), "congestion_control: \"bbr\"")
        assertContains(anyTls.yaml(), "type: \"anytls\"")
        assertContains(socks.yaml(), "type: \"socks5\"")
    }

    @Test
    fun parsesMultilineAndWholeBase64BlobSkipsInvalidLinesAndDeduplicatesNames() {
        val first = "socks5://socks.invalid:1080#Same"
        val second = "http://http.invalid:8080#Same"
        val input = "$first\nnot-a-link\n$second"
        val result = ShareLinkParser.parse(input)
        assertEquals(2, result.succeeded)
        assertEquals(1, result.failed)
        assertEquals(listOf("Same", "Same-2"), result.nodes.map { it.name })

        val encoded = base64("$first\n$second")
        val decodedResult = ShareLinkParser.parse(encoded)
        assertEquals(2, decodedResult.succeeded)
        assertTrue(decodedResult.yaml().contains("proxy-groups:"))
        assertTrue(decodedResult.yaml().contains("type: url-test"))
    }

    @Test
    fun parsesPlainShadowsocksAndVlessWebSocket() {
        val ss = ShareLinkParser.parse("ss://aes-128-gcm:fake-password@ss.invalid:8388#PlainSS")
        val vless = ShareLinkParser.parse("vless://44444444-4444-4444-4444-444444444444@vless.invalid:443?security=tls&type=ws&host=cdn.invalid&path=%2Fvless&sni=cdn.invalid#VLESS")
        assertEquals(1, ss.succeeded)
        assertContains(ss.yaml(), "cipher: \"aes-128-gcm\"")
        assertContains(vless.yaml(), "ws-opts:")
    }

    @Test
    fun parsesTrojanHttpHttpsAndSsrLinks() {
        val trojan = ShareLinkParser.parse("trojan://fake-password@trojan.invalid:443?security=tls&sni=cdn.invalid&type=grpc&serviceName=grpc-service#Trojan")
        val http = ShareLinkParser.parse("http://fake-user:fake-password@http.invalid:8080#HTTP")
        val https = ShareLinkParser.parse("https://fake-user:fake-password@https.invalid:443?insecure=1#HTTPS")
        val ssrPayload = "ssr.invalid:443:origin:aes-256-gcm:plain:${base64("fake-password")}/?remarks=SSR"
        val ssr = ShareLinkParser.parse("ssr://${base64(ssrPayload)}")
        assertEquals(1, trojan.succeeded)
        assertContains(trojan.yaml(), "grpc-opts:")
        assertContains(http.yaml(), "type: \"http\"")
        assertContains(https.yaml(), "skip-cert-verify: true")
        assertContains(ssr.yaml(), "type: \"ssr\"")
    }

    private fun base64(value: String): String = Base64.getEncoder().encodeToString(value.toByteArray(StandardCharsets.UTF_8))
}
