package com.zhiwei.qbot.bot

import com.zhiwei.qbot.core.MenuButton
import com.zhiwei.qbot.core.MenuDef
import org.json.JSONArray
import org.json.JSONObject

/**
 * QQ 内嵌键盘（消息按钮）。
 *
 * action.type 的官方语义（这是之前点不动按钮的直接原因之一）：
 * - 0：跳转链接，data 是 URL；
 * - 1：**输入指令**——点击后把 data 填进输入框，用户还得自己按发送；
 * - 2：**回调**——点击后由平台直接推 INTERACTION_CREATE，机器人立刻能收到。
 *
 * 旧代码把回调按钮写成了 type=1，于是点下去只是「把指令塞进输入框」，
 * 后台永远收不到 INTERACTION_CREATE，表现就是「点了没反应」。
 * 现在只有明确要「只填框不发送」时才用 1，其余一律 2（回调）。
 *
 * 另外两条硬限制这里做截断：每行最多 5 个、最多 5 行。
 */
object Keyboard {

    fun build(menu: MenuDef): JSONObject {
        val rows = JSONArray()
        val perRow = menu.perRow.coerceIn(1, 5)
        val buttons = menu.buttons.take(25)
        buttons.chunked(perRow).take(5).forEachIndexed { rowIndex, rowButtons ->
            val row = JSONObject()
            val arr = JSONArray()
            rowButtons.forEachIndexed { i, b ->
                // id 用「在整张菜单里的全局序位」，不是行内序号：
                // 回调只带 button_id 时，反查侧要能用同一个下标算回来，
                // 而反查侧手里只有扁平列表，不可能重建「第几行第几个」。
                val flat = rowIndex * perRow + i
                arr.put(button(b, flat))
            }
            row.put("buttons", arr)
            rows.put(row)
        }
        val content = JSONObject().put("rows", rows)
        return JSONObject().put("content", content)
    }

    /** 按钮 id：位置 + 指令哈希。改指令就必须改 id，否则平台侧会缓存旧按钮 */
    fun idOf(btn: MenuButton, index: Int): String = "b${index}_${btn.command.hashCode()}"

    fun idOf(menu: MenuDef, index: Int): String = idOf(menu.buttons[index], index)

    private fun button(btn: MenuButton, index: Int): JSONObject {
        val label = btn.label.ifBlank { "按钮" }.take(10)
        val render = JSONObject()
            .put("label", label)
            .put("visited_label", label)
            .put("style", if (btn.style == 1) 1 else 0)
        // permission.type=2：所有人可点（0 仅指定用户，1 仅管理员）
        val permission = JSONObject().put("type", 2)
        val action = JSONObject().apply {
            when {
                btn.link -> {
                    put("type", 0)
                    put("data", btn.command)
                    put("unsupport_tips", "请升级 QQ 到最新版本")
                }
                else -> {
                    // 2 = 回调：点一下平台就推 INTERACTION_CREATE，机器人立刻可响应
                    put("type", 2)
                    put("data", btn.command)
                    put("unsupport_tips", "请升级 QQ 到最新版本")
                    // 部分客户端在 type=2 下要求有 enter 行为声明
                    put("enter", false)
                }
            }
            put("permission", permission)
        }
        return JSONObject()
            .put("id", idOf(btn, index))
            .put("render_data", render)
            .put("action", action)
    }
}