package com.zhiwei.qbot.bot

import com.zhiwei.qbot.core.Backup
import com.zhiwei.qbot.core.Config
import com.zhiwei.qbot.core.Logs
import com.zhiwei.qbot.core.Memory
import com.zhiwei.qbot.core.Prefs
import com.zhiwei.qbot.core.Shortcut
import com.zhiwei.qbot.core.Shortcuts
import com.zhiwei.qbot.core.Sticker
import com.zhiwei.qbot.core.Store
import com.zhiwei.qbot.net.AiApi
import com.zhiwei.qbot.net.ImageApi
import com.zhiwei.qbot.net.QqApi
import com.zhiwei.qbot.net.TtsApi
import com.zhiwei.qbot.util.DeviceInfo
import com.zhiwei.qbot.util.FileBrowser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * 消息大脑：事件 -> 指令 or AI -> 分句 -> 发出去。
 *
 * 记忆分三层：
 * 1. 短期上下文：每个会话一份滑动窗口；
 * 2. 长期记忆：按人存（Memory），群聊私聊共用，所以私聊聊熟的人在群里也认得；
 * 3. 提示词注入：当前说话人的资料 + 和这句话最相关的几条记忆。
 *
 * 稳定性约定：
 * 1. 同一会话串行（Mutex），并发消息不会把被动回复次数搅乱；
 * 2. 全局最多 4 个模型请求（Semaphore）；
 * 3. 模型失败重试 3 次（指数退避），全失败才回一句人话；
 * 4. 发送流程整体 try/catch，单条消息出错不影响下一条。
 */
object Brain {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val histories = LinkedHashMap<String, MutableList<AiApi.Msg>>()
    private val historyLock = Any()
    private val convLocks = ConcurrentHashMap<String, Mutex>()
    private val aiGate = Semaphore(4)

    /** 由 BotService 注入：/重连 时真正重建网关 */
    var reconnectHook: (() -> Unit)? = null

    fun onDispatch(type: String, d: JSONObject) {
        when (type) {
            "GROUP_AT_MESSAGE_CREATE" -> {
                val groupId = d.optString("group_openid")
                val conv = Conversation(true, groupId, d.optString("id"))
                val author = d.optJSONObject("author")
                // union_openid 是应用级唯一，跨群稳定；member_openid 每个群都不一样
                handleMessage(
                    conv,
                    d.optString("content"),
                    author?.optString("union_openid") ?: "",
                    author?.optString("member_openid") ?: "",
                    author?.optString("member_name") ?: "群友",
                    "群·" + groupId.takeLast(4),
                    d
                )
            }
            "C2C_MESSAGE_CREATE" -> {
                val author = d.optJSONObject("author")
                val userOpenId = author?.optString("user_openid") ?: ""
                val conv = Conversation(false, userOpenId, d.optString("id"))
                handleMessage(
                    conv,
                    d.optString("content"),
                    author?.optString("union_openid") ?: "",
                    userOpenId,
                    author?.optString("username") ?: "对方",
                    "私聊",
                    d
                )
            }
            "AT_MESSAGE_CREATE" -> Logs.i("频道消息暂不处理（本工具只接群聊与单聊）")
            "INTERACTION_CREATE" -> handleInteraction(d)
            "GROUP_ADD_ROBOT" -> greetGroup(d.optString("group_openid"))
            else -> {
                if (Prefs.current.verbose) Logs.i("事件：$type")
            }
        }
    }

    /* ---------------- 入站 ---------------- */

    /**
     * 从事件里捞出图片链接（只看当前这条消息）。
     *
     * QQ 的附件在 `attachments` 里，`content_type` 形如 image/jpeg；
     * `url` 有时是协议相对地址（//multimedia.nt.qq.com.cn/...），必须补 https。
     * 只取前 4 张：识图模型对多图有额外计费与长度限制，超过也没意义。
     */
    private fun imageUrls(d: JSONObject): List<String> = collectImages(d)

    /** 从任意消息体里抽图片：`attachments` 与 `msg_elements` 两种结构都认 */
    private fun collectImages(d: JSONObject): List<String> {
        val out = ArrayList<String>()
        fun scan(arr: org.json.JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                // msg_elements 里可能再套一层 attachment
                val node = a.optJSONObject("attachment") ?: a
                val type = node.optString("content_type").lowercase()
                val name = node.optString("filename").lowercase()
                val isImage = type.startsWith("image/") ||
                    name.endsWith(".jpg") || name.endsWith(".jpeg") ||
                    name.endsWith(".png") || name.endsWith(".webp") || name.endsWith(".gif")
                if (!isImage) continue
                val url = node.optString("url").trim()
                if (url.isBlank()) continue
                out.add(if (url.startsWith("//")) "https:$url" else url)
                if (out.size >= 4) return
            }
        }
        scan(d.optJSONArray("attachments"))
        if (out.isEmpty()) scan(d.optJSONArray("msg_elements"))
        return out
    }

    /**
     * 解析「引用/携带」场景里的图片。
     *
     * 用户在群里引用一张图再 @ 机器人时，图片在原消息里，当前事件只带一个
     * `message_reference.message_id`。以前只读顶层 `attachments`，
     * 于是模型收到的是「（发了图片）」这类空描述，只能瞎猜。
     * 这里按引用 id 回查一次原消息，把附件捞出来。
     */
    private fun referencedImages(d: JSONObject): List<String> {
        val ref = d.optJSONObject("message_reference") ?: return emptyList()
        val mid = ref.optString("message_id").ifBlank { ref.optString("id") }
        if (mid.isBlank()) return emptyList()
        val groupOpenId = d.optString("group_openid")
        val userOpenId = d.optJSONObject("author")?.optString("user_openid") ?: ""
        val fetched = runCatching {
            QqApi.getMessage(
                isGroup = groupOpenId.isNotBlank(),
                openId = groupOpenId.ifBlank { userOpenId },
                messageId = mid
            )
        }.onFailure { Logs.w("拉取被引用消息失败：${it.message}") }.getOrNull()
        if (fetched == null) {
            Logs.w("引用消息 $mid 没拉到，本次只能按无图处理")
            return emptyList()
        }
        val imgs = collectImages(fetched)
        if (imgs.isNotEmpty()) Logs.i("引用消息里找到 ${imgs.size} 张图片，一起送去识图")
        return imgs
    }

    private fun clean(raw: String): String =
        raw.replace(Regex("<@!?[A-Za-z0-9]+>"), "")
            .replace('\u2005', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()

    /** 同一会话一把锁，避免两句并发把上下文和 msg_seq 搅在一起 */
    private fun lockFor(key: String): Mutex {
        if (convLocks.size > 80) convLocks.clear()
        return convLocks.computeIfAbsent(key) { Mutex() }
    }

    /**
     * 见到一个人：先把 [unionId]（跨群唯一）与 [openId]（群内唯一）归并成同一个人，
     * 再更新资料、落一条原始对话。返回合并后的主键，供提示词与后续写入复用。
     */
    private fun rememberPerson(unionId: String, openId: String, senderName: String, text: String, scene: String): String {
        if (!Prefs.current.memory.enabled) return openId
        val key = Memory.resolve(unionId, openId).ifBlank { openId }
        if (key.isBlank()) return ""
        Memory.touch(key, senderName)
        // 关键：每句话都落库，不再靠正则「抠喜好」，聊天记录本身就是记忆
        if (Prefs.current.memory.rememberAll) {
            Memory.rememberMsg(key, text, fromUser = true, scene = scene)
        }
        Memory.mineFromMessage(key, text)
        return key
    }

    private fun handleMessage(
        conv: Conversation,
        raw: String,
        unionId: String,
        openId: String,
        senderName: String,
        scene: String,
        event: JSONObject? = null
    ) {
        if (conv.openId.isBlank()) return
        val text = clean(raw)
        // 本条的图片：纯字段解析，不联网，留在事件线程上没问题
        val inlineImages = if (event != null) imageUrls(event) else emptyList()
        val needRef = inlineImages.size < 4 && event?.optJSONObject("message_reference") != null
        if (text.isBlank() && inlineImages.isEmpty() && !needRef) return

        scope.launch {
            /*
             * 引用回查是一次真实 HTTP 请求（最坏 20 秒超时）。以前它在 handleMessage
             * 里同步执行，而 handleMessage 是被 Gateway 的读循环直接调用的——
             * 一旦用户引用的那条消息查得慢，整个 WebSocket 事件处理就被卡住，
             * 心跳 ACK 跟着停，表现就是「有人在群里引用了张图，机器人整体卡死/掉线」。
             * 所以整段挪进 IO 协程，读循环立刻返回。
             */
            val images = LinkedHashSet<String>()
            images.addAll(inlineImages)
            if (images.size < 4 && needRef && event != null) {
                images.addAll(referencedImages(event))
            }
            val imgList = images.take(4)
            if (imgList.isNotEmpty()) Logs.i("收到 ${imgList.size} 张图片，走识图")
            if (text.isBlank() && imgList.isEmpty()) return@launch

            Logs.i("[${if (conv.isGroup) "群" else "私聊"}] ${senderName.ifBlank { "某人" }}：${text.take(60)}")
            val memText = if (imgList.isEmpty()) text
            else (text.ifBlank { "（发了 ${imgList.size} 张图）" } + " [图片×${imgList.size}]")
            val memKey = rememberPerson(unionId, openId, senderName, memText, scene)
            // 权限判定仍用平台原始 id（管理员列表里填的是 openid / union_openid）
            val ownerId = openId.ifBlank { unionId }
            lockFor(convKey(conv)).withLock {
                try {
                    // 带图就别当指令解析了，直接交给识图模型看
                    if (imgList.isEmpty() && routeCommand(text, conv, ownerId, senderName, memKey = memKey)) return@withLock
                    val cfg = Prefs.current
                    if (conv.isGroup && !cfg.aiGroup) return@withLock
                    if (!conv.isGroup && !cfg.aiC2c) return@withLock
                    replyWithAi(conv, text, memKey, senderName, ownerId, imgList)
                } catch (e: Exception) {
                    Logs.e("处理消息出错：${e.message}")
                }
            }
        }
    }

    private fun handleInteraction(d: JSONObject) {
        val interactionId = d.optString("id")
        if (interactionId.isBlank()) return
        QqApi.ackInteraction(interactionId)
        val data = d.optJSONObject("data")
        val resolved = data?.optJSONObject("resolved")

        /*
         * 指令来源有两个字段，缺一不可：
         * 1. resolved.button_data —— 平台把按钮的 action.data 原样回传；
         * 2. data.button_data / data.resolved.button_id 兜底 —— 不同版本回调结构有差异，
         *    老代码只读第一个，字段一变就整条回调被当成「空指令」直接 return，
         *    表现正是「点按钮没有任何反应」。现在多路兜底，并在日志里打全量 JSON 便于排查。
         */
        val command = resolved?.optString("button_data")?.trim().orEmpty()
            .ifBlank { data?.optString("button_data")?.trim().orEmpty() }
            .ifBlank { d.optString("button_data").trim() }
            .ifBlank {
                // 真拿不到 data 时，退回 button_id → 反查菜单配置里同 id 的按钮指令
                val bid = resolved?.optString("button_id").orEmpty()
                    .ifBlank { data?.optString("button_id").orEmpty() }
                commandByButtonId(bid)
            }

        val groupOpenId = d.optString("group_openid")
        val userOpenId = d.optString("user_openid")
            .ifBlank { resolved?.optString("user_id") ?: "" }
            .ifBlank { data?.optString("user_openid") ?: "" }
        val unionOpenId = resolved?.optString("union_openid") ?: d.optString("union_openid")
        val isGroup = groupOpenId.isNotBlank()

        /*
         * 【关键修复】这里原来传的是 interactionId。
         * 但 Conversation.msgId 的语义是「被动回复可以引用的那条**消息** id」，
         * 而 interactionId 是**交互事件**的 id，两者不通用。
         * 拿交互 id 当 msg_id 发给平台，平台回 4xx，日志里就是「发送失败」，
         * 用户看到的则是「点了按钮，机器人没反应」。
         * 正确做法：按被点击的那条原消息 id 回复；拿不到就不带 msg_id（发主动消息）。
         */
        val replyToMsgId = d.optString("msg_id")
            .ifBlank { resolved?.optString("message_id").orEmpty() }
            .ifBlank { data?.optString("message_id").orEmpty() }
            .ifBlank { null }

        val conv = Conversation(isGroup, if (isGroup) groupOpenId else userOpenId, replyToMsgId)
        Logs.i("按钮回调：${command.ifBlank { "(空)" }}｜interaction=${interactionId.take(12)}｜replyMsg=${replyToMsgId ?: "无"}")
        if (command.isBlank()) {
            // 打全量便于对齐平台文档：以前这里静默 return，问题永远查不到
            Logs.w("按钮回调没解析出指令，原始数据：${d.toString().take(600)}")
            return
        }
        val memKey = Memory.resolve(unionOpenId, userOpenId)
        scope.launch {
            lockFor(convKey(conv)).withLock {
                try {
                    if (routeCommand(command, conv, userOpenId, "", fromButton = true)) return@withLock
                    val cfg = Prefs.current
                    if (isGroup && !cfg.aiGroup) return@withLock
                    if (!isGroup && !cfg.aiC2c) return@withLock
                    replyWithAi(conv, command, memKey, "群友", userOpenId)
                } catch (e: Exception) {
                    Logs.e("处理按钮回调出错：${e.message}")
                }
            }
        }
    }

    /**
     * 按 button_id 反查指令。
     *
     * `Keyboard` 生成的按钮 id 形如 `b0_1234567`（序位_指令hash）。
     * 这里直接复用 [Keyboard.idOf]，让「生成 id」和「反查 id」共用同一份规则——
     * 两处各写一遍的话，任何一边改了拼法（行号、每行个数、hash 源）都会静默失配，
     * 表现就是「平台只回 button_id 时点了没反应」。
     */
    private fun commandByButtonId(buttonId: String): String {
        if (buttonId.isBlank()) return ""
        val cfg = Prefs.current
        cfg.menus.forEach { menu ->
            menu.buttons.take(25).forEachIndexed { i, b ->
                if (Keyboard.idOf(b, i) == buttonId) return b.command
            }
        }
        return ""
    }

    private fun greetGroup(groupOpenId: String) {
        if (groupOpenId.isBlank()) return
        val cfg = Prefs.current
        val main = cfg.menus.firstOrNull { it.id == "main" } ?: cfg.menus.firstOrNull()
        if (main == null) {
            Sender.sendText(Conversation(true, groupOpenId, null), cfg.persona.greeting)
        } else {
            Sender.sendText(Conversation(true, groupOpenId, null), cfg.persona.greeting, main)
        }
        Logs.i("已进群，发出开场白")
    }

    /* ---------------- 指令 ---------------- */

    private fun isOwner(senderId: String): Boolean {
        val owners = Prefs.current.owners.split(',', '，', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (owners.isEmpty()) return true
        return owners.any { it == senderId }
    }

    private fun statusText(): String {
        val s = Runtime.snap.value
        val sb = StringBuilder(DeviceInfo.statusText())
        sb.append("\n")
        sb.append("在线 ").append(DeviceInfo.duration(System.currentTimeMillis() - s.since))
        sb.append("｜线路 ").append(s.gateway.ifBlank { "-" }).append('\n')
        sb.append("收发 收 ").append(s.received).append("｜发 ").append(s.sent)
        sb.append("｜失败 ").append(s.fails).append('\n')
        sb.append("记忆 ").append(Memory.summaryLine())
        return sb.toString()
    }

    private fun myMemoryText(memKey: String): String {
        val p = Memory.person(memKey)
            ?: return "我这儿还没有你的资料，多聊几句就记住了。"
        val sb = StringBuilder()
        sb.append("我记得你：").append(p.displayName())
        if (p.names.size > 1) {
            sb.append("（也叫 ").append(p.names.filter { !it.equals(p.name, true) }.take(3).joinToString("、")).append("）")
        }
        sb.append('\n')
        sb.append("聊过 ").append(p.msgCount).append(" 句｜存了 ").append(p.msgs.size).append(" 条对话")
        sb.append("｜第一次见 ").append(dateText(p.firstSeen)).append('\n')
        if (p.aliasIds.isNotEmpty()) {
            sb.append("在 ").append(p.aliasIds.size).append(" 个身份标识下认得你（换群也认）\n")
        }
        if (p.notes.isEmpty()) {
            sb.append("提炼记忆暂时没有，但你说的每句话我都留着，随时能翻。")
        } else {
            p.notes.takeLast(10).forEachIndexed { i, n ->
                sb.append(i + 1).append(". ").append(n.text).append('\n')
            }
            if (p.notes.size > 10) sb.append("……还有 ").append(p.notes.size - 10).append(" 条")
        }
        return sb.toString().trim()
    }

    private fun dateText(at: Long): String =
        runCatching { SimpleDateFormat("MM-dd", Locale.CHINA).format(Date(at)) }.getOrDefault("-")

    private fun routeCommand(
        text: String,
        conv: Conversation,
        ownerId: String,
        senderName: String,
        fromButton: Boolean = false,
        memKey: String = ownerId
    ): Boolean {
        val cfg = Prefs.current
        val lower = text.lowercase()

        cfg.menus.firstOrNull { menu ->
            menu.triggers.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }
                .any { it.equals(text, true) }
        }?.let { menu ->
            Sender.sendMenu(conv, menu)
            return true
        }

        if (lower.startsWith("menu:") || lower.startsWith("菜单:")) {
            val id = text.substringAfter(':').trim()
            val menu = cfg.menus.firstOrNull { it.id == id }
            if (menu != null) Sender.sendMenu(conv, menu) else Sender.sendText(conv, "没这个菜单：$id")
            return true
        }
        // 快捷指令：q / w / e / s 与自然语言「发送某某文档」
        if (handleShortcut(text, conv, ownerId)) return true

        when {
            lower == "/状态" || lower == "状态" -> {
                Sender.sendText(conv, statusText())
                return true
            }
            lower == "/分句开" -> {
                Prefs.update { it.copy(send = it.send.copy(split = true)) }
                Sender.sendText(conv, "分句已开。")
                return true
            }
            lower == "/分句关" -> {
                Prefs.update { it.copy(send = it.send.copy(split = false)) }
                Sender.sendText(conv, "分句已关，整段发。")
                return true
            }
            lower == "/清除" || lower == "/重置" -> {
                synchronized(historyLock) { histories.remove(convKey(conv)) }
                Sender.sendText(conv, "这段对话的记忆清了。（长期记忆还在，发 /忘记 才删）")
                return true
            }
            lower == "/重载" -> {
                Prefs.saveNow()
                Memory.saveNow()
                Sender.sendText(conv, "配置已重载。")
                return true
            }
            lower == "/重连" -> {
                if (!isOwner(ownerId)) {
                    Sender.sendText(conv, "重连只有管理员能动。")
                    return true
                }
                val hook = reconnectHook
                if (hook == null) {
                    Sender.sendText(conv, "机器人没在跑，先在应用里点启动。")
                } else {
                    hook.invoke()
                    Sender.sendText(conv, "已断开重连。")
                }
                return true
            }
            lower.startsWith("/记忆库") -> {
                if (!isOwner(ownerId)) {
                    Sender.sendText(conv, "记忆库只有管理员能看。")
                    return true
                }
                val people = Memory.allPeople()
                if (people.isEmpty()) {
                    Sender.sendText(conv, "记忆库是空的。")
                    return true
                }
                val sb = StringBuilder("记忆库：").append(Memory.summaryLine()).append('\n')
                people.take(8).forEach { p ->
                    sb.append("· ").append(p.displayName()).append("（")
                        .append(p.notes.size).append(" 条记忆，")
                        .append(p.msgs.size).append(" 条对话）\n")
                }
                if (people.size > 8) sb.append("……还有 ").append(people.size - 8).append(" 人")
                Sender.sendText(conv, sb.toString().trim())
                return true
            }
            lower == "/记忆" -> {
                Sender.sendText(conv, myMemoryText(memKey))
                return true
            }
            lower.startsWith("/记住") -> {
                val what = text.substring(3).trim()
                if (what.isBlank()) {
                    Sender.sendText(conv, "写法：/记住 你喜欢猫，讨厌加班")
                    return true
                }
                val parts = what.split('，', ',', '；', ';').map { it.trim() }.filter { it.isNotEmpty() }
                var added = 0
                parts.take(3).forEach { if (Memory.learn(memKey, it, "manual")) added++ }
                Sender.sendText(
                    conv,
                    if (added > 0) "记下了（$added 条）。以后在群里也认得你。" else "这条我好像已经记过了。"
                )
                return true
            }
            lower == "/忘记" || lower == "/忘掉我" -> {
                Memory.forget(memKey)
                Sender.sendText(conv, "行，把你忘干净了。")
                return true
            }
            lower.startsWith("/语音") -> {
                if (!isOwner(ownerId)) {
                    Sender.sendText(conv, "语音只有管理员能点。")
                    return true
                }
                val say = text.removePrefix("/语音").trim()
                if (say.isBlank()) {
                    Sender.sendText(conv, "写法：/语音 要说的话")
                    return true
                }
                scope.launch { speak(conv, say, report = true) }
                return true
            }
            lower.startsWith("/画图") || lower.startsWith("/画") -> {
                val prompt = text.substringAfter(' ').trim()
                if (prompt.isBlank()) {
                    Sender.sendText(conv, "写法：/画图 一只在雨里打伞的橘猫，赛博朋克风格")
                    return true
                }
                val holder = conv
                scope.launch {
                    Sender.sendText(holder, "画一张，等我一下。")
                    drawImage(holder, prompt, Prefs.current)
                }
                return true
            }
            lower.startsWith("/表情") || lower.startsWith("/贴纸") -> {
                val name = text.substringAfter(' ').trim()
                if (name.isBlank()) {
                    val names = cfg.stickers.joinToString("、") { it.name }
                    Sender.sendText(conv, if (names.isBlank()) "表情包库是空的，先去应用里加几张。" else "有的：$names")
                    return true
                }
                val sticker = findSticker(name)
                if (sticker == null) Sender.sendText(conv, "没找到这个表情。") else scope.launch { Sender.sendSticker(conv, sticker) }
                return true
            }
            lower.startsWith("/文件") || lower.startsWith("/发送") -> {
                if (!isOwner(ownerId) && !cfg.send.fileForAll) {
                    Sender.sendText(conv, "发文件只有管理员能用。")
                    return true
                }
                val target = text.substring(3).trim()
                if (target.isBlank()) {
                    Sender.sendText(
                        conv,
                        "发本机文件：/文件 /sdcard/Download/a.pdf\n" +
                            "发一整个目录：/文件 /sdcard/Download/资料\n" +
                            "发公网文件：/文件 https://…/a.zip\n" +
                            "快捷写法：q 看文件 · w 找安装包 · e 发安装包 · s 发压缩包\n" +
                            "图片、视频、silk 语音、apk 都能发，其它按普通文件发。"
                    )
                    return true
                }
                scope.launch { Sender.sendFile(conv, target) }
                return true
            }
            lower == "/帮助" || lower == "/指令" -> {
                val main = cfg.menus.firstOrNull { it.id == "main" }
                if (main != null) {
                    Sender.sendMenu(conv, main)
                } else {
                    Sender.sendText(
                        conv,
                        "指令：/状态 /记忆 /记住 内容 /忘记 /文件 路径或目录 /语音 文本 /画图 描述 /表情 名字 /分句开 /分句关 /清除 /重连\n" +
                            "快捷：q 看文件 · w 找安装包 · e 发安装包 · s 发压缩包"
                    )
                }
                return true
            }
        }
        if (fromButton && text.isNotBlank() && !text.startsWith("/")) {
            // 按钮回调了纯文本，交给 AI 当成一句话处理
            return false
        }
        return false
    }

    /* ---------------- 快捷指令 ---------------- */

    /**
     * 快捷指令入口。
     *
     * 触发词不再写死在代码里，而是从 [Shortcuts] 表里查：
     * 用户在设置页加的、改的、禁用的，这里立刻生效，AI 提示词里看到的也是同一份表。
     *
     * 内置动作（列目录/扫 apk/发文件/发目录/备份/状态）走固定实现，
     * 自定义条目可以指定任一种动作，也可以干脆交给 AI。
     */
    private fun handleShortcut(text: String, conv: Conversation, senderId: String): Boolean {
        val raw = text.trim()
        if (raw.isEmpty()) return false
        val cfg = Prefs.current
        val word = raw.substringBefore(' ').trim()
        val arg = raw.substringAfter(' ', "").trim()
        // 中文触发词可能是整句（「目录」「备份」），所以整句也要试着匹配一次
        val hit = Shortcuts.match(cfg, word) ?: Shortcuts.match(cfg, raw)
        if (hit == null) return handleNaturalSend(raw, conv, senderId)
        val param = if (hit.trigger.equals(word, true)) arg else ""

        when (hit.action) {
            Shortcut.ACTION_LIST_DIR -> {
                val target = param.ifBlank { hit.arg.ifBlank { "/sdcard" } }
                scope.launch {
                    val body = runCatching { FileBrowser.listDirectory(target) }
                        .getOrElse { "列不出来：${it.message}" }
                    Sender.sendText(conv, body)
                }
                return true
            }
            Shortcut.ACTION_FIND_APK -> {
                if (!canSendFile(senderId)) {
                    Sender.sendText(conv, "发文件只有管理员能用。")
                    return true
                }
                val key = param.ifBlank { hit.arg }
                scope.launch {
                    val body = runCatching {
                        val list = if (key.isBlank()) FileBrowser.findApks() else FileBrowser.findApks(key)
                        if (list.isEmpty()) {
                            "没扫到安装包。" + (if (key.isBlank()) "试试指定目录：${hit.trigger} /sdcard/Download" else "换个关键词：${hit.trigger} 微信")
                        } else {
                            buildString {
                                append("📦 找到 ").append(list.size).append(" 个安装包：\n")
                                list.forEachIndexed { i, f ->
                                    append(i + 1).append(". ").append(f.name)
                                        .append("（").append(FileBrowser.sizeOf(f)).append("）\n")
                                    append("   ").append(f.absolutePath).append('\n')
                                }
                                append("发哪个就发：e ").append(list.first().absolutePath)
                            }
                        }
                    }.getOrElse { "扫安装包出错：${it.message}" }
                    Sender.sendText(conv, body)
                }
                return true
            }
            Shortcut.ACTION_SEND_APK -> {
                if (!canSendFile(senderId)) {
                    Sender.sendText(conv, "发安装包只有管理员能用。")
                    return true
                }
                val target = param.ifBlank { hit.arg }
                if (target.isBlank()) {
                    Sender.sendText(conv, "写法：${hit.trigger} /sdcard/Download/app.apk\n或：${hit.trigger} /sdcard/Download app.apk")
                    return true
                }
                scope.launch { sendByArg(conv, target, preferApk = true) }
                return true
            }
            Shortcut.ACTION_SEND_FILE -> {
                if (!canSendFile(senderId)) {
                    Sender.sendText(conv, "发文件只有管理员能用。")
                    return true
                }
                val target = param.ifBlank { hit.arg }
                if (target.isBlank()) {
                    Sender.sendText(conv, "写法：${hit.trigger} /sdcard/Download/资料.zip")
                    return true
                }
                scope.launch { sendByArg(conv, target, preferApk = false) }
                return true
            }
            Shortcut.ACTION_SEND_DIR -> {
                if (!canSendFile(senderId)) {
                    Sender.sendText(conv, "发目录只有管理员能用。")
                    return true
                }
                val target = param.ifBlank { hit.arg }
                if (target.isBlank()) {
                    Sender.sendText(conv, "写法：${hit.trigger} /sdcard/Download/某个文件夹")
                    return true
                }
                scope.launch { Sender.sendDirectory(conv, FileBrowser.resolve(target)) }
                return true
            }
            Shortcut.ACTION_BACKUP -> {
                if (!isOwner(senderId)) {
                    Sender.sendText(conv, "备份只有管理员能做。")
                    return true
                }
                scope.launch {
                    val r = runCatching { Backup.backup().getOrThrow() }
                    if (r.isSuccess) {
                        val f = r.getOrThrow()
                        Sender.sendText(conv, "已备份：\n${f.absolutePath}\n${FileBrowser.sizeOf(f)}")
                    } else {
                        Sender.sendText(conv, "备份失败：${r.exceptionOrNull()?.message}")
                    }
                }
                return true
            }
            Shortcut.ACTION_STATUS -> {
                Sender.sendText(conv, statusText())
                return true
            }
            else -> {
                // 交给 AI 的指令：把整句继续往下走
                return handleNaturalSend(raw, conv, senderId)
            }
        }
    }

    private fun canSendFile(senderId: String): Boolean =
        isOwner(senderId) || Prefs.current.send.fileForAll

    /** `e` / `s` 的参数解析：整条路径 → 目录+文件名 → 关键词搜 */
    private fun sendByArg(conv: Conversation, arg: String, preferApk: Boolean) {
        val target = arg.trim().trim('"', '\'', '`')
        if (target.startsWith("http://") || target.startsWith("https://")) {
            Sender.sendFile(conv, target)
            return
        }
        val direct = File(target)
        if (direct.exists() && direct.isFile) {
            Sender.sendFile(conv, direct.absolutePath)
            return
        }
        if (direct.exists() && direct.isDirectory) {
            Sender.sendDirectory(conv, direct.absolutePath)
            return
        }
        // 目录 + 文件名："/sdcard/Download 资料.zip"
        val parts = target.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (parts.size >= 2 && parts.first().startsWith("/")) {
            val dir = parts.first()
            val name = parts.drop(1).joinToString(" ")
            val hits = FileBrowser.findIn(dir, name)
            if (hits.isNotEmpty()) {
                if (hits.size > 1) {
                    Sender.sendText(conv, "找到 ${hits.size} 个，先发最新的：${hits.first().name}")
                }
                Sender.sendFile(conv, hits.first().absolutePath)
                return
            }
            Sender.sendText(conv, "目录里没找到「$name」：$dir\n先看看有什么：q $dir")
            return
        }
        // 只有名字：按类型去常见目录找
        val key = parts.joinToString(" ")
        val hits = if (preferApk) {
            val apks = FileBrowser.findApks(key)
            if (apks.isEmpty()) FileBrowser.search(key, limit = 10) else apks
        } else {
            val archives = FileBrowser.findArchives().filter { it.name.contains(key, true) }
            if (archives.isEmpty()) FileBrowser.search(key, limit = 10) else archives
        }
        if (hits.isEmpty()) {
            Sender.sendText(conv, "没找到「$key」。\n看目录：q /sdcard/Download\n看安装包：w")
            return
        }
        if (hits.size > 1) {
            Sender.sendText(conv, "找到 ${hits.size} 个，先发这个：${hits.first().absolutePath}")
        }
        Sender.sendFile(conv, hits.first().absolutePath)
    }

    /**
     * 自然语言发送：
     * 「发送 /sdcard/Download/a.docx」「把照片 /sdcard/DCIM/a.jpg 发我」
     * 「发个视频 b.mp4」「发送压缩包 /sdcard/Download/资料.zip」
     */
    private fun handleNaturalSend(raw: String, conv: Conversation, senderId: String): Boolean {
        val t = raw.trim()
        if (t.length > 200) return false
        val verbs = listOf("发送", "发给我", "发给我吧", "发一下", "发个", "发一个", "给我发", "传给我", "传一下", "来一份", "来一张", "来一个")
        val kinds = listOf("文档", "文件", "照片", "图片", "视频", "压缩包", "安装包", "apk", "音乐", "音频", "录音")
        val hasVerb = verbs.any { t.contains(it, true) }
        val kind = kinds.firstOrNull { t.contains(it, true) } ?: ""
        if (!hasVerb && kind.isEmpty()) return false
        if (!hasVerb) return false

        // 先看有没有像路径的东西：带 / 或带扩展名的片段
        val candidates = t.split(Regex("[\\s，,。；;：:！!？?]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filter { it.contains('/') || Regex("\\.[A-Za-z0-9]{2,5}$").containsMatchIn(it) }
        val path = candidates.firstOrNull { it.contains('/') }
            ?: candidates.firstOrNull { Regex("\\.[A-Za-z0-9]{2,5}$").containsMatchIn(it) }
        if (path == null) {
            // 只说了类型没说文件：给用法，别硬猜
            if (kind.isNotEmpty() && (t.contains("怎么", true) || t.contains("如何", true))) return false
            return false
        }
        if (!canSendFile(senderId)) {
            Sender.sendText(conv, "发文件只有管理员能用。")
            return true
        }
        val target = if (path.startsWith("/")) {
            path
        } else if (path.contains('/')) {
            "/sdcard/$path"
        } else {
            path
        }
        scope.launch { sendByArg(conv, target, preferApk = kind.contains("安装包") || kind.contains("apk", true)) }
        return true
    }

    /* ---------------- AI ---------------- */

    private fun convKey(conv: Conversation): String =
        (if (conv.isGroup) "g:" else "c:") + conv.openId

    private fun buildSystemPrompt(cfg: Config, isGroup: Boolean): String {
        val p = cfg.persona
        val stickerNames = cfg.stickers.take(12).joinToString("、") { it.name }
        val sb = StringBuilder()
        sb.append("你在 QQ 的").append(if (isGroup) "群聊" else "私聊")
            .append("里跟人聊天。你不是助手程序，你就是【").append(p.name).append("】本人。\n")
        sb.append("【你是谁】你的名字是「").append(p.name).append("」。这是你唯一的名字，")
            .append("无论对方叫什么、昵称是什么、自称什么，都不能把对方的名字当成自己的名字。\n")
        sb.append("【谁是对方】对话里由「某某：」开头的句子，那个「某某」是跟你说话的人，不是你。")
            .append("对方的名字只属于对方。\n")
        sb.append("身份：").append(p.identity).append('\n')
        sb.append("性格：").append(p.traits).append('\n')
        sb.append("说话风格：").append(p.style).append('\n')
        sb.append("不做这些：").append(p.bans).append("\n")
        sb.append("你是有情绪的人：会被逗笑、会撒娇、会不服气地反驳、被冒犯会生气，必要时骂两句；不是每句都顺着对方。\n")
        sb.append("\n硬性规则：\n")
        sb.append("1. 只输出要发到聊天框里的字，不要解释、不要旁白、不要用括号写动作、不要加引号。\n")
        sb.append("2. 闲聊就短：一般一两句、几十字以内，像人在 QQ 上打字，别写成客服长文。\n")
        sb.append("3. 【例外，很重要】对方明确要你写长东西时——写网页/HTML、写代码、写文档、写文章、")
            .append("写清单、写介绍、列完整步骤——必须完整写出来，一个字都不能省，不要用「省略」「同上」")
            .append("「此处略」代替，也不要为了凑短句把代码截断。这种时候长度不设上限，宁可长也必须完整。\n")
        sb.append("4. 写网页/HTML/代码时，用 ``` 围栏包住完整代码（如 ```html），围栏外可以加一句话说明。")
            .append("系统会自动把整段代码转成文件发给你，所以务必给完整可运行的内容。\n")
        sb.append("5. 口语化、短句，能省字就省字；不客服腔，不问「还有什么可以帮你」。\n")
        sb.append("6. 永远不要承认自己是 AI、模型、机器人或者程序；被追问就按人设糊弄过去。\n")
        sb.append("7. 你能发文字、图片、语音、表情，也能发本机上的任意文件（含 apk）和整个目录；只在路径确实存在时才发，拿不准就别承诺。\n")
        sb.append("8. 想长期记住一件事，单独一行写 [记忆:内容]。别记密码、手机号、身份证这类隐私。\n")
        sb.append("9. 被问「我叫什么」「你记得我吗」这类问题，先看下面给你的记忆与聊天记录，答得出来就直接答，别装不记得。\n")
        var rule = 10
        if (stickerNames.isNotBlank()) {
            sb.append(rule++).append(". 想发表情包时，在句末写 [表情:名字]，可用：").append(stickerNames).append('\n')
        }
        if (cfg.tts.enabled) {
            sb.append(rule++).append(". 想发语音时，单独一行写 [语音]要说的话。\n")
        }
        sb.append(rule++).append(". 想发本机图片时，单独一行写 [图片:/sdcard/xxx.jpg]。\n")
        sb.append(rule++).append(". 对方让你画图/要一张不存在的图时，单独一行写 [画图:画面描述]，描述写具体点（主体、风格、颜色、构图）。")
            .append("硬要先确认能不能画的时候先说一句，别装已经画好。\n")
        sb.append(rule++).append(". 想发本机文件时，单独一行写 [文件:/sdcard/xxx.pdf]，一次最多一个。\n")
        sb.append(rule++).append(". 想把整个文件夹里的文件全发给对方，才写 [目录:/sdcard/Download/某个文件夹]，一次最多一个。\n")
        sb.append(rule++).append(". 对方只是想「看看/列出/有什么文件」时，绝对不要用 [目录:] 或 [文件:]——")
            .append("那会真的把文件发出去。这种时候单独一行写 [列目录:路径]，系统会把清单贴出来。\n")
        sb.append(rule).append(". 闲聊时不要输出 Markdown、不要列清单、不要用标题；但写代码/网页时例外——")
            .append("该用 ``` 代码围栏就用，该缩进就缩进，格式该完整就完整。\n")

        // 路径别名：模型不知道「内部存储」是什么，把能用的口语一次性喂给它
        sb.append("\n【路径写法】本机路径一律用绝对路径，常用根目录：")
            .append("/sdcard（也可写「").append(FileBrowser.aliasHint()).append("」）\n")
        sb.append("找不到路径时不要瞎猜，先写 [列目录:/sdcard] 看真实内容。\n")

        // 快捷指令：让模型看得见、会主动推荐，而不是把它当成普通聊天
        val shortcuts = Shortcuts.promptBlock(cfg)
        if (shortcuts.isNotBlank()) {
            sb.append("\n【现在的快捷指令】对方可以直接发这些词，系统会自己处理，你不用模仿也不要复述：\n")
            sb.append(shortcuts).append('\n')
            sb.append("对方问「有什么快捷指令」时，就照上面的列表答。想让他用某条指令时，直接说指令名，别解释原理。\n")
        }

        if (p.extra.isNotBlank()) sb.append("补充设定：").append(p.extra).append('\n')
        if (cfg.ai.extraPrompt.isNotBlank()) sb.append("额外要求：").append(cfg.ai.extraPrompt).append('\n')
        return sb.toString()
    }

    /**
     * 按用途挑模型。
     *
     * 只区分「有没有图片要识图」：带图走 [ModelRouting.vision]，其余走 [ModelRouting.chat]。
     * 槽位没填时 [ModelRouting.effective] 自动回落到全局模型，所以不配也能跑。
     */
    private fun modelFor(cfg: Config, hasImages: Boolean): com.zhiwei.qbot.core.AiConfig {
        if (!cfg.routing.enabled) return cfg.ai
        val slot = if (hasImages) cfg.routing.vision else cfg.routing.chat
        return runCatching { cfg.routing.effective(slot, cfg.ai) }.getOrDefault(cfg.ai)
    }

    /** 当前说话人的资料 + 提炼记忆 + 相关原始对话，直接拼进系统提示词 */
    private fun memoryBlock(cfg: Config, senderId: String, senderName: String, text: String): String {
        if (!cfg.memory.enabled) return ""
        val p = Memory.person(senderId) ?: return ""
        val notes = Memory.recall(senderId, text, cfg.memory.injectLimit.coerceIn(0, 20))
        val sb = StringBuilder()
        sb.append("\n【现在说话的人（不是你）】").append(p.displayName().ifBlank { senderName })
        if (p.names.size > 1) {
            val others = p.names.filter { !it.equals(p.name, true) }.take(3)
            if (others.isNotEmpty()) sb.append("，也叫 ").append(others.joinToString("、"))
        }
        sb.append("｜第一次见 ").append(dateText(p.firstSeen))
        sb.append("｜已经聊过 ").append(p.msgCount).append(" 句")
        if (p.msgs.isNotEmpty()) sb.append("｜存了 ").append(p.msgs.size).append(" 条对话")
        sb.append('\n')
        sb.append("再强调一次：你的名字是「").append(cfg.persona.name).append("」，")
            .append("上面这个名字是对方的，别弄反。\n")
        if (notes.isNotEmpty()) {
            sb.append("【你记得他的事】\n")
            notes.forEachIndexed { i, n -> sb.append(i + 1).append(". ").append(n).append('\n') }
        }
        if (cfg.memory.rememberAll) {
            val history = Memory.recallMsgs(senderId, text, cfg.memory.recallMsgs.coerceIn(0, 20))
            if (history.isNotEmpty()) {
                sb.append("【你们聊过的原话（挑相关的）】\n")
                history.forEach { m ->
                    sb.append(if (m.fromUser) p.displayName() else cfg.persona.name)
                        .append("[").append(Memory.dateText(m.at)).append("]：")
                        .append(m.text.take(120)).append('\n')
                }
            }
        }
        return sb.toString()
    }

    private fun buildMessages(
        cfg: Config,
        key: String,
        text: String,
        senderId: String,
        senderName: String,
        isGroup: Boolean,
        images: List<String> = emptyList()
    ): List<AiApi.Msg> {
        val list = ArrayList<AiApi.Msg>()
        var system = buildSystemPrompt(cfg, isGroup) + memoryBlock(cfg, senderId, senderName, text)
        if (images.isNotEmpty()) {
            system += "\n【这次带了图】对方发来 ${images.size} 张图片，图片就在这条消息里。" +
                "你要真的看图说话：说出你看到了什么，不要泛泛地说“图片很好看”。" +
                "图看不清或看不懂就直说，别编内容。"
        }
        list.add(AiApi.Msg("system", system))
        synchronized(historyLock) {
            histories[key]?.takeLast(cfg.ai.history.coerceIn(0, 40))?.let { list.addAll(it) }
        }
        val body = if (isGroup) "${senderName.ifBlank { "群友" }}：${text.ifBlank { "（发了图片）" }}" else text.ifBlank { "（发了图片）" }
        // images 只挂在最后这条上：历史里的图片地址是会过期的，留着只会让下次请求 404
        list.add(AiApi.Msg("user", body, images))
        return list
    }

    private fun remember(cfg: Config, key: String, user: String, reply: String, isGroup: Boolean, senderName: String) {
        synchronized(historyLock) {
            if (histories.size > 60) {
                val first = histories.keys.firstOrNull()
                if (first != null && first != key) histories.remove(first)
            }
            val list = histories.getOrPut(key) { ArrayList() }
            list.add(AiApi.Msg("user", if (isGroup) "${senderName.ifBlank { "群友" }}：$user" else user))
            list.add(AiApi.Msg("assistant", reply))
            val cap = cfg.ai.history.coerceIn(0, 40)
            while (list.size > cap * 2) list.removeAt(0)
        }
    }

    /**
     * 走模型拿回复。
     *
     * 两处提速/放开：
     * 1. 用 [AiApi.chatStream] 流式读取——首字延迟从「整段生成完」降到「第一句生成完」；
     * 2. 流式期间只要攒出一个完整句子就先发出去（见下方 `streamSafe` 判定），
     *    用户看到的不是转圈，而是字在往外蹦。
     *
     * 完整文本仍会照常落库、进记忆、走 [deliver] 发剩余的——不因为「抢发」丢内容。
     */
    private suspend fun replyWithAi(
        conv: Conversation,
        text: String,
        memKey: String,
        senderName: String,
        ownerId: String = memKey,
        images: List<String> = emptyList()
    ) {
        val cfg = Prefs.current
        val key = convKey(conv)
        val messages = buildMessages(cfg, key, text, memKey, senderName, conv.isGroup, images)
        val started = System.currentTimeMillis()
        val chatCfg = modelFor(cfg, images.isNotEmpty())
        var reply: String? = null
        // 这次回答是否被截断（撞 max_tokens 或流中断）。用于决定要不要提示用户
        var truncated = false
        var truncReason = ""
        var lastError = ""
        // 已抢发出去的句子（拼起来正好是完整回复的前缀），用于把剩下的补完
        val earlySent = StringBuilder()
        // 一旦出现指令标记或代码围栏，就停止抢发，交给完整流程处理（否则标记会被拆断）
        var streamSafe = true
        var earlyCount = 0
        var lastFlushAt = 0L
        val buf = StringBuilder()

        aiGate.withPermit {
            for (attempt in 1..3) {
                try {
                    earlySent.setLength(0)
                    streamSafe = true
                    earlyCount = 0
                    lastFlushAt = 0L
                    buf.setLength(0)
                    truncated = false
                    truncReason = ""
                    val streamed = AiApi.chatStream(messages, chatCfg) { delta ->
                        if (!streamSafe || earlyCount >= EARLY_MAX || delta.isEmpty()) return@chatStream
                        buf.append(delta)
                        // 出现 [ 或 ``` 就立刻收手：这类内容必须整段处理，拆开发只会发残废
                        if (buf.contains('[') || buf.contains("```")) {
                            streamSafe = false
                            return@chatStream
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastFlushAt < EARLY_GAP_MS) return@chatStream
                        val cut = lastSentenceEnd(buf)
                        if (cut <= 0) return@chatStream
                        val piece = buf.substring(0, cut).trim()
                        if (piece.length < 4) return@chatStream
                        val menu = if (cfg.send.attachMenu) cfg.menus.firstOrNull { it.id == "main" } else null
                        if (Sender.sendText(conv, piece, menu)) {
                            earlySent.append(buf.substring(0, cut))
                            earlyCount++
                            lastFlushAt = now
                        }
                        buf.delete(0, cut)
                    }
                    reply = streamed.text
                    truncated = !streamed.complete
                    truncReason = streamed.reason
                    return@withPermit
                } catch (e: Exception) {
                    lastError = e.message ?: "未知错误"
                    Logs.w("模型调用失败（$attempt/3）：$lastError")
                    // 已经发出去了几句就别重试：重试会从头发一遍，用户看到重复
                    if (earlySent.isNotEmpty()) return@withPermit
                    if (attempt < 3) delay(700L * attempt + Random.nextLong(0, 400))
                }
            }
        }
        val draft = reply
        if (draft == null) {
            Logs.e("模型最终失败：$lastError")
            Sender.sendText(conv, "等一下，脑子卡了一下。")
            return
        }
        Logs.i("模型 ${System.currentTimeMillis() - started}ms 返回 ${draft.length} 字" +
            if (earlySent.isNotEmpty()) "（已提前发出 ${earlySent.length} 字）" else "")
        val answer = harvestMemories(draft, memKey)
        remember(cfg, key, text, answer, conv.isGroup, senderName)
        // 机器人自己说的话也挂到这个人名下，形成完整对话串
        if (cfg.memory.enabled && cfg.memory.rememberAll && memKey.isNotBlank()) {
            Memory.rememberMsg(memKey, answer, fromUser = false, scene = if (conv.isGroup) "群" else "私聊")
        }
        // 已经抢先发过开头：只补后面那截。对不上（模型被 harvest 修剪过）就整段再发，宁重不漏
        val sentPrefix = earlySent.toString()
        val rest = if (sentPrefix.isNotEmpty() && answer.startsWith(sentPrefix)) {
            answer.substring(sentPrefix.length)
        } else if (sentPrefix.isNotEmpty()) {
            answer
        } else {
            answer
        }
        if (rest.isBlank()) return
        try {
            deliver(conv, rest, cfg, ownerId)
        } catch (e: Exception) {
            Logs.e("发送流程出错：${e.message}")
        }
        // 内容不完整时必须说清楚，否则用户只会觉得「它又只写了三行」
        if (truncated) {
            val why = when (truncReason) {
                "length" -> "撞到单次输出上限了"
                "error", "dangling" -> "生成到一半连接断了"
                else -> "没生成完"
            }
            runCatching {
                Sender.sendText(
                    conv,
                    "（$why，上面这部分是不完整的。回一句「继续」我就接着写。）"
                )
            }
        }
    }

    /** 流式抢发的节流参数：最快每 900ms 发一句、最多抢先发 4 句，超了就老实等完整 */
    private val EARLY_GAP_MS = 900L
    private val EARLY_MAX = 4

    /**
     * 找 [buf] 里最后一个完整句末的位置（含标点）。
     * 只认真正的句末，逗号分号不算——否则会把一句话拦腰截断。
     */
    private fun lastSentenceEnd(buf: CharSequence): Int {
        for (i in buf.length - 1 downTo 0) {
            when (buf[i]) {
                '。', '！', '？', '!', '?', '…', '~', '\n' -> return i + 1
            }
        }
        return 0
    }

    /** 把模型写的 [记忆:xxx] 落库，并从要发出去的文字里删掉 */
    private fun harvestMemories(reply: String, memKey: String): String {
        if (!Prefs.current.memory.enabled) return reply
        val re = Regex("\\[记忆\\s*[:：]\\s*([^\\]]+)]")
        val found = re.findAll(reply).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()
        found.take(2).forEach { Memory.learn(memKey, it, "ai") }
        if (found.isEmpty()) return reply
        Logs.i("模型记了 ${found.size} 条：${found.take(2).joinToString("；")}")
        return re.replace(reply, "").replace(Regex("\\n{3,}"), "\n\n").trim()
    }

    /* ---------------- 出站 ---------------- */

    private sealed class Piece {
        class Text(val text: String) : Piece()
        /** 代码块：落成本地文件发出去，长 HTML 只有这样才完整 */
        class CodePiece(val lang: String, val code: String) : Piece()
        class StickerPiece(val name: String) : Piece()
        class VoicePiece(val text: String) : Piece()
        class FilePiece(val path: String) : Piece()
        class DirPiece(val path: String) : Piece()
        /** 只贴清单，不发文件 —— 「让它列目录却把文件发过来」的根治点 */
        class ListPiece(val path: String) : Piece()
        /** 现画一张图：走 image 槽位的生图接口，和 [FilePiece] 的「发本机图」是两回事 */
        class ImagePiece(val prompt: String) : Piece()
    }

    private val markerRe = Regex(
        "```([A-Za-z0-9+#._-]{0,16})\\n([\\s\\S]*?)```" + "|" +
            "\\[(?:表情|表情包|贴纸)\\s*[:：]\\s*([^\\]]+)]" +
            "|\\[(?:文件|图片)\\s*[:：]\\s*([^\\]]+)]" +
            "|\\[目录\\s*[:：]\\s*([^\\]]+)]" +
            "|\\[语音\\]\\s*([^\\n\\[]*)" +
            "|\\[(?:列目录|目录清单|看看目录)\\s*[:：]?\\s*([^\\]\\n]*)]" +
            "|\\[(?:画图|绘图|生图|生成图片|画一张)\\s*[:：]\\s*([^\\]]+)]"
    )

    private fun parsePieces(reply: String): List<Piece> {
        val out = ArrayList<Piece>()
        var cursor = 0
        markerRe.findAll(reply).forEach { match ->
            if (match.range.first > cursor) {
                val t = reply.substring(cursor, match.range.first).trim()
                if (t.isNotEmpty()) out.add(Piece.Text(t))
            }
            val lang = match.groupValues[1]
            val code = match.groupValues[2]
            val sticker = match.groupValues[3]
            val file = match.groupValues[4]
            val dir = match.groupValues[5]
            val voice = match.groupValues[6]
            val listing = match.groupValues[7]
            val drawing = match.groupValues[8]
            when {
                // 代码块优先：```html … ``` 整段原样接住（以前会被分句器删掉）
                code.isNotBlank() || lang.isNotBlank() -> out.add(Piece.CodePiece(lang, code))
                sticker.isNotBlank() -> out.add(Piece.StickerPiece(sticker))
                file.isNotBlank() -> out.add(Piece.FilePiece(file))
                dir.isNotBlank() -> out.add(Piece.DirPiece(dir))
                voice.isNotBlank() -> out.add(Piece.VoicePiece(voice))
                listing.isNotBlank() -> out.add(Piece.ListPiece(listing))
                drawing.isNotBlank() -> out.add(Piece.ImagePiece(drawing))
            }
            cursor = match.range.last + 1
        }
        if (cursor < reply.length) {
            val t = reply.substring(cursor).trim()
            if (t.isNotEmpty()) out.add(Piece.Text(t))
        }
        if (out.isEmpty()) out.add(Piece.Text(reply.trim()))
        return out
    }

    private suspend fun deliver(conv: Conversation, rawReply: String, cfg: Config, senderId: String) {
        val pieces = parsePieces(rawReply)
        var totalSent = 0
        /**
         * 发送条数上限。
         *
         * 这不是「消息字数限制」，而是防炸号保险：单次回复刷出几百条会被平台判为滥用。
         * 以前这里硬写 10 条，写网页/发目录/长回答全在第十条被砍断，看起来就像「只回了三行」。
         * 现在给到 300 条（长文按 1200 字一块，理论上足够几十万字），
         * 真撞到这一层会明确提示「还有内容没发完」，不再静默截断。
         */
        val maxTotal = 300
        val splitOn = cfg.send.split
        val longFormAt = cfg.send.longFormAt.coerceIn(200, 20_000)
        val chunk = cfg.send.longFormChunk.coerceIn(300, 2000)
        // 闲聊段落数上限；长文不受它约束
        val chatSegments = cfg.send.maxSegments.coerceIn(1, 8)
        var exit = false

        for (piece in pieces) {
            if (exit || totalSent >= maxTotal) break
            when (piece) {
                is Piece.CodePiece -> {
                    val sent = sendCodeFile(conv, piece.lang, piece.code, cfg)
                    totalSent++
                    if (!sent) {
                        // 文件发不出去（普通文件能力没开）就退化成聊天文字切块，
                        // 至少内容一个字不少地送到
                        sendLongText(conv, "```${piece.lang}\n${piece.code}\n```", cfg, chunk, maxTotal - totalSent)
                            .let { totalSent += it }
                    }
                    delay(400)
                }
                is Piece.Text -> {
                    val text = piece.text
                    if (text.isBlank()) continue
                    val isLong = text.length >= longFormAt
                    val parts = if (!splitOn) {
                        if (text.length > chunk) Splitter.split(text, 1, chunk, longFormAt = 1, chunk = chunk)
                        else listOf(text)
                    } else if (isLong) {
                        // 长文：不做「像人说话」的切句，只按块切，保证完整
                        Splitter.split(text, chatSegments, cfg.send.maxChars.coerceIn(20, 200), longFormAt, chunk)
                    } else {
                        Splitter.split(text, chatSegments, cfg.send.maxChars.coerceIn(20, 200), longFormAt, chunk)
                    }
                    for (part in parts) {
                        if (totalSent >= maxTotal) break
                        if (part.isBlank()) continue
                        val menu = if (cfg.send.attachMenu) cfg.menus.firstOrNull { it.id == "main" } else null
                        val ok = Sender.sendText(conv, part, menu)
                        totalSent++
                        if (!ok) {
                            exit = true
                            break
                        }
                        delay(gapFor(part, cfg))
                    }
                }
                is Piece.StickerPiece -> {
                    val sticker = findSticker(piece.name)
                    if (sticker == null) {
                        Logs.w("表情库里没有：${piece.name}")
                    } else {
                        Sender.sendSticker(conv, sticker)
                        totalSent++
                        delay(600)
                    }
                }
                is Piece.VoicePiece -> {
                    speak(conv, piece.text, report = false)
                    totalSent++
                }
                is Piece.FilePiece -> {
                    if (isOwner(senderId) || Prefs.current.send.fileForAll) {
                        Sender.sendFile(conv, piece.path)
                    } else {
                        Logs.w("非管理员请求发文件，已忽略：${piece.path}")
                    }
                    totalSent++
                    delay(500)
                }
                is Piece.DirPiece -> {
                    if (isOwner(senderId) || Prefs.current.send.fileForAll) {
                        Sender.sendDirectory(conv, piece.path)
                    } else {
                        Logs.w("非管理员请求发目录，已忽略：${piece.path}")
                    }
                    totalSent++
                    delay(500)
                }
                is Piece.ListPiece -> {
                    val target = piece.path.ifBlank { "/sdcard" }
                    val body = runCatching { FileBrowser.compactList(target) }
                        .getOrElse { "列不出来：${it.message}" }
                    Sender.sendText(conv, body)
                    totalSent++
                    delay(300)
                }
                is Piece.ImagePiece -> {
                    val ok = drawImage(conv, piece.prompt, cfg)
                    if (ok) totalSent++
                    delay(500)
                }
            }
        }
        // 撞到条数上限：说明后面还有内容没发。必须说一声，不能让用户以为「就这么多」
        if (totalSent >= maxTotal) {
            Logs.w("本次回复撞到 $maxTotal 条发送上限，剩余内容未发出")
            runCatching { Sender.sendText(conv, "（内容太长，这次只发到这儿。要剩下的就说「继续」。）") }
        }
    }

    /**
     * 把模型输出的代码块落成文件发出去。
     *
     * 为什么必须落文件：QQ 单条消息装不下一个完整 HTML，
     * 硬塞只能截断。写成 .html 当普通文件发，对方点开就是能跑的完整页面。
     *
     * 语言标记决定扩展名，认不出来按 .txt 发（内容照样完整）。
     */
    private fun sendCodeFile(conv: Conversation, lang: String, code: String, cfg: Config): Boolean {
        if (!cfg.send.sendCodeAsFile) return false
        val body = code.trim()
        if (body.isBlank()) return false
        val ext = when (lang.trim().lowercase()) {
            "html", "htm" -> "html"
            "css" -> "css"
            "js", "javascript" -> "js"
            "ts", "typescript" -> "ts"
            "json" -> "json"
            "xml" -> "xml"
            "py", "python" -> "py"
            "kt", "kotlin" -> "kt"
            "java" -> "java"
            "c" -> "c"
            "cpp", "c++" -> "cpp"
            "sh", "bash", "shell" -> "sh"
            "md", "markdown" -> "md"
            "yml", "yaml" -> "yaml"
            "sql" -> "sql"
            "" -> "txt"
            else -> lang.trim().lowercase().take(8).filter { it.isLetterOrDigit() }.ifBlank { "txt" }
        }
        val name = "code-" + System.currentTimeMillis() + "." + ext
        val file = runCatching { Store.writeTemp(name, body.toByteArray(Charsets.UTF_8)) }.getOrElse {
            Logs.e("代码落盘失败：${it.message}")
            return false
        }
        val ok = Sender.sendFile(conv, file.absolutePath)
        if (ok) {
            Logs.i("→ 代码文件 ${file.name} ${body.length} 字")
        } else {
            Logs.w("代码文件没发出去，改走文字：${file.name}")
        }
        return ok
    }

    /** 长文兜底：按块切成聊天文字发，返回实际发出的条数 */
    private suspend fun sendLongText(
        conv: Conversation,
        text: String,
        cfg: Config,
        chunk: Int,
        budget: Int
    ): Int {
        if (budget <= 0) return 0
        val parts = Splitter.split(text, 1, chunk, longFormAt = 1, chunk = chunk)
        var sent = 0
        for (p in parts) {
            if (sent >= budget) break
            if (p.isBlank()) continue
            Sender.sendText(conv, p)
            sent++
            delay(320)
        }
        return sent
    }

    private fun gapFor(text: String, cfg: Config): Long {
        val base = Random.nextLong(
            cfg.send.minGapMs.coerceAtLeast(0).toLong(),
            cfg.send.maxGapMs.coerceAtLeast(cfg.send.minGapMs).toLong() + 1
        )
        val typing = if (cfg.send.typingSim) (text.length * 35L).coerceAtMost(1500L) else 0L
        return base + typing
    }

    private fun findSticker(name: String): Sticker? {
        val key = name.trim().lowercase()
        val list = Prefs.current.stickers
        return list.firstOrNull { it.name.lowercase() == key }
            ?: list.firstOrNull { it.name.lowercase().contains(key) || it.tags.lowercase().contains(key) }
    }

    /** 语音：TTS 现合成现发，失败时按需回报，不刷屏 */
    private fun speak(conv: Conversation, text: String, report: Boolean) {
        val cfg = Prefs.current
        if (!cfg.tts.enabled) {
            if (report) Sender.sendText(conv, "语音没开，先去应用里把 TTS 配上。")
            return
        }
        val script = voiceScript(text, cfg)
        runCatching { TtsApi.synthesize(script, cfg.tts) }
            .onSuccess { audio -> Sender.sendVoice(conv, audio.bytes) }
            .onFailure {
                Logs.e("语音合成失败：${it.message}")
                if (report) Sender.sendText(conv, "语音没合成出来：${it.message?.take(60)}")
            }
    }

    /**
     * 语音稿：`tts` 槽位填了才生效。
     *
     * 直接念聊天文字经常带表情符号、Markdown、颜文字，合成出来是噪音；
     * 配了语音模型就先把这段过一遍，转成能念的口语。没配就原样念，零成本零风险。
     */
    private fun voiceScript(text: String, cfg: Config): String {
        if (!cfg.routing.enabled || !cfg.routing.tts.filled) return text
        val slot = runCatching { cfg.routing.effective(cfg.routing.tts, cfg.ai) }
            .getOrDefault(cfg.ai)
            .copy(temperature = 0.4, maxTokens = 200)
        val msgs = listOf(
            AiApi.Msg("system", "把下面这句改写成能直接念出来的口语：只输出要念的字，不加引号、不解释、不带表情符号和 Markdown，保持原意，别啰嗦。"),
            AiApi.Msg("user", text)
        )
        val out = runCatching { AiApi.chat(msgs, slot) }.getOrNull()?.trim()
        return if (out.isNullOrBlank()) text else out
    }

    /**
     * 现画一张图并发出。
     *
     * 走 `image` 槽位；这一栏没填就回落到主模型那组（同一个中转站常常也能生图）。
     * 任何失败都只回一句人话，不抛出去——画不出来不能把后面的消息链带崩。
     */
    private fun drawImage(conv: Conversation, prompt: String, cfg: Config): Boolean {
        val clean = prompt.trim()
        if (clean.isBlank()) return false
        val slot = runCatching { cfg.routing.effective(cfg.routing.image, cfg.ai) }
            .getOrDefault(cfg.ai)
        return runCatching { ImageApi.generate(clean, slot) }
            .onSuccess { img ->
                val name = "draw-" + System.currentTimeMillis() + "." + img.ext
                val ok = Sender.sendImageBytes(conv, img.bytes, name)
                if (ok) Logs.i("→ 画图 ${img.ext} ${img.bytes.size / 1024}KB：${clean.take(30)}")
            }
            .onFailure {
                Logs.e("画图失败：${it.message}")
                Sender.sendText(conv, "画不出来：${it.message?.take(80)}")
            }
            .isSuccess
    }

    /* ---------------- 本地测试 ---------------- */

    fun testReply(text: String): Result<List<String>> = runCatching {
        val cfg = Prefs.current
        val messages = buildMessages(cfg, "test:local", text, "test:local", "我", false)
        val reply = AiApi.chat(messages, cfg.ai)
        remember(cfg, "test:local", text, reply, false, "我")
        if (cfg.send.split) Splitter.split(reply, cfg.send.maxSegments, cfg.send.maxChars) else listOf(reply)
    }

    fun testTts(text: String): Result<ByteArray> = runCatching {
        val audio = TtsApi.synthesize(text, Prefs.current.tts)
        audio.bytes
    }

    fun clearTestHistory() {
        synchronized(historyLock) { histories.remove("test:local") }
    }

    /** 清空所有会话上下文（关于页的「清空对话记忆」） */
    fun clearAllHistory() {
        synchronized(historyLock) { histories.clear() }
    }

    /** 设置页里直接看当前生效的系统提示词 */
    fun previewPrompt(isGroup: Boolean = true): String =
        buildSystemPrompt(Prefs.current, isGroup) +
            memoryBlock(Prefs.current, "preview", "预览", "")
}