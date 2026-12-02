package com.zhiwei.qbot.bot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.zhiwei.qbot.core.Logs

/**
 * 常驻保活悬浮窗：折叠态是一颗小球，点开后是运行面板。
 *
 * 【保活原理（不要删掉这段，它是整个方案成立的前提）】
 * Android 12+ 的 Cached Apps Freezer 会把 cached 状态的后台进程整组 SIGSTOP 冻住。
 * 冻结后协程的 delay 不走、Handler 消息不执行、已经入队的 AlarmManager 广播也不处理，
 * PARTIAL_WAKE_LOCK / WifiLock 还"持有"着，但一行代码都跑不了 —— 心跳发不出去，
 * 服务端两个周期后踢连接，表现就是"前台没事、后台必断"。
 *
 * 而系统判定进程优先级的唯一硬依据是 oomAdj / importance：
 * 持有一个可见窗口，进程就会被标为 IMPORTANCE_PERCEPTIBLE，Freezer 只冻结 CACHED 及以下。
 * 所以这个窗口同时是「保活装置」和「状态面板」，不是为了好看才挂的。
 *
 * 【两种形态都保持可见】
 * 折叠态 54dp 圆球、展开态 248dp 面板，都是真实可见窗口，
 * 所以保活效果不依赖是否展开 —— 用户收起它，进程照样不会被冻结。
 */
object OverlayKeep {

    /** WindowManager 必须在有 Looper 的线程操作，统一回主线程 */
    private val main = Handler(Looper.getMainLooper())

    private var wm: WindowManager? = null
    private var host: OverlayHost? = null

    @Volatile
    private var attached = false

    /** 是否持有悬浮窗权限。Android 6 以下没有这个机制，按有权限处理 */
    fun canShow(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(context) else true
    }.getOrDefault(false)

    fun isAttached(): Boolean = attached

    fun start(context: Context) {
        val app = context.applicationContext
        main.post { attach(app) }
    }

    private fun attach(app: Context) {
        if (attached) return
        if (!canShow(app)) {
            Logs.w("保活悬浮窗：没有悬浮窗权限，跳过（后台仍会被系统冻结）")
            return
        }
        runCatching {
            val manager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val v = OverlayHost(app)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 24
                y = 240
                setTitle("zhiwei:qbot:keepalive")
            }
            manager.addView(v, params)
            wm = manager
            host = v
            attached = true
            Logs.i("保活悬浮窗已挂载：进程已钉在可感知级别，后台冻结对它无效")
        }.onFailure { Logs.e("保活悬浮窗添加失败：${it.message}") }
    }

    fun stop() {
        main.post { detach() }
    }

    private fun detach() {
        val v = host
        val m = wm
        host = null
        wm = null
        attached = false
        if (v != null && m != null) {
            v.release()
            runCatching { m.removeViewImmediate(v) }
                .onFailure { Logs.w("保活悬浮窗移除失败：${it.message}") }
            Logs.i("保活悬浮窗已移除")
        }
    }

    /** 展开/收起，供外部（例如通知栏动作）调用 */
    fun toggle() {
        main.post { host?.toggleExpanded() }
    }
}

/**
 * 悬浮窗根容器：自己画内容、自己处理拖动与展开动画。
 *
 * 用纯 View 而不是 ComposeView 的原因：
 * 悬浮窗要常驻，Compose 需要一个带 LifecycleOwner / SavedStateRegistry 的宿主持有
 * ComposeView 才不会在配置变化后崩；为一个面板搭整套宿主不划算，
 * 而这套面板只有几个圆角矩形和文字，用 Canvas 画更确定、更省内存。
 */
private class OverlayHost(
    context: Context
) : FrameLayout(context) {
    private var expanded = false
    private val ball: BallView
    private val panel: PanelView
    /** 当前显示的视图；切换时做动画 */
    private var current: View
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    init {
        setBackgroundColor(0x00000000)
        ball = BallView(context)
        panel = PanelView(context, onCollapse = { setExpanded(false) })
        current = ball
        addView(ball, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        ball.setOnTouchListener { _, e -> handleBallTouch(e) }
    }
    fun toggleExpanded() = setExpanded(!expanded)
    fun release() {
        // 面板可能一次都没展开过（从未 addView），onDetachedFromWindow 不会触发，
        // 必须显式退订，否则 Runtime 会一直持有这个已丢弃的 View。
        panel.release()
    }

    private fun setExpanded(on: Boolean) {
        if (expanded == on) return
        expanded = on
        val from = current
        val to: View = if (on) panel else ball
        current = to
        if (to.parent == null) {
            addView(to, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        // 窗口是 WRAP_CONTENT：形态一换尺寸就变，靠近屏幕右下角时会被裁掉，
        // 所以每次切换都把窗口位置夹回安全区（圆球在角落点开面板是最常见的场景）。
        clampWindowToScreen()
        to.alpha = 0f
        to.scaleX = if (on) 0.80f else 1.15f
        to.scaleY = if (on) 0.80f else 1.15f
        to.pivotX = if (on) 0f else to.width / 2f
        to.pivotY = if (on) 0f else to.height / 2f

        to.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(if (on) 210L else 150L)
            .start()

        from.animate()
            .alpha(0f)
            .scaleX(if (on) 0.72f else 1f)
            .scaleY(if (on) 0.72f else 1f)
            .setDuration(if (on) 130L else 110L)
            .withEndAction {
                // withEndAction 里必须再判一次：用户可能在动画中途又点了回去
                if (from !== current) removeView(from)
            }
            .start()

        if (on) panel.startTicking() else panel.stopTicking()
    }

    /**
     * 拖动 + 点击的区分。
     *
     * 关键点：**返回值必须始终是 true**。拖动后若返回 false，
     * 系统会判这次手势"未消费"，后续 MOVE 不再送到这里，球就拖不动了。
     */
    private fun handleBallTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.rawX
                lastY = e.rawY
                downX = e.rawX
                downY = e.rawY
                ball.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.rawX - lastX
                val dy = e.rawY - lastY
                if (dx != 0f || dy != 0f) {
                    moveBy(dx.toInt(), dy.toInt())
                    lastX = e.rawX
                    lastY = e.rawY
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                ball.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                // 位移小于阈值才算点击，否则拖两下就误展开
                val moved = Math.abs(e.rawX - downX) > 12 || Math.abs(e.rawY - downY) > 12
                if (!moved && e.actionMasked == MotionEvent.ACTION_UP) {
                    setExpanded(true)
                }
            }
        }
        return true
    }

    private fun moveBy(dx: Int, dy: Int) {
        shift(dx, dy)
    }
    /** 只对 x/y 做增量偏移，并把结果夹在屏幕内 */
    private fun shift(dx: Int, dy: Int) {
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val lp = layoutParams as? WindowManager.LayoutParams ?: return
        // 夹在屏幕内：FLAG_LAYOUT_NO_LIMITS 下系统不管越界，拖出去就再也拖不回来了
        val dm = resources.displayMetrics
        val maxX = (dm.widthPixels - width).coerceAtLeast(0)
        val maxY = (dm.heightPixels - height).coerceAtLeast(0)
        lp.x = (lp.x + dx).coerceIn(0, maxX)
        lp.y = (lp.y + dy).coerceIn(0, maxY)
        runCatching { manager.updateViewLayout(this, lp) }
    }
    /**
     * 形态切换后按新尺寸把窗口夹回屏幕。
     * 依赖 getWidth 拿不到未测量视图的真实尺寸，所以直接用两种形态的固定尺寸算。
     */
    private fun clampWindowToScreen() {
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val lp = layoutParams as? WindowManager.LayoutParams ?: return
        val dm = resources.displayMetrics
        val targetW = if (expanded) panel.widthPx else ball.ballSize
        val targetH = if (expanded) panel.heightPx else ball.ballSize
        val nx = lp.x.coerceIn(0, (dm.widthPixels - targetW).coerceAtLeast(0))
        val ny = lp.y.coerceIn(0, (dm.heightPixels - targetH).coerceAtLeast(0))
        if (nx == lp.x && ny == lp.y) return
        lp.x = nx
        lp.y = ny
        runCatching { manager.updateViewLayout(this, lp) }
    }
}

/**
 * 折叠态：一颗圆球，中间两只会随状态变色的小眼睛。
 *
 * 「可见」这件事本身就是功能：用户能看见它、能拖它、能点它，
 * 而系统看见的是一个可见窗口 —— 进程因此拿不到 Cached 等级。
 */
private class BallView(context: Context) : View(context) {

    private val d = resources.displayMetrics.density
    val ballSize = (54 * d).toInt()

    private fun accentOf(state: Runtime.State): Int = when (state) {
        Runtime.State.ONLINE -> 0xFF5FD6FF.toInt()
        Runtime.State.CONNECTING, Runtime.State.RECONNECTING -> 0xFFFFC24B.toInt()
        Runtime.State.ERROR -> 0xFFFF6B7B.toInt()
        else -> 0xFF9B95B3.toInt()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(ballSize, ballSize)
    }

    override fun onDraw(canvas: Canvas) {
        val snap = Runtime.snap.value
        val online = snap.state == Runtime.State.ONLINE
        val accent = accentOf(snap.state)
        val cx = width / 2f
        val cy = height / 2f
        val r = width / 2f - 2 * d

        // 外发光：在线更亮，状态一眼可辨，不必读文字
        canvas.drawCircle(
            cx, cy, r + 1.5f * d,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = if (online) 3f * d else 1.5f * d
                color = accent
                alpha = if (online) 90 else 45
            }
        )

        canvas.drawCircle(cx, cy, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF161224.toInt() })

        canvas.drawCircle(
            cx, cy, r,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f * d
                color = accent
                alpha = if (online) 230 else 120
            }
        )

        // 两只眼睛
        val eye = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        val gap = r * 0.30f
        val eyeR = r * 0.17f
        canvas.drawCircle(cx - gap, cy, eyeR, eye)
        canvas.drawCircle(cx + gap, cy, eyeR, eye)
    }

    /**
     * 状态一变就重绘：球上的颜色必须实时反映在线与否。
     *
     * 必须在 attach/detach 成对注册/退订 —— 展开面板时球会被 removeView，
     * 收起时再 addView 回来；只在 init 注册一次的话，回来的球就是个死球，颜色永远不变。
     */
    private var cancel: (() -> Unit)? = null
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        cancel?.invoke()
        cancel = Runtime.addListener { post { invalidate() } }
    }
    override fun onDetachedFromWindow() {
        cancel?.invoke()
        cancel = null
        super.onDetachedFromWindow()
    }
}

/**
 * 展开态：运行面板。
 *
 * 内容克制在「一眼判断好不好」的范围内：状态、收/发/失败、静默时长、重连/收起。
 * 不放设置项 —— 那是应用本体的活。
 */
private class PanelView(
    context: Context,
    private val onCollapse: () -> Unit
) : View(context) {

    private val d = resources.displayMetrics.density
    val widthPx = (248 * d).toInt()
    val heightPx = (188 * d).toInt()

    /** 三个可点区域：右上角 X、重连、收起。坐标在 onDraw 里算 */
    private val hit = Array(3) { RectF() }
    private var ticker: Runnable? = null
    /**
     * 状态一变就重绘，与 500ms 计时器互补。
     *
     * 成对写在 attach/detach：面板会随展开/收起反复 addView/removeView，
     * 只在 init 注册一次的话，第二次展开回来就再也不刷新了。
     */
    private var cancel: (() -> Unit)? = null
    private fun accentOf(state: Runtime.State): Int = when (state) {
        Runtime.State.ONLINE -> 0xFF5FD6FF.toInt()
        Runtime.State.CONNECTING, Runtime.State.RECONNECTING -> 0xFFFFC24B.toInt()
        Runtime.State.ERROR -> 0xFFFF6B7B.toInt()
        else -> 0xFF9B95B3.toInt()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(widthPx, heightPx)
    }

    fun startTicking() {
        stopTicking()
        val r = object : Runnable {
            override fun run() {
                invalidate()
                postDelayed(this, 500)
            }
        }
        ticker = r
        post(r)
    }

    fun stopTicking() {
        ticker?.let { removeCallbacks(it) }
        ticker = null
    }
    /**
     * 外部强制释放：面板可能从未 attach 过（用户没点开就退服务），
     * 那种情况下 onDetachedFromWindow 不会来，这里主动退订。
     */
    fun release() {
        stopTicking()
        canceled = true
        cancel?.invoke()
        cancel = null
    }
    private var canceled = false
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (canceled) return
        cancel?.invoke()
        cancel = Runtime.addListener { post { invalidate() } }
    }
    override fun onDetachedFromWindow() {
        // removeView 只是暂时移出（收起），不是销毁：退订即可，canceled 保持 false，
        // 下次 addView 回来时 onAttachedToWindow 会重新注册。
        cancel?.invoke()
        cancel = null
        stopTicking()
        super.onDetachedFromWindow()
    }
    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = 14 * d
        val radius = 18 * d

        canvas.drawRoundRect(
            0f, 0f, w, h, radius, radius,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF0151023.toInt() }
        )
        canvas.drawRoundRect(
            0f, 0f, w, h, radius, radius,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.2f * d
                color = 0xFF2E2743.toInt()
            }
        )

        val snap = Runtime.snap.value
        val accent = accentOf(snap.state)

        var y = pad + 4 * d

        // 标题行：状态点 + 名字
        canvas.drawCircle(
            pad + 4 * d, y + 5 * d, 4 * d,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        )
        canvas.drawText(
            snap.botName.ifBlank { "知微" }, pad + 14 * d, y + 9 * d,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFF4F2FA.toInt()
                textSize = 13 * d
                isFakeBoldText = true
            }
        )

        // 右上角 X：收起回小球（不是销毁窗口）
        val xc = w - pad - 6 * d
        val xr = 5 * d
        val xPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF9B95B3.toInt()
            strokeWidth = 1.8f * d
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawLine(xc - xr, y + 5 * d - xr, xc + xr, y + 5 * d + xr, xPaint)
        canvas.drawLine(xc + xr, y + 5 * d - xr, xc - xr, y + 5 * d + xr, xPaint)
        hit[0].set(xc - 14 * d, y - 9 * d, xc + 14 * d, y + 19 * d)

        y += 26 * d

        // 状态 + 详情
        val stateText = when (snap.state) {
            Runtime.State.ONLINE -> "在线"
            Runtime.State.CONNECTING -> "连接中"
            Runtime.State.RECONNECTING -> "重连中"
            Runtime.State.ERROR -> "出错"
            Runtime.State.STOPPED -> "已停止"
        }
        canvas.drawText(
            stateText, pad, y,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = accent
                textSize = 11 * d
                isFakeBoldText = true
            }
        )
        canvas.drawText(
            snap.detail.take(14), pad + 40 * d, y,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF9B95B3.toInt()
                textSize = 10 * d
            }
        )

        y += 18 * d

        // 三格数据
        val cellW = (w - pad * 2) / 3f
        val cells = listOf(
            "收到" to snap.received.toString(),
            "发送" to snap.sent.toString(),
            "失败" to snap.fails.toString()
        )
        cells.forEachIndexed { i, pair ->
            val cx = pad + cellW * i
            canvas.drawText(
                pair.first, cx, y,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFF67607E.toInt()
                    textSize = 9 * d
                }
            )
            canvas.drawText(
                pair.second, cx, y + 18 * d,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFF4F2FA.toInt()
                    textSize = 15 * d
                    isFakeBoldText = true
                }
            )
        }

        y += 34 * d

        // 静默/在线时长：最能反映"是不是假在线"
        val dur = if (snap.since > 0) (System.currentTimeMillis() - snap.since) / 1000 else 0
        val durText = when (snap.state) {
            Runtime.State.ONLINE -> "已在线 ${fmt(dur)}"
            Runtime.State.STOPPED -> "服务未运行"
            else -> "${snap.detail.take(18)} · ${fmt(dur)}"
        }
        canvas.drawText(
            durText, pad, y,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF9B95B3.toInt()
                textSize = 10 * d
            }
        )

        y += 16 * d

        // 底部两个按钮
        val btnH = 28 * d
        val gap = 8 * d
        val btnW = (w - pad * 2 - gap) / 2f
        val reconnectRect = RectF(pad, y, pad + btnW, y + btnH)
        val collapseRect = RectF(pad + btnW + gap, y, w - pad, y + btnH)
        hit[1].set(reconnectRect)
        hit[2].set(collapseRect)

        canvas.drawRoundRect(
            reconnectRect, btnH / 2, btnH / 2,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF5C9D.toInt() }
        )
        canvas.drawRoundRect(
            collapseRect, btnH / 2, btnH / 2,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.2f * d
                color = 0xFF443A62.toInt()
            }
        )

        val btnText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11 * d
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        btnText.color = 0xFF12060D.toInt()
        canvas.drawText("重连", reconnectRect.centerX(), reconnectRect.centerY() + 4 * d, btnText)
        btnText.color = 0xFF9B95B3.toInt()
        canvas.drawText("收起", collapseRect.centerX(), collapseRect.centerY() + 4 * d, btnText)
    }

    private fun fmt(sec: Long): String = when {
        sec < 60 -> "${sec}s"
        sec < 3600 -> "${sec / 60}m${sec % 60}s"
        else -> "${sec / 3600}h${(sec % 3600) / 60}m"
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP) {
            val x = e.x
            val y = e.y
            when {
                hit[0].contains(x, y) -> onCollapse()
                hit[1].contains(x, y) -> BotService.reconnect(context)
                hit[2].contains(x, y) -> onCollapse()
            }
        }
        return true
    }
}
