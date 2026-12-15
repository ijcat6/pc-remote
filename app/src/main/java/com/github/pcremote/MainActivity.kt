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
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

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

    // 核心线程数为 0：空闲 5 秒自动销毁线程，切后台零常驻线程
    private val executor = ThreadPoolExecutor(
        0,
        1,
        5L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    )
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("pc_remote_cfg", Context.MODE_PRIVATE) }

    private data class HttpResult(val code: Int, val body: String?, val retryAfter: String?)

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
        renderIdlePrompt()

        findViewById<Button>(R.id.btnSettings).setOnClickListener { showConfigDialog() }
        btnRefresh.setOnClickListener { fetchStatus() }
        btnLock.setOnClickListener { confirmAndSendCommand("lock", "立即锁屏") }
        btnSleep.setOnClickListener { confirmAndSendCommand("sleep", "进入睡眠") }
    }

    override fun onStop() {
        super.onStop()
        // 切后台立刻取消挂起的 UI 回调，避免无谓唤醒
        mainHandler.removeCallbacksAndMessages(null)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
    }

    private fun getServerUrl(): String = (prefs.getString("url", "") ?: "").trim().trimEnd('/')
    private fun getToken(): String = (prefs.getString("token", "") ?: "").trim()

    private fun renderIdlePrompt() {
        if (getServerUrl().isNotEmpty() && getToken().isNotEmpty()) {
            setBadge("手动模式", "#F1F5F9", "#475569")
            tvStatusTitle.text = "点击下方刷新状态"
            tvStatusTitle.setTextColor(Color.parseColor("#0F172A"))
            tvStatusDetail.text = "按需手动查询，平时不占用后台电量"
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
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        val etToken = EditText(this).apply {
            hint = "访问密钥 (RELAY_TOKEN)"
            setText(getToken())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        layout.addView(etUrl)
        layout.addView(etToken)

        AlertDialog.Builder(this)
            .setTitle("服务器配置")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                prefs.edit()
                    .putString("url", etUrl.text.toString().trim().trimEnd('/'))
                    .putString("token", etToken.text.toString().trim())
                    .apply()
                renderIdlePrompt()
                Toast.makeText(this, "配置已保存，可点击刷新测试连接", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun fetchStatus() {
        val url = getServerUrl()
        val token = getToken()
        if (url.isEmpty() || token.isEmpty()) {
            showConfigDialog()
            return
        }

        btnRefresh.isEnabled = false
        btnRefresh.alpha = 0.6f
        btnRefresh.text = "正在刷新..."

        executor.execute {
            val result = httpRequest("GET", "$url/api/mobile/status", token, null)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post

                btnRefresh.isEnabled = true
                btnRefresh.alpha = 1f
                btnRefresh.text = "刷新电脑状态"

                when {
                    result.code == 200 && result.body != null -> {
                        renderStatus(JSONObject(result.body))
                    }
                    result.code == 429 -> {
                        setBadge("已限流", "#FEE2E2", "#B91C1C")
                        tvStatusTitle.text = "鉴权失败过多"
                        tvStatusTitle.setTextColor(Color.parseColor("#B91C1C"))
                        val waitSec = result.retryAfter ?: "600"
                        tvStatusDetail.text = "请核对密钥，约 ${waitSec} 秒后重试"
                        updateControlButtons(false, false)
                    }
                    else -> {
                        setBadge("连接异常", "#FEE2E2", "#B91C1C")
                        tvStatusTitle.text = "查询失败"
                        tvStatusTitle.setTextColor(Color.parseColor("#B91C1C"))
                        tvStatusDetail.text = if (result.code == 401) {
                            "访问密钥错误，请点击右上角重新配置"
                        } else {
                            "HTTP ${result.code}：${result.body ?: "网络不可达"}"
                        }
                        updateControlButtons(false, false)
                    }
                }
            }
        }
    }

    private fun renderStatus(json: JSONObject) {
        val online = json.optBoolean("online", false)
        val effective = json.optString("effective_status", "offline")
        val lastSeenUnix = json.optLong("last_seen_unix", 0L)
        val secSince = json.optLong("seconds_since_seen", 0L)
        val pc = json.optJSONObject("pc_state")
        val ack = json.optJSONObject("last_ack")

        val host = pc?.optString("hostname", "")?.takeIf { it.isNotBlank() } ?: "我的电脑"
        val todaySec = pc?.optDouble("today_sec", 0.0) ?: 0.0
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
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            fmt.format(Date(lastSeenUnix * 1000L))
        } else {
            "暂无记录"
        }

        if (ack != null) {
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            val ackTime = fmt.format(Date(ack.optLong("ack_at", 0L) * 1000L))
            tvLastAck.text = "最近指令：[$ackTime] ${ack.optString("message")}"
        } else {
            tvLastAck.text = "最近指令：暂无"
        }

        updateControlButtons(
            lockEnabled = online && effective == "active",
            sleepEnabled = online
        )
    }

    private fun setBadge(text: String, bgHex: String, textHex: String) {
        tvStatusBadge.text = text
        tvStatusBadge.setTextColor(Color.parseColor(textHex))
        val bg = (tvStatusBadge.background.mutate() as? GradientDrawable)
        bg?.setColor(Color.parseColor(bgHex))
    }

    private fun updateControlButtons(lockEnabled: Boolean, sleepEnabled: Boolean) {
        btnLock.isEnabled = lockEnabled
        btnLock.alpha = if (lockEnabled) 1f else 0.42f

        btnSleep.isEnabled = sleepEnabled
        btnSleep.alpha = if (sleepEnabled) 1f else 0.42f
    }

    private fun confirmAndSendCommand(action: String, label: String) {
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
        updateControlButtons(false, false)

        executor.execute {
            val body = JSONObject().put("action", action).toString()
            val result = httpRequest("POST", "$url/api/mobile/command", token, body)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post

                if (result.code == 200) {
                    Toast.makeText(this, "已发送【$label】指令，几秒后可点刷新确认", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "发送失败 (HTTP ${result.code})", Toast.LENGTH_LONG).show()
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
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { br -> br.readText() }
            }
            HttpResult(code, text, retryAfter)
        } catch (e: Exception) {
            HttpResult(-1, e.message, null)
        } finally {
            conn?.disconnect()
        }
    }
}