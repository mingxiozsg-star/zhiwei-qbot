package com.zhiwei.qbot.bot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.zhiwei.qbot.MainActivity
import com.zhiwei.qbot.R
import com.zhiwei.qbot.core.Logs
import com.zhiwei.qbot.core.Prefs
import com.zhiwei.qbot.net.Gateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 前台服务承载网关。specialUse 类型是刻意选的：
 * dataSync 在 Android 15 起有 6 小时/天的限制，且不允许开机自启拉起，
 * 而长期在线的机器人连接属于特殊用途，用 specialUse 才能稳定常驻。
 *
 * 这一版加了守护协程：网关不在了就自己拉起来，状态卡死就重连，
 * 不用等用户手动点。
 */
class BotService : Service() {

    companion object {
        const val ACTION_START = "com.zhiwei.qbot.START"
        const val ACTION_STOP = "com.zhiwei.qbot.STOP"
        const val ACTION_RECONNECT = "com.zhiwei.qbot.RECONNECT"
        private const val CHANNEL = "qbot_running"
        private const val NOTIFY_ID = 1001

        /**
         * 守护进程多久没心跳算死亡。
         * 给到 120 秒而不是 60 秒：主进程的巡检节拍本身是 30 秒一次，
         * Doze 下还会被拉长；阈值太紧会在守护只是被冻结时误判成死亡，反复触发急闹钟反而耗电。
         */
        private const val GUARD_DEAD_MS = 120_000L

        /**
         * 服务是否活着。给同进程内的代码用；
         * 跨进程（守护 :guard、闹钟）要读 [KeepAliveCore.isAlive] 的文件心跳，静态变量跨不过去。
         */
        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            // 用户点了「启动」：先把意图写正，再拉服务。
            // 顺序反了的话，服务 onStartCommand 里可能先读到「已停止」而自杀。
            KeepAliveCore.setEnabled(context, true)
            // 主服务与守护一起起来：守护在独立进程，负责主进程被回收后把它拉回来
            GuardService.start(context)
            startWithoutGuard(context)
        }

        /**
         * 只拉主服务，不动守护。
         * 守护进程内部调它，避免「守护拉起主服务 → 主服务又去拉起守护」的循环调用。
         */
        fun startWithoutGuard(context: Context) {
            // 只拉主服务的路径（守护内部、闹钟补位）也必须认「用户已停止」，
            // 否则守护先复活、再顺手把主服务拉起来，停止等于没生效。
            if (!KeepAliveCore.userEnabled(context)) {
                Logs.i("用户已停止，忽略主服务启动")
                return
            }
            val intent = Intent(context, BotService::class.java).setAction(ACTION_START)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { Logs.e("启动服务失败：${it.message}") }
        }

        /**
         * 用户点「停止」。
         *
         * 【修复】旧版这里是：
         *   GuardService.stop() → startService(ACTION_STOP)，失败才 stopService()
         * 两个洞：
         * 1. 没写「用户想要停」的意图文件，闹钟/守护/网络恢复会各自把它拉回来；
         * 2. 后台 startService 抛异常走兜底 stopService()，直接跳过 stopEverything()，
         *    于是闹钟没取消、心跳没清、锁没释放，下一次闹钟照常唤醒。
         *
         * 现在：先落意图 → 拆闹钟与心跳 → 关守护 → 再要求主服务自停。
         * 无论 startService 成不成功，都不会留下能复活的东西。
         */
        fun stop(context: Context) {
            KeepAliveCore.shutdown(context)
            // 先关守护，否则它 20 秒后会把刚停掉的机器人又拉起来
            GuardService.stop(context)
            val sent = runCatching {
                context.startService(Intent(context, BotService::class.java).setAction(ACTION_STOP))
            }.isSuccess
            if (!sent) {
                // 后台起服务失败也不影响「停」：前面已经断了所有复活路径，
                // 这里直接干掉进程内的服务即可
                runCatching { context.stopService(Intent(context, BotService::class.java)) }
                runCatching { context.stopService(Intent(context, GuardService::class.java)) }
                Logs.i("停止指令没送达，直接停服务")
            }
        }

        fun reconnect(context: Context) {
            // 已停止状态下不允许「重连」顺带把服务带起来
            if (!KeepAliveCore.userEnabled(context)) {
                Logs.i("用户已停止，忽略重连请求")
                return
            }
            runCatching {
                context.startService(Intent(context, BotService::class.java).setAction(ACTION_RECONNECT))
            }.onFailure { Logs.e("重连指令没发出去：${it.message}") }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var gateway: Gateway? = null
    private var stateJob: Job? = null
    private var guardJob: Job? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var foreground = false

    @Volatile private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createChannel()
        goForeground("正在启动…")
        // 应用内 /重连：优先原地换连接（保留会话），只有网关本身没跑时才重建
        Brain.reconnectHook = {
            val g = gateway
            if (g != null && g.isRunning()) g.forceReconnect("应用内请求") else reconnectGateway("应用内请求")
        }
        // 心跳：别的进程靠这个文件判断主服务死没死，比任何内存标记都可靠
        KeepAliveCore.beat(this)
        KeepAliveCore.schedule(this)
        // 本服务可能是在闹钟豁免窗口里被单独拉起来的（守护没跟上来），
        // 此刻仍处于允许启动前台服务的窗口内，立即把守护补回去，不必等 30 秒后的巡检。
        if (GuardService.wanted(this) && !KeepAliveCore.isGuardAlive(this)) {
            runCatching { GuardService.start(this) }
                .onFailure { Logs.w("守护补位失败：${it.message}") }
        }
        startNetworkWatch()
        // 把进程钉在「可感知」级别。
        // 这是「挂悬浮窗就不断、一收后台就断」的唯一有效解：
        // 之前所有保活手段都在保资源（CPU、WiFi、闹钟），而杀死连接的是**冻结**——
        // 进程被 SIGSTOP 之后，WakeLock 还握着、心跳协程一行都跑不了。
        // 一个可见窗口能把本进程的 oomAdj 抬到 PERCEPTIBLE，Freezer 就够不着它。
        attachOverlay()
        stateJob = scope.launch {
            Runtime.snap.map { it.state }.distinctUntilChanged().collect { updateNotification() }
        }
        guardJob = scope.launch {
            while (!stopping) {
                // 心跳与巡检同一个节拍，避免两处各自维护定时器
                KeepAliveCore.beat(this@BotService)
                delay(30_000)
                if (stopping) break
                keepAliveCheck()
            }
        }
    }

    /**
     * 从最近任务划掉卡片时走这里。
     * 不清心跳、不 stopSelf，并立刻把服务重新拉起来——用户划卡片是想清后台，不是想关机器人。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Logs.w("任务被划掉，尝试复活")
        // 用户已经点过停止：划卡片更不该复活，直接放弃
        if (!KeepAliveCore.userEnabled(this)) {
            Logs.i("用户已停止，划掉任务不复活")
            super.onTaskRemoved(rootIntent)
            return
        }
        if (Prefs.current.autoStart) {
            KeepAliveCore.beat(this)
            KeepAliveCore.schedule(this)
            // 不能在这里直接 startForegroundService：划掉任务的瞬间本服务正在被移除，
            // Android 12+ 会判为后台启动而抛异常。走急闹钟，由广播在豁免窗口里拉起。
            KeepAliveCore.fireNow(this, 1_500L)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Logs.i("收到停止指令")
                stopEverything()
                return START_NOT_STICKY
            }
            ACTION_RECONNECT -> {
                // 用户/外部明确要求重连：必须真的换一条连接。
                // 之前这里走 connectNow，而 connectNow 在「socket 还在且刚有数据」时会跳过，
                // 于是用户点了重连、界面毫无变化，看起来就是「点了没用」。
                val g = gateway
                if (g != null && g.isRunning()) g.forceReconnect("外部请求重连") else reconnectGateway("外部请求重连")
                return START_STICKY
            }
            else -> {
                stopping = false
                /*
                 * START_STICKY 的系统重启会再走一次这里。用户此前点了「停止」的话，
                 * 系统重启 + 本分支 ensureRunning 就是「停止后自己又上线」的另一条来源。
                 * 所以开门先看持久意图：已停止就地自尽，并返回 NOT_STICKY 告诉系统别再拉。
                 */
                if (!KeepAliveCore.userEnabled(this)) {
                    Logs.i("用户已停止，主服务不再启动")
                    stopEverything()
                    return START_NOT_STICKY
                }
                ensureRunning()
                // 闹钟唤醒时 service 已经在跑，ensureRunning 会直接返回，
                // 但长连接可能已经半死（socket 还在、ACK 早停了）。
                // connectNow 只在「静默超过两拍心跳」时才真重连，正好当「唤醒即体检」用。
                gateway?.connectNow("保活唤醒")
            }
        }
        return START_STICKY
    }

    private fun ensureRunning() {
        if (gateway?.isRunning() == true) return
        val cfg = Prefs.current
        if (cfg.appId.isBlank() || cfg.appSecret.isBlank()) {
            goForeground("还没填 AppID / AppSecret")
            Logs.w("未配置机器人凭证，服务空转")
            return
        }
        Runtime.setState(Runtime.State.CONNECTING, "启动中")
        gateway?.stop()
        gateway = Gateway { type, data -> Brain.onDispatch(type, data) }.also { it.start(scope) }
        if (cfg.wakeLock) acquireWakeLock()
        updateNotification()
        Logs.i("服务已启动")
    }

    /** 守护检查：网关死了就重建；重连卡太久也重建；「假在线」也要揪出来 */
    private fun keepAliveCheck() {
        if (stopping) return
        val cfg = Prefs.current
        if (cfg.appId.isBlank() || cfg.appSecret.isBlank()) return
        // 反向探活：守护进程活在 :guard 独立进程里，它被杀掉时主进程毫无感知，
        // 双进程保活就静默退化成单进程（再挂一次就没人拉起来了）。
        // 这里由主进程反向补位，形成双向互救。
        if (GuardService.wanted(this) && !KeepAliveCore.isGuardAlive(this, GUARD_DEAD_MS)) {
            Logs.w("守护：守护进程已死，重新拉起")
            // 用急闹钟通道而不是直接 startForegroundService：
            // 这里通常处于后台，直接拉起会被 Android 12+ 拦掉，静默失败。
            KeepAliveCore.fireNow(this, 1_000L)
        }
        // 之前注册网络监听失败一次就再也不试了，等于这根「网络恢复立刻踢醒」的救命绳断了。
        // 每次巡检补一次，能补上就补上。
        if (netCallback == null) startNetworkWatch()
        // 悬浮窗是进程等级的唯一保障，掉了就等于又回到「可被冻结」状态，每次巡检都补一遍。
        // 用户中途才给权限也不用重启：授权后用户回到应用，下一次巡检（≤30 秒）就挂上了。
        if (cfg.keepOverlay && !OverlayKeep.isAttached()) attachOverlay()
        // 系统在极端情况下会把持有的锁回收（例如被 Doze 深度压制后），发现没了就重新拿
        if (cfg.wakeLock && !KeepAliveCore.isLocked()) {
            Logs.w("守护：锁已丢失，重新获取")
            KeepAliveCore.lock(this)
        }
        val g = gateway
        val snap = Runtime.snap.value
        when {
            g == null || !g.isRunning() -> {
                Logs.w("守护：网关没在跑，重新拉起")
                ensureRunning()
            }
            // 假在线：socket 对象还在、状态还是 ONLINE，但服务端早就没数据了。
            // 这种情况比「断了」更阴险——界面显示在线，用户以为一切正常，实际收不到任何消息。
            // 阈值放宽到心跳两倍 + 60 秒，避免和 Gateway 自带的看门狗抢着重连。
            snap.state == Runtime.State.ONLINE &&
                g.silentMs() > maxOf(g.heartbeatMs() * 2 + 60_000L, 180_000L) -> {
                Logs.w("守护：${g.silentMs() / 1000}s 无服务端数据，判定假在线，踢一次")
                // 这里已经确认连接不可用，直接换，不走 connectNow 的「看着还活就跳过」
                g.forceReconnect("假在线巡检")
            }
            snap.state == Runtime.State.RECONNECTING &&
                System.currentTimeMillis() - snap.since > 5 * 60_000L -> {
                Logs.w("守护：重连超过 5 分钟，重建连接")
                reconnectGateway("重连超时")
            }
            snap.state == Runtime.State.STOPPED -> {
                Logs.w("守护：状态是已停止但服务还在，重新连接")
                Runtime.setState(Runtime.State.CONNECTING, "重新连接")
                reconnectGateway("状态复位")
            }
        }
    }

    private fun reconnectGateway(reason: String) {
        Logs.i("重建网关：$reason")
        val old = gateway
        gateway = null
        old?.stop()
        ensureRunning()
    }

    /**
     * 监听网络变化。
     *
     * 痛点：Gateway 的退避最多等 30 秒，Doze 下这个 delay 会被冻成几分钟甚至更久。
     * WiFi 从「息屏省电断连」里恢复时，如果还在傻等退避，表现就是「网明明回来了，机器人还是不理人」。
     * 这里在网络可用的一瞬间把连接踢醒，绕开退避。
     */
    private fun startNetworkWatch() {
        if (netCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            /**
             * registerDefaultNetworkCallback 注册后会**立刻**回调一次当前网络，
             * 那次并不是"网络恢复"。旧代码不区分，服务一启动就被自己的回调踢一脚，
             * 刚建立的连接白扔。
             * 这里用首次标记把"注册瞬间的回调"和真正的网络切换分开。
             */
            private var first = true

            override fun onAvailable(network: Network) {
                if (first) {
                    first = false
                    Logs.i("网络监听就绪（忽略注册瞬间的回调）")
                    return
                }
                Logs.i("网络恢复，踢一下网关")
                KeepAliveCore.beat(this@BotService)
                gateway?.connectNow("网络恢复")
            }

            override fun onLost(network: Network) {
                Logs.w("网络断开，等待恢复")
                Runtime.setState(Runtime.State.RECONNECTING, "网络断开")
            }
        }
        // 用 registerDefaultNetworkCallback：不关心具体是 WiFi 还是流量，
        // 只要系统默认网络换了就该重连，交给系统判断比手写 NetworkRequest 更准
        val ok = runCatching { cm.registerDefaultNetworkCallback(cb) }.isSuccess
        if (ok) {
            netCallback = cb
        } else {
            Logs.w("网络监听注册失败，退化为纯看门狗")
        }
    }

    private fun stopNetworkWatch() {
        val cb = netCallback ?: return
        netCallback = null
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        }
    }

    private fun acquireWakeLock() {
        // 统一走 KeepAliveCore：CPU 锁 + WiFi 锁一起拿。
        // 之前只拿 PARTIAL_WAKE_LOCK，息屏后 WiFi 会进省电模式掐掉长连接，
        // 这才是「给了所有权限还是掉线」的真因之一。
        KeepAliveCore.lock(this)
    }

    /**
     * 挂载/摘除保活悬浮窗。
     *
     * 与 [Prefs.current] 的 keepOverlay 开关联动：用户可能在设置里关掉它。
     * 这里再做一次开关判断，是因为巡检补挂时也必须尊重用户选择。
     */
    private fun attachOverlay() {
        if (!Prefs.current.keepOverlay) {
            OverlayKeep.stop()
            return
        }
        if (!OverlayKeep.canShow(this)) {
            Logs.w("保活悬浮窗：未授予悬浮窗权限，后台仍可能被系统冻结")
            return
        }
        OverlayKeep.start(this)
    }

    private fun releaseWakeLock() {
        KeepAliveCore.unlock()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL, "机器人运行状态", NotificationManager.IMPORTANCE_LOW).apply {
            description = "保持 QQ 机器人长连接"
            setShowBadge(false)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val snap = Runtime.snap.value
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BotService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val reconnectIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, BotService::class.java).setAction(ACTION_RECONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_bot)
            .setContentTitle(snap.botName.ifBlank { Prefs.current.persona.name } + " · " + snap.detail)
            .setContentText("收 ${snap.received}｜发 ${snap.sent}｜失败 ${snap.fails}")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(0, "重连", reconnectIntent)
            .addAction(0, "停止", stopIntent)
            .build()
    }

    private fun goForeground(text: String) {
        val n = buildNotification()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFY_ID, n)
            }
            foreground = true
        }.onFailure { Logs.e("前台通知失败：${it.message}") }
        Logs.i("前台服务：$text")
    }

    private fun updateNotification() {
        if (!foreground) return
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFY_ID, buildNotification())
        }
    }

    private fun stopEverything() {
        stopping = true
        isRunning = false
        stopNetworkWatch()
        // 服务停了必须摘掉窗口：孤儿悬浮窗会一直把进程留在可感知级别，白耗电
        OverlayKeep.stop()
        gateway?.stop()
        gateway = null
        foreground = false
        releaseWakeLock()
        KeepAliveCore.cancel(this)
        KeepAliveCore.clearBeat(this)
        Brain.reconnectHook = null
        stateJob?.cancel()
        guardJob?.cancel()
        scope.cancel()
        Runtime.stop()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        stopSelf()
    }

    override fun onDestroy() {
        stopping = true
        isRunning = false
        stopNetworkWatch()
        guardJob?.cancel()
        runCatching { gateway?.stop() }
        gateway = null
        // 被系统回收时不清心跳（否则守护会以为用户关了），但要摘掉窗口：
        // 进程都要没了，窗口留着只会让系统记一笔异常
        OverlayKeep.stop()
        releaseWakeLock()
        // 只有用户明确点了停止才清心跳；被系统杀掉时不能清，
        // 否则守护进程会以为「用户关了」，再也不拉起
        if (!Prefs.current.autoStart) {
            KeepAliveCore.cancel(this)
            KeepAliveCore.clearBeat(this)
            KeepAliveCore.clearGuardBeat(this)
        }
        Brain.reconnectHook = null
        Runtime.stop()
        super.onDestroy()
    }
}