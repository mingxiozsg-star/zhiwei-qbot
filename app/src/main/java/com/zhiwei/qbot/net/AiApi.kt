package com.zhiwei.qbot.net

import com.zhiwei.qbot.core.AiConfig
import com.zhiwei.qbot.core.Logs
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * OpenAI 兼容格式的对话接口。中转站、one-api、本地 vLLM 都能直接填 BaseURL。
 *
 * 速度上做了两件事：
 * 1. 优先走 `stream=true`。整段等待的耗时全压在「模型把话说完」上，
 *    流式能把首字延迟从整段生成时间压到几百毫秒。
 * 2. 流式中途拿到完整句子就能先发（由调用方决定），不必等整段结束才张嘴。
 */
object AiApi {

    data class Msg(val role: String, val content: String, val images: List<String> = emptyList())

    private fun endpoint(baseUrl: String): String {
        val base = baseUrl.trim().trimEnd('/')
        if (base.endsWith("/chat/completions")) return base
        if (base.endsWith("/v1")) return "$base/chat/completions"
        return "$base/v1/chat/completions"
    }

    private fun headers(cfg: AiConfig): Map<String, String> = buildMap {
        put("Content-Type", "application/json")
        if (cfg.apiKey.isNotBlank()) put("Authorization", "Bearer ${cfg.apiKey.trim()}")
    }

    private fun messagesJson(messages: List<Msg>): JSONArray {
        val arr = JSONArray()
        messages.forEach { m ->
            val node = JSONObject().put("role", m.role)
            if (m.images.isEmpty()) {
                node.put("content", m.content)
            } else {
                // 多模态：OpenAI 兼容格式，文字 + image_url 混排。识图模型靠这个看图片
                val parts = JSONArray()
                if (m.content.isNotBlank()) {
                    parts.put(JSONObject().put("type", "text").put("text", m.content))
                }
                m.images.forEach { url ->
                    parts.put(
                        JSONObject()
                            .put("type", "image_url")
                            .put("image_url", JSONObject().put("url", url))
                    )
                }
                node.put("content", parts)
            }
            arr.put(node)
        }
        return arr
    }

    private fun body(messages: List<Msg>, cfg: AiConfig, stream: Boolean): JSONObject =
        JSONObject()
            .put("model", cfg.model.trim())
            .put("messages", messagesJson(messages))
            .put("temperature", cfg.temperature)
            .put("max_tokens", cfg.maxTokens)
            .put("stream", stream)

    /* ---------------- 非流式 ---------------- */

    fun chat(messages: List<Msg>, cfg: AiConfig): String {
        require(cfg.baseUrl.isNotBlank()) { "还没填模型接口地址" }
        require(cfg.model.isNotBlank()) { "还没填模型名" }
        val text = Http.postJson(
            endpoint(cfg.baseUrl),
            body(messages, cfg, stream = false).toString(),
            headers(cfg),
            timeoutSec = cfg.timeoutSec.coerceIn(10, 180)
        )
        val json = JSONObject(text)
        val choices = json.optJSONArray("choices")
            ?: throw IllegalStateException("模型返回里没有 choices：${text.take(200)}")
        if (choices.length() == 0) throw IllegalStateException("模型没有返回任何内容")
        val message = choices.optJSONObject(0)?.optJSONObject("message")
            ?: throw IllegalStateException("模型返回格式不对：${text.take(200)}")
        val content = when (val node = message.opt("content")) {
            is String -> node
            is JSONArray -> buildString {
                for (i in 0 until node.length()) {
                    val t = node.optJSONObject(i)?.optString("text").orEmpty()
                    if (t.isNotEmpty()) append(t)
                }
            }
            else -> ""
        }
        if (content.isBlank()) throw IllegalStateException("模型返回了空内容")
        return content.trim()
    }

    /* ---------------- 流式 ---------------- */

    /**
     * 流式返回结果。
     *
     * [complete] 是这次真实运行日志逼出来的字段：
     * 写 HTML 写了一半，如果只是「停在上限」或「连接了断」，旧代码会把半截内容
     * 当完整结果落成文件发出去，用户拿到的是一份跑不起来的残页，还以为是模型不行。
     * 现在把「完整 / 被截断 / 中途断线」区分开，上层据此明确告知。
     */
    data class Streamed(
        val text: String,
        /** false = 服务端因 token 上限截断，或流被异常中断 */
        val complete: Boolean,
        /** stop / length / error / fallback */
        val reason: String = "stop"
    )

    /**
     * 流式对话：每拿到一段增量就回调 [onDelta]。
     *
     * 返回值是完整文本（用于落库与记忆），但发送不依赖它——
     * 调用方可以边收边发，用户看到的第一句话会明显更早到。
     *
     * 兼容性兜底：一个字都没收到就出问题时自动退回 [chat]，
     * 不让「为了快」变成「发不出去」。
     */
    fun chatStream(
        messages: List<Msg>,
        cfg: AiConfig,
        onDelta: (String) -> Unit
    ): Streamed {
        require(cfg.baseUrl.isNotBlank()) { "还没填模型接口地址" }
        require(cfg.model.isNotBlank()) { "还没填模型名" }
        val req = Request.Builder()
            .url(endpoint(cfg.baseUrl))
            .post(body(messages, cfg, stream = true).toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .apply { headers(cfg).forEach { (k, v) -> header(k, v) } }
            .build()
        val full = StringBuilder()
        var sawAny = false
        /** 服务端最后给出的结束原因：stop=正常说完，length=撞到 max_tokens 被砍 */
        var finishReason = ""
        var sawDone = false
        try {
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errText = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                    throw HttpException(resp.code, errText)
                }
                val source = resp.body?.source() ?: throw IllegalStateException("流式响应为空")
                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val payload = line.removePrefix("data:").trim()
                    if (payload.isEmpty()) continue
                    if (payload == "[DONE]") {
                        sawDone = true
                        break
                    }
                    val delta = runCatching {
                        val json = JSONObject(payload)
                        val choices = json.optJSONArray("choices") ?: return@runCatching ""
                        if (choices.length() == 0) return@runCatching ""
                        val choice = choices.optJSONObject(0) ?: return@runCatching ""
                        // finish_reason 在最后一个 chunk 里，通常没有 content
                        choice.optString("finish_reason").takeIf { it.isNotBlank() && it != "null" }
                            ?.let { finishReason = it }
                        val d = choice.optJSONObject("delta") ?: return@runCatching ""
                        d.optString("content").orEmpty()
                    }.getOrDefault("")
                    if (delta.isEmpty()) continue
                    sawAny = true
                    full.append(delta)
                    onDelta(delta)
                }
            }
        } catch (e: Exception) {
            // 已经收到一部分就认这一部分，别把它丢了——但必须标记「不完整」
            if (sawAny && full.isNotBlank()) {
                Logs.w("流式中断，已保留 ${full.length} 字：${e.message}")
                return Streamed(full.toString().trim(), complete = false, reason = "error")
            }
            // 一个字都没收到：退回非流式再试一次
            return Streamed(chat(messages, cfg), complete = true, reason = "fallback")
        }
        val text = full.toString().trim()
        if (text.isEmpty()) {
            return Streamed(chat(messages, cfg), complete = true, reason = "fallback")
        }
        // 撞到 max_tokens：内容被砍，不完整；服务端没给 finish_reason 时按完整处理
        val truncated = finishReason == "length"
        if (truncated) Logs.w("模型撞到 max_tokens 上限，输出被截断：${text.length} 字")
        // 既没 [DONE] 也没有 finish_reason，多半是连接被对端收掉，同样按不完整报
        val dangling = !sawDone && finishReason.isBlank()
        return Streamed(text, complete = !truncated && !dangling, reason = if (truncated) "length" else if (dangling) "dangling" else "stop")
    }

    fun listModels(cfg: AiConfig): List<String> {
        val base = cfg.baseUrl.trim().trimEnd('/')
        val url = if (base.endsWith("/chat/completions")) base.removeSuffix("/chat/completions") + "/models" else "$base/models"
        val text = Http.get(url, headers(cfg), timeoutSec = 25)
        val json = JSONObject(text)
        val data = json.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until data.length()) {
            data.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        }
        return out
    }
}