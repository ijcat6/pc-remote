package com.github.pcremote

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

class MainActivity : Activity() {

    private companion object {
        const val PREFS_NAME = "pc_remote_cfg"
        const val KEY_URL = "url"
        const val KEY_TOKEN = "token"
        const val MIN_TOKEN_LENGTH = 32
        const val CONNECT_TIMEOUT_MS = 5000
        const val READ_TIMEOUT_MS = 5000
        const val MAX_BODY_BYTES = 16 * 1024
        const val AUTO_REFRESH_COOLDOWN_MS = 15_000L

        val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    }

    private lateinit var tvHostSubtitle: TextView
    private lateinit var tvStatusBadge: TextView
    private lateinit var tvSyncTime: TextView
    private lateinit var tvStatusTitle: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var tvTodayTime: TextView
    private lateinit var tvLastSeen: TextView
    private lateinit var tvLastAck: TextView
    private lateinit var btnRefresh: Button
    private lateinit var btnLock: Button
    private lateinit var btnSleep: Button

    // 核心线程为 0：空闲 5 秒自动回收线程，退入后台后零常驻线程
    private val executor = ThreadPoolExecutor(
        0,
        1,
        5L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    )
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    private val requestSeq = AtomicInteger(0)
    private val activeConnection = AtomicReference<HttpURLConnection?>(null)

    private var activeDialog: AlertDialog? = null
    private var isRequestInFlight = false
    private var lastLockEnabled = false
    private var lastSleepEnabled = false
    private var lastAutoRefreshElapsed = 0L

    private data class HttpResult(
        val code: Int,
        val body: String?,
        val retryAfter: String?,
        val elapsedMs: Long
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootScroll = findViewById<ScrollView>(R.id.rootScroll)
        rootScroll.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        tvHostSubtitle = findViewById(R.id.tvHostSubtitle)
        tvStatusBadge = findViewById(R.id.tvStatusBadge)
        tvSyncTime = findViewById(R.id.tvSyncTime)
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
        btnRefresh.setOnClickListener { fetchStatus(force = true) }
        btnLock.setOnClickListener { confirmAndSendCommand("lock", "立即锁屏") }
        btnSleep.setOnClickListener { confirmAndSendCommand("sleep", "进入睡眠") }
    }

    override fun onStart() {
        super.onStart()
        val url = getServerUrl()
        val token = getToken()
        if (url.isEmpty() || token.isEmpty()) return

        // 冷启动或超过 15 秒切回前台时自动刷新，避免反复亮屏造成无谓耗电
        val now = SystemClock.elapsedRealtime()
        if (lastAutoRefreshElapsed == 0L || now - lastAutoRefreshElapsed >= AUTO_REFRESH_COOLDOWN_MS) {
            fetchStatus(force = false)
        }
    }

    override fun onStop() {
        super.onStop()
        // 切后台立刻中止在途网络请求并复原界面，防止后台挂起超时耗电
        if (isRequestInFlight) {
            cancelActiveRequest()
            setBusyState(busy = false, refreshText = "刷新电脑状态")
            updateControlButtons(lastLockEnabled, lastSleepEnabled)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        dismissActiveDialog()
        cancelActiveRequest()
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
    }

    private fun getServerUrl(): String = (prefs.getString(KEY_URL, "") ?: "").trim().trimEnd('/')
    private fun getToken(): String = (prefs.getString(KEY_TOKEN, "") ?: "").trim()

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun dismissActiveDialog() {
        activeDialog?.takeIf { it.isShowing }?.dismiss()
        activeDialog = null
    }

    private fun cancelActiveRequest() {
        requestSeq.incrementAndGet()
        val conn = activeConnection.getAndSet(null) ?: return
        Thread { runCatching { conn.disconnect() } }.apply {
            isDaemon = true
            start()
        }
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    private fun validateConfig(url: String, token: String): String? {
        if (url.isEmpty()) return "请输入中继服务器地址"
        if (!url.startsWith("https://", ignoreCase = true)) return "仅支持 HTTPS 安全地址"
        if (token.isEmpty()) return "请输入访问密钥 (RELAY_TOKEN)"
        if (token.length < MIN_TOKEN_LENGTH) return "密钥长度至少需要 $MIN_TOKEN_LENGTH 位"
        return null
    }

    private fun formatEpochTime(epochSec: Long): String {
        return Instant.ofEpochSecond(epochSec)
            .atZone(ZoneId.systemDefault())
            .format(TIME_FORMATTER)
    }

    private fun currentTimeText(): String {
        return Instant.now()
            .atZone(ZoneId.systemDefault())
            .format(TIME_FORMATTER)
    }

    private fun renderInitialState() {
        if (getServerUrl().isNotEmpty() && getToken().isNotEmpty()) {
            setBadge("准备就绪", "#F1F5F9", "#475569")
            tvStatusTitle.text = "正在获取状态..."
            tvStatusTitle.setTextColor(Color.parseColor("#0F172A"))
            tvStatusDetail.text = "正在连接中继服务查询电脑状态"
        } else {
            setBadge("待配置", "#F1F5F9", "#475569")
            tvHostSubtitle.text = "尚未连接主机"
            tvSyncTime.text = "未同步"
            tvStatusTitle.text = "未配置服务器"
            tvStatusTitle.setTextColor(Color.parseColor("#0F172A"))
            tvStatusDetail.text = "点击右上角配置中继地址与密钥"
            tvTodayTime.text = "--"
            tvLastSeen.text = "--"
            tvLastAck.text = "最近指令：暂无"
        }
    }

    private fun showConfigDialog() {
        dismissActiveDialog()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(6))
        }

        val etUrl = EditText(this).apply {
            hint = "中继地址，如 https://pc.example.com"
            setText(getServerUrl())
            isSingleLine = true
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        val etToken = EditText(this).apply {
            hint = "访问密钥 (至少 32 位)"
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
        val tvTestResult = TextView(this).apply {
            visibility = View.GONE
            textSize = 13f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#F1F5F9"))
            }
        }

        layout.addView(etUrl)
        layout.addView(etToken)
        layout.addView(cbShowToken)
        layout.addView(tvTestResult)

        fun showTestFeedback(text: String, bgHex: String, textHex: String) {
            tvTestResult.visibility = View.VISIBLE
            tvTestResult.text = text
            tvTestResult.setTextColor(Color.parseColor(textHex))
            (tvTestResult.background as? GradientDrawable)?.setColor(Color.parseColor(bgHex))
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("服务器配置")
            .setView(layout)
            .setNeutralButton("测试连接", null)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .create()

        var isTesting = false

        dialog.setOnShowListener {
            val btnTest = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            val btnSave = dialog.getButton(AlertDialog.BUTTON_POSITIVE)

            btnTest.setOnClickListener {
                if (isTesting) return@setOnClickListener

                val url = normalizeUrl(etUrl.text.toString())
                val token = etToken.text.toString().trim()
                if (url != etUrl.text.toString().trim()) {
                    etUrl.setText(url)
                }

                val err = validateConfig(url, token)
                if (err != null) {
                    showTestFeedback("✗ $err", "#FEE2E2", "#B91C1C")
                    return@setOnClickListener
                }
                if (!isNetworkAvailable()) {
                    showTestFeedback("✗ 当前无可用网络连接", "#FEE2E2", "#B91C1C")
                    return@setOnClickListener
                }

                isTesting = true
                btnTest.isEnabled = false
                btnSave.isEnabled = false
                btnTest.text = "测试中..."
                showTestFeedback("正在连接 $url ...", "#F1F5F9", "#475569")

                cancelActiveRequest()
                val seq = requestSeq.incrementAndGet()

                executor.execute {
                    val result = httpRequest("GET", "$url/api/mobile/status", token, null)
                    mainHandler.post {
                        if (isFinishing || isDestroyed || !dialog.isShowing || seq != requestSeq.get()) {
                            return@post
                        }

                        isTesting = false
                        btnTest.isEnabled = true
                        btnSave.isEnabled = true
                        btnTest.text = "测试连接"

                        when {
                            result.code == 200 && result.body != null -> {
                                try {
                                    val json = JSONObject(result.body)
                                    val pc = json.optJSONObject("pc_state")
                                    val host = pc?.optString("hostname", "")?.takeIf { it.isNotBlank() } ?: "未上报主机"
                                    val statusLabel = when (json.optString("effective_status", "offline")) {
                                        "active" -> "运行中（未锁屏）"
                                        "locked" -> "已锁屏"
                                        "sleeping" -> "已睡眠"
                                        else -> "离线"
                                    }
                                    showTestFeedback(
                                        "✓ 连接成功（${result.elapsedMs}ms）\n主机：$host · 状态：$statusLabel",
                                        "#DCFCE7",
                                        "#15803D"
                                    )
                                } catch (_: JSONException) {
                                    showTestFeedback("✗ 服务端返回非标准 JSON，请核对路径", "#FEE2E2", "#B91C1C")
                                }
                            }
                            result.code == 401 -> {
                                showTestFeedback("✗ 密钥错误（HTTP 401），请核对 RELAY_TOKEN", "#FEE2E2", "#B91C1C")
                            }
                            result.code == 429 -> {
                                val waitSec = result.retryAfter ?: "600"
                                showTestFeedback("✗ 鉴权失败次数过多已限流，请约 ${waitSec} 秒后重试", "#FEE2E2", "#B91C1C")
                            }
                            result.code in 300..399 -> {
                                showTestFeedback("✗ 地址触发重定向（HTTP ${result.code}），请检查域名", "#FEE2E2", "#B91C1C")
                            }
                            else -> {
                                val detail = if (result.code > 0) "HTTP ${result.code}" else (result.body ?: "网络不可达")
                                showTestFeedback("✗ 连接失败：$detail", "#FEE2E2", "#B91C1C")
                            }
                        }
                    }
                }
            }

            btnSave.setOnClickListener {
                val url = normalizeUrl(etUrl.text.toString())
                val token = etToken.text.toString().trim()

                // 允许两项同时留空以清空配置
                if (url.isNotEmpty() || token.isNotEmpty()) {
                    val err = validateConfig(url, token)
                    if (err != null) {
                        showTestFeedback("✗ $err", "#FEE2E2", "#B91C1C")
                        return@setOnClickListener
                    }
                }

                prefs.edit()
                    .putString(KEY_URL, url)
                    .putString(KEY_TOKEN, token)
                    .apply()

                cancelActiveRequest()
                setBusyState(busy = false, refreshText = "刷新电脑状态")
                lastLockEnabled = false
                lastSleepEnabled = false
                lastAutoRefreshElapsed = 0L
                updateControlButtons(false, false)

                dialog.dismiss()
                if (url.isEmpty()) {
                    renderInitialState()
                    Toast.makeText(this, "配置已清空", Toast.LENGTH_SHORT).show()
                } else {
                    fetchStatus(force = true)
                }
            }
        }

        dialog.setOnDismissListener {
            if (isTesting) {
                cancelActiveRequest()
            }
            if (activeDialog === dialog) {
                activeDialog = null
            }
        }

        activeDialog = dialog
        dialog.show()
    }

    private fun fetchStatus(force: Boolean) {
        if (isRequestInFlight) return

        val url = getServerUrl()
        val token = getToken()
        if (url.isEmpty() || token.isEmpty()) {
            if (force) showConfigDialog()
            return
        }

        val err = validateConfig(url, token)
        if (err != null) {
            renderError("配置异常", "配置无效", err)
            return
        }

        if (!isNetworkAvailable()) {
            renderError("无网络", "当前离线", "请检查手机 Wi-Fi 或移动数据连接")
            return
        }

        val seq = requestSeq.incrementAndGet()
        setBusyState(busy = true, refreshText = "正在刷新...")

        executor.execute {
            val result = httpRequest("GET", "$url/api/mobile/status", token, null)
            mainHandler.post {
                if (isFinishing || isDestroyed || seq != requestSeq.get()) return@post

                setBusyState(busy = false, refreshText = "刷新电脑状态")
                lastAutoRefreshElapsed = SystemClock.elapsedRealtime()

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
                        val detail = if (result.code > 0) "HTTP ${result.code}" else (result.body ?: "网络不可达")
                        renderError("连接异常", "查询失败", detail)
                    }
                }
            }
        }
    }

    private fun renderError(badge: String, title: String, detail: String) {
        setBadge(badge, "#FEE2E2", "#B91C1C")
        tvSyncTime.text = "失败于 ${currentTimeText()}"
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
        tvSyncTime.text = "更新于 ${currentTimeText()}"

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

        tvLastSeen.text = if (lastSeenUnix > 0) formatEpochTime(lastSeenUnix) else "暂无记录"

        if (ack != null) {
            val ackUnix = ack.optLong("ack_at", 0L)
            val ackTime = if (ackUnix > 0) formatEpochTime(ackUnix) else "--:--:--"
            val msg = ack.optString("message", "").ifBlank { "已执行" }
            tvLastAck.text = "最近指令：[$ackTime] $msg"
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
        (tvStatusBadge.background.mutate() as? GradientDrawable)?.setColor(Color.parseColor(bgHex))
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
        dismissActiveDialog()

        val dialog = AlertDialog.Builder(this)
            .setTitle("确认远程操作")
            .setMessage("确定要让电脑【$label】吗？")
            .setPositiveButton("确定") { _, _ -> sendCommand(action, label) }
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
        }

        activeDialog = dialog
        dialog.show()
    }

    private fun sendCommand(action: String, label: String) {
        val url = getServerUrl()
        val token = getToken()
        if (validateConfig(url, token) != null) return

        if (!isNetworkAvailable()) {
            Toast.makeText(this, "当前无可用网络连接", Toast.LENGTH_SHORT).show()
            return
        }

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
                setRequestProperty("Connection", "close")
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                }
            }
            activeConnection.set(conn)

            val code = conn.responseCode
            val retryAfter = conn.getHeaderField("Retry-After")
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { readLimitedText(it, MAX_BODY_BYTES) }
            HttpResult(code, text, retryAfter, SystemClock.elapsedRealtime() - startMs)
        } catch (_: MalformedURLException) {
            HttpResult(-1, "中继地址格式不正确", null, SystemClock.elapsedRealtime() - startMs)
        } catch (_: UnknownHostException) {
            HttpResult(-1, "无法解析服务器域名，请检查网络", null, SystemClock.elapsedRealtime() - startMs)
        } catch (_: SocketTimeoutException) {
            HttpResult(-1, "连接服务器超时，请稍后重试", null, SystemClock.elapsedRealtime() - startMs)
        } catch (_: SSLException) {
            HttpResult(-1, "HTTPS 证书校验失败", null, SystemClock.elapsedRealtime() - startMs)
        } catch (e: Exception) {
            HttpResult(-1, e.message ?: "请求异常", null, SystemClock.elapsedRealtime() - startMs)
        } finally {
            activeConnection.compareAndSet(conn, null)
            runCatching { conn?.disconnect() }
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
