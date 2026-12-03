package com.zhiwei.qbot.bot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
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
 *
 * 【为什么主进程和 :guard 进程要挂不同的东西】
 * oomAdj 是**按进程**计算的：:guard 挂了窗口，主进程依然是 Cached。
 * 所以两个进程都得挂。但只有**主进程**该显示界面 —— :guard 只是保活，它和 UI 无关。
 * 早前两个进程都挂完整 UI，用户屏幕上就会出现两个可交互的悬浮窗（其中一个的数据永远是空的，
 * 因为 :guard 里没有 Runtime 状态）。现在按进程分流：
 * - 主进程：完整的小球 + 面板；
 * - :guard：1x1 全透明窗口，只保活、不显示、不可点。
 *
 * 【无障碍】
 * 面板必须是真实的 View 层级（TextView / Button），不能用 Canvas 手绘 ——
 * 手绘图元没有无障碍节点，TalkBack 触摸探索读不到任何内容，读屏用户等于用不了一个黑块。
 */
object OverlayKeep {
    /** WindowManager 必须在有 Looper 的线程操作，统一回主线程 */
    private val main = Handler(Looper.getMainLooper())

    private var wm: WindowManager? = null
    private var host: OverlayHost? = null
    private var ghost: View? = null

    @Volatile
    private var attached = false

    /**
     * 进程名。只在启动时算一次，之后复用 ——
     * Application.getProcessName 在 P 以下不存在，用 /proc/self/cmdline 兜底。
     */
    private fun processName(): String = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            android.app.Application.getProcessName().orEmpty()
        } else {
            java.io.File("/proc/self/cmdline").readText().trim('\u0000', '\n', ' ')
        }
    }.getOrDefault("")

    /** 是否主进程。:guard 的进程名是 "包名:guard"，主进程就等于包名 */
    private fun isMainProcess(context: Context): Boolean {
        val proc = processName()
        return proc.isEmpty() || proc == context.packageName
    }

    /** 是否持有悬浮窗权限。Android 6 以下没有这个机制，按有权限处理 */
    fun canShow(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(context) else true
    }.getOrDefault(false)

    fun isAttached(): Boolean = attached

    fun start(context: Context) {
        val app = context.applicationContext
        val ui = isMainProcess(app)
        val job = Runnable { if (ui) attach(app) else attachGhost(app) }
        // 已在主线程就直接干：onDestroy 里 post 出去的消息很可能永远不被处理
        if (Looper.myLooper() == Looper.getMainLooper()) job.run() else main.post(job)
    }

    /** :guard 进程专用：1x1 全透明，只为把该进程的 oomAdj 抬上去 */
    private fun attachGhost(app: Context) {
        if (ghost != null) return
        if (!canShow(app)) return
        runCatching {
            val manager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val v = View(app).apply {
                setBackgroundColor(Color.TRANSPARENT)
                // 不让它进无障碍树：它对用户没有任何意义，只会干扰读屏探索
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val params = WindowManager.LayoutParams(
                1, 1, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                // alpha 必须大于 0，否则系统按"不可见"处理，保活就失效了
                alpha = 0.01f
                setTitle("zhiwei:qbot:keepalive-ghost")
            }
            manager.addView(v, params)
            // 必须记住 manager：detach() 靠 wm 移除 ghost，
            // 上一版没赋值，:guard 进程里的隐形窗口永远删不掉（泄漏）。
            wm = manager
            ghost = v
            attached = true
            Logs.i("守护进程保活窗口已挂载（隐形，不显示界面）")
        }.onFailure { Logs.e("守护进程保活窗口添加失败：${it.message}") }
    }

    private fun attach(app: Context) {
        if (host != null) return
        if (!canShow(app)) {
            Logs.w("保活悬浮窗：没有悬浮窗权限，跳过（后台仍会被系统冻结）")
            return
        }
        runCatching {
            val manager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val v = OverlayHost(app)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                // 不加 FLAG_NOT_TOUCHABLE：这个窗口必须能点、能拖。
                // 也不加 FLAG_LAYOUT_NO_LIMITS：交给系统裁剪，比自己算边界可靠。
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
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

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    fun stop() {
        if (Looper.myLooper() == Looper.getMainLooper()) detach() else main.post { detach() }
    }

    private fun detach() {
        val v = host
        val m = wm
        val g = ghost
        host = null
        wm = null
        ghost = null
        attached = false
        if (v != null && m != null) {
            v.release()
            runCatching { m.removeViewImmediate(v) }
                .onFailure { Logs.w("保活悬浮窗移除失败：${it.message}") }
            Logs.i("保活悬浮窗已移除")
        }
        if (g != null && m != null) {
            runCatching { m.removeViewImmediate(g) }
        }
    }

    /** 展开/收起，供外部（例如通知栏动作）调用 */
    fun toggle() {
        if (Looper.myLooper() == Looper.getMainLooper()) host?.toggleExpanded()
        else main.post { host?.toggleExpanded() }
    }
}

/**
 * 悬浮窗根容器：负责形态切换与拖动。
 *
 * 内容本身用真实 View（TextView / 自定义按钮），不用 Canvas 手绘 ——
 * 手绘的图元对无障碍服务完全不可见，TalkBack 用户只能摸到一片空白。
 */
private class OverlayHost(
    context: Context
) : FrameLayout(context) {

    private var expanded = false
    private val ball: BallView
    private val panel: PanelView
    private var current: View
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    /** 面板拖动是否已成立：一旦判定为拖动，就吞掉后续事件，避免误触按钮 */
    private var dragging = false
    /** 手势是否起手在可点控件上：是则整段交给子 View，绝不拖动窗口 */
    private var downOnChild = false

    init {
        setBackgroundColor(Color.TRANSPARENT)
        ball = BallView(context)
        panel = PanelView(context, onCollapse = { setExpanded(false) })
        current = ball
        addView(ball, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        ball.setOnTouchListener { _, e -> handleTouch(e, ball, expandOnTap = true) }
        // 读屏双击触发的是 performClick，不会经过 OnTouchListener；
        // 缺这一行，TalkBack 用户点不动这颗球。
        ball.setOnClickListener { setExpanded(true) }
    }

    fun toggleExpanded() = setExpanded(!expanded)

    fun release() {
        panel.release()
    }

    /**
     * 面板拖动。
     *
     * 不能用 setOnTouchListener —— 那会**抢在子 View 之前消费事件**，
     * 面板里的「重连」「收起」「✕」就永远收不到点击了（上一版正是这个问题）。
     * 正确做法是覆写 dispatchTouchEvent：先看是不是落在可点控件上，
     * 不是才当作拖动处理。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (expanded) {
            val target = panel.hitChild(ev.x, ev.y)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = ev.rawX
                    lastY = ev.rawY
                    downX = ev.rawX
                    downY = ev.rawY
                    dragging = false
                    downOnChild = target != null
                    // 落在按钮上：放行给子 View。
                    // 落在空白处：必须自己吃掉并返回 true ——
                    // 返回 false 的话这个窗口就不再接收后续 MOVE，拖不动。
                    if (downOnChild) return super.dispatchTouchEvent(ev)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    // 起手在按钮上：整段手势都归子 View，不许中途变成拖动
                    if (downOnChild) return super.dispatchTouchEvent(ev)
                    val dx = ev.rawX - lastX
                    val dy = ev.rawY - lastY
                    val moved = Math.abs(ev.rawX - downX) > 12 || Math.abs(ev.rawY - downY) > 12
                    if (moved) dragging = true
                    if (dragging) {
                        moveBy(dx.toInt(), dy.toInt())
                        lastX = ev.rawX
                        lastY = ev.rawY
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDrag = dragging
                    dragging = false
                    downOnChild = false
                    if (wasDrag) return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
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
        if (on) {
            panel.startTicking()
            // 必须等一帧再播报：刚 addView 完还没测量布局，
            // 部分机型此时发无障碍事件会被丢掉
            panel.post { panel.announceState() }
        } else {
            panel.stopTicking()
        }
    }

    /**
     * 拖动 + 点击。
     *
     * 关键点：**返回值必须始终是 true**。拖动后若返回 false，
     * 系统会判这次手势"未消费"，后续 MOVE 不再送到这里，就拖不动了。
     */
    private fun handleTouch(e: MotionEvent, target: View, expandOnTap: Boolean): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.rawX
                lastY = e.rawY
                downX = e.rawX
                downY = e.rawY
                target.animate().scaleX(0.96f).scaleY(0.96f).setDuration(80).start()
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
                target.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                val moved = Math.abs(e.rawX - downX) > 12 || Math.abs(e.rawY - downY) > 12
                if (!moved && e.actionMasked == MotionEvent.ACTION_UP && expandOnTap) {
                    setExpanded(true)
                }
            }
        }
        return true
    }

    private fun moveBy(dx: Int, dy: Int) {
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val lp = layoutParams as? WindowManager.LayoutParams ?: return
        lp.x += dx
        lp.y += dy
        runCatching { manager.updateViewLayout(this, lp) }
    }

    /**
     * 形态切换后按新尺寸把窗口夹回屏幕。
     * getWidth 对未测量视图不可靠，所以直接用两种形态的固定尺寸算。
     */
    private fun clampWindowToScreen() {
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val lp = layoutParams as? WindowManager.LayoutParams ?: return
        val dm = resources.displayMetrics
        // 面板高度是 WRAP_CONTENT，量不出来；用屏幕高度兜底，宁可不动也不要算错
        val targetW = if (expanded) panel.panelWidth else ball.ballSize
        val targetH = if (expanded) 0 else ball.ballSize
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
        val eye = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        val gap = r * 0.30f
        val eyeR = r * 0.17f
        canvas.drawCircle(cx - gap, cy, eyeR, eye)
        canvas.drawCircle(cx + gap, cy, eyeR, eye)
    }

    /**
     * 状态一变就重绘。
     * 必须在 attach/detach 成对注册 —— 展开面板时球会被 removeView，
     * 收起时再 addView 回来；只在 init 注册一次的话，回来的球就是个死球。
     */
    private var cancel: (() -> Unit)? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        cancel?.invoke()
        cancel = Runtime.addListener {
            // 读屏描述也要跟着状态变，否则 TalkBack 永远念「已停止」。
            // 静止时不去改，避免每秒都甩一条无障碍事件打扰读屏。
            post { syncDesc(); invalidate() }
        }
        // 读屏：让球本身可被念出来，并告诉用户它是可点击的
        isClickable = true
        isFocusable = true
        syncDesc()
    }

    /** 描述只在文案真变时赋值 */
    private fun syncDesc() {
        val text = "知微机器人悬浮窗，${stateLabel()}，双击展开面板"
        if (contentDescription != text) contentDescription = text
    }

    override fun onDetachedFromWindow() {
        cancel?.invoke()
        cancel = null
        super.onDetachedFromWindow()
    }

    private fun stateLabel(): String = when (Runtime.snap.value.state) {
        Runtime.State.ONLINE -> "在线"
        Runtime.State.CONNECTING -> "连接中"
        Runtime.State.RECONNECTING -> "重连中"
        Runtime.State.ERROR -> "出错"
        Runtime.State.STOPPED -> "已停止"
    }
}

/**
 * 展开态：运行面板。
 *
 * 全部使用真实 View，提供无障碍语义。上一版是 Canvas 手绘，
 * TalkBack 触摸探索摸到的是一片空白 —— 对读屏用户而言这个面板根本不存在。
 */
private class PanelView(
    context: Context,
    private val onCollapse: () -> Unit
) : LinearLayout(context) {

    private val d = resources.displayMetrics.density
    /** 面板固定宽度。高度交给内容撑开（WRAP_CONTENT），不再硬编码 */
    val panelWidth = (280 * d).toInt()

    private val tvBadge: TextView
    private val tvName: TextView
    private val tvState: TextView
    private val tvDetail: TextView
    private val tvRecv: TextView
    private val tvSent: TextView
    private val tvFails: TextView
    private val tvDur: TextView
    private val btnClose: TextView
    private val btnReconnect: TextView
    private val btnCollapse: TextView

    private var ticker: Runnable? = null
    private var cancel: (() -> Unit)? = null
    private var canceled = false

    private fun accentOf(state: Runtime.State): Int = when (state) {
        Runtime.State.ONLINE -> 0xFF5FD6FF.toInt()
        Runtime.State.CONNECTING, Runtime.State.RECONNECTING -> 0xFFFFC24B.toInt()
        Runtime.State.ERROR -> 0xFFFF6B7B.toInt()
        else -> 0xFF9B95B3.toInt()
    }

    private fun label(size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        includeFontPadding = false
    }

    init {
        orientation = VERTICAL
        val pad = (16 * d).toInt()
        setPadding(pad, pad, pad, pad)
        background = GradientDrawable().apply {
            setColor(0xFA151023.toInt())
            cornerRadius = 18 * d
            setStroke((1.2f * d).toInt(), 0xFF3A3154.toInt())
        }

        // —— 标题行 ——
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvBadge = TextView(context).apply {
            text = "●"
            textSize = 13f
            setTextColor(0xFF5FD6FF.toInt())
            includeFontPadding = false
        }
        tvName = label(17f, 0xFFFFFFFF.toInt(), bold = true).apply { text = "知微" }
        val spacer = View(context).apply { layoutParams = LayoutParams(0, 1, 1f) }
        btnClose = TextView(context).apply {
            text = "✕"
            textSize = 18f
            setTextColor(0xFFC9C4DA.toInt())
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = "收起面板"
            setOnClickListener { onCollapse() }
            layoutParams = LayoutParams((40 * d).toInt(), (40 * d).toInt())
        }
        header.addView(tvBadge)
        header.addView(tvName, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = (8 * d).toInt() })
        header.addView(spacer)
        header.addView(btnClose)
        addView(header)

        // —— 状态 + 详情 ——
        tvState = label(20f, 0xFF5FD6FF.toInt(), bold = true).apply {
            text = "已停止"
            setPadding(0, (12 * d).toInt(), 0, 0)
        }
        tvDetail = label(13f, 0xFFB9B3CC.toInt()).apply {
            text = "未启动"
            setPadding(0, (4 * d).toInt(), 0, 0)
        }
        addView(tvState)
        addView(tvDetail)

        // —— 三格数据 ——
        val stats = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, (16 * d).toInt(), 0, 0)
        }
        fun makeCell(title: String): TextView {
            val box = LinearLayout(context).apply {
                orientation = VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val caption = label(12f, 0xFFB9B3CC.toInt()).apply { text = title }
            val value = label(22f, 0xFFFFFFFF.toInt(), bold = true).apply { text = "0" }
            box.addView(caption)
            box.addView(value)
            stats.addView(box)
            return value
        }
        tvRecv = makeCell("收到")
        tvSent = makeCell("发送")
        tvFails = makeCell("失败")
        addView(stats)

        // —— 在线时长 ——
        tvDur = label(13f, 0xFFB9B3CC.toInt()).apply {
            text = "服务未运行"
            setPadding(0, (14 * d).toInt(), 0, 0)
        }
        addView(tvDur)

        // —— 底部按钮：48dp 高，达到无障碍最小触摸目标 ——
        val buttons = LinearLayout(context).apply {
            orientation = HORIZONTAL
            setPadding(0, (16 * d).toInt(), 0, 0)
        }
        btnReconnect = TextView(context).apply {
            text = "重连"
            textSize = 15f
            setTextColor(0xFF12060D.toInt())
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(0xFFFF5C9D.toInt())
                cornerRadius = 16 * d
            }
            isClickable = true
            isFocusable = true
            contentDescription = "立即重连网关"
            setOnClickListener { BotService.reconnect(context) }
            layoutParams = LinearLayout.LayoutParams(0, (48 * d).toInt(), 1f).apply {
                rightMargin = (10 * d).toInt()
            }
        }
        btnCollapse = TextView(context).apply {
            text = "收起"
            textSize = 15f
            setTextColor(0xFFE4E0F0.toInt())
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0xFF241D3B.toInt())
                cornerRadius = 16 * d
                setStroke((1.2f * d).toInt(), 0xFF4A3F6B.toInt())
            }
            isClickable = true
            isFocusable = true
            contentDescription = "收起为小球"
            setOnClickListener { onCollapse() }
            layoutParams = LinearLayout.LayoutParams(0, (48 * d).toInt(), 1f)
        }
        buttons.addView(btnReconnect)
        buttons.addView(btnCollapse)
        addView(buttons)

        refresh()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(panelWidth, MeasureSpec.EXACTLY),
            heightMeasureSpec
        )
    }

    /**
     * 触点是否落在可点控件上。
     * 给 OverlayHost.dispatchTouchEvent 用：落在这里就放行给子 View，
     * 否则当作拖动，避免抢掉按钮的点击。
     */
    fun hitChild(x: Float, y: Float): View? {
        val targets = arrayOf(btnClose, btnReconnect, btnCollapse)
        for (v in targets) {
            // v.left/top 是相对**各自父容器**的：btnClose 在 header 里、
            // btnReconnect 在 buttons 里，直接拿来和面板坐标比会全部算错。
            // 必须逐层累加到 panel 的坐标系。
            var px = 0f
            var py = 0f
            var cur: View? = v
            while (cur != null && cur !== this) {
                px += cur.left
                py += cur.top
                cur = cur.parent as? View
            }
            if (x >= px && x <= px + v.width && y >= py && y <= py + v.height) return v
        }
        return null
    }

    /** 把最新状态写进 TextView，而不是每次 invalidate 重画 */
    private fun refresh() {
        val snap = Runtime.snap.value
        val accent = accentOf(snap.state)
        tvBadge.setTextColor(accent)
        tvState.setTextColor(accent)
        tvName.text = snap.botName.ifBlank { "知微" }
        tvState.text = when (snap.state) {
            Runtime.State.ONLINE -> "在线"
            Runtime.State.CONNECTING -> "连接中"
            Runtime.State.RECONNECTING -> "重连中"
            Runtime.State.ERROR -> "出错"
            Runtime.State.STOPPED -> "已停止"
        }
        tvDetail.text = snap.detail.ifBlank { "—" }
        tvRecv.text = snap.received.toString()
        tvSent.text = snap.sent.toString()
        tvFails.text = snap.fails.toString()
        val sec = if (snap.since > 0) (System.currentTimeMillis() - snap.since) / 1000 else 0
        tvDur.text = when (snap.state) {
            Runtime.State.ONLINE -> "已在线 ${fmt(sec)}"
            Runtime.State.STOPPED -> "服务未运行"
            else -> "${fmt(sec)} 前开始尝试"
        }
        // 面板本身不设 contentDescription：否则 TalkBack 只念一句摘要，
        // 摸不到「重连」「收起」这些真正的操作。可读性交给子控件。
        contentDescription = null
    }

    private fun fmt(sec: Long): String = when {
        sec < 60 -> "${sec}秒"
        sec < 3600 -> "${sec / 60}分${sec % 60}秒"
        else -> "${sec / 3600}小时${(sec % 3600) / 60}分"
    }

    fun startTicking() {
        stopTicking()
        val r = object : Runnable {
            override fun run() {
                refresh()
                postDelayed(this, 1000)
            }
        }
        ticker = r
        post(r)
    }

    fun stopTicking() {
        ticker?.let { removeCallbacks(it) }
        ticker = null
    }

    /** 展开时主动播报一次，读屏用户不用去摸索 */
    fun announceState() {
        refresh()
        val snap = Runtime.snap.value
        announceForAccessibility(
            "运行面板已展开，" + tvState.text + "，" + tvDetail.text +
                "，收到 " + snap.received + "，发送 " + snap.sent + "，失败 " + snap.fails
        )
    }

    fun release() {
        stopTicking()
        canceled = true
        cancel?.invoke()
        cancel = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (canceled) return
        cancel?.invoke()
        cancel = Runtime.addListener { post { refresh() } }
        refresh()
    }

    override fun onDetachedFromWindow() {
        cancel?.invoke()
        cancel = null
        stopTicking()
        super.onDetachedFromWindow()
    }
}
