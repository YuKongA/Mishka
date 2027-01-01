package top.yukonga.mishka.domain.sharelink

import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Pure Kotlin parser and mihomo profile generator for individual proxy share links. */
object ShareLinkParser {
    private val supportedSchemes = setOf(
        "ss", "ssr", "vmess", "vless", "trojan", "hysteria2", "hy2", "tuic", "anytls",
        "socks5", "socks", "http", "https",
    )
    private val json = Json { ignoreUnknownKeys = true }

    fun isShareLink(input: String): Boolean = input.trim().substringBefore("://", "").lowercase() in supportedSchemes - setOf("http", "https")

    fun parse(input: String): ShareLinkParseResult {
        val lines = input.trim().lines().map(String::trim).filter(String::isNotEmpty)
        val candidates = if (lines.size == 1 && !hasSupportedScheme(lines.first())) {
            decodeWholeBase64(lines.first()) ?: lines
        } else {
            lines
        }
        val nodes = mutableListOf<ShareNode>()
        var failed = 0
        candidates.forEach { candidate ->
            val node = runCatching { parseLine(candidate) }.getOrNull()
            if (node == null) failed++ else nodes += node
        }
        val usedNames = mutableListOf<String>()
        val named = nodes.mapIndexed { index, node ->
            val name = uniqueName(node.name.ifBlank { "Node ${index + 1}" }, usedNames)
            usedNames += name
            node.copy(name = name)
        }
        return ShareLinkParseResult(named, nodes.size, failed)
    }

    fun generateYaml(nodes: List<ShareNode>): String {
        require(nodes.isNotEmpty()) { "No share links were parsed" }
        val selectName = "Share links"
        val builder = StringBuilder()
        builder.append("mixed-port: 7890\n")
        builder.append("allow-lan: false\n")
        builder.append("mode: rule\n")
        builder.append("proxies:\n")
        nodes.forEach { node ->
            builder.append("  - name: ").append(yamlString(node.name)).append('\n')
            builder.append("    type: ").append(yamlString(node.type)).append('\n')
            node.fields.forEach { (key, value) -> appendYamlField(builder, key, value, 4) }
        }
        builder.append("proxy-groups:\n")
        builder.append("  - name: ").append(yamlString(selectName)).append('\n')
        builder.append("    type: select\n")
        builder.append("    proxies:\n")
        nodes.forEach { builder.append("      - ").append(yamlString(it.name)).append('\n') }
        builder.append("      - DIRECT\n")
        if (nodes.size > 1) {
            builder.append("  - name: ").append(yamlString("Share links auto")).append('\n')
            builder.append("    type: url-test\n")
            builder.append("    url: \"http://www.gstatic.com/generate_204\"\n")
            builder.append("    interval: 300\n")
            builder.append("    proxies:\n")
            nodes.forEach { builder.append("      - ").append(yamlString(it.name)).append('\n') }
        }
        builder.append("rules:\n")
        builder.append("  - ").append(yamlString("MATCH,$selectName")).append('\n')
        return builder.toString()
    }

    private fun parseLine(raw: String): ShareNode {
        val scheme = raw.substringBefore("://", "").lowercase()
        require(scheme in supportedSchemes) { "Unsupported share link" }
        return when (scheme) {
            "ss" -> parseShadowsocks(raw)
            "ssr" -> parseShadowsocksR(raw)
            "vmess" -> parseVmess(raw)
            "vless" -> parseVless(raw)
            "trojan" -> parseTrojan(raw)
            "hysteria2", "hy2" -> parseHysteria2(raw)
            "tuic" -> parseTuic(raw)
            "anytls" -> parseAnyTls(raw)
            "socks", "socks5" -> parseSocks(raw)
            "http", "https" -> parseHttp(raw)
            else -> error("Unsupported share link")
        }
    }

    private fun parseShadowsocks(raw: String): ShareNode {
        val (withoutFragment, name) = splitFragment(raw)
        val body = withoutFragment.substringAfter("://")
        val rawAuthority = body.substringBefore('?').trimEnd('/')
        val authority = if (!rawAuthority.contains('@')) {
            decodeBase64(rawAuthority)?.takeIf { it.contains('@') } ?: rawAuthority
        } else rawAuthority
        val query = body.substringAfter('?', "")
        val decodedUserInfo = decodeBase64(authority.substringBefore('@'))?.takeIf { ':' in it }
        if (!authority.contains('@') && decodedUserInfo != null) {
            val endpoint = endpointFromAuthority(decodedUserInfo.substringAfter(':'), name)
            return ShareNode(
                name = endpoint.name.ifBlank { endpoint.host },
                type = "ss",
                fields = linkedMapOf(
                    "server" to endpoint.host,
                    "port" to endpoint.port,
                    "cipher" to decodedUserInfo.substringBefore(':'),
                    "password" to decodedUserInfo.substringAfter(':'),
                    "udp" to true,
                ),
            )
        }
        val endpoint = if (decodedUserInfo != null) {
            endpointFromAuthority(authority.substringAfter('@'), name)
                .copy(user = decodedUserInfo.substringBefore(':'), password = decodedUserInfo.substringAfter(':'))
        } else {
            endpointFromAuthority(authority, name)
        }
        val cipher = endpoint.user.takeIf { it.isNotBlank() } ?: error("Missing cipher")
        val password = endpoint.password
        val fields = linkedMapOf<String, Any>("server" to endpoint.host, "port" to endpoint.port, "cipher" to cipher, "password" to password, "udp" to true)
        val plugin = parseSsPlugin(query)
        if (plugin != null) {
            fields["plugin"] = plugin.first
            if (plugin.second.isNotEmpty()) fields["plugin-opts"] = plugin.second
        }
        return ShareNode(name = endpoint.name.ifBlank { endpoint.host }, type = "ss", fields = fields)
    }

    private fun parseShadowsocksR(raw: String): ShareNode {
        val (withoutFragment, fragmentName) = splitFragment(raw)
        val payload = decodeBase64(withoutFragment.substringAfter("://")) ?: error("Invalid SSR payload")
        val main = payload.substringBefore('/').split(':')
        require(main.size >= 6) { "Invalid SSR payload" }
        val query = payload.substringAfter('/', "").removePrefix("?").split('&').mapNotNull {
            val pair = it.split('=', limit = 2)
            if (pair.size == 2) pair[0] to pair[1] else null
        }.toMap()
        val password = decodeBase64(main[5]) ?: urlDecode(main[5])
        val fields = linkedMapOf<String, Any>(
            "server" to main[0], "port" to main[1].toInt(), "protocol" to main[2],
            "cipher" to main[3], "obfs" to main[4], "password" to password, "udp" to true,
        )
        val remarks = query["remarks"]?.let { raw ->
            decodeBase64(raw)?.takeIf { decoded -> decoded.isNotBlank() && decoded.all { !it.isISOControl() } }
                ?: urlDecode(raw)
        }.orEmpty()
        return ShareNode(fragmentName.ifBlank { remarks.ifBlank { main[0] } }, "ssr", fields)
    }

    private fun parseVmess(raw: String): ShareNode {
        val (withoutFragment, fragmentName) = splitFragment(raw)
        val payload = decodeBase64(withoutFragment.substringAfter("://")) ?: error("Invalid vmess payload")
        val objectValue = json.parseToJsonElement(payload).jsonObject
        val host = string(objectValue, "add").ifBlank { error("Missing vmess server") }
        val port = number(objectValue, "port")
        require(port > 0) { "Missing vmess port" }
        val fields = linkedMapOf<String, Any>(
            "server" to host, "port" to port, "uuid" to string(objectValue, "id"),
            "alterId" to number(objectValue, "aid"), "cipher" to string(objectValue, "scy").ifBlank { "auto" },
            "udp" to true,
        )
        val network = string(objectValue, "net").ifBlank { "tcp" }
        fields["network"] = network
        if (string(objectValue, "tls").lowercase() !in setOf("", "none", "false")) fields["tls"] = true
        string(objectValue, "sni").ifBlank { string(objectValue, "host") }.takeIf(String::isNotBlank)?.let { fields["servername"] = it }
        string(objectValue, "fp").takeIf(String::isNotBlank)?.let { fields["client-fingerprint"] = it }
        val path = string(objectValue, "path")
        val hostHeader = string(objectValue, "host")
        if (network == "ws") fields["ws-opts"] = linkedMapOf<String, Any>().apply {
            if (path.isNotBlank()) put("path", path)
            if (hostHeader.isNotBlank()) put("headers", linkedMapOf("Host" to hostHeader))
        }
        if (network == "grpc") fields["grpc-opts"] = linkedMapOf("grpc-service-name" to path)
        return ShareNode(fragmentName.ifBlank { string(objectValue, "ps") }.ifBlank { host }, "vmess", fields)
    }

    private fun parseVless(raw: String): ShareNode {
        val parsed = parseUri(raw)
        val query = parsed.query
        val fields = linkedMapOf<String, Any>(
            "server" to parsed.host, "port" to parsed.port, "uuid" to parsed.user, "udp" to true,
            "network" to query["type"].orEmpty().ifBlank { "tcp" },
        )
        addTlsFields(fields, query, parsed.host, realityAllowed = true)
        addTransportFields(fields, query)
        query["flow"]?.takeIf(String::isNotBlank)?.let { fields["flow"] = it }
        query["encryption"]?.takeIf(String::isNotBlank)?.let { fields["encryption"] = it }
        return ShareNode(parsed.name.ifBlank { parsed.host }, "vless", fields)
    }

    private fun parseTrojan(raw: String): ShareNode {
        val parsed = parseUri(raw)
        val fields = linkedMapOf<String, Any>("server" to parsed.host, "port" to parsed.port, "password" to parsed.user, "udp" to true)
        parsed.query["type"]?.takeIf(String::isNotBlank)?.let { fields["network"] = it }
        addTlsFields(fields, parsed.query, parsed.host, realityAllowed = true)
        fields.remove("servername")?.let { fields["sni"] = it }
        addTransportFields(fields, parsed.query)
        return ShareNode(parsed.name.ifBlank { parsed.host }, "trojan", fields)
    }

    private fun parseHysteria2(raw: String): ShareNode {
        val parsed = parseUri(raw)
        val query = parsed.query
        val fields = linkedMapOf<String, Any>("server" to parsed.host, "port" to parsed.port, "password" to parsed.user, "udp" to true)
        query["sni"]?.takeIf(String::isNotBlank)?.let { fields["sni"] = it }
        query["insecure"]?.let { fields["skip-cert-verify"] = it.toBooleanFlag() }
        query["obfs"]?.takeIf(String::isNotBlank)?.let { fields["obfs"] = it }
        query["obfs-password"]?.takeIf(String::isNotBlank)?.let { fields["obfs-password"] = it }
        query["up"]?.let { fields["up"] = it.toIntOrNull() ?: it }
        query["upmbps"]?.let { fields["up"] = it.toIntOrNull() ?: it }
        query["down"]?.let { fields["down"] = it.toIntOrNull() ?: it }
        query["downmbps"]?.let { fields["down"] = it.toIntOrNull() ?: it }
        return ShareNode(parsed.name.ifBlank { parsed.host }, "hysteria2", fields)
    }

    private fun parseTuic(raw: String): ShareNode {
        val parsed = parseUri(raw)
        val query = parsed.query
        val fields = linkedMapOf<String, Any>("server" to parsed.host, "port" to parsed.port, "uuid" to parsed.user, "password" to parsed.password, "udp" to true)
        mapQuery(query, fields, "congestion_control", "udp_relay_mode")
        query["alpn"]?.takeIf(String::isNotBlank)?.let { fields["alpn"] = it.split(',') }
        query["sni"]?.takeIf(String::isNotBlank)?.let { fields["sni"] = it }
        query["insecure"]?.let { fields["skip-cert-verify"] = it.toBooleanFlag() }
        return ShareNode(parsed.name.ifBlank { parsed.host }, "tuic", fields)
    }

    private fun parseAnyTls(raw: String): ShareNode {
        val parsed = parseUri(raw)
        val fields = linkedMapOf<String, Any>("server" to parsed.host, "port" to parsed.port, "password" to parsed.user)
        parsed.query["sni"]?.takeIf(String::isNotBlank)?.let { fields["sni"] = it }
        parsed.query["insecure"]?.let { fields["skip-cert-verify"] = it.toBooleanFlag() }
        parsed.query["alpn"]?.takeIf(String::isNotBlank)?.let { fields["alpn"] = it.split(',') }
        return ShareNode(parsed.name.ifBlank { parsed.host }, "anytls", fields)
    }

    private fun parseSocks(raw: String): ShareNode {
        val parsed = parseUri(raw)
        val fields = linkedMapOf<String, Any>("server" to parsed.host, "port" to parsed.port, "udp" to true)
        parsed.user.takeIf(String::isNotBlank)?.let { fields["username"] = it }
        parsed.password.takeIf(String::isNotBlank)?.let { fields["password"] = it }
        return ShareNode(parsed.name.ifBlank { parsed.host }, "socks5", fields)
    }

    private fun parseHttp(raw: String): ShareNode {
        val parsed = parseUri(raw)
        val fields = linkedMapOf<String, Any>("server" to parsed.host, "port" to parsed.port)
        parsed.user.takeIf(String::isNotBlank)?.let { fields["username"] = it }
        parsed.password.takeIf(String::isNotBlank)?.let { fields["password"] = it }
        if (parsed.scheme == "https") fields["tls"] = true
        parsed.query["insecure"]?.let { fields["skip-cert-verify"] = it.toBooleanFlag() }
        return ShareNode(parsed.name.ifBlank { parsed.host }, "http", fields)
    }

    private fun addTlsFields(fields: MutableMap<String, Any>, query: Map<String, String>, host: String, realityAllowed: Boolean) {
        val security = query["security"].orEmpty()
        if (security == "tls" || security == "reality" || query.containsKey("sni") || query.containsKey("serverName")) {
            fields["tls"] = true
            query["sni"].orEmpty().ifBlank { query["serverName"].orEmpty() }.ifBlank { host }.let { fields["servername"] = it }
        }
        query["fp"]?.takeIf(String::isNotBlank)?.let { fields["client-fingerprint"] = it }
        query["alpn"]?.takeIf(String::isNotBlank)?.let { fields["alpn"] = it.split(',') }
        query["allowInsecure"]?.let { fields["skip-cert-verify"] = it.toBooleanFlag() }
        query["insecure"]?.let { fields["skip-cert-verify"] = it.toBooleanFlag() }
        if (realityAllowed && security == "reality") {
            val opts = linkedMapOf<String, Any>()
            query["pbk"]?.takeIf(String::isNotBlank)?.let { opts["public-key"] = it }
            query["sid"]?.takeIf(String::isNotBlank)?.let { opts["short-id"] = it }
            fields["reality-opts"] = opts
        }
    }

    private fun addTransportFields(fields: MutableMap<String, Any>, query: Map<String, String>) {
        when (query["type"].orEmpty()) {
            "ws" -> fields["ws-opts"] = linkedMapOf<String, Any>().apply {
                query["path"]?.let { put("path", it) }
                query["host"]?.takeIf(String::isNotBlank)?.let { put("headers", linkedMapOf("Host" to it)) }
            }
            "grpc" -> fields["grpc-opts"] = linkedMapOf("grpc-service-name" to query["serviceName"].orEmpty().ifBlank { query["path"].orEmpty() })
            "xhttp" -> fields["xhttp-opts"] = linkedMapOf<String, Any>().apply {
                query["path"]?.let { put("path", it) }
                query["host"]?.takeIf(String::isNotBlank)?.let { put("headers", linkedMapOf("Host" to it)) }
                query["mode"]?.let { put("mode", it) }
            }
            "httpupgrade" -> fields["http-upgrade-opts"] = linkedMapOf<String, Any>().apply {
                query["path"]?.let { put("path", it) }
                query["host"]?.takeIf(String::isNotBlank)?.let { put("headers", linkedMapOf("Host" to it)) }
            }
        }
    }

    private fun parseSsPlugin(query: String): Pair<String, Map<String, Any>>? {
        val value = query.split('&').firstOrNull { it.substringBefore('=') == "plugin" }?.substringAfter('=') ?: return null
        val decoded = urlDecode(value)
        val parts = decoded.split(';')
        val pluginName = when (parts.firstOrNull().orEmpty()) {
            "obfs-local", "simple-obfs" -> "obfs"
            "v2ray-plugin" -> "v2ray-plugin"
            else -> parts.firstOrNull().orEmpty()
        }
        val opts = linkedMapOf<String, Any>()
        parts.drop(1).forEach { part ->
            val key = part.substringBefore('=')
            val valuePart = part.substringAfter('=', "true")
            if (key.isNotBlank()) opts[key] = valuePart.toBooleanStrictOrNull() ?: valuePart
        }
        return pluginName to opts
    }

    private fun parseUri(raw: String): ParsedUri {
        val (withoutFragment, fragmentName) = splitFragment(raw)
        val uri = URI(withoutFragment)
        val scheme = uri.scheme.lowercase()
        val host = uri.host ?: uri.rawAuthority.orEmpty().substringAfterLast('@').substringBeforeLast(':').removePrefix("[").removeSuffix("]")
        require(host.isNotBlank()) { "Missing server" }
        val port = if (uri.port > 0) uri.port else defaultPort(scheme)
        require(port > 0) { "Missing port" }
        val userInfo = uri.rawUserInfo.orEmpty().split(':', limit = 2)
        return ParsedUri(scheme, urlDecode(host), port, urlDecode(userInfo.getOrElse(0) { "" }), urlDecode(userInfo.getOrElse(1) { "" }), parseQuery(uri.rawQuery), urlDecode(fragmentName))
    }

    private fun endpointFromAuthority(authority: String, name: String): Endpoint {
        val at = authority.lastIndexOf('@')
        val userInfo = if (at >= 0) authority.substring(0, at) else ""
        val endpoint = if (at >= 0) authority.substring(at + 1) else authority
        val split = endpoint.splitHostPort()
        val credentials = userInfo.split(':', limit = 2)
        return Endpoint(urlDecode(split.first), split.second.toInt(), urlDecode(credentials.getOrElse(0) { "" }), urlDecode(credentials.getOrElse(1) { "" }), urlDecode(name))
    }

    private fun splitFragment(raw: String): Pair<String, String> {
        val index = raw.indexOf('#')
        return if (index < 0) raw to "" else raw.substring(0, index) to urlDecode(raw.substring(index + 1))
    }

    private fun parseQuery(raw: String?): Map<String, String> = raw.orEmpty().split('&').mapNotNull {
        if (it.isBlank()) null else it.substringBefore('=') to urlDecode(it.substringAfter('=', ""))
    }.toMap()

    private fun mapQuery(query: Map<String, String>, fields: MutableMap<String, Any>, vararg names: String) {
        names.forEach { query[it]?.takeIf(String::isNotBlank)?.let { value -> fields[it] = value } }
    }

    private fun decodeWholeBase64(value: String): List<String>? {
        val decoded = decodeBase64(value) ?: return null
        val lines = decoded.lines().map(String::trim).filter(String::isNotEmpty)
        return lines.takeIf { it.isNotEmpty() && it.any(::hasSupportedScheme) }
    }

    private fun decodeBase64(value: String): String? = runCatching {
        val cleaned = value.trim().replace("-", "+").replace("_", "/").trimEnd('=')
        val normalized = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
        String(Base64.getDecoder().decode(normalized), StandardCharsets.UTF_8)
    }.getOrNull()

    private fun hasSupportedScheme(value: String): Boolean = value.substringBefore("://", "").lowercase() in supportedSchemes
    private fun urlDecode(value: String): String = runCatching {
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            if (value[i] == '%' && i + 2 < value.length) {
                bytes.write(value.substring(i + 1, i + 3).toInt(16))
                i += 3
            } else {
                bytes.write(value[i].toString().toByteArray(StandardCharsets.UTF_8))
                i++
            }
        }
        String(bytes.toByteArray(), StandardCharsets.UTF_8)
    }.getOrDefault(value)
    private fun string(obj: JsonObject, key: String): String = obj[key]?.jsonPrimitive?.content.orEmpty()
    private fun number(obj: JsonObject, key: String): Int = obj[key]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
    private fun String.toBooleanFlag(): Boolean = lowercase() in setOf("1", "true", "yes")
    private fun defaultPort(scheme: String): Int = when (scheme) {
        "https", "vless", "trojan", "hysteria2", "hy2", "tuic", "anytls" -> 443
        "http" -> 80
        "socks", "socks5" -> 1080
        "ss" -> 8388
        else -> 0
    }
    private fun uniqueName(name: String, previous: List<String>): String {
        if (name !in previous) return name
        var index = 2
        while ("$name-$index" in previous) index++
        return "$name-$index"
    }

    private data class ParsedUri(val scheme: String, val host: String, val port: Int, val user: String, val password: String, val query: Map<String, String>, val name: String)
    private data class Endpoint(val host: String, val port: Int, val user: String, val password: String, val name: String)
}

data class ShareNode(val name: String, val type: String, val fields: LinkedHashMap<String, Any>)
data class ShareLinkParseResult(val nodes: List<ShareNode>, val succeeded: Int, val failed: Int) {
    fun yaml(): String = ShareLinkParser.generateYaml(nodes)
}

private fun String.splitHostPort(): Pair<String, String> {
    if (startsWith('[')) {
        val end = indexOf(']')
        require(end > 0 && getOrNull(end + 1) == ':') { "Invalid endpoint" }
        return substring(1, end) to substring(end + 2)
    }
    val index = lastIndexOf(':')
    require(index > 0 && index < lastIndex) { "Invalid endpoint" }
    return substring(0, index) to substring(index + 1)
}

private fun appendYamlField(builder: StringBuilder, key: String, value: Any, indent: Int) {
    val prefix = " ".repeat(indent)
    when (value) {
        is Map<*, *> -> {
            if (value.isEmpty()) return
            builder.append(prefix).append(key).append(':').append('\n')
            value.forEach { (nestedKey, nestedValue) ->
                if (nestedValue is Map<*, *>) appendYamlField(builder, nestedKey.toString(), nestedValue, indent + 2)
                else builder.append(" ".repeat(indent + 2)).append(nestedKey).append(": ").append(yamlValue(nestedValue)).append('\n')
            }
        }
        is List<*> -> {
            if (value.isEmpty()) return
            builder.append(prefix).append(key).append(':').append('\n')
            value.forEach { builder.append(" ".repeat(indent + 2)).append("- ").append(yamlValue(it)).append('\n') }
        }
        else -> builder.append(prefix).append(key).append(": ").append(yamlValue(value)).append('\n')
    }
}

private fun yamlValue(value: Any?): String = when (value) {
    is Boolean, is Number -> value.toString()
    else -> yamlString(value?.toString().orEmpty())
}

private fun yamlString(value: String): String = "\"${value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")}\""
