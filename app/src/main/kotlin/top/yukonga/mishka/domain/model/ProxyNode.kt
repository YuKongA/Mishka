package top.yukonga.mishka.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class ProxyNode(
    val name: String = "",
    val type: String = "",
    val now: String = "",
    val all: List<String> = emptyList(),
    val history: List<ProxyHistory> = emptyList(),
    val extra: Map<String, ProxyTestHistory> = emptyMap(),
    val icon: String = "",
    val fixed: String = "",
    val hidden: Boolean = false,
    val testUrl: String = "",
    val expectedStatus: String = "",
)

@Serializable
data class ProxyHistory(
    val delay: Int = 0,
)

@Serializable
data class ProxyTestHistory(val history: List<ProxyHistory> = emptyList())
