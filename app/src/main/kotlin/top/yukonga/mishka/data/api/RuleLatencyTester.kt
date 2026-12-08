package top.yukonga.mishka.data.api

import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.prepareGet
import io.ktor.http.Url
import top.yukonga.mishka.domain.model.DelayResult
import java.io.IOException
import kotlin.time.TimeSource

/**
 * 请求经本机 HTTP 代理入口发出，延迟和出口按 mihomo 实际匹配的规则测量。
 */
class RuleLatencyTester {
    suspend fun measure(proxyPort: Int, url: String, timeoutMillis: Long): Int {
        // 每次新建 client：复用连接池会省掉 TCP 握手，让重复刷新测出的数字逐次偏低，口径不稳
        val client = buildClient(proxyPort, timeoutMillis)
        return try {
            val start = TimeSource.Monotonic.markNow()
            client.prepareGet(url).execute { response ->
                // 本地代理的 502 可能立即返回，不能把它计成目标站点的延迟。
                if (response.status.value in 200..399) {
                    start.elapsedNow().inWholeMilliseconds.toInt().coerceAtLeast(1)
                } else {
                    DelayResult.FAILED
                }
            }
        } catch (_: HttpRequestTimeoutException) {
            DelayResult.TIMEOUT
        } catch (_: IOException) {
            DelayResult.FAILED
        } finally {
            client.close()
        }
    }

    private fun buildClient(proxyPort: Int, timeoutMillis: Long) = HttpClient {
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = timeoutMillis
            requestTimeoutMillis = timeoutMillis
        }
        // 3xx 仍表示站点已响应；不跟随跳转，避免把后续往返计入延迟。
        followRedirects = false
        engine { proxy = ProxyBuilder.http(Url("http://127.0.0.1:$proxyPort")) }
    }
}
