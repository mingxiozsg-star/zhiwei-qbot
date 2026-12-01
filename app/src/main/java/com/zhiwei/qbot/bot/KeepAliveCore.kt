package com.zhiwei.qbot.bot

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.PowerManager
import com.zhiwei.qbot.core.Logs
import java.io.File

/**
 * 保活的底层三件套。前台服务 + 电池优化白名单在国产 ROM 上必然掉线，
 * 因为掉线是三条独立链路各自断的，必须分别堵：
 *
 * 1. `PARTIAL_WAKE_LOCK` 只保证 CPU 不睡，**不保证 WiFi 不断**。
 *    息屏后 WiFi 进省电模式会掐掉连接，得再要一把 `WifiLock`，否则表现就是
 *    「服务还活着，网页能开，但 WebSocket 已经死了」。
 * 2. 进程被冻结（cached freezer）时协程的 `delay` 一起冻结，
 *    「每 20 秒巡检」实际可能几十分钟才跑一次。只有 `AlarmManager` 能穿透 Doze 把进程叫醒。
 * 3. 从最近任务划掉卡片走 `onTaskRemoved`，默认不复活。
 *
 * 锁不设超时：超时释放后不会有人来续，等于保活只保了一半。
 */
object KeepAliveCore {

    const val ACTION_KEEPALIVE = "com.zhiwei.qbot.KEEPALIVE"

    private const val ALARM_REQUEST = 2001

    /**
     * 急唤醒必须用**独立**的 requestCode。
     *
     * AlarmManager 判断「是不是同一个闹钟」看 requestCode + filterEquals。
     * 之前 fireNow 和 schedule 共用 2001，于是「排急唤醒」会把 15 分钟的周期闹钟顶掉；
     * 一旦那次急唤醒因为凭证为空等原因提前 return，周期性保活就彻底没了，没人再叫醒进程。
     */
    private const val ALARM_NOW_REQUEST = 2002

    /** 急唤醒最小间隔：防止「拉起 → 秒挂 → 再拉起」变成 20 秒一轮的自伤循环 */
    private const val FIRE_MIN_GAP_MS = 60_000L

    /** 15 分钟：`setAndAllowWhileIdle` 在 Doze 下就是这个量级的下限，再短系统也不批 */
    private const val ALARM_INTERVAL_MS = 15 * 60 * 1000L

    /** 心跳文件：跨进程唯一可靠的存在性证明 */
    private const val BEAT_FILE = "bot.alive"

    /**
     * 用户是否**希望**机器人运行。
     *
     * 这是这次「手动停止 22 秒后自己又起来了」的修复核心：
     * 之前只有 `Prefs.autoStart` 一个开关，那个开关的语义是「允许开机自启」，
     * 用户在主页点「停止」并不会改它，于是闹钟广播、守护进程、网络恢复回调
     * 三个入口各自按自己的判断把服务又拉了起来。
     *
     * 现在「用户点了停止」和「用户允许自启」分成两件事：
     * - autoStart：系统层面允不允许自启（换机/重启后仍生效）；
     * - bot.enabled：现在这一刻用户要不要它跑。
     * 任何拉起路径都必须同时满足两者，缺一个就不许启动。
     *
     * 用文件而不是 Prefs：:guard 是独立进程，静态变量跨不过去。
     */
    private const val ENABLED_FILE = "bot.enabled"

    private fun enabledFile(context: Context) = File(context.applicationContext.filesDir, ENABLED_FILE)

    /** 记录用户意图。true=希望运行，false=用户明确停止 */
    fun setEnabled(context: Context, on: Boolean) {
        runCatching { enabledFile(context).writeText(if (on) "1" else "0") }
    }

    /**
     * 用户现在要不要机器人跑。
     * 文件不存在（老版本升级上来）按「要」处理，保持向后兼容，
     * 否则升级后所有人的机器人会突然不自启。
     */
    fun userEnabled(context: Context): Boolean {
        val f = enabledFile(context)
        if (!f.exists()) return true
        return runCatching { f.readText().trim() != "0" }.getOrDefault(true)
    }

    /** 守护进程心跳。主进程靠它判断 `:guard` 死没死，否则守护被杀后没人知道，双进程架构退化成单进程 */
    private const val GUARD_FILE = "guard.alive"

    /** 心跳超过这个时长就算死了。留足 4 个心跳周期，避免误判后重复拉起 */
    private const val BEAT_STALE_MS = 2 * 60 * 1000L

    private const val WAKE_TAG = "zhiwei:qbot:core"
    private const val WIFI_TAG = "zhiwei:qbot:wifi"

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /** 上次急唤醒时间戳，配合 FIRE_MIN_GAP_MS 做去抖。必须落盘：主进程与 :guard 各有一份内存，不共享 */
    private const val FIRE_STAMP_FILE = "fire.stamp"

    private fun fireStampFile(context: Context): File =
        File(context.applicationContext.filesDir, FIRE_STAMP_FILE)

    /** 读上次急唤醒时间。读不到就当作「很久以前」，宁可多拉一次也不漏拉 */
    private fun lastFireAt(context: Context): Long =
        runCatching { fireStampFile(context).readText().trim().toLong() }.getOrDefault(0L)

    private fun markFire(context: Context, at: Long) {
        runCatching { fireStampFile(context).writeText(at.toString()) }
    }

    /**
     * 主服务写心跳。别的进程（守护、闹钟接收器）读它判断主服务死没死。
     * 静态变量在独立进程里是两份内存，只有文件能跨进程。
     */
    fun beat(context: Context) {
        runCatching {
            File(context.applicationContext.filesDir, BEAT_FILE).writeText(System.currentTimeMillis().toString())
        }
    }

    fun beatFile(context: Context): File = File(context.applicationContext.filesDir, BEAT_FILE)

    fun isAlive(context: Context): Boolean {
        val f = beatFile(context)
        if (!f.exists()) return false
        val at = runCatching { f.readText().trim().toLong() }.getOrNull() ?: return false
        return System.currentTimeMillis() - at < BEAT_STALE_MS
    }

    fun clearBeat(context: Context) {
        runCatching { beatFile(context).delete() }
    }

    /** 守护进程写心跳 */
    fun guardBeat(context: Context) {
        runCatching {
            File(context.applicationContext.filesDir, GUARD_FILE).writeText(System.currentTimeMillis().toString())
        }
    }

    /**
     * 守护进程是否还活着。
     * 阈值给到 3 个巡检周期（60 秒）：守护每 20 秒一跳，
     * 偶尔一次被 Doze 冻住不至于误判成死亡而重复拉起。
     */
    fun isGuardAlive(context: Context, staleMs: Long = 60_000L): Boolean {
        val f = File(context.applicationContext.filesDir, GUARD_FILE)
        if (!f.exists()) return false
        val at = runCatching { f.readText().trim().toLong() }.getOrNull() ?: return false
        return System.currentTimeMillis() - at < staleMs
    }

    fun clearGuardBeat(context: Context) {
        runCatching { File(context.applicationContext.filesDir, GUARD_FILE).delete() }
    }

    fun lock(context: Context) {
        lockCpu(context)
        lockWifi(context)
    }

    private fun lockCpu(context: Context) {
        if (wakeLock?.isHeld == true) return
        val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = runCatching {
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Logs.e("CPU 锁获取失败：${it.message}") }.getOrNull()
        if (wakeLock?.isHeld == true) Logs.i("已持有 CPU 锁")
    }

    private fun lockWifi(context: Context) {
        if (wifiLock?.isHeld == true) return
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        wifiLock = runCatching {
            @Suppress("DEPRECATION")
            wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WIFI_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Logs.e("WiFi 锁获取失败：${it.message}") }.getOrNull()
        if (wifiLock?.isHeld == true) Logs.i("已持有 WiFi 锁")
    }

    fun unlock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    /**
     * 两把锁都要在。
     *
     * 之前只看 CPU 锁：WiFi 锁被系统单独回收时这里仍返回 true，
     * 巡检永远不会补锁，于是「CPU 醒着、网络早被掐」，表现正是挂着挂着就掉线。
     */
    fun isLocked(): Boolean = wakeLock?.isHeld == true && wifiLock?.isHeld == true

    /**
     * 排下一次唤醒。
     * 用 `setAndAllowWhileIdle` 而不是 `setExactAndAllowWhileIdle`：
     * 前者能穿透 Doze，且不需要 `SCHEDULE_EXACT_ALARM` 权限，不会因为用户没授权而直接抛 SecurityException。
     *
     * 触发时间**必须对齐到绝对时间栅格**，不能写成 `now + 15min`。
     * 原因：守护进程每 20 秒调一次本方法续闹钟，若每次都按“当前时间 +15 分钟”重排，
     * 触发点会被无限往后推——闹钟永远到不了那一刻，保活闹钟等于从来没有存在过。
     * 对齐栅格后，同一周期内反复调用算出的是同一个绝对时刻，只会覆盖为相同值，不影响真正触发。
     */
    fun schedule(context: Context) {
        val app = context.applicationContext
        val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val now = System.currentTimeMillis()
        val at = (now / ALARM_INTERVAL_MS + 1) * ALARM_INTERVAL_MS
        // 不再做「排过就跳过」的内存去重：守护进程和主进程各有一份内存，
        // 跨进程根本去不了重，反而会因为一边记录了、另一边读到旧值而漏排。
        // setAndAllowWhileIdle 对同一个 PendingIntent 本就是覆盖语义，重复设置无副作用。
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(app))
        }.onFailure { Logs.e("保活闹钟排程失败：${it.message}") }
    }

    /**
     * 立刻叫醒自己（约 2 秒后）。
     *
     * 这是 Android 12+ 唯一的合规拉起通道。
     * 从 Android 12 起，处于后台的应用直接调 `startForegroundService` 会抛
     * `ForegroundServiceStartNotAllowedException`——守护进程里那句「主服务不在，拉起」
     * 在新系统上是**静默失败**的，于是主进程被杀掉后就再也回不来，表现正是「挂后台一会儿就掉线」。
     *
     * 而应用在收到 AlarmManager 广播后会有约 10 秒的临时前台豁免窗口，
     * 在这个窗口里 startForegroundService 是被允许的。
     * 所以拉起路径必须绕一圈：守护 → 排急闹钟 → 广播 → 真正拉起。
     */
    fun fireNow(context: Context, delayMs: Long = 2_000L) {
        val app = context.applicationContext
        val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val now = System.currentTimeMillis()
        if (now - lastFireAt(context) < FIRE_MIN_GAP_MS) return
        val safeDelay = delayMs.coerceIn(0L, 60_000L)
        // 只在排程成功后才记账：失败若也记账，等于把接下来 60 秒的所有拉起请求全丢掉。
        val ok = runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, now + safeDelay, pending(app, ALARM_NOW_REQUEST))
        }.onFailure { Logs.e("急唤醒排程失败：${it.message}") }.isSuccess
        if (ok) markFire(context, now)
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { fireStampFile(app).delete() }
        runCatching { am.cancel(pending(app, ALARM_REQUEST)) }
        runCatching { am.cancel(pending(app, ALARM_NOW_REQUEST)) }
    }

    /**
     * 彻底停机：用户明确说「别跑了」时唯一应该调用的入口。
     *
     * 顺序很重要：**先把意图写进文件，再拆资源**。
     * 反过来的话，拆到一半被别的进程的巡检读到「还该跑」，就会立刻一起复活。
     */
    fun shutdown(context: Context) {
        setEnabled(context, false)
        cancel(context)
        clearBeat(context)
        clearGuardBeat(context)
        unlock()
    }

    private fun pending(context: Context, request: Int = ALARM_REQUEST): PendingIntent {
        val intent = Intent(context, KeepAliveReceiver::class.java).setAction(ACTION_KEEPALIVE)
        return PendingIntent.getBroadcast(
            context,
            request,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
