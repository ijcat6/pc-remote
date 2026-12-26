package com.pcremote.app

import android.content.Context
import android.os.SystemClock
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

internal data class RelayConfig(
    val url: String,
    val token: String
) {
    val isConfigured: Boolean
        get() = url.isNotEmpty() && token.isNotEmpty()

    companion object {
        private const val PREFS_NAME = "pc_remote_cfg"
        private const val KEY_URL = "url"
        private const val KEY_TOKEN = "token"
        const val MIN_TOKEN_LENGTH = 32

        fun load(context: Context): RelayConfig {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return RelayConfig(
                url = normalizeUrl(prefs.getString(KEY_URL, "") ?: ""),
                token = (prefs.getString(KEY_TOKEN, "") ?: "").trim()
            )
        }

        fun save(context: Context, config: RelayConfig) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_URL, config.url)
                .putString(KEY_TOKEN, config.token)
                .apply()
        }

        fun normalizeUrl(raw: String): String {
            var s = raw.trim().trimEnd('/')
            if (s.isEmpty()) return ""
            if (!s.startsWith("https://", ignoreCase = true) &&
                !s.startsWith("http://", ignoreCase = true)
            ) {
                s = "https://$s"
            }
            val apiIdx = s.indexOf("/api/", ignoreCase = true)
            if (apiIdx > 8) {
                s = s.substring(0, apiIdx)
            }
            return s.trimEnd('/')
        }

        fun validate(url: String, token: String): String? = when {
            url.isEmpty() -> "请输入中继服务器地址"
            !url.startsWith("https://", ignoreCase = true) -> "仅支持 HTTPS 安全地址"
            token.isEmpty() -> "请输入访问密钥 (RELAY_TOKEN)"
            token.length < MIN_TOKEN_LENGTH -> "密钥长度至少需要 $MIN_TOKEN_LENGTH 位"
            else -> null
        }
    }
}

internal enum class EffectiveStatus {
    ACTIVE, LOCKED, SLEEPING, OFFLINE;

    companion object {
        fun fromWire(value: String): EffectiveStatus = when (value) {
            "active" -> ACTIVE
            "locked" -> LOCKED
            "sleeping" -> SLEEPING
            else -> OFFLINE
        }
    }
}

internal data class StatusSnapshot(
    val online: Boolean,
    val effectiveStatus: EffectiveStatus,
    val lastSeenUnix: Long,
    val secondsSinceSeen: Long,
    val hostname: String,
    val todaySeconds: Double,
    val lastAckMessage: String?,
    val lastAckUnix: Long
)

internal sealed interface ApiResult<out T> {
    data class Success<T>(val data: T, val elapsedMs: Long) : ApiResult<T>
    data class RateLimited(val retryAfterSec: Int) : ApiResult<Nothing>
    data object Unauthorized : ApiResult<Nothing>
    data class Failure(val title: String, val detail: String) : ApiResult<Nothing>
}

internal class RelayClient {

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5000
        const val READ_TIMEOUT_MS = 5000
        const val MAX_BODY_BYTES = 16 * 1024
    }

    private val activeConnection = AtomicReference<HttpURLConnection?>(null)

    fun cancelActive() {
        val conn = activeConnection.getAndSet(null) ?: return
        Thread({ runCatching { conn.disconnect() } }, "PcRemoteCancel").apply {
            isDaemon = true
            start()
        }
    }

    fun fetchStatus(url: String, token: String): ApiResult<StatusSnapshot> {
        val raw = execute("GET", "$url/api/mobile/status", token, null)
        return when {
            raw.code == 200 && raw.body != null -> parseStatus(raw.body, raw.elapsedMs)
            raw.code == 401 -> ApiResult.Unauthorized
            raw.code == 429 -> ApiResult.RateLimited(raw.retryAfter?.toIntOrNull() ?: 600)
            raw.code in 300..399 -> ApiResult.Failure("地址异常", "发生重定向 (HTTP ${raw.code})，请检查域名")
            raw.code > 0 -> ApiResult.Failure("查询失败", "HTTP ${raw.code}")
            else -> ApiResult.Failure("查询失败", raw.body ?: "网络不可达")
        }
    }

    fun sendCommand(url: String, token: String, action: String): ApiResult<Unit> {
        val payload = JSONObject().put("action", action).toString()
        val raw = execute("POST", "$url/api/mobile/command", token, payload)
        return when {
            raw.code == 200 -> ApiResult.Success(Unit, raw.elapsedMs)
            raw.code == 401 -> ApiResult.Unauthorized
            raw.code == 429 -> ApiResult.RateLimited(raw.retryAfter?.toIntOrNull() ?: 600)
            raw.code > 0 -> ApiResult.Failure("发送失败", "HTTP ${raw.code}")
            else -> ApiResult.Failure("发送失败", raw.body ?: "网络不可达")
        }
    }

    private fun parseStatus(body: String, elapsedMs: Long): ApiResult<StatusSnapshot> {
        return try {
            val json = JSONObject(body)
            val pc = json.optJSONObject("pc_state")
            val ack = json.optJSONObject("last_ack")

            ApiResult.Success(
                StatusSnapshot(
                    online = json.optBoolean("online", false),
                    effectiveStatus = EffectiveStatus.fromWire(json.optNonBlank("effective_status") ?: "offline"),
                    lastSeenUnix = json.optLong("last_seen_unix", 0L),
                    secondsSinceSeen = json.optLong("seconds_since_seen", 0L).coerceAtLeast(0L),
                    hostname = pc?.optNonBlank("hostname") ?: "我的电脑",
                    todaySeconds = pc?.optDouble("today_sec", 0.0)?.takeIf { !it.isNaN() && it >= 0.0 } ?: 0.0,
                    lastAckMessage = ack?.optNonBlank("message"),
                    lastAckUnix = ack?.optLong("ack_at", 0L) ?: 0L
                ),
                elapsedMs
            )
        } catch (_: JSONException) {
            ApiResult.Failure("数据格式错误", "服务端返回非标准 JSON，请检查中继地址或代理")
        }
    }

    private fun JSONObject.optNonBlank(key: String): String? {
        if (isNull(key)) return null
        return optString(key, "").trim().takeIf { it.isNotEmpty() }
    }

    private data class RawResponse(
        val code: Int,
        val body: String?,
        val retryAfter: String?,
        val elapsedMs: Long
    )

    private fun execute(method: String, targetUrl: String, token: String, jsonBody: String?): RawResponse {
        val startMs = SystemClock.elapsedRealtime()
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("X-Auth-Token", token)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Connection", "close")
            }
            activeConnection.set(conn)

            if (jsonBody != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }

            val code = conn.responseCode
            val retryAfter = conn.getHeaderField("Retry-After")
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { readLimited(it, MAX_BODY_BYTES) }
            RawResponse(code, text, retryAfter, SystemClock.elapsedRealtime() - startMs)
        } catch (_: MalformedURLException) {
            RawResponse(-1, "中继地址格式不正确", null, SystemClock.elapsedRealtime() - startMs)
        } catch (_: UnknownHostException) {
            RawResponse(-1, "无法解析服务器域名，请检查网络", null, SystemClock.elapsedRealtime() - startMs)
        } catch (_: SocketTimeoutException) {
            RawResponse(-1, "连接服务器超时，请稍后重试", null, SystemClock.elapsedRealtime() - startMs)
        } catch (_: SSLException) {
            RawResponse(-1, "HTTPS 证书校验失败", null, SystemClock.elapsedRealtime() - startMs)
        } catch (e: Exception) {
            RawResponse(-1, e.message ?: "请求异常", null, SystemClock.elapsedRealtime() - startMs)
        } finally {
            activeConnection.compareAndSet(conn, null)
            runCatching { conn?.disconnect() }
        }
    }

    private fun readLimited(stream: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream(256)
        val buf = ByteArray(1024)
        var total = 0
        while (total < maxBytes) {
            val read = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (read <= 0) break
            out.write(buf, 0, read)
            total += read
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
