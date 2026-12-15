package com.example.pcremote

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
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
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var tvStatusTitle: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var tvTodayTime: TextView
    private lateinit var tvLastSeen: TextView
    private lateinit var tvLastAck: TextView
    private lateinit var btnRefresh: Button
    private lateinit var btnLock: Button
    private lateinit var btnSleep: Button
    private lateinit var btnHibernate: Button

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("pc_remote_cfg", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatusTitle = findViewById(R.id.tvStatusTitle)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        tvTodayTime = findViewById(R.id.tvTodayTime)
        tvLastSeen = findViewById(R.id.tvLastSeen)
        tvLastAck = findViewById(R.id.tvLastAck)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnLock = findViewById(R.id.btnLock)
        btnSleep = findViewById(R.id.btnSleep)
        btnHibernate = findViewById(R.id.btnHibernate)

        setControlButtonsEnabled(false)

        findViewById<Button>(R.id.btnSettings).setOnClickListener { showConfigDialog() }
        btnRefresh.setOnClickListener { fetchStatus() }
        btnLock.setOnClickListener { confirmAndSendCommand("lock", "立即锁屏") }
        btnSleep.setOnClickListener { confirmAndSendCommand("sleep", "进入睡眠") }
        btnHibernate.setOnClickListener { confirmAndSendCommand("hibernate", "进入休眠") }
    }

    override fun onResume() {
        super.onResume()
        if (getServerUrl().isNotEmpty() && getToken().isNotEmpty()) {
            fetchStatus()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdownNow()
    }

    private fun getServerUrl(): String = (prefs.getString("url", "") ?: "").trim().trimEnd('/')
    private fun getToken(): String = (prefs.getString("token", "") ?: "").trim()

    private fun showConfigDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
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
                fetchStatus()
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
        executor.execute {
            val result = httpRequest("GET", "$url/api/mobile/status", token, null)
            mainHandler.post {
                btnRefresh.isEnabled = true
                if (result.first == 200 && result.second != null) {
                    renderStatus(JSONObject(result.second!!))
                } else {
                    tvStatusTitle.text = "查询失败"
                    tvStatusTitle.setTextColor(Color.parseColor("#DC2626"))
                    tvStatusDetail.text = "HTTP ${result.first}：${result.second ?: "网络不可达"}"
                    setControlButtonsEnabled(false)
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

        val host = pc?.optString("hostname", "PC") ?: "PC"
        val idleSec = pc?.optInt("idle_sec", 0) ?: 0
        val todaySec = pc?.optDouble("today_sec", 0.0) ?: 0.0

        when (effective) {
            "active" -> {
                tvStatusTitle.text = "未锁屏（运行中）"
                tvStatusTitle.setTextColor(Color.parseColor("#D97706"))
                val idleText = if (idleSec >= 60) "键鼠已闲置 ${idleSec / 60} 分钟" else "刚刚有操作（闲置 ${idleSec} 秒）"
                tvStatusDetail.text = "$host 当前处于解锁状态 · $idleText"
            }
            "locked" -> {
                tvStatusTitle.text = "已锁屏（安全）"
                tvStatusTitle.setTextColor(Color.parseColor("#16A34A"))
                tvStatusDetail.text = "$host 处于锁屏状态，仍在线待命"
            }
            "sleeping" -> {
                tvStatusTitle.text = "已睡眠 / 休眠"
                tvStatusTitle.setTextColor(Color.parseColor("#2563EB"))
                tvStatusDetail.text = "$host 已进入低功耗睡眠或休眠状态"
            }
            else -> {
                tvStatusTitle.text = "已关机或离线"
                tvStatusTitle.setTextColor(Color.parseColor("#6B7280"))
                tvStatusDetail.text = "$host 已超过 ${secSince / 60} 分钟无心跳"
            }
        }

        val hours = (todaySec / 3600).toInt()
        val mins = ((todaySec % 3600) / 60).toInt()
        tvTodayTime.text = "今日工作时长：${hours} 小时 ${String.format(Locale.US, "%02d", mins)} 分钟"

        if (lastSeenUnix > 0) {
            val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
            tvLastSeen.text = "最后心跳：${fmt.format(Date(lastSeenUnix * 1000L))}（${secSince} 秒前）"
        } else {
            tvLastSeen.text = "最后心跳：暂无记录"
        }

        if (ack != null) {
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            val ackTime = fmt.format(Date(ack.optLong("ack_at", 0L) * 1000L))
            tvLastAck.text = "最近指令：[$ackTime] ${ack.optString("message")}"
        } else {
            tvLastAck.text = "最近指令：无"
        }

        btnLock.isEnabled = online && effective == "active"
        btnSleep.isEnabled = online
        btnHibernate.isEnabled = online
    }

    private fun setControlButtonsEnabled(enabled: Boolean) {
        btnLock.isEnabled = enabled
        btnSleep.isEnabled = enabled
        btnHibernate.isEnabled = enabled
    }

    private fun confirmAndSendCommand(action: String, label: String) {
        AlertDialog.Builder(this)
            .setTitle("确认操作")
            .setMessage("确定要让电脑【$label】吗？")
            .setPositiveButton("确定") { _, _ -> sendCommand(action, label) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun sendCommand(action: String, label: String) {
        val url = getServerUrl()
        val token = getToken()
        setControlButtonsEnabled(false)

        executor.execute {
            val body = JSONObject().put("action", action).toString()
            val result = httpRequest("POST", "$url/api/mobile/command", token, body)
            mainHandler.post {
                if (result.first == 200) {
                    Toast.makeText(this, "已发送【$label】指令，正在等待电脑确认...", Toast.LENGTH_SHORT).show()
                    mainHandler.postDelayed({ fetchStatus() }, 1500)
                    mainHandler.postDelayed({ fetchStatus() }, 4000)
                } else {
                    Toast.makeText(this, "发送失败 (HTTP ${result.first})", Toast.LENGTH_LONG).show()
                    fetchStatus()
                }
            }
        }
    }

    private fun httpRequest(method: String, targetUrl: String, token: String, jsonBody: String?): Pair<Int, String?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("X-Auth-Token", token)
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { br -> br.readText() }
            }
            Pair(code, text)
        } catch (e: Exception) {
            Pair(-1, e.message)
        } finally {
            conn?.disconnect()
        }
    }
}