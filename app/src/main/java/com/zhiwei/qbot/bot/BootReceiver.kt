package com.zhiwei.qbot.bot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zhiwei.qbot.core.Logs
import com.zhiwei.qbot.core.Prefs

/**
 * 开机 / 应用更新后自启。
 *
 * 【修复】同样补上「用户意图」判断：手动停止过机器人的人，
 * 不该在下次开机或升级后被偷偷拉起来。开机自启的前提是
 * ① 允许自启（autoStart）且 ② 用户此刻想让它跑（bot.enabled）。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext
        val action = intent?.action ?: return
        if (!KeepAliveCore.userEnabled(app)) {
            Logs.i("收到 $action，但用户已停止，不自动启动")
            return
        }
        if (!Prefs.current.autoStart) return
        if (Prefs.current.appId.isBlank() || Prefs.current.appSecret.isBlank()) return
        Logs.i("收到 $action，尝试自动启动")
        // 开机/更新后先把保活闹钟排上。
        // 只靠 startService 是不够的：进程一旦被系统回收，没有闹钟就再也没人叫醒它。
        KeepAliveCore.setEnabled(app, true)
        KeepAliveCore.schedule(app)
        runCatching { BotService.start(app) }
            .onFailure { Logs.w("开机自启失败：${it.message}") }
    }
}