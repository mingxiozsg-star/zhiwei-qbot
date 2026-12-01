package com.zhiwei.qbot.bot

/**
 * 分句器：把回复切成像是人一条条打出来的短句。
 *
 * 【重要修正】旧版本这里有一句
 * `replace(Regex("```[\\s\\S]*?```"), "")`
 * —— 直接把代码块整段删掉。于是「让它写个 HTML 介绍自己」永远只剩三行前言，
 * 代码本体在发送前就被吃掉了。现在一个字都不删。
 *
 * 两条路径：
 * 1. 闲聊（长度 < longFormAt）：按句末标点切、太碎合并、太长按逗号再切，保持「人味」；
 * 2. 长文（≥ longFormAt）：不做语义切分，只按字数硬切块（[chunk] 字一段），
 *    保证代码、HTML、表格原样送达，不因为「像不像人说话」而破坏内容。
 */
object Splitter {

    private val sentenceEnd = Regex("(?<=[。！？!?…~～\n])")
    private val softBreak = Regex("(?<=[，,；;、])")

    /**
     * @param maxSegments 分句模式下最多几段（仅闲聊路径生效，长文不受限）
     * @param maxChars 分句模式下每段最多多少字
     * @param longFormAt 超过这个字数走长文路径，不切句、只切块
     * @param chunk 长文路径每块最多多少字
     */
    fun split(
        text: String,
        maxSegments: Int,
        maxChars: Int,
        longFormAt: Int = 600,
        chunk: Int = 1200
    ): List<String> {
        val clean = text
            .replace("\r", "")
            .replace(Regex("[ \\t]+"), " ")
            .trim()
        if (clean.isEmpty()) return emptyList()

        // 长文优先判定：不删任何东西，只按长度切块
        if (clean.length >= longFormAt.coerceIn(200, 20_000)) {
            return chunked(clean, chunk.coerceIn(300, 2000))
        }

        val merged = ArrayList<String>()
        sentenceEnd.split(clean).forEach { part ->
            val p = part.trim()
            if (p.isEmpty()) return@forEach
            if (p.length > maxChars) {
                softBreak.split(p).forEach { sub ->
                    val s = sub.trim()
                    if (s.isEmpty()) return@forEach
                    if (s.length <= maxChars) merged.add(s) else hardCut(s, maxChars).forEach { merged.add(it) }
                }
            } else {
                merged.add(p)
            }
        }

        // 太短的碎片并到前一句，避免「嗯。」「好。」刷屏
        val tidy = ArrayList<String>()
        merged.forEach { piece ->
            val last = tidy.lastOrNull()
            if (last != null && last.length < 6) {
                tidy[tidy.size - 1] = last + piece
            } else {
                tidy.add(piece)
            }
        }

        val limit = maxSegments.coerceIn(1, 8)
        if (tidy.size <= limit) return tidy

        // 闲聊超段数：合并尾部而不是丢弃
        val head = tidy.subList(0, limit - 1)
        val tail = tidy.subList(limit - 1, tidy.size).joinToString("")
        return head + tail
    }

    /**
     * 长文切块：优先在换行处断开，避免把一行 HTML 标签劈成两半。
     * 找不到换行才硬切。
     */
    private fun chunked(text: String, chunk: Int): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            val end = (i + chunk).coerceAtMost(text.length)
            if (end >= text.length) {
                out.add(text.substring(i))
                break
            }
            var cut = -1
            for (p in end downTo (i + chunk / 2)) {
                if (text[p - 1] == '\n') {
                    cut = p
                    break
                }
            }
            val real = if (cut > i) cut else end
            out.add(text.substring(i, real))
            i = real
        }
        return out
    }

    private fun hardCut(text: String, maxChars: Int): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            val end = (i + maxChars).coerceAtMost(text.length)
            out.add(text.substring(i, end))
            i = end
        }
        return out
    }
}
