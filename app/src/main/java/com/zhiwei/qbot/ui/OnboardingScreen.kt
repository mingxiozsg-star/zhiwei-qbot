package com.zhiwei.qbot.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zhiwei.qbot.bot.Runtime
import com.zhiwei.qbot.core.Prefs
import com.zhiwei.qbot.util.KeepAlive

/**
 * 全屏新手引导。
 *
 * 与旧版的区别（旧版是 `SimpleDialog`，点「跳过」或按返回键就永久不再出现）：
 * 1. **全屏覆盖**，压住底栏与所有页面，没有遮罩外点击这种「隐性取消」；
 * 2. **返回键被吞掉**（由 MainActivity 侧注册的 BackHandler 拦住），不提供跳过入口；
 * 3. 只有走到最后一步点「完成」才写 `onboarded=true`；
 * 4. 中途要去填 AppID 可以「临时让路」跳到配置页，回来继续，进度不丢。
 *
 * 唯一的出路就是把它走完——这正是「不可随意取消」的实现方式。
 * 但仍然保留「去配置」的跳转，否则真被卡住的用户只能卸载。
 */
@Composable
fun OnboardingFlow(onOpen: (String) -> Unit, onFinish: () -> Unit) {
    val cfg by Prefs.state.collectAsState()
    val snap by Runtime.snap.collectAsState()
    val ctx = LocalContext.current
    var step by rememberSaveable { mutableStateOf(0) }
    // 每次翻页重算一次权限态：用户可能刚去设置里开了通知再滑回来
    var tick by remember { mutableStateOf(0) }

    val hasCredential = cfg.appId.isNotBlank() && cfg.appSecret.isNotBlank()
    val hasAi = cfg.ai.apiKey.isNotBlank() && cfg.ai.model.isNotBlank()
    val hasPerm = remember(tick) { KeepAlive.ignoringBattery(ctx) && KeepAlive.notificationsEnabled(ctx) }
    val online = snap.state == Runtime.State.ONLINE

    val steps = listOf(
        OnbStep(
            badge = "👋",
            title = "这是你的 QQ 机器人",
            lead = "一台手机上跑完的官方接口机器人，不用服务器、不用扫码登录。",
            points = listOf(
                "消息走 QQ 官方 WebSocket，机器人被拉进群或私聊就会自动回。",
                "记忆按人存，群里私聊聊过的人在另一个群也认得。",
                "后台常驻靠前台服务 + 双进程守护，配好就不用再打开它。"
            ),
            done = true,
            route = null,
            action = null
        ),
        OnbStep(
            badge = "🔑",
            title = "第一步：拿 AppID / AppSecret",
            lead = "去 open.qq.com 建一个机器人应用，开发设置里就有这两串。",
            points = listOf(
                "「接收消息类型」要改成全部，否则群里收不到消息。",
                "机器人得先被拉进群，且群里 @ 它才会触发（默认只认 @）。",
                "沙箱环境可选：调试期勾上，正式上线前再关掉。"
            ),
            done = hasCredential,
            route = "connect",
            action = "去填凭证"
        ),
        OnbStep(
            badge = "🧠",
            title = "第二步：接一个模型",
            lead = "任何 OpenAI 兼容接口都行：官方、中转站、本地都认。",
            points = listOf(
                "填 BaseURL + Key + 模型名，点「测试一句」能回话就算通了。",
                "要识图就再配「识图」那栏，支持多模态的模型才能看图。",
                "不填模型也能跑指令（/状态、/文件），但不会聊天。"
            ),
            done = hasAi,
            route = "ai",
            action = "去配模型"
        ),
        OnbStep(
            badge = "🛡️",
            title = "第三步：开权限，别让它半夜掉线",
            lead = "国产 ROM 会主动掐后台，这两项不开关掉是必然的。",
            points = listOf(
                "通知权限：前台服务没有通知会被系统直接掐掉。",
                "电池优化白名单：进了白名单才允许它在 Doze 下被闹钟叫醒。",
                "自启动按机型手动允许；要发文件再开「访问所有文件」。"
            ),
            done = hasPerm,
            route = "perms",
            action = "去开权限"
        ),
        OnbStep(
            badge = "🚀",
            title = "第四步：启动，然后在 QQ 里说话",
            lead = "点启动后状态变「在线」，就可以在 QQ 里找它了。",
            points = listOf(
                "群里 @它 说话；私聊直接发。发 /菜单 看按钮。",
                "点下面的「完成」才算走完引导，之后不会再拦你。",
                "想换回来：主页 → 新手引导，随时重看。"
            ),
            done = online,
            route = "guide",
            action = "看完整说明"
        )
    )

    val last = steps.lastIndex
    val current = steps[step.coerceIn(0, last)]
    val progress by animateFloatAsState(
        targetValue = (step + 1f) / steps.size,
        animationSpec = tween(320),
        label = "onbProgress"
    )

    AuroraBackground {
        Column(modifier = Modifier.fillMaxSize()) {

            // 顶部：品牌行 + 分段进度
            Column(modifier = Modifier.padding(start = 22.dp, end = 22.dp, top = 26.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(PinkBrush),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("知", fontSize = 15.sp, color = Color(0xFF12060D), fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "知微 QQ 机器人",
                        fontSize = 15.sp,
                        color = TextMain,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        "${step + 1} / ${steps.size}",
                        fontSize = 12.sp,
                        color = TextFaint
                    )
                }
                Spacer(Modifier.height(16.dp))
                // 分段进度条：四段独立小条，比单条长条更清楚「还剩几步」
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    steps.forEachIndexed { i, _ ->
                        val active = i <= step
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(4.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(if (active) Pink else CardBg3)
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "第 ${step + 1} 步，共 ${steps.size} 步 · 大约 10 分钟",
                    fontSize = 10.sp,
                    color = TextFaint
                )
            }

            // 中部：可滚动内容
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp)
                    .padding(top = 18.dp, bottom = 10.dp)
            ) {
                CardBox {
                    Row(verticalAlignment = Alignment.Top) {
                        IconBadge(current.badge, if (current.done) Green else Pink)
                        Column(modifier = Modifier.padding(start = 12.dp).weight(1f)) {
                            Text(
                                current.title,
                                fontSize = 17.sp,
                                color = TextMain,
                                fontWeight = FontWeight.Bold,
                                lineHeight = 24.sp
                            )
                            if (current.done && current.route != null) {
                                Text(
                                    "✓ 已完成",
                                    fontSize = 11.sp,
                                    color = Green,
                                    modifier = Modifier.padding(top = 3.dp)
                                )
                            }
                        }
                    }
                    Text(
                        current.lead,
                        fontSize = 13.sp,
                        color = TextDim,
                        lineHeight = 20.sp,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                }

                SectionTitle("要点")
                CardBox {
                    current.points.forEachIndexed { i, p ->
                        Row(
                            modifier = Modifier.padding(vertical = 5.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Box(
                                modifier = Modifier
                                    .padding(top = 7.dp)
                                    .size(5.dp)
                                    .background(Pink.copy(alpha = 0.8f), CircleShape)
                            )
                            Text(
                                p,
                                fontSize = 12.sp,
                                color = TextDim,
                                lineHeight = 19.sp,
                                modifier = Modifier.padding(start = 9.dp)
                            )
                        }
                    }
                }

                if (current.action != null && current.route != null) {
                    Spacer(Modifier.height(6.dp))
                    Ghost(current.action) { tick++; onOpen(current.route) }
                    Hint(
                        if (current.done) "这项已经配好了，可以直接下一步。"
                        else "配完按返回键回来，进度不会丢。"
                    )
                }

                Spacer(Modifier.height(6.dp))
            }

            // 底部：主操作区（固定，不随内容滚动）
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp)
                    .padding(bottom = 22.dp, top = 4.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(CardBg.copy(alpha = 0.55f))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress)
                            .height(4.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Brush.horizontalGradient(listOf(Pink, Cyan)))
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (step > 0) {
                        Ghost("上一步", modifier = Modifier.weight(1f)) { step-- }
                    }
                    Primary(
                        text = if (step == last) "完成，进入应用" else "下一步",
                        modifier = Modifier
                            .weight(if (step > 0) 1.4f else 1f)
                            .heightIn(min = 48.dp)
                    ) {
                        if (step == last) {
                            Prefs.setOnboarded(true)
                            Prefs.saveNow()
                            onFinish()
                        } else {
                            step++
                            tick++
                        }
                    }
                }
                if (step == last) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "点「完成」后不再拦你。想重看：主页 → 新手引导。",
                        fontSize = 10.sp,
                        color = TextFaint,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

/** 单步描述。`route` 为空表示这步没有可跳转的配置页（纯说明） */
private data class OnbStep(
    val badge: String,
    val title: String,
    val lead: String,
    val points: List<String>,
    val done: Boolean,
    val route: String?,
    val action: String?
)
