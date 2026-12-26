package com.pcremote.app

import android.app.Activity
import android.app.AlertDialog
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {

    private companion object {
        // 30 秒内反复亮屏或切回前台不重复自动联网，降低射频唤醒耗电
        const val AUTO_REFRESH_COOLDOWN_MS = 30_000L
        val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    }

    private lateinit var tvHostSubtitle: TextView
    private lateinit var tvStatusBadge: TextView
    private lateinit var tvSyncTime: TextView
    private lateinit var tvStatusTitle: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var tvTodayTime: TextView
    private lateinit var tvLastSeen: TextView
    private lateinit var tvLastAck: TextView
    private lateinit var btnRefresh: LinearLayout
    private lateinit var tvRefreshText: TextView
    private lateinit var btnLock: LinearLayout
    private lateinit var btnSleep: LinearLayout
    private lateinit var statusBadgeBg: GradientDrawable
    private lateinit var statusDotDrawable: GradientDrawable

    // 单线程按需创建，空闲 3 秒自动销毁，切后台后零常驻线程
    private val worker = ThreadPoolExecutor(
        1,
        1,
        3L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val relayClient = RelayClient()
    private val requestSeq = AtomicInteger(0)

    private lateinit var config: RelayConfig
    private var currentTask: Future<*>? = null
    private var activeDialog: AlertDialog? = null
    private var onCancelDialogTest: (() -> Unit)? = null
    private var isRequestInFlight = false
    private var lastLockEnabled = false
    private var lastSleepEnabled = false
    private var lastRefreshElapsed = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootScroll = findViewById<ScrollView>(R.id.rootScroll)
        UiKit.setupEdgeToEdge(this, rootScroll)

        tvHostSubtitle = findViewById(R.id.tvHostSubtitle)
        tvStatusBadge = findViewById(R.id.tvStatusBadge)
        tvSyncTime = findViewById(R.id.tvSyncTime)
        tvStatusTitle = findViewById(R.id.tvStatusTitle)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        tvTodayTime = findViewById(R.id.tvTodayTime)
        tvLastSeen = findViewById(R.id.tvLastSeen)
        tvLastAck = findViewById(R.id.tvLastAck)
        btnRefresh = findViewById(R.id.btnRefresh)
        tvRefreshText = findViewById(R.id.tvRefreshText)
        btnLock = findViewById(R.id.btnLock)
        btnSleep = findViewById(R.id.btnSleep)

        val btnSettings = findViewById<View>(R.id.btnSettings)
        bindVisuals(btnSettings)

        config = RelayConfig.load(this)
        setActionButtonsEnabled(lockEnabled = false, sleepEnabled = false)
        renderInitialState()

        btnSettings.setOnClickListener { showConfigDialog() }
        btnRefresh.setOnClickListener { fetchStatus(manual = true) }
        btnLock.setOnClickListener { confirmCommand("lock", "立即锁屏") }
        btnSleep.setOnClickListener { confirmCommand("sleep", "进入睡眠") }
    }

    private fun bindVisuals(btnSettings: View) {
        btnSettings.background = UiKit.rippleCard(
            this, R.color.btn_ghost_bg, R.color.border_card, R.color.ripple_ghost, 12f
        )
        findViewById<ImageView>(R.id.ivSettingsIcon)
            .setImageDrawable(UiKit.iconSettings(this, getColor(R.color.btn_ghost_text)))

        findViewById<View>(R.id.cardStatus).background =
            UiKit.roundedBox(this, R.color.bg_card, R.color.border_card, 18f)
        findViewById<View>(R.id.cardControl).background =
            UiKit.roundedBox(this, R.color.bg_card, R.color.border_card, 18f)
        findViewById<View>(R.id.subcardToday).background =
            UiKit.roundedBox(this, R.color.bg_subcard, R.color.border_subtle, 12f)
        findViewById<View>(R.id.subcardLastSeen).background =
            UiKit.roundedBox(this, R.color.bg_subcard, R.color.border_subtle, 12f)

        statusBadgeBg = UiKit.pill(this, R.color.status_offline_bg)
        tvStatusBadge.background = statusBadgeBg
        statusDotDrawable = UiKit.statusDot(this, getColor(R.color.status_offline_fg))
        tvStatusBadge.setCompoundDrawablesRelativeWithIntrinsicBounds(statusDotDrawable, null, null, null)

        btnRefresh.background = UiKit.rippleSolid(this, R.color.btn_primary, R.color.ripple_light, 14f)
        findViewById<ImageView>(R.id.ivRefreshIcon).setImageDrawable(UiKit.iconRefresh(this))

        btnLock.background = UiKit.rippleSolid(this, R.color.btn_lock, R.color.ripple_light, 14f)
        findViewById<ImageView>(R.id.ivLockIcon).setImageDrawable(UiKit.iconLock(this))

        btnSleep.background = UiKit.rippleSolid(this, R.color.btn_sleep, R.color.ripple_light, 14f)
        findViewById<ImageView>(R.id.ivSleepIcon).setImageDrawable(UiKit.iconSleep(this))
    }

    override fun onStart() {
        super.onStart()
        if (!config.isConfigured || activeDialog?.isShowing == true) return
        val now = SystemClock.elapsedRealtime()
        if (lastRefreshElapsed == 0L || now - lastRefreshElapsed >= AUTO_REFRESH_COOLDOWN_MS) {
            fetchStatus(manual = false)
        }
    }

    override fun onStop() {
        super.onStop()
        // 切后台立刻中止一切在途网络请求（包含配置页测试），确保后台零射频挂起
        if (currentTask != null) {
            cancelPendingRequest()
        }
        onCancelDialogTest?.invoke()
        if (isRequestInFlight) {
            setBusy(busy = false, label = "刷新电脑状态")
            setActionButtonsEnabled(lastLockEnabled, lastSleepEnabled)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        dismissDialog()
        cancelPendingRequest()
        mainHandler.removeCallbacksAndMessages(null)
        worker.shutdownNow()
    }

    private fun dismissDialog() {
        onCancelDialogTest = null
        activeDialog?.takeIf { it.isShowing }?.dismiss()
        activeDialog = null
    }

    private fun cancelPendingRequest() {
        requestSeq.incrementAndGet()
        currentTask?.cancel(true)
        currentTask = null
        relayClient.cancelActive()
    }

    private fun runAsync(task: () -> Unit) {
        if (worker.isShutdown) return
        currentTask = runCatching { worker.submit(task) }.getOrNull()
    }

    private fun hasInternetCapability(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun formatEpoch(epochSec: Long): String =
        Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault()).format(TIME_FMT)

    private fun nowTimeText(): String =
        Instant.now().atZone(ZoneId.systemDefault()).format(TIME_FMT)

    private fun formatOfflineElapsed(secSince: Long): String {
        val totalMins = maxOf(1L, secSince / 60L)
        return if (totalMins >= 60L) {
            val hours = totalMins / 60L
            val mins = totalMins % 60L
            if (mins > 0L) "已超过 ${hours} 小时 ${mins} 分钟未收到心跳"
            else "已超过 ${hours} 小时未收到心跳"
        } else {
            "已超过 ${totalMins} 分钟未收到心跳"
        }
    }

    private fun renderInitialState() {
        if (config.isConfigured) {
            applyBadge("准备就绪", R.color.status_offline_bg, R.color.status_offline_fg)
            tvStatusTitle.text = "正在获取状态..."
            tvStatusTitle.setTextColor(getColor(R.color.text_primary))
            tvStatusDetail.text = "正在连接中继服务查询电脑状态"
        } else {
            applyBadge("待配置", R.color.status_offline_bg, R.color.status_offline_fg)
            tvHostSubtitle.text = "尚未连接主机"
            tvSyncTime.text = "未同步"
            tvStatusTitle.text = "未配置服务器"
            tvStatusTitle.setTextColor(getColor(R.color.text_primary))
            tvStatusDetail.text = "点击右上角配置中继地址与密钥"
            tvTodayTime.text = "--"
            tvLastSeen.text = "--"
            tvLastAck.text = "最近指令：暂无"
        }
    }

    private fun showConfigDialog() {
        dismissDialog()

        val contentView = layoutInflater.inflate(R.layout.dialog_config, null)
        val etUrl = contentView.findViewById<EditText>(R.id.etUrl)
        val etToken = contentView.findViewById<EditText>(R.id.etToken)
        val cbShowToken = contentView.findViewById<CheckBox>(R.id.cbShowToken)
        val tvTestResult = contentView.findViewById<TextView>(R.id.tvTestResult)

        val testResultBg = UiKit.roundedBox(this, R.color.bg_subcard, R.color.border_subtle, 12f)
        etUrl.background = UiKit.roundedBox(this, R.color.bg_input, R.color.border_card, 10f)
        etToken.background = UiKit.roundedBox(this, R.color.bg_input, R.color.border_card, 10f)
        tvTestResult.background = testResultBg

        etUrl.setText(config.url)
        etToken.setText(config.token)
        cbShowToken.setOnCheckedChangeListener { _, checked ->
            etToken.inputType = if (checked) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            etToken.setSelection(etToken.text.length)
        }

        fun showFeedback(message: String, bgColorRes: Int, fgColorRes: Int) {
            tvTestResult.visibility = View.VISIBLE
            tvTestResult.text = message
            tvTestResult.setTextColor(getColor(fgColorRes))
            testResultBg.setColor(getColor(bgColorRes))
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("服务器配置")
            .setView(contentView)
            .setNeutralButton("测试连接", null)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .create()

        var isTesting = false

        dialog.setOnShowListener {
            val btnTest = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            val btnSave = dialog.getButton(AlertDialog.BUTTON_POSITIVE)

            fun resetTestUi() {
                if (!isTesting) return
                isTesting = false
                btnTest.isEnabled = true
                btnSave.isEnabled = true
                btnTest.text = "测试连接"
            }

            onCancelDialogTest = {
                if (isTesting) {
                    resetTestUi()
                    showFeedback("已取消测试", R.color.bg_subcard, R.color.text_secondary)
                }
            }

            btnTest.setOnClickListener {
                if (isTesting) return@setOnClickListener

                val url = RelayConfig.normalizeUrl(etUrl.text.toString())
                val token = etToken.text.toString().trim()
                if (url != etUrl.text.toString().trim()) {
                    etUrl.setText(url)
                }

                val err = RelayConfig.validate(url, token)
                if (err != null) {
                    showFeedback("✗ $err", R.color.status_error_bg, R.color.status_error_fg)
                    return@setOnClickListener
                }
                if (!hasInternetCapability()) {
                    showFeedback("✗ 当前无可用网络连接", R.color.status_error_bg, R.color.status_error_fg)
                    return@setOnClickListener
                }

                isTesting = true
                btnTest.isEnabled = false
                btnSave.isEnabled = false
                btnTest.text = "测试中..."
                showFeedback("正在连接 $url ...", R.color.bg_subcard, R.color.text_secondary)

                cancelPendingRequest()
                val seq = requestSeq.incrementAndGet()

                runAsync {
                    val result = relayClient.fetchStatus(url, token)
                    mainHandler.post {
                        if (isFinishing || isDestroyed || !dialog.isShowing || seq != requestSeq.get()) {
                            return@post
                        }

                        currentTask = null
                        resetTestUi()

                        when (result) {
                            is ApiResult.Success -> {
                                val snap = result.data
                                val statusText = when (snap.effectiveStatus) {
                                    EffectiveStatus.ACTIVE -> "运行中（未锁屏）"
                                    EffectiveStatus.LOCKED -> "已锁屏"
                                    EffectiveStatus.SLEEPING -> "已睡眠"
                                    EffectiveStatus.OFFLINE -> "离线"
                                }
                                showFeedback(
                                    "✓ 连接成功（${result.elapsedMs}ms）\n主机：${snap.hostname} · 状态：$statusText",
                                    R.color.status_locked_bg,
                                    R.color.status_locked_fg
                                )
                            }
                            is ApiResult.Unauthorized -> {
                                showFeedback(
                                    "✗ 密钥错误（HTTP 401），请核对 RELAY_TOKEN",
                                    R.color.status_error_bg,
                                    R.color.status_error_fg
                                )
                            }
                            is ApiResult.RateLimited -> {
                                showFeedback(
                                    "✗ 鉴权失败次数过多已限流，请约 ${result.retryAfterSec} 秒后重试",
                                    R.color.status_error_bg,
                                    R.color.status_error_fg
                                )
                            }
                            is ApiResult.Failure -> {
                                showFeedback(
                                    "✗ ${result.title}：${result.detail}",
                                    R.color.status_error_bg,
                                    R.color.status_error_fg
                                )
                            }
                        }
                    }
                }
            }

            btnSave.setOnClickListener {
                val url = RelayConfig.normalizeUrl(etUrl.text.toString())
                val token = etToken.text.toString().trim()

                if (url.isNotEmpty() || token.isNotEmpty()) {
                    val err = RelayConfig.validate(url, token)
                    if (err != null) {
                        showFeedback("✗ $err", R.color.status_error_bg, R.color.status_error_fg)
                        return@setOnClickListener
                    }
                }

                config = RelayConfig(url, token)
                RelayConfig.save(this, config)

                cancelPendingRequest()
                setBusy(busy = false, label = "刷新电脑状态")
                lastLockEnabled = false
                lastSleepEnabled = false
                lastRefreshElapsed = 0L
                setActionButtonsEnabled(false, false)

                dialog.dismiss()
                if (!config.isConfigured) {
                    renderInitialState()
                    Toast.makeText(this, "配置已清空", Toast.LENGTH_SHORT).show()
                } else {
                    fetchStatus(manual = true)
                }
            }
        }

        dialog.setOnDismissListener {
            onCancelDialogTest = null
            if (isTesting) cancelPendingRequest()
            if (activeDialog === dialog) activeDialog = null
        }

        activeDialog = dialog
        dialog.show()
    }

    private fun fetchStatus(manual: Boolean) {
        if (isRequestInFlight) return

        if (!config.isConfigured) {
            if (manual) showConfigDialog()
            return
        }

        val err = RelayConfig.validate(config.url, config.token)
        if (err != null) {
            renderError("配置异常", "配置无效", err)
            return
        }

        if (!hasInternetCapability()) {
            renderError("无网络", "当前离线", "请检查手机 Wi-Fi 或移动数据连接")
            return
        }

        val seq = requestSeq.incrementAndGet()
        setBusy(busy = true, label = "正在刷新...")

        val targetUrl = config.url
        val targetToken = config.token

        runAsync {
            val result = relayClient.fetchStatus(targetUrl, targetToken)
            mainHandler.post {
                if (isFinishing || isDestroyed || seq != requestSeq.get()) return@post

                currentTask = null
                setBusy(busy = false, label = "刷新电脑状态")

                when (result) {
                    is ApiResult.Success -> {
                        lastRefreshElapsed = SystemClock.elapsedRealtime()
                        renderSnapshot(result.data)
                    }
                    is ApiResult.Unauthorized -> {
                        // 密钥错误时也进入冷却，防止反复切前台触发服务端 429 封禁
                        lastRefreshElapsed = SystemClock.elapsedRealtime()
                        renderError("鉴权失败", "密钥错误", "请点击右上角重新核对访问密钥")
                    }
                    is ApiResult.RateLimited -> {
                        lastRefreshElapsed = SystemClock.elapsedRealtime()
                        renderError("已限流", "鉴权失败过多", "请核对密钥，约 ${result.retryAfterSec} 秒后重试")
                    }
                    is ApiResult.Failure -> {
                        renderError("连接异常", result.title, result.detail)
                    }
                }
            }
        }
    }

    private fun renderSnapshot(snap: StatusSnapshot) {
        tvHostSubtitle.text = "目标主机：${snap.hostname}"
        tvSyncTime.text = "更新于 ${nowTimeText()}"

        when (snap.effectiveStatus) {
            EffectiveStatus.ACTIVE -> {
                applyBadge("在线 · 未锁屏", R.color.status_active_bg, R.color.status_active_fg)
                tvStatusTitle.text = "运行中（未锁屏）"
                tvStatusTitle.setTextColor(getColor(R.color.status_active_fg))
                tvStatusDetail.text = "电脑当前处于解锁桌面状态"
            }
            EffectiveStatus.LOCKED -> {
                applyBadge("在线 · 已保护", R.color.status_locked_bg, R.color.status_locked_fg)
                tvStatusTitle.text = "已锁屏"
                tvStatusTitle.setTextColor(getColor(R.color.status_locked_fg))
                tvStatusDetail.text = "屏幕已锁定，可按需远程进入睡眠"
            }
            EffectiveStatus.SLEEPING -> {
                applyBadge("低功耗待机", R.color.status_sleeping_bg, R.color.status_sleeping_fg)
                tvStatusTitle.text = "已睡眠"
                tvStatusTitle.setTextColor(getColor(R.color.status_sleeping_fg))
                tvStatusDetail.text = "电脑已进入睡眠状态，无需额外操作"
            }
            EffectiveStatus.OFFLINE -> {
                applyBadge("未在线", R.color.status_offline_bg, R.color.status_offline_fg)
                tvStatusTitle.text = "已关机或离线"
                tvStatusTitle.setTextColor(getColor(R.color.text_secondary))
                tvStatusDetail.text = if (snap.lastSeenUnix > 0) {
                    formatOfflineElapsed(snap.secondsSinceSeen)
                } else {
                    "尚未收到该电脑的状态上报"
                }
            }
        }

        val hours = (snap.todaySeconds / 3600).toInt()
        val mins = ((snap.todaySeconds % 3600) / 60).toInt()
        tvTodayTime.text = if (hours > 0) {
            "${hours} 小时 ${String.format(Locale.US, "%02d", mins)} 分"
        } else {
            "${mins} 分钟"
        }

        tvLastSeen.text = if (snap.lastSeenUnix > 0) formatEpoch(snap.lastSeenUnix) else "暂无记录"

        tvLastAck.text = if (snap.lastAckMessage != null) {
            val timeStr = if (snap.lastAckUnix > 0) formatEpoch(snap.lastAckUnix) else "--:--:--"
            "最近指令：[$timeStr] ${snap.lastAckMessage}"
        } else {
            "最近指令：暂无"
        }

        lastLockEnabled = snap.online && snap.effectiveStatus == EffectiveStatus.ACTIVE
        lastSleepEnabled = snap.online
        setActionButtonsEnabled(lastLockEnabled, lastSleepEnabled)
    }

    private fun renderError(badge: String, title: String, detail: String) {
        applyBadge(badge, R.color.status_error_bg, R.color.status_error_fg)
        tvSyncTime.text = "失败于 ${nowTimeText()}"
        tvStatusTitle.text = title
        tvStatusTitle.setTextColor(getColor(R.color.status_error_fg))
        tvStatusDetail.text = detail
        lastLockEnabled = false
        lastSleepEnabled = false
        setActionButtonsEnabled(false, false)
    }

    private fun applyBadge(label: String, bgColorRes: Int, fgColorRes: Int) {
        val fgColor = getColor(fgColorRes)
        tvStatusBadge.text = label
        tvStatusBadge.setTextColor(fgColor)
        statusDotDrawable.setColor(fgColor)
        statusBadgeBg.setColor(getColor(bgColorRes))
    }

    private fun setBusy(busy: Boolean, label: String) {
        isRequestInFlight = busy
        btnRefresh.isEnabled = !busy
        btnRefresh.isClickable = !busy
        btnRefresh.alpha = if (busy) 0.6f else 1f
        tvRefreshText.text = label
        if (busy) {
            setActionButtonsEnabled(false, false)
        }
    }

    private fun setActionButtonsEnabled(lockEnabled: Boolean, sleepEnabled: Boolean) {
        btnLock.isEnabled = lockEnabled
        btnLock.isClickable = lockEnabled
        btnLock.alpha = if (lockEnabled) 1f else 0.42f

        btnSleep.isEnabled = sleepEnabled
        btnSleep.isClickable = sleepEnabled
        btnSleep.alpha = if (sleepEnabled) 1f else 0.42f
    }

    private fun confirmCommand(action: String, label: String) {
        if (isRequestInFlight) return
        dismissDialog()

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
        if (RelayConfig.validate(config.url, config.token) != null) return
        if (!hasInternetCapability()) {
            Toast.makeText(this, "当前无可用网络连接", Toast.LENGTH_SHORT).show()
            return
        }

        val seq = requestSeq.incrementAndGet()
        setBusy(busy = true, label = "正在发送指令...")

        val targetUrl = config.url
        val targetToken = config.token

        runAsync {
            val result = relayClient.sendCommand(targetUrl, targetToken, action)
            mainHandler.post {
                if (isFinishing || isDestroyed || seq != requestSeq.get()) return@post

                currentTask = null
                setBusy(busy = false, label = "刷新电脑状态")

                when (result) {
                    is ApiResult.Success -> {
                        lastLockEnabled = false
                        lastSleepEnabled = false
                        lastRefreshElapsed = 0L // 下次切回前台自动刷新核对结果
                        setActionButtonsEnabled(false, false)
                        tvStatusDetail.text = "已下发【$label】指令，请稍后点刷新确认结果"
                        Toast.makeText(this, "已发送【$label】指令", Toast.LENGTH_SHORT).show()
                    }
                    is ApiResult.Unauthorized -> {
                        setActionButtonsEnabled(lastLockEnabled, lastSleepEnabled)
                        Toast.makeText(this, "发送失败：访问密钥错误 (401)", Toast.LENGTH_LONG).show()
                    }
                    is ApiResult.RateLimited -> {
                        setActionButtonsEnabled(lastLockEnabled, lastSleepEnabled)
                        Toast.makeText(this, "发送失败：已限流，请约 ${result.retryAfterSec} 秒后重试", Toast.LENGTH_LONG).show()
                    }
                    is ApiResult.Failure -> {
                        setActionButtonsEnabled(lastLockEnabled, lastSleepEnabled)
                        Toast.makeText(this, "${result.title}：${result.detail}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
}
