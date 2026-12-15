package com.github.pcremote

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

class MainActivity : Activity() {

    private lateinit var tvHostSubtitle: TextView
    private lateinit var tvStatusBadge: TextView
    private lateinit var tvStatusTitle: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var tvTodayTime: TextView
    private lateinit var tvLastSeen: TextView
    private lateinit var tvLastAck: TextView
    private lateinit var btnRefresh: Button
    private lateinit var btnLock: Button
    private lateinit var btnSleep: Button

    // 核心线程数为 0：空闲 5 秒自动回收线程，切后台零常驻线程
    private val executor = ThreadPoolExecutor(
        0,
        1,
        5L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    )
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("pc_remote_cfg", Context.MODE_PRIVATE) }
    private val timeFmt by lazy { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    private val requestSeq = AtomicInteger(0)
    private var isRequestInFlight = false
    private var lastLockEnabled = false
    private var lastSleepEnabled = false

    private data class HttpResult(
        val code: Int,
        val body: String?,
        val retryAfter: String?
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvHostSubtitle = findViewById(R.id.tvHostSubtitle)
        tvStatusBadge = findViewById(R.id.tvStatusBadge)
        tvStatusTitle = findViewById(R.id.tvStatusTitle)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        tvTodayTime = findViewById(R.id.tvTodayTime)
        tvLastSeen = findViewById(R.id.tvLastSeen)
        tvLastAck = findViewById(R.id.tvLastAck)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnLock = findViewById(R.id.btnLock)
        btnSleep = findViewById(R.id.btnSleep)

        updateControlButtons(lockEnabled = false, sleepEnabled = false)
        renderInitialState()

        findViewById<Button>(R.id.btnSettings).setOnClickListener { showConfigDialog() }
        btnRefresh.setOnClickListener { fetchStatus() }
        btnLock.setOnClickListener { confirmAndSendCommand("lock", "立即锁屏") }
        btnSleep.setOnClickListener { confirmAndSendCommand("sleep", "进入睡眠") }
    }

    override fun onStart() {
        super.onStart()
        // 每次冷启动或从后台切回前台时自动刷新一次
        if (getServerUrl().isNotEmpty() && getToken().isNotEmpty()) {
            fetchStatus()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        requestSeq.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
    }

    private fun getServerUrl(): String = (prefs.getString("url", "") ?: "").trim().trimEnd('/')
    private fun getToken(): String = (prefs.getString("token", "") ?: "").trim()

    private fun renderInitialState() {
        if (getServerUrl().isNotEmpty() && getToken().isNotEmpty()) {
            setBadge("查询中", "#F1F5F9", "#475569")
            tvStatusTitle.text = "正在获取状态..."
            tvStatusTitle.setTextColor(Color.parseColor("#0F172A"))
            tvStatusDetail.text = "正在连接中继服务查询电脑状态"
        } else {
            setBadge("待配置", "#F1F5F9", "#475569")
            tvStatusTitle.text = "未配置服务器"
            tvStatusTitle.setTextColor(Color.parseColor("#0F172A"))
            tvStatusDetail.text = "点击右上角配置中继地址与密钥"
        }
    }

    private fun showConfigDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(52, 28, 52, 12)
        }
        val etUrl = EditText(this).apply {
            hint = "中继地址，如 https://pc.example.com"
            setText(getServerUrl())
            isSingleLine = true
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        val etToken = EditText(this).apply {
            hint = "访问密钥 (RELAY_TOKEN)"
            setText(getToken())
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val cbShowToken = CheckBox(this).apply {
            text = "显示密钥"
            setOnCheckedChangeListener { _, checked ->
                etToken.inputType = if (checked) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                etToken.setSelection(etToken.text.length)
            }
        }
        layout.addView(etUrl)
        layout.addView(etToken)
        layout.addView(cbShowToken)

        AlertDialog.Builder(this)
            .setTitle("服务器配置")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                var url = etUrl.text.toString().trim().trimEnd('/')
                val token = etToken.text.toString().trim()

                if (url.isNotEmpty() && !url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true)) {
                    url = "https://$url"
                }

                prefs.edit()
                    .putString("url", url)
                    .putString("token", token)
                    .apply()

                // 作废可能仍在进行的旧请求
                requestSeq.incrementAndGet()
                setBusyState(busy = false, refreshText = "刷新电脑状态")
                lastLockEnabled = false
                lastSleepEnabled = false
                updateControlButtons(false, false)

                when {
                    url.isEmpty() || token.isEmpty() -> {
                        renderInitialState()
                        Toast.makeText(this, "配置已清空", Toast.LENGTH_SHORT).show()
                    }
                    url.startsWith("http://", ignoreCase = true) -> {
                        renderInitialState()
                        Toast.makeText(this, "已保存，注意本应用仅允许 HTTPS 地址", Toast.LENGTH_LONG).show()
                    }
                    token.length < 32 -> {
                        renderInitialState()
                        Toast.makeText(this, "已保存，提示：服务端要求密钥至少 32 位", Toast.LENGTH_LONG).show()
                    }
                    else -> {
                        fetchStatus()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun fetchStatus() {
        if (isRequestInFlight) return

        val url = getServerUrl()
        val token = getToken()
        if (url.isEmpty() || token.isEmpty()) {
            showConfigDialog()
            return
        }

        val seq = requestSeq.incrementAndGet()
        setBusyState(busy = true, refreshText = "正在刷新...")

        executor.execute {
            val result = httpRequest("GET", "$url/api/mobile/status", token, null)
            mainHandler.post {
                if (isFinishing || isDestroyed || seq != requestSeq.get()) return@post

                setBusyState(busy = false, refreshText = "刷新电脑状态")

                when {
                    result.code == 200 && result.body != null -> {
                        try {
                            renderStatus(JSONObject(result.body))
                        } catch (_: JSONException) {
                            renderError("响应异常", "数据格式错误", "请核对中继地址或检查网络代理")
                        }
                    }
                    result.code == 429 -> {
                        val waitSec = result.retryAfter ?: "600"
                        renderError("已限流", "鉴权失败过多", "请核对密钥，约 ${waitSec} 秒后重试")
                    }
                    result.code == 401 -> {
                        renderError("鉴权失败", "密钥错误", "请点击右上角重新核对访问密钥")
                    }
                    result.code in 300..399 -> {
                        renderError("地址异常", "发生重定向 (${result.code})", "请确认填写了正确的 HTTPS 域名")
                    }
                    else -> {
                        val detail = if (result.code > 0) {
                            "HTTP ${result.code}"
                        } else {
                            result.body ?: "网络不可达"
                        }
                        renderError("连接异常", "查询失败", detail)
                    }
                }
            }
        }
    }

    private fun renderError(badge: String, title: String, detail: String) {
        setBadge(badge, "#FEE2E2", "#B91C1C")
        tvStatusTitle.text = title
        tvStatusTitle.setTextColor(Color.parseColor("#B91C1C"))
        tvStatusDetail.text = detail
        lastLockEnabled = false
        lastSleepEnabled = false
        updateControlButtons(false, false)
    }

    private fun renderStatus(json: JSONObject) {
        val online = json.optBoolean("online", false)
        val effective = json.optString("effective_status", "offline")
        val lastSeenUnix = json.optLong("last_seen_unix", 0L)
        val secSince = json.optLong("seconds_since_seen", 0L)
        val pc = json.optJSONObject("pc_state")
        val ack = json.optJSONObject("last_ack")

        val host = pc?.optString("hostname", "")?.takeIf { it.isNotBlank() } ?: "我的电脑"
        val todaySec = pc?.optDouble("today_sec", 0.0)?.coerceAtLeast(0.0) ?: 0.0
        tvHostSubtitle.text = "目标主机：$host"

        when (effective) {
            "active" -> {
                setBadge("在线 · 未锁屏", "#FEF3C7", "#B45309")
                tvStatusTitle.text = "运行中（未锁屏）"
                tvStatusTitle.setTextColor(Color.parseColor("#B45309"))
                tvStatusDetail.text = "电脑当前处于解锁桌面状态"
            }
            "locked" -> {
                setBadge("在线 · 已保护", "#DCFCE7", "#15803D")
                tvStatusTitle.text = "已锁屏"
                tvStatusTitle.setTextColor(Color.parseColor("#15803D"))
                tvStatusDetail.text = "屏幕已锁定，可按需远程进入睡眠"
            }
            "sleeping" -> {
                setBadge("低功耗待机", "#DBEAFE", "#1D4ED8")
                tvStatusTitle.text = "已睡眠"
                tvStatusTitle.setTextColor(Color.parseColor("#1D4ED8"))
                tvStatusDetail.text = "电脑已进入睡眠状态，无需额外操作"
            }
            else -> {
                setBadge("未在线", "#F1F5F9", "#475569")
                tvStatusTitle.text = "已关机或离线"
                tvStatusTitle.setTextColor(Color.parseColor("#475569"))
                tvStatusDetail.text = if (lastSeenUnix > 0) {
                    "已超过 ${maxOf(1L, secSince / 60)} 分钟未收到心跳"
                } else {
                    "尚未收到该电脑的状态上报"
                }
            }
        }

        val hours = (todaySec / 3600).toInt()
        val mins = ((todaySec % 3600) / 60).toInt()
        tvTodayTime.text = if (hours > 0) {
            "${hours} 小时 ${String.format(Locale.US, "%02d", mins)} 分"
        } else {
            "${mins} 分钟"
        }

        tvLastSeen.text = if (lastSeenUnix > 0) {
            timeFmt.format(Date(lastSeenUnix * 1000L))
        } else {
            "暂无记录"
        }

        if (ack != null) {
            val ackTime = timeFmt.format(Date(ack.optLong("ack_at", 0L) * 1000L))
            tvLastAck.text = "最近指令：[$ackTime] ${ack.optString("message")}"
        } else {
            tvLastAck.text = "最近指令：暂无"
        }

        lastLockEnabled = online && effective == "active"
        lastSleepEnabled = online
        updateControlButtons(lastLockEnabled, lastSleepEnabled)
    }

    private fun setBadge(text: String, bgHex: String, textHex: String) {
        tvStatusBadge.text = text
        tvStatusBadge.setTextColor(Color.parseColor(textHex))
        val bg = tvStatusBadge.background.mutate() as? GradientDrawable
        bg?.setColor(Color.parseColor(bgHex))
    }

    private fun setBusyState(busy: Boolean, refreshText: String) {
        isRequestInFlight = busy
        btnRefresh.isEnabled = !busy
        btnRefresh.alpha = if (busy) 0.6f else 1f
        btnRefresh.text = refreshText
        if (busy) {
            updateControlButtons(false, false)
        }
    }

    private fun updateControlButtons(lockEnabled: Boolean, sleepEnabled: Boolean) {
        btnLock.isEnabled = lockEnabled
        btnLock.alpha = if (lockEnabled) 1f else 0.42f

        btnSleep.isEnabled = sleepEnabled
        btnSleep.alpha = if (sleepEnabled) 1f else 0.42f
    }

    private fun confirmAndSendCommand(action: String, label: String) {
        if (isRequestInFlight) return

        AlertDialog.Builder(this)
            .setTitle("确认远程操作")
            .setMessage("确定要让电脑【$label】吗？")
            .setPositiveButton("确定") { _, _ -> sendCommand(action, label) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun sendCommand(action: String, label: String) {
        val url = getServerUrl()
        val token = getToken()
        if (url.isEmpty() || token.isEmpty()) return

        val seq = requestSeq.incrementAndGet()
        setBusyState(busy = true, refreshText = "正在发送指令...")

        executor.execute {
            val body = JSONObject().put("action", action).toString()
            val result = httpRequest("POST", "$url/api/mobile/command", token, body)
            mainHandler.post {
                if (isFinishing || isDestroyed || seq != requestSeq.get()) return@post

                setBusyState(busy = false, refreshText = "刷新电脑状态")

                if (result.code == 200) {
                    lastLockEnabled = false
                    lastSleepEnabled = false
                    updateControlButtons(false, false)
                    Toast.makeText(this, "已发送【$label】指令，几秒后可点刷新确认", Toast.LENGTH_SHORT).show()
                } else {
                    updateControlButtons(lastLockEnabled, lastSleepEnabled)
                    val reason = if (result.code > 0) "HTTP ${result.code}" else (result.body ?: "网络错误")
                    Toast.makeText(this, "发送失败（$reason）", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun httpRequest(method: String, targetUrl: String, token: String, jsonBody: String?): HttpResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 6000
                readTimeout = 6000
                useCaches = false
                instanceFollowRedirects = false // 禁止重定向，防 X-Auth-Token 泄露
                setRequestProperty("X-Auth-Token", token)
                setRequestProperty("Connection", "close")
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                }
            }
            val code = conn.responseCode
            val retryAfter = conn.getHeaderField("Retry-After")
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { readLimitedText(it, 16384) }
            HttpResult(code, text, retryAfter)
        } catch (_: UnknownHostException) {
            HttpResult(-1, "无法解析服务器域名，请检查网络", null)
        } catch (_: SocketTimeoutException) {
            HttpResult(-1, "连接服务器超时，请稍后重试", null)
        } catch (_: SSLException) {
            HttpResult(-1, "HTTPS 证书校验失败", null)
        } catch (e: Exception) {
            HttpResult(-1, e.message ?: "请求异常", null)
        } finally {
            conn?.disconnect()
        }
    }

    private fun readLimitedText(stream: InputStream, maxBytes: Int): String {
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
