package com.zhiwei.qbot.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ── 调色板 ──────────────────────────────────────────────────────────────
// 深空紫作底，粉做强调，青做信息色。卡片不再用「单层纯色 + 硬边框」，
// 改成「渐变填充 + 顶部亮、底部暗的描边」，靠明度和色相拉开层次。
val Pink = Color(0xFFFF5C9D)
val PinkSoft = Color(0xFFFF8FBC)
val Cyan = Color(0xFF5FD6FF)
val Violet = Color(0xFF8B7BFF)

val BgTop = Color(0xFF120D1E)
val BgBottom = Color(0xFF07060C)
val CardBg = Color(0xFF161224)
val CardBg2 = Color(0xFF1F1A31)
val CardBg3 = Color(0xFF2A2342)
val Stroke = Color(0xFF2E2743)
val StrokeLight = Color(0xFF443A62)
val TextMain = Color(0xFFF4F2FA)
val TextDim = Color(0xFF9B95B3)
val TextFaint = Color(0xFF67607E)
val Green = Color(0xFF3BE59B)
val Amber = Color(0xFFFFC24B)
val Red = Color(0xFFFF6B7B)

/** 卡片填充：左上偏亮、右下偏深，带一点粉紫倾向，比纯灰更有温度 */
val CardBrush = Brush.linearGradient(
    colors = listOf(Color(0xFF201A33), Color(0xFF151123)),
    start = Offset.Zero,
    end = Offset.Infinite
)

/** 主按钮与进度条共用的粉渐变 */
val PinkBrush = Brush.horizontalGradient(listOf(Pink, Color(0xFFFF8CBE)))

@Composable
fun QbotTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = androidx.compose.material3.darkColorScheme(
            primary = Pink,
            secondary = Cyan,
            tertiary = Violet,
            background = BgBottom,
            surface = CardBg,
            surfaceVariant = CardBg2,
            onPrimary = Color(0xFF12060D),
            onSecondary = Color(0xFF02141B),
            onBackground = TextMain,
            onSurface = TextMain,
            outline = Stroke
        ),
        content = content
    )
}

/**
 * 页面背景：底层竖向渐变 + 两块极淡径向光斑（粉在左上、青在右中）。
 * 不打光斑的话整屏就是一块死黑，内容一多就显廉价。
 */
@Composable
fun AuroraBackground(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(BgTop, Color(0xFF0C0916), BgBottom)))
            .drawBehind {
                val r1 = size.width * 0.85f
                val c1 = Offset(size.width * 0.18f, size.height * 0.05f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Pink.copy(alpha = 0.14f), Color.Transparent),
                        center = c1,
                        radius = r1
                    ),
                    radius = r1,
                    center = c1
                )
                val r2 = size.width * 0.7f
                val c2 = Offset(size.width * 0.95f, size.height * 0.58f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Cyan.copy(alpha = 0.10f), Color.Transparent),
                        center = c2,
                        radius = r2
                    ),
                    radius = r2,
                    center = c2
                )
            }
    ) { content() }
}

/** 统一页面骨架：标题栏 + 可滚动内容 */
@Composable
fun Page(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    scroll: Boolean = true,
    content: @Composable () -> Unit
) {
    AuroraBackground {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onBack != null) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(CardBg2)
                            .border(1.dp, StrokeLight.copy(alpha = 0.5f), CircleShape)
                            .clickable(onClick = onBack),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("‹", fontSize = 22.sp, color = Pink, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(12.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = TextMain)
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            subtitle,
                            fontSize = 11.sp,
                            color = TextFaint,
                            modifier = Modifier.padding(top = 2.dp)
                        )
                    }
                }
                if (trailing != null) trailing()
            }
            if (scroll) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp)
                        .padding(bottom = 30.dp)
                ) { content() }
            } else {
                Column(modifier = Modifier.weight(1f)) { content() }
            }
        }
    }
}

/** 分组标题：细竖条 + 文字，竖条用粉紫渐变，成本极低但立刻不土 */
@Composable
fun SectionTitle(text: String) {
    Row(
        modifier = Modifier.padding(start = 4.dp, top = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(width = 3.dp, height = 12.dp)
                .background(Brush.verticalGradient(listOf(Pink, Violet)), RoundedCornerShape(2.dp))
        )
        Text(
            text,
            fontSize = 12.sp,
            color = TextDim,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.6.sp,
            modifier = Modifier.padding(start = 8.dp)
        )
    }
}

@Composable
fun CardBox(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(CardBrush)
            .border(
                width = 1.dp,
                brush = Brush.verticalGradient(
                    listOf(StrokeLight.copy(alpha = 0.7f), Stroke.copy(alpha = 0.3f))
                ),
                shape = RoundedCornerShape(20.dp)
            )
    ) {
        Column(modifier = Modifier.padding(16.dp)) { content() }
    }
}

@Composable
fun Dot(color: Color, size: Int = 8) {
    Box(
        modifier = Modifier
            .size(size.dp)
            .background(color, CircleShape)
    )
}

/**
 * 呼吸发光点：外圈光晕 + 内核。
 * 表示在线状态时，动态的东西比静态色块直观——「它在动」就等於「它活着」。
 */
@Composable
fun PulseDot(color: Color, size: Int = 10) {
    val transition = rememberInfiniteTransition(label = "pulse")
    val halo by transition.animateFloat(
        initialValue = 0.6f,
        targetValue = 0.05f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "halo"
    )
    Box(contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .size((size * 2.2f).dp)
                .alpha(halo)
                .background(
                    Brush.radialGradient(listOf(color.copy(alpha = 0.8f), Color.Transparent)),
                    CircleShape
                )
        )
        Box(
            modifier = Modifier
                .size(size.dp)
                .background(color, CircleShape)
        )
    }
}

@Composable
fun StatusPill(text: String, color: Color) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(color.copy(alpha = 0.12f))
            .border(1.dp, color.copy(alpha = 0.28f), RoundedCornerShape(20.dp))
            .padding(horizontal = 11.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Dot(color, 6)
        Text(text, fontSize = 12.sp, color = color, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun ToggleRow(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, fontSize = 15.sp, color = TextMain)
            if (desc.isNotBlank()) {
                Text(desc, fontSize = 11.sp, color = TextFaint, modifier = Modifier.padding(top = 3.dp))
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF12060D),
                checkedTrackColor = Pink,
                checkedBorderColor = Pink,
                uncheckedThumbColor = Color(0xFF8E88A6),
                uncheckedTrackColor = Color(0xFF272138),
                uncheckedBorderColor = Stroke
            )
        )
    }
}

@Composable
fun SpaceH(h: Int) {
    Spacer(modifier = Modifier.height(h.dp))
}