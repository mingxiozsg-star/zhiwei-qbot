package com.zhiwei.qbot

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.zhiwei.qbot.core.Memory
import com.zhiwei.qbot.core.Prefs
import com.zhiwei.qbot.ui.AboutScreen
import com.zhiwei.qbot.ui.AiScreen
import com.zhiwei.qbot.ui.BackupScreen
import com.zhiwei.qbot.ui.BgBottom
import com.zhiwei.qbot.ui.BottomBar
import com.zhiwei.qbot.ui.ConnectScreen
import com.zhiwei.qbot.ui.FilesScreen
import com.zhiwei.qbot.ui.GuideScreen
import com.zhiwei.qbot.ui.HomeScreen
import com.zhiwei.qbot.ui.LogsScreen
import com.zhiwei.qbot.ui.MenusScreen
import com.zhiwei.qbot.ui.MemoryScreen
import com.zhiwei.qbot.ui.OnboardingFlow
import com.zhiwei.qbot.ui.PermsScreen
import com.zhiwei.qbot.ui.PersonaScreen
import com.zhiwei.qbot.ui.QbotTheme
import com.zhiwei.qbot.ui.RoutingScreen
import com.zhiwei.qbot.ui.SendScreen
import com.zhiwei.qbot.ui.SettingsScreen
import com.zhiwei.qbot.ui.ShortcutsScreen
import com.zhiwei.qbot.ui.StickersScreen
import com.zhiwei.qbot.ui.TalkScreen
import com.zhiwei.qbot.ui.VoiceScreen

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        setContent {
            QbotTheme {
                AppRoot()
            }
        }
    }

    /** 退到后台时把防抖中的配置与记忆落盘，避免进程被回收时丢最后几笔设置 */
    override fun onStop() {
        runCatching { Prefs.saveNow() }
        runCatching { Memory.saveNow() }
        super.onStop()
    }
}

/** 二级页（带返回箭头，底栏隐藏） */
private val SUB_PAGES = setOf(
    "connect", "persona", "send", "ai", "voice", "stickers", "files",
    "menus", "memory", "perms", "logs", "guide", "about",
    "shortcuts", "routing", "backup"
)

@Composable
private fun AppRoot() {
    // 是否已完成引导。用本地状态而不是每次读 Prefs，是为了「同一次会话里刚走完就立刻放行」
    var onboarded by remember { mutableStateOf(Prefs.current.onboarded) }
    var route by rememberSaveable { mutableStateOf(if (Prefs.current.onboarded) "home" else "onb") }
    var backTo by rememberSaveable { mutableStateOf("onb") }

    val open: (String) -> Unit = { target ->
        if (target in SUB_PAGES && route !in SUB_PAGES) backTo = route
        route = target
    }

    // 引导进行中：返回键被吞掉，不允许退出应用，也不允许回到主页绕过引导。
    // 这是「不可随意取消」的关键一环——旧版的 SimpleDialog 按一下返回就永久跳过了。
    val inOnboarding = !onboarded && route == "onb"
    BackHandler(enabled = inOnboarding) {
        // 只让引导自己往前走，系统返回在这里终止
    }
    // 从引导临时跳去配置页时，返回键回到引导而不是主页
    BackHandler(enabled = !inOnboarding && route != "home") {
        route = if (route in SUB_PAGES) backTo else "home"
    }

    Column(modifier = Modifier.fillMaxSize().background(BgBottom)) {
        Box(modifier = Modifier.weight(1f)) {
            when (route) {
                // 全屏引导：不套 Page、不带返回箭头，独占整块内容区
                "onb" -> OnboardingFlow(
                    onOpen = open,
                    onFinish = {
                        onboarded = true
                        route = "home"
                    }
                )
                "home" -> HomeScreen(onOpen = open, onTalk = { route = "talk" })
                "talk" -> TalkScreen()
                "settings" -> SettingsScreen(onOpen = open, onBack = { route = "home" })
                "connect" -> ConnectScreen(onBack = { route = backTo })
                "persona" -> PersonaScreen(onBack = { route = backTo })
                "send" -> SendScreen(onBack = { route = backTo })
                "ai" -> AiScreen(onBack = { route = backTo })
                "voice" -> VoiceScreen(onBack = { route = backTo })
                "stickers" -> StickersScreen(onBack = { route = backTo })
                "files" -> FilesScreen(onBack = { route = backTo })
                "menus" -> MenusScreen(onBack = { route = backTo })
                "memory" -> MemoryScreen(onBack = { route = backTo })
                "shortcuts" -> ShortcutsScreen(onBack = { route = backTo })
                "routing" -> RoutingScreen(onBack = { route = backTo })
                "backup" -> BackupScreen(onBack = { route = backTo })
                "perms" -> PermsScreen(onBack = { route = backTo })
                "logs" -> LogsScreen(onBack = { route = backTo })
                "guide" -> GuideScreen(onBack = { route = backTo }, onOpen = open)
                "about" -> AboutScreen(onBack = { route = backTo })
                else -> HomeScreen(onOpen = open, onTalk = { route = "talk" })
            }
        }
        if (route == "home" || route == "talk" || route == "settings") {
            BottomBar(current = route) { route = it }
        }
    }
}