package com.zhiwei.qbot.bot

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.zhiwei.qbot.core.Logs

/**
 * 常驻保活悬浮窗：把进程钉在「可感知」级别。
 *
 * 【为什么必须靠它】
 * 之前所有保活手段——前台服务、PARTIAL_WAKE_LOCK、WifiLock、setAndAllowWhileIdle 闹钟、
 * 双进程互拉——全都解决不了「一到后台就断」，因为它们管的是**资源**，不是**调度权**：
 *
 * - WakeLock 只保证 CPU 不休眠，**不保证进程被调度**。进程一旦进入 cached 状态，
 *   Android 12+ 的 Cached Apps Freezer 会把整个进程组 SIGSTOP 冻住，
 *   此时协程的 delay、Handler 的消息、甚至已经在队列里的闹钟广播都不会执行。
 *   锁还在手上，代码一行都跑不了 —— 心跳自然发不出去，服务端两个周期后就踢连接。
 * - 国产 ROM（OriginOS / MIUI / ColorOS）比 AOSP 更激进：不看 oomAdj，直接按自家白名单压制。
 *   所以「权限全给了、锁都拿了」照样断。
 *
 * 【为什么这个窗口有效】
 * 系统判定进程优先级的唯一硬依据是 `oomAdj` / `importance`。
 * 只要本进程持有一个**可见窗口**（哪怕 1x1 像素），进程就会被标成
 * `IMPORTANCE_VISIBLE(200)` / `PERCEPTIBLE(230)`，而 Freezer 只会冻结
 * `CACHED(400)` 及以下的进程。这是 AOSP 与所有国产 ROM 共同遵守的分界线。
 *
 * 用户的实测已经验证了这条：**挂着悬浮窗时挂多久都不掉，一收回后台立刻断**
 * —— 那不是网络问题，那就是进程被冻住了。
 *
 * 【为什么是 1x1】
 * 不可见（alpha 0）的窗口会被系统判为不可见而失去优先级，所以不能做成全透明；
 * 这里用 1x1 像素 + alpha=1/255 的背景色（`0x01000000`），
 * 人眼完全看不见，但系统认为它是一个真实可见的窗口。
 * 不拦触摸（FLAG_NOT_TOUCHABLE）、不抢焦点（FLAG_NOT_FOCUSABLE），不干扰任何操作。
 */
object OverlayKeep {

    /** WindowManager 必须在有 Looper 的线程操作，统一回主线程 */
    private val main = Handler(Looper.getMainLooper())

    private var wm: WindowManager? = null
    private var view: View? = null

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
            val v = View(app).apply {
                setBackgroundColor(0x01000000)
                /*
                 * 系统（尤其是国产 ROM 的省电清理）可能单方面把窗口摘掉。
                 * 那时 attached 还停在 true，巡检看到「已挂载」就不再补，
                 * 于是进程悄悄退回可被冻结的状态——正好是最难查的那类退化。
                 * 这里监听脱离事件把状态打回 false，下一次巡检（≤30 秒）自动补挂。
                 */
                addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) {
                        if (view === v) {
                            attached = false
                            Logs.w("保活悬浮窗被系统摘除，下一次巡检会补挂")
                        }
                    }
                })
            }
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                1, 1, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                setTitle("zhiwei:qbot:keepalive")
            }
            manager.addView(v, params)
            wm = manager
            view = v
            attached = true
            Logs.i("保活悬浮窗已挂载：进程已钉在可感知级别，后台冻结对它无效")
        }.onFailure { Logs.e("保活悬浮窗添加失败：${it.message}") }
    }

    fun stop() {
        main.post { detach() }
    }

    private fun detach() {
        val v = view
        val m = wm
        view = null
        wm = null
        attached = false
        if (v != null && m != null) {
            runCatching { m.removeViewImmediate(v) }
                .onFailure { Logs.w("保活悬浮窗移除失败：${it.message}") }
            Logs.i("保活悬浮窗已移除")
        }
    }
}
