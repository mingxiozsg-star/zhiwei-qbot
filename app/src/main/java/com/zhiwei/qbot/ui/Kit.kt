package com.zhiwei.qbot.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 输入框统一外观：半透明填充 + 圆角，聚焦时描边转粉，省掉 Material 的默认下沉线 */
@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = TextMain,
    unfocusedTextColor = TextMain,
    focusedContainerColor = Color(0xFF1C1730),
    unfocusedContainerColor = Color(0xFF17122A),
    focusedBorderColor = Pink.copy(alpha = 0.75f),
    unfocusedBorderColor = Stroke,
    focusedLabelColor = Pink,
    unfocusedLabelColor = TextDim,
    cursorColor = Pink
)

@Composable
fun Field(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    hint: String = "",
    singleLine: Boolean = true,
    secret: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    minLines: Int = 1,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, fontSize = 12.sp) },
        placeholder = if (hint.isBlank()) null else ({ Text(hint, fontSize = 13.sp, color = TextFaint) }),
        singleLine = singleLine,
        minLines = minLines,
        shape = RoundedCornerShape(14.dp),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        colors = fieldColors(),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
    )
}

@Composable
fun NumField(
    label: String,
    value: Int,
    onChange: (Int) -> Unit,
    hint: String = ""
) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        value = text,
        onValueChange = { input ->
            text = input.filter { it.isDigit() }
            text.toIntOrNull()?.let(onChange)
        },
        label = { Text(label, fontSize = 12.sp) },
        placeholder = if (hint.isBlank()) null else ({ Text(hint, fontSize = 13.sp, color = TextFaint) }),
        singleLine = true,
        shape = RoundedCornerShape(14.dp),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        colors = fieldColors(),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
    )
}

@Composable
fun ActionRow(title: String, desc: String = "", trailing: String = "›", onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, color = TextMain)
            if (desc.isNotBlank()) {
                Text(desc, fontSize = 11.sp, color = TextFaint, modifier = Modifier.padding(top = 3.dp))
            }
        }
        Text(trailing, fontSize = 18.sp, color = TextFaint)
    }
}

/** 主按钮：渐变底 + 深字，比纯色填充更有质感 */
@Composable
fun Primary(text: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(15.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.Transparent,
            contentColor = Color(0xFF12060D),
            disabledContainerColor = CardBg3,
            disabledContentColor = TextFaint
        ),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 20.dp, vertical = 11.dp),
        modifier = modifier
            .padding(vertical = 4.dp)
            .then(
                if (enabled) Modifier.background(PinkBrush, RoundedCornerShape(15.dp))
                else Modifier
            )
    ) {
        Text(text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    }
}

/** 次按钮：半透明填充 + 细描边，弱化但可点 */
@Composable
fun Ghost(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(15.dp),
        border = BorderStroke(1.dp, StrokeLight.copy(alpha = 0.55f)),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color(0xFF1B1630),
            contentColor = TextMain
        ),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 18.dp, vertical = 11.dp),
        modifier = modifier.padding(vertical = 4.dp)
    ) {
        Text(text, fontSize = 14.sp)
    }
}

@Composable
fun TinyBtn(text: String, color: Color = Cyan, onClick: () -> Unit) {
    Text(
        text,
        color = color,
        fontSize = 12.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(11.dp))
            .background(color.copy(alpha = 0.12f))
            .border(1.dp, color.copy(alpha = 0.28f), RoundedCornerShape(11.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    )
}

@Composable
fun Line() {
    HorizontalDivider(
        color = Stroke.copy(alpha = 0.6f),
        thickness = 1.dp,
        modifier = Modifier.padding(vertical = 6.dp)
    )
}

@Composable
fun Hint(text: String) {
    Text(
        text,
        fontSize = 11.sp,
        color = TextFaint,
        lineHeight = 16.sp,
        modifier = Modifier.padding(top = 3.dp, bottom = 4.dp)
    )
}

@Composable
fun Chips(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { (value, label) ->
            val active = value == selected
            Text(
                label,
                fontSize = 12.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                color = if (active) Color(0xFF12060D) else TextDim,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .then(
                        if (active) Modifier.background(PinkBrush)
                        else Modifier
                            .background(Color(0xFF1B1630))
                            .border(1.dp, Stroke.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
                    )
                    .clickable { onSelect(value) }
                    .padding(horizontal = 13.dp, vertical = 7.dp)
            )
        }
    }
}

/** 细进度条：背景线性进度，用于更新下载 */
@Composable
fun ThinProgress(progress: Float, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xFF2A2342))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(progress.coerceIn(0f, 1f))
                .height(6.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(PinkBrush)
        )
    }
}

/** 图标胶囊：给菜单项一个统一体量的「图标位」，比裸 Emoji 排得齐 */
@Composable
fun IconBadge(emoji: String, tint: Color = Pink) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(tint.copy(alpha = 0.13f))
            .border(1.dp, tint.copy(alpha = 0.22f), RoundedCornerShape(13.dp)),
        contentAlignment = Alignment.Center
    ) {
        Text(emoji, fontSize = 17.sp)
    }
}

@Composable
fun SimpleDialog(
    title: String,
    text: String,
    confirm: String = "知道了",
    dismiss: String? = null,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardBg2,
        shape = RoundedCornerShape(22.dp),
        title = { Text(title, fontSize = 17.sp, color = TextMain, fontWeight = FontWeight.SemiBold) },
        text = {
            Text(
                text,
                fontSize = 13.sp,
                color = TextDim,
                lineHeight = 19.sp,
                modifier = Modifier.padding(top = 6.dp)
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirm, color = Pink, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = if (dismiss == null) null else ({
            TextButton(onClick = onDismiss) { Text(dismiss, color = TextFaint) }
        })
    )
}