package com.wow.mictv

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.wow.tv.local.LocalHttpServer
import com.wow.tv.mic.MicInfo
import com.wow.tv.mic.MicMixer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 大屏界面：一张二维码 + 在线手机麦的音量与电平。
 * 遥控器：上下选行，左右调值，OK 开关（每支麦的 OK 是静音）。
 */
class MainActivity : Activity() {

    private companion object {
        const val C_BG_TOP = 0xFF0B0F14.toInt()
        const val C_BG_BOTTOM = 0xFF101923.toInt()
        const val C_CARD = 0xFF151E29.toInt()
        const val C_CARD_FOCUS = 0xFF1D2B3A.toInt()
        const val C_LINE = 0xFF243244.toInt()
        const val C_LINE_FOCUS = 0xFF4FD1C5.toInt()
        const val C_TEXT = 0xFFE9F0F7.toInt()
        const val C_MUTED = 0xFF8CA0B5.toInt()
        const val C_ACCENT = 0xFF4FD1C5.toInt()
        const val C_WARN = 0xFFFFBF47.toInt()
        const val C_RED = 0xFFFF6B7A.toInt()
    }

    private var scale = 1f
    private fun u(v: Int): Int = (v * scale).roundToInt().coerceAtLeast(1)

    private val handler = Handler(Looper.getMainLooper())

    // 右侧状态
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var countText: TextView
    private lateinit var listBox: LinearLayout

    // 左侧
    private lateinit var qrImage: ImageView
    private lateinit var qrCard: FrameLayout
    private lateinit var webValue: TextView
    private lateinit var appValue: TextView

    // 设置
    private lateinit var volumeValue: TextView
    private lateinit var reverbValue: TextView
    private lateinit var bootValue: TextView
    private lateinit var openValue: TextView

    private val micRows = LinkedHashMap<String, MicRow>()
    private var lastMicKey: List<Triple<String, String, String>> = emptyList()
    private var listBuilt = false
    private var lastQr = ""
    private var lastEngine: Any? = null

    private class MicRow(
        val root: LinearLayout,
        val name: TextView,
        val meta: TextView,
        val meter: LevelMeter,
        val level: TextView,
        val mute: TextView,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawable(GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(C_BG_TOP, C_BG_BOTTOM)))
        goFullscreen()
        scale = resources.displayMetrics.heightPixels / 1080f
        setContentView(buildRoot())
        handler.post(tick)
    }

    override fun onResume() {
        super.onResume()
        goFullscreen()
        // 打开界面就意味着“要工作”：清掉手动停止的标记并确保服务在跑
        val p = Prefs(this)
        p.userStopped = false
        MicService.start(this)
        handler.postDelayed({ refresh() }, 300)
    }

    /** 返回键统一在 Activity 层收口：焦点在任何一行（含麦克风行/音量/混响）都能退出界面。 */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) finish()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun goFullscreen() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    // ---------------------------------------------------------------- 界面搭建

    private fun buildRoot(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(u(56), u(44), u(56), u(40))
        }
        root.addView(buildLeft(), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(buildRight(), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.12f)
            .apply { marginStart = u(48) })
        return root
    }

    private fun buildLeft(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // 图标 + 两行标题：图标圆形、在左侧上下居中，两行文字左对齐到「电视话筒」的左边
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(RoundIconView(this), LinearLayout.LayoutParams(u(96), u(96)))
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(22), 0, 0, 0)
        }
        titles.addView(text("电视话筒", 46, C_TEXT, bold = true))
        titles.addView(text("手机说话，电视发声。", 32, C_MUTED).apply { setPadding(0, u(8), 0, 0) })
        head.addView(titles, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = u(30)
        })

        // 中间：上方“扫码使用：”左对齐，二维码居中；整体在左侧剩余空间里上下居中
        col.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        val qrSize = (resources.displayMetrics.heightPixels * 0.42f).toInt()
        col.addView(text("扫码使用：", 26, C_TEXT), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // 一个空行的间距
        col.addView(View(this), LinearLayout.LayoutParams(1, u(28)))

        qrCard = FrameLayout(this).apply {
            background = round(0xFFFFFFFF.toInt(), u(20).toFloat())
            setPadding(u(18), u(18), u(18), u(18))
        }
        qrImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        qrCard.addView(qrImage, FrameLayout.LayoutParams(qrSize, qrSize))
        val qrWrap = FrameLayout(this).apply { addView(qrCard) }
        col.addView(qrWrap, LinearLayout.LayoutParams(qrSize + u(36), qrSize + u(36)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })

        col.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        // 地址卡片
        val addr = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = round(C_CARD, u(18).toFloat(), C_LINE)
            setPadding(u(22), u(18), u(22), u(18))
        }
        addr.addView(text("网页话筒（推荐）", 18, C_MUTED))
        webValue = text("正在启动…", 22, C_TEXT, mono = true).apply { setPadding(0, u(4), 0, u(14)) }
        addr.addView(webValue)
        addr.addView(text("安卓 App / 原生协议", 18, C_MUTED))
        appValue = text("正在启动…", 22, C_TEXT, mono = true).apply { setPadding(0, u(4), 0, 0) }
        addr.addView(appValue)
        col.addView(addr, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return col
    }

    private fun buildRight(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val status = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = round(C_CARD, u(18).toFloat(), C_LINE)
            setPadding(u(22), u(16), u(22), u(16))
            isFocusable = true
            isFocusableInTouchMode = true
            background = focusCard()
        }
        statusDot = View(this).apply { background = circle(C_ACCENT, u(12)) }
        status.addView(statusDot, LinearLayout.LayoutParams(u(12), u(12)))
        statusText = text("正在连接服务…", 26, C_TEXT, bold = true).apply { setPadding(u(14), 0, 0, 0) }
        status.addView(statusText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        countText = text("0 支麦", 22, C_MUTED)
        status.addView(countText)
        status.setOnKeyListener { _, code, e -> keyAction(e, code) { startServiceAgain() } }
        status.setOnClickListener { startServiceAgain() }
        col.addView(text("服务状态", 22, C_MUTED).apply { setPadding(u(6), 0, 0, u(10)) })
        col.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(text("话筒连接", 22, C_MUTED).apply {
            setPadding(u(6), u(26), 0, u(10))
        })

        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(listBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        col.addView(text("功能设置", 22, C_MUTED).apply { setPadding(u(6), u(24), 0, u(10)) })
        col.addView(buildSettings(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return col
    }

    private fun buildSettings(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = round(C_CARD, u(18).toFloat(), C_LINE)
            setPadding(u(10), u(10), u(10), u(10))
        }
        val p = Prefs(this)

        val volume = settingRow("麦克总音量设置", "${p.volume}%")
        volumeValue = volume.second
        volume.first.setOnKeyListener { _, code, e ->
            keyStep(e, code, onLeft = {
                p.volume = p.volume - 5
                applyVolume(p)
            }, onRight = {
                p.volume = p.volume + 5
                applyVolume(p)
            })
        }

        val reverb = settingRow("混响开关调大小", reverbName(p.reverb))
        reverbValue = reverb.second
        reverb.first.setOnKeyListener { _, code, e ->
            keyStep(e, code, onLeft = { cycleReverb(-1) }, onRight = { cycleReverb(1) })
        }

        val boot = settingRow("开机自启保后台", if (p.autoStart) "开" else "关")
        bootValue = boot.second
        boot.first.setOnKeyListener { _, code, e ->
            keyAction(e, code) { toggleAutoStart(boot.first) }
        }
        boot.first.setOnClickListener { toggleAutoStart(boot.first) }

        val openUi = settingRow("开机打开本界面", if (p.openUiOnBoot) "开" else "关")
        openValue = openUi.second
        openUi.first.setOnKeyListener { _, code, e ->
            keyAction(e, code) {
                p.openUiOnBoot = !p.openUiOnBoot
                openValue.text = if (p.openUiOnBoot) "开" else "关"
                flash(openUi.first)
            }
        }
        openUi.first.setOnClickListener {
            p.openUiOnBoot = !p.openUiOnBoot
            openValue.text = if (p.openUiOnBoot) "开" else "关"
            flash(openUi.first)
        }

        val rows = listOf(volume, reverb, boot, openUi)
        rows.forEachIndexed { i, row ->
            box.addView(row.first, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { if (i < rows.size - 1) bottomMargin = u(10) })
        }
        return box
    }

    private fun settingRow(title: String, value: String): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(18), u(16), u(18), u(16))
            isFocusable = true
            isFocusableInTouchMode = true
            background = focusCard(radius = u(12).toFloat())
        }
        val name = text(title, 22, C_TEXT)
        row.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val v = text(value, 24, C_ACCENT, bold = true)
        row.addView(v)
        return row to v
    }

    // ---------------------------------------------------------------- 手机麦列表

    private fun rebuildMics(list: List<MicInfo>) {
        val focusTag = currentFocus?.tag as? String
        micRows.clear()
        listBox.removeAllViews()

        if (list.isEmpty()) {
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                background = round(0x0DFFFFFF, u(18).toFloat(), C_LINE)
                setPadding(u(28), u(22), u(28), u(22))
            }
            empty.addView(text("等待连接…", 26, C_TEXT, bold = true))
            empty.addView(text("用手机扫左边的二维码，点「开始连接」。", 20, C_MUTED).apply {
                setPadding(0, u(10), 0, 0)
            })
            // 只占内容高度：下面留白由权重撑开，避免和下面的设置卡片贴边
            listBox.addView(empty, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = u(4); bottomMargin = u(20) })
            listBox.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
            return
        }

        for (m in list) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = focusCard()
                setPadding(u(22), u(16), u(22), u(14))
                isFocusable = true
                isFocusableInTouchMode = true
                tag = "mic:" + m.id
                setOnKeyListener { _, code, e ->
                    keyStep(e, code,
                        onLeft = { adjustMic(m.id, -5) },
                        onRight = { adjustMic(m.id, 5) })
                }
                setOnClickListener { toggleMute(m.id) }
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val name = text(m.name.ifBlank { "手机" }, 30, C_TEXT, bold = true)
            top.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val mute = text("", 20, C_WARN)
            top.addView(mute)
            row.addView(top)

            val second = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, u(12), 0, 0)
            }
            val meta = text(kindName(m.kind), 19, C_MUTED).apply {
                maxLines = 1
                isSingleLine = true
            }
            second.addView(meta, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginEnd = u(16) })
            val meter = LevelMeter(this@MainActivity)
            // 前面的小字是 wrap + 单行，先量好再让电平条吃掉剩下的宽度；
            // 音量数字只留够显示“100% / 静音”的固定宽度，避免它白占一大块。
            second.addView(meter, LinearLayout.LayoutParams(0, u(18), 1f).apply { marginEnd = u(16) })
            val level = text("100%", 22, C_ACCENT, bold = true).apply { gravity = Gravity.END }
            second.addView(level, LinearLayout.LayoutParams(u(78), ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(second)

            listBox.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = u(12) })
            micRows[m.id] = MicRow(row, name, meta, meter, level, mute)
        }

        if (list.size < 4) {
            listBox.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        }
    }

    private fun MicRow.refresh(engine: com.wow.tv.mic.MicEngine, m: MicInfo) {
        meter.setLevel(engine.readMeter(m.id) / 32768f)
        val muted = engine.isMuted(m.id)
        level.text = if (muted) "静音" else "${engine.levelOf(m.id)}%"
        level.setTextColor(if (muted) C_MUTED else C_ACCENT)
        mute.text = if (muted) "已静音" else ""
        meta.text = kindName(m.kind) + "·" + stateName(m.stats.state)
    }

    private fun kindName(kind: String) = when (kind) {
        "web" -> "网页话筒"
        "android" -> "安卓话筒"
        else -> "手机"
    }

    private fun stateName(state: String) = when (state) {
        "live" -> "正在说话"
        "silent" -> "在线"
        "muted" -> "手机端静音"
        "interrupted" -> "切到后台"
        "bad_rate" -> "采样率不支持"
        else -> "连接中"
    }

    // ---------------------------------------------------------------- 交互

    /** 只吃 ←→；其它键（尤其返回键）必须放行给 Activity，否则返回键会被吞掉。 */
    private fun keyStep(e: KeyEvent, code: Int, onLeft: () -> Unit, onRight: () -> Unit): Boolean {
        if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return false
        if (e.action != KeyEvent.ACTION_DOWN) return true
        if (code == KeyEvent.KEYCODE_DPAD_LEFT) onLeft() else onRight()
        return true
    }

    private fun keyAction(e: KeyEvent, code: Int, action: () -> Unit): Boolean {
        if (e.action != KeyEvent.ACTION_DOWN) return false
        return when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                action()
                true
            }
            else -> false
        }
    }

    private fun adjustMic(id: String, delta: Int) {
        val engine = MicRuntime.engine ?: return
        val v = (engine.levelOf(id) + delta).coerceIn(0, MicMixer.MAX_LEVEL)
        engine.setLevel(id, v, engine.isMuted(id))
        refresh()
    }

    private fun toggleMute(id: String) {
        val engine = MicRuntime.engine ?: return
        engine.setLevel(id, engine.levelOf(id), !engine.isMuted(id))
        refresh()
    }

    private fun applyVolume(p: Prefs) {
        volumeValue.text = "${p.volume}%"
        MicRuntime.engine?.applySettings(p.volume, p.reverb)
    }

    private fun cycleReverb(delta: Int) {
        val keys = listOf("off", "low", "mid", "high")
        val p = Prefs(this)
        val i = keys.indexOf(p.reverb).let { if (it < 0) 2 else it } + delta
        val next = keys[(i + keys.size) % keys.size]
        p.reverb = next
        reverbValue.text = reverbName(next)
        MicRuntime.engine?.applySettings(p.volume, next)
    }

    private fun reverbName(key: String) = when (key) {
        "off" -> "关"
        "low" -> "低"
        "high" -> "高"
        else -> "中"
    }

    private fun toggleAutoStart(row: View) {
        val p = Prefs(this)
        p.autoStart = !p.autoStart
        bootValue.text = if (p.autoStart) "开" else "关"
        val comp = ComponentName(this, BootReceiver::class.java)
        packageManager.setComponentEnabledSetting(
            comp,
            if (p.autoStart) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
        if (p.autoStart) startServiceAgain()
        flash(row)
    }

    private fun startServiceAgain() {
        Prefs(this).userStopped = false
        MicService.start(this)
    }

    private fun flash(v: View) {
        v.alpha = 0.5f
        v.animate().alpha(1f).setDuration(180).start()
    }

    // ---------------------------------------------------------------- 每秒刷新

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 400)
        }
    }

    private fun refresh() {
        val server = MicRuntime.server
        val engine = server?.engine
        val running = MicRuntime.alive && server != null && server.httpRunning

        if (engine !== lastEngine) {
            lastEngine = engine
            lastMicKey = emptyList()
            listBuilt = false
            micRows.clear()
            listBox.removeAllViews()
        }

        statusDot.background = circle(if (running) C_ACCENT else C_RED, u(12))
        statusText.text = when {
            running -> "服务已开启"
            else -> "服务未运行 · 按 OK 启动"
        }
        statusText.setTextColor(if (running) C_TEXT else C_WARN)

        val ip = LocalHttpServer.localLanIp()
        val webPort = server?.webPort ?: 0
        val httpPort = server?.androidPort ?: 0
        webValue.text = if (ip != null && webPort > 0) "https://$ip:$webPort" else "网页话筒未就绪"
        appValue.text = if (ip != null && httpPort > 0) "http://$ip:$httpPort" else "等待服务启动"

        val qrText = if (ip != null && webPort > 0) "https://$ip:$webPort/"
        else if (ip != null && httpPort > 0) "http://$ip:$httpPort/"
        else ""
        if (qrText != lastQr) {
            lastQr = qrText
            val bmp = if (qrText.isEmpty()) null else makeQr(qrText, 640)
            qrImage.setImageBitmap(bmp)
            qrImage.visibility = if (bmp == null) View.INVISIBLE else View.VISIBLE
        }

        val mics = engine?.mics() ?: emptyList()
        countText.text = if (mics.isEmpty()) "0 支麦" else "${mics.size} 支麦"

        val key = mics.map { Triple(it.id, it.name, it.kind) }
        // listBuilt：第一次也要建一次，否则“还没有手机连上”的空状态根本不会出现
        if (key != lastMicKey || !listBuilt) {
            lastMicKey = key
            listBuilt = true
            rebuildMics(mics)
            if (mics.isNotEmpty()) {
                listBox.post { micRows.values.firstOrNull()?.root?.requestFocus() }
            }
        }
        if (engine != null) {
            for (m in mics) micRows[m.id]?.refresh(engine, m)
        }

        val p = Prefs(this)
        if (!volumeValue.text.equals("${p.volume}%")) volumeValue.text = "${p.volume}%"
        reverbValue.text = reverbName(p.reverb)
        bootValue.text = if (p.autoStart) "开" else "关"
        openValue.text = if (p.openUiOnBoot) "开" else "关"
    }

    // ---------------------------------------------------------------- 小部件

    private fun text(s: String, sizePx: Int, color: Int, bold: Boolean = false, mono: Boolean = false): TextView =
        TextView(this).apply {
            text = s
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, u(sizePx).toFloat())
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            if (mono) typeface = Typeface.MONOSPACE
            includeFontPadding = false
        }

    private fun round(color: Int, radius: Float, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
            if (stroke != 0) setStroke(u(1), stroke)
        }

    private fun circle(color: Int, size: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setSize(size, size)
        }

    private fun focusCard(radius: Float = u(18).toFloat()): StateListDrawable {
        val focused = round(C_CARD_FOCUS, radius, C_LINE_FOCUS).apply { setStroke(u(2), C_LINE_FOCUS) }
        val normal = round(C_CARD, radius, C_LINE)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun makeQr(content: String, size: Int): Bitmap? = try {
        val hints = hashMapOf<EncodeHintType, Any>(
            EncodeHintType.MARGIN to 0,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        for (y in 0 until size) {
            for (x in 0 until size) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        bmp
    } catch (e: Exception) {
        null
    }

    /** 圆角矩形图标：用 clipPath 裁切，保证任何系统版本都是圆角（clipToOutline 在部分 ROM 上不生效）。 */
    private inner class RoundIconView(context: Context) : View(context) {
        private val icon: Drawable? = resources.getDrawable(R.drawable.app_icon, null)
        private var radius = 0f                // 圆形：每次绘制按短边的一半算
        private val path = Path()
        private val rect = RectF()
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = u(2).toFloat()
            color = C_LINE
        }

        override fun onDraw(canvas: Canvas) {
            if (width == 0 || height == 0) return
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            radius = minOf(width, height) / 2f
            path.reset()
            path.addRoundRect(rect, radius, radius, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(path)
            icon?.let {
                it.setBounds(0, 0, width, height)
                it.draw(canvas)
            }
            canvas.restore()
            rect.inset(border.strokeWidth / 2f, border.strokeWidth / 2f)
            canvas.drawRoundRect(rect, radius, radius, border)
        }
    }

    /** 电平条：22 段，绿 → 黄 → 红。 */
    private inner class LevelMeter(context: android.content.Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var level = 0f
        private val rect = RectF()

        fun setLevel(v: Float) {
            val nv = v.coerceIn(0f, 1f)
            if (abs(nv - level) < 0.02f) return
            level = nv
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val n = 22
            val w = width.toFloat()
            val h = height.toFloat()
            val gap = w * 0.012f
            val seg = (w - gap * (n - 1)) / n
            val lit = (sqrt(level) * n).roundToInt().coerceIn(0, n)
            for (i in 0 until n) {
                val left = i * (seg + gap)
                rect.set(left, 0f, left + seg, h)
                paint.color = if (i < lit) {
                    when {
                        i >= n - 3 -> C_RED
                        i >= n - 7 -> C_WARN
                        else -> C_ACCENT
                    }
                } else {
                    0xFF202B38.toInt()
                }
                canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
            }
        }
    }
}
