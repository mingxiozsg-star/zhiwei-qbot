package com.zhiwei.qbot.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import com.zhiwei.qbot.bot.BotService
import com.zhiwei.qbot.bot.Runtime
import com.zhiwei.qbot.core.AppInfo
import com.zhiwei.qbot.core.Memory
import com.zhiwei.qbot.core.Prefs
import com.zhiwei.qbot.core.Updater
import com.zhiwei.qbot.net.AiApi
import com.zhiwei.qbot.net.QqApi
import com.zhiwei.qbot.util.KeepAlive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun stateColor(state: Runtime.State) = when (state) {
    Runtime.State.ONLINE -> Green
    Runtime.State.CONNECTING, Runtime.State.RECONNECTING -> Amber
    Runtime.State.ERROR -> Red
    else -> TextFaint
}

private fun stateText(state: Runtime.State) = when (state) {
    Runtime.State.ONLINE -> "在线"
    Runtime.State.CONNECTING -> "连接中"
    Runtime.State.RECONNECTING -> "重连中"
    Runtime.State.ERROR -> "出错"
    else -> "未启动"
}

@Composable
fun HomeScreen(onOpen: (String) -> Unit, onTalk: () -> Unit) {
    val cfg by Prefs.state.collectAsState()
    val snap by Runtime.snap.collectAsState()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var checkText by remember { mutableStateOf<String?>(null) }
    val running = snap.state == Runtime.State.ONLINE ||
        snap.state == Runtime.State.CONNECTING ||
        snap.state == Runtime.State.RECONNECTING

    // 进主页静默查一次更新：失败不打扰，成功才在卡片上留痕
    LaunchedEffect(Unit) {
        runCatching { Updater.check(ctx, silent = true) }
    }

    Page(title = "知微 QQ 机器人", subtitle = "v${AppInfo.VERSION} · 本地常驻 · 官方接口") {
        if (cfg.appId.isBlank() || cfg.appSecret.isBlank() || cfg.ai.apiKey.isBlank()) {
            SetupCard(onClick = { onOpen("guide") })
        }

        StatusHero(snap)
        ActionBar(running, scope, ctx, onTalk) { text -> checkText = text }

        UpdateCard()

        SectionTitle("配置")
        QuickTile("🔌", "接入与连接", "AppID / 密钥 / 备用线路", Pink) { onOpen("connect") }
        QuickTile("🪪", "人设与回复", "性格、语气、开场白、分句", PinkSoft) { onOpen("persona") }
        QuickTile("💾", "记忆库", "按人记，群聊私聊都认得", Cyan) { onOpen("memory") }
        QuickTile("🔘", "菜单按钮", "像图片那样发按钮菜单", Violet) { onOpen("menus") }
        QuickTile("🧠", "模型接口", "OpenAI 兼容格式", Cyan) { onOpen("ai") }
        QuickTile("🗣️", "语音 TTS", "自配接口，发真语音", Violet) { onOpen("voice") }
        QuickTile("🖼️", "表情包", "自己加图，AI 会挑着发", PinkSoft) { onOpen("stickers") }
        QuickTile("📤", "文件发送", "图片、视频、语音、任意文件", Cyan) { onOpen("files") }
        QuickTile("⌨️", "快捷指令", "自定义触发词，聊天里直接敲", Violet) { onOpen("shortcuts") }
        QuickTile("🧩", "模型分配", "对话 / 识图 / 语音 / 画图各走各的", Cyan) { onOpen("routing") }
        QuickTile("🗄️", "备份与恢复", "配置 + 记忆 + 表情整包导出", Pink) { onOpen("backup") }

        SectionTitle("系统")
        QuickTile(
            "🛡️",
            "权限与保活",
            if (KeepAlive.ignoringBattery(ctx)) "电池白名单已开" else "电池白名单未开，点这里处理",
            if (KeepAlive.ignoringBattery(ctx)) Green else Amber
        ) { onOpen("perms") }
        QuickTile("📜", "运行日志", "连接、收发、报错全在这里", TextDim) { onOpen("logs") }
        QuickTile("❓", "新手引导", "四步走完就能用", TextDim) { onOpen("guide") }

        Text(
            "开源地址 github.com/mingxiozsg-star · 只走 QQ 官方机器人接口",
            fontSize = 10.sp,
            color = TextFaint,
            modifier = Modifier.padding(top = 20.dp, start = 4.dp)
        )
    }

    checkText?.let { text ->
        SimpleDialog(
            title = "自检结果",
            text = text,
            confirm = "知道了",
            onConfirm = { checkText = null },
            onDismiss = { checkText = null }
        )
    }
}

/** 顶部引导卡：只在新装/未填完时出现，粉紫渐变外框强调重要性 */
@Composable
private fun SetupCard(onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.linearGradient(
                    listOf(Pink.copy(alpha = 0.16f), Violet.copy(alpha = 0.10f))
                )
            )
            .border(1.dp, Pink.copy(alpha = 0.35f), RoundedCornerShape(20.dp))
            .clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBadge("🚀", Pink)
                Column(modifier = Modifier.padding(start = 12.dp)) {
                    Text("还差几步就能跑起来", fontSize = 15.sp, color = Pink, fontWeight = FontWeight.Bold)
                    Text(
                        "填好 AppID / AppSecret 与模型接口，点启动即上线",
                        fontSize = 11.sp,
                        color = TextDim,
                        modifier = Modifier.padding(top = 3.dp)
                    )
                }
            }
            Text(
                "点这里看新手引导 →",
                fontSize = 11.sp,
                color = PinkSoft,
                modifier = Modifier.padding(top = 10.dp)
            )
        }
    }
}

/** 状态主卡：呼吸灯 + 状态词 + 机器人名 + 四格统计 */
@Composable
private fun StatusHero(snap: Runtime.Snapshot) {
    val color = stateColor(snap.state)
    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PulseDot(color, 11)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stateText(snap.state),
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = color
                )
                Text(
                    snap.detail.ifBlank { "等待启动" },
                    fontSize = 11.sp,
                    color = TextFaint,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            StatusPill(
                text = if (snap.botName.isBlank()) "未连接" else "已连接",
                color = if (snap.botName.isBlank()) TextFaint else Green
            )
        }

        Row(
            modifier = Modifier.padding(top = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "当前身份",
                fontSize = 10.sp,
                color = TextFaint
            )
            Text(
                snap.botName.ifBlank { Prefs.current.persona.name },
                fontSize = 13.sp,
                color = TextMain,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(start = 8.dp)
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 14.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF120E22).copy(alpha = 0.55f))
                .padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            MiniStat("收到", snap.received.toString(), Cyan)
            StatDivider()
            MiniStat("发出", snap.sent.toString(), Green)
            StatDivider()
            MiniStat("失败", snap.fails.toString(), if (snap.fails > 0) Red else TextFaint)
            StatDivider()
            MiniStat("在线", uptime(snap.since, snap.state), PinkSoft)
        }
    }
}

@Composable
private fun StatDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(24.dp)
            .background(Stroke.copy(alpha = 0.7f))
    )
}

@Composable
private fun ActionBar(
    running: Boolean,
    scope: kotlinx.coroutines.CoroutineScope,
    ctx: android.content.Context,
    onTalk: () -> Unit,
    onChecked: (String) -> Unit
) {
    var checking by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (running) {
            Ghost("停止机器人") { BotService.stop(ctx) }
        } else {
            Primary("启动机器人") {
                Prefs.saveNow()
                BotService.start(ctx)
            }
        }
        Ghost("测试对话", onClick = onTalk)
    }
    Ghost(
        if (checking) "自检中…" else "一键自检",
        modifier = Modifier.fillMaxWidth()
    ) {
        if (checking) return@Ghost
        checking = true
        scope.launch {
            val sb = StringBuilder()
            val token = withContext(Dispatchers.IO) { runCatching { QqApi.accessToken(force = true) } }
            sb.append(if (token.isSuccess) "✓ 机器人凭证\n" else "✗ 凭证：${token.exceptionOrNull()?.message}\n")
            val gw = withContext(Dispatchers.IO) { runCatching { QqApi.gatewayUrl() } }
            sb.append(if (gw.isSuccess) "✓ 网关地址\n" else "✗ 网关：${gw.exceptionOrNull()?.message}\n")
            val ai = withContext(Dispatchers.IO) {
                runCatching {
                    AiApi.chat(
                        listOf(
                            AiApi.Msg("system", "只回一个字：好"),
                            AiApi.Msg("user", "在吗")
                        ),
                        Prefs.current.ai
                    )
                }
            }
            sb.append(if (ai.isSuccess) "✓ 模型接口\n" else "✗ 模型：${ai.exceptionOrNull()?.message}\n")
            sb.append(if (KeepAlive.ignoringBattery(ctx)) "✓ 电池白名单\n" else "✗ 电池白名单未开\n")
            sb.append(if (KeepAlive.notificationsEnabled(ctx)) "✓ 通知权限\n" else "✗ 通知权限未开\n")
            sb.append(if (KeepAlive.hasAllFiles()) "✓ 文件权限\n" else "△ 文件权限未开（发本机文件会失败）")
            checking = false
            onChecked(sb.toString())
        }
    }
    if (running) {
        Hint("后台常驻已开启。加入电池白名单会更稳。")
    }
}

/**
 * 更新卡：检查 / 下载 / 安装三步都在卡片里闭环，不跳浏览器。
 * 空闲时是低调的一行，有新版本时才升级成粉紫高亮，避免平时抢主状态卡的注意力。
 */
@Composable
private fun UpdateCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by Updater.status.collectAsState()
    val current = remember { Updater.currentVersion(ctx) }

    val highlight = status is Updater.Status.Available || status is Updater.Status.Ready

    if (!highlight && status is Updater.Status.Idle) {
        // 首次进入还没查完：显示轻量入口
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 5.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF171229).copy(alpha = 0.7f))
                .clickable { scope.launch { Updater.check(ctx, silent = false) } }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("当前版本 v$current", fontSize = 12.sp, color = TextFaint, modifier = Modifier.weight(1f))
            Text("检查更新", fontSize = 12.sp, color = Pink, fontWeight = FontWeight.Medium)
        }
        return
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(
                if (highlight) Brush.linearGradient(
                    listOf(Pink.copy(alpha = 0.18f), Violet.copy(alpha = 0.12f))
                ) else CardBrush
            )
            .border(
                1.dp,
                if (highlight) Pink.copy(alpha = 0.4f) else Stroke.copy(alpha = 0.5f),
                RoundedCornerShape(20.dp)
            )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            when (val s = status) {
                is Updater.Status.Checking -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PulseDot(Cyan, 8)
                        Text(
                            "正在检查更新…",
                            fontSize = 13.sp,
                            color = TextDim,
                            modifier = Modifier.padding(start = 10.dp)
                        )
                    }
                }

                is Updater.Status.UpToDate -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge("✓", Green)
                        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                            Text("已是最新版本", fontSize = 14.sp, color = TextMain, fontWeight = FontWeight.Medium)
                            Text("v${s.current}", fontSize = 11.sp, color = TextFaint)
                        }
                        TinyBtn("再查一次", Cyan) {
                            scope.launch { Updater.check(ctx, silent = false) }
                        }
                    }
                }

                is Updater.Status.Available -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge("⬆", Pink)
                        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(
                                "发现新版本 ${s.release.version}",
                                fontSize = 14.sp,
                                color = Pink,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                buildString {
                                    append("当前 v$current")
                                    if (s.release.sizeBytes > 0) {
                                        append(" · ")
                                        append("%.1f MB".format(s.release.sizeBytes / 1024f / 1024f))
                                    }
                                },
                                fontSize = 11.sp,
                                color = TextFaint
                            )
                        }
                    }
                    if (s.release.notes.isNotBlank()) {
                        Text(
                            s.release.notes.lineSequence()
                                .filter { it.isNotBlank() }
                                .take(4)
                                .joinToString("\n") { "· " + it.trim().take(70) },
                            fontSize = 11.sp,
                            color = TextDim,
                            lineHeight = 17.sp,
                            modifier = Modifier.padding(top = 10.dp)
                        )
                    }
                    Row(
                        modifier = Modifier.padding(top = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Primary("下载并安装") {
                            scope.launch { Updater.download(ctx, s.release) }
                        }
                        Ghost("查看说明") {
                            Updater.openReleasePage(ctx, s.release.htmlUrl)
                        }
                    }
                }

                is Updater.Status.Downloading -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge("↓", Cyan)
                        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(
                                "正在下载 ${s.release.version}",
                                fontSize = 14.sp,
                                color = TextMain,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                "${(s.progress * 100).toInt()}%  ·  ${s.done / 1024} / ${s.total / 1024} KB",
                                fontSize = 11.sp,
                                color = TextFaint
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    ThinProgress(s.progress)
                }

                is Updater.Status.Ready -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge("✓", Green)
                        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(
                                "${s.release.version} 已下载",
                                fontSize = 14.sp,
                                color = TextMain,
                                fontWeight = FontWeight.Medium
                            )
                            Text("签名已核验，可直接覆盖安装", fontSize = 11.sp, color = TextFaint)
                        }
                    }
                    Row(
                        modifier = Modifier.padding(top = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Primary("立即安装") {
                            if (!Updater.canInstall(ctx)) {
                                Updater.openInstallPermission(ctx)
                            } else {
                                Updater.install(ctx, s.apk).onFailure {
                                    Updater.openInstallPermission(ctx)
                                }
                            }
                        }
                        Ghost("稍后") { Updater.clearDownloaded(ctx) }
                    }
                }

                is Updater.Status.Failed -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBadge("!", Amber)
                        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                            Text("检查更新失败", fontSize = 14.sp, color = TextMain, fontWeight = FontWeight.Medium)
                            Text(s.message.take(80), fontSize = 11.sp, color = TextFaint)
                        }
                        TinyBtn("重试", Amber) {
                            scope.launch { Updater.check(ctx, silent = false) }
                        }
                    }
                }

                Updater.Status.Idle -> Unit
            }
        }
    }
}

@Composable
private fun MiniStat(label: String, value: String, tint: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, fontSize = 17.sp, color = tint, fontWeight = FontWeight.Bold)
        Text(label, fontSize = 10.sp, color = TextFaint, modifier = Modifier.padding(top = 2.dp))
    }
}

private fun uptime(since: Long, state: Runtime.State): String {
    if (state != Runtime.State.ONLINE || since <= 0) return "-"
    val sec = (System.currentTimeMillis() - since) / 1000
    return when {
        sec < 60 -> "${sec}s"
        sec < 3600 -> "${sec / 60}m"
        else -> "${sec / 3600}h"
    }
}

/** 主页的快捷入口：图标胶囊 + 两行文字，间距与色相统一 */
@Composable
fun QuickTile(emoji: String, title: String, desc: String, tint: Color = Pink, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .clip(RoundedCornerShape(17.dp))
            .background(Color(0xFF161128).copy(alpha = 0.72f))
            .border(1.dp, Stroke.copy(alpha = 0.35f), RoundedCornerShape(17.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconBadge(emoji, tint)
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, fontSize = 14.sp, color = TextMain, fontWeight = FontWeight.Medium)
            Text(desc, fontSize = 11.sp, color = TextFaint, modifier = Modifier.padding(top = 2.dp))
        }
        Text("›", fontSize = 18.sp, color = StrokeLight)
    }
}

@Composable
fun BottomBar(current: String, onSelect: (String) -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(Color(0xFF171229).copy(alpha = 0.96f))
            .border(1.dp, Stroke.copy(alpha = 0.55f), RoundedCornerShape(22.dp))
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Tab("🏠", "主页", current == "home") { onSelect("home") }
            Tab("💬", "测试", current == "talk") { onSelect("talk") }
            Tab("⚙️", "设置", current == "settings") { onSelect("settings") }
        }
    }
}

/** 选中的 Tab 有粉色胶囊底，未选中只留灰字，一眼看出所在位置 */
@Composable
private fun Tab(icon: String, label: String, active: Boolean, onClick: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .then(
                if (active) Modifier.background(Pink.copy(alpha = 0.14f))
                else Modifier
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 6.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(icon, fontSize = 17.sp)
        }
        Text(
            label,
            fontSize = 10.sp,
            color = if (active) Pink else TextFaint,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(top = 2.dp)
        )
    }
}

@Composable
fun SettingsScreen(onOpen: (String) -> Unit, onBack: () -> Unit) {
    val cfg by Prefs.state.collectAsState()
    Page(title = "设置", subtitle = "所有数据都存在本机", onBack = onBack) {
        SectionTitle("运行")
        CardBox {
            ActionRow("接入与连接", "AppID、密钥、备用网关") { onOpen("connect") }
            Line()
            ActionRow("权限与保活", "电池白名单、自启动、所有文件") { onOpen("perms") }
            Line()
            ActionRow("运行日志", "最近的收发与报错") { onOpen("logs") }
        }

        SectionTitle("机器人")
        CardBox {
            ActionRow("人设与回复", cfg.persona.name) { onOpen("persona") }
            Line()
            ActionRow("记忆库", Memory.summaryLine()) { onOpen("memory") }
            Line()
            ActionRow("回复与分句", if (cfg.send.split) "分句已开 · 最多 ${cfg.send.maxSegments} 段" else "整段发送") { onOpen("send") }
            Line()
            ActionRow("模型接口", cfg.ai.model) { onOpen("ai") }
            Line()
            ActionRow("菜单按钮", "${cfg.menus.size} 个菜单") { onOpen("menus") }
        }

        SectionTitle("内容")
        CardBox {
            ActionRow("语音 TTS", if (cfg.tts.enabled) "已开启" else "未开启") { onOpen("voice") }
            Line()
            ActionRow("表情包", "${cfg.stickers.size} 张") { onOpen("stickers") }
            Line()
            ActionRow(
                "文件发送",
                if (cfg.send.allowPlainFile) "上限 ${cfg.send.fileMaxMb}MB · 支持任意文件" else "只发图片 / 视频 / 语音"
            ) { onOpen("files") }
            Line()
            ActionRow("快捷指令", "自定义触发词与提示词") { onOpen("shortcuts") }
        }

        SectionTitle("模型与数据")
        CardBox {
            ActionRow("模型分配", "对话 / 识图 / 语音 / 画图") { onOpen("routing") }
            Line()
            ActionRow("备份与恢复", "整包导出与还原") { onOpen("backup") }
        }

        SectionTitle("其他")
        CardBox {
            ActionRow("新手引导", "重新看一遍怎么配") { onOpen("guide") }
            Line()
            ActionRow("关于与开源", "版本、更新、许可、联系方式") { onOpen("about") }
        }
    }
}