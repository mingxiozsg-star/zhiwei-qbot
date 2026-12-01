package com.zhiwei.qbot.bot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.zhiwei.qbot.core.Logs
import com.zhiwei.qbot.core.Prefs

/**
 * `AlarmManager` 的落点：进程被 Doze 冻住时，这条闹钟是唯一能把它叫醒的东西。
 *
 * 【修复】以前这里只判断 `Prefs.autoStart`（语义是「允许开机自启」），
 * 用户在主页点了「停止」之后这个开关依然是 true，
 * 于是已经排队的那颗闹钟照常把服务拉了起来——日志里就是
 * 「21:59:56 收到停止指令」→「22:00:18 前台服务：正在启动…」。
 *
 * 现在开门第一件事是检查用户意图 [KeepAliveCore.userEnabled]，
 * 不想要就直接返回，连闹钟都不续，从源头上断掉复活链。
 *
 * 唤醒后做四件事：
 * 1. 用户意图为「停」→ 清干净退出；
 * 2. 把下一次闹钟排上（闹钟是一次性的，不续等于保活只保 15 分钟）；
 * 3. 主服务不在就拉起，活着就踢一次连接；
 * 4. 守护进程不在也补起来——否则「双进程保活」在某次回收后永久退化成单进程。
 */
class KeepAliveReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext

        // 第一道闸：用户已经明确停止。这里必须最先判，且要顺手把残留闹钟拆掉
        if (!KeepAliveCore.userEnabled(app)) {
            Logs.i("保活闹钟唤醒，但用户已停止，忽略")
            KeepAliveCore.cancel(app)
            KeepAliveCore.clearBeat(app)
            return
        }

        val cfg = Prefs.current
        if (!cfg.autoStart) return
        if (cfg.appId.isBlank() || cfg.appSecret.isBlank()) return
        Logs.i("保活闹钟唤醒")
        // 无论后续分支怎么走，下一发必须先排上
        KeepAliveCore.schedule(app)

        if (!KeepAliveCore.isAlive(app)) {
            Logs.w("保活闹钟：主服务不在，拉起")
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(Intent(app, BotService::class.java).setAction(BotService.ACTION_START))
                } else {
                    app.startService(Intent(app, BotService::class.java).setAction(BotService.ACTION_START))
                }
            }.onFailure { Logs.e("保活闹钟拉起失败：${it.message}") }
        } else {
            // 服务活着但可能已经和服务器失联（进程被冻结时谁都不会发现）。
            // 走 RECONNECT：内部只在 ACK 过期时才真重连，不会无事折腾连接。
            runCatching { BotService.reconnect(app) }
                .onFailure { Logs.w("保活闹钟唤醒连接失败：${it.message}") }
        }
    }
}