package io.github.jinzechen.museisland

/**
 * 岛字幕卡片分页。思路来自 R-Dilipkumar/LiveSub-Offline-Translator 的
 * SubtitlePager(MIT):长文字不滚动,切成电影式卡片,一张停够阅读时间
 * 再翻下一张;还在长的一句话原地长大;说话比阅读快就加快翻、跳最旧的,
 * 字幕不越落越远。这里按岛的尺寸重写,纯逻辑不依赖安卓,服务器可测。
 *
 * 一张卡三行:320dp 减内边距,17sp 一行约17个汉字,预算50个加权字
 * (汉字1、拉丁字母0.5)。切卡优先切在后半段的句号,其次逗号。
 */
class CaptionPager {
    private var curId = ""
    private var text = ""
    private var cards: List<String> = emptyList()
    private var cardIndex = 0
    private var cardShownSince = 0L
    private var nextWaitingSince: Long? = null
    private var seenIds = ArrayDeque<String>() // 最近处理过的消息,旧消息晚到不回头

    /** 送一条消息的当前全文。同 id 原地长大;新 id 另起,旧的没读完也让位给新的。 */
    fun submit(id: String, newText: String, nowMs: Long): Boolean {
        val t = newText.trim()
        if (t.isEmpty()) return false
        if (id != curId) {
            if (id in seenIds) return false // 旧消息晚到的更新,丢
            if (curId.isNotEmpty()) { seenIds.addLast(curId); while (seenIds.size > 8) seenIds.removeFirst() }
            curId = id; text = t; cards = paginate(t); cardIndex = 0
            cardShownSince = nowMs; nextWaitingSince = if (cards.size > 1) nowMs else null
            return true
        }
        if (t == text) return false
        text = t
        val newCards = paginate(t)
        // 文字长大只许往后加卡;页面改写导致变短时停在最后一张,不倒退
        cards = newCards
        cardIndex = cardIndex.coerceIn(0, cards.lastIndex.coerceAtLeast(0))
        if (cardIndex < cards.lastIndex && nextWaitingSince == null) nextWaitingSince = nowMs
        if (cardIndex >= cards.lastIndex) nextWaitingSince = null
        return true
    }

    fun hasText(): Boolean = cards.isNotEmpty()

    /** 现在该显示的卡;到点就翻。nextCheckAtMs 是下次翻卡时刻,没有下一张时为空。 */
    fun display(nowMs: Long): Frame {
        if (cards.isEmpty()) return Frame("", null, true)
        // 落太远:等着的卡超过五张,跳掉最旧的,保现在的话
        while (cards.lastIndex - cardIndex > MAX_BACKLOG) {
            cardIndex++; cardShownSince = nowMs; nextWaitingSince = nowMs
        }
        if (cardIndex < cards.lastIndex && nowMs >= dueAt()) {
            cardIndex++; cardShownSince = nowMs
            nextWaitingSince = if (cardIndex < cards.lastIndex) nowMs else null
        }
        val last = cardIndex >= cards.lastIndex
        return Frame(cards[cardIndex], if (last) null else dueAt(), last)
    }

    /** 最后一张卡读完的时刻,收回预约用(还要跟 linger 和说话状态取晚的)。 */
    fun lastCardReadAtMs(): Long =
        if (cards.isEmpty()) 0L else cardShownSince + readingHoldMs(cards[cardIndex])

    fun clear() { curId = ""; text = ""; cards = emptyList(); cardIndex = 0; nextWaitingSince = null }

    private fun dueAt(): Long {
        val behind = cards.lastIndex - cardIndex > FAST_BACKLOG
        val hold = if (behind) FAST_HOLD_MS else readingHoldMs(cards[cardIndex])
        val settle = if (behind) FAST_HOLD_MS else minOf(SETTLE_MS, hold)
        val waiting = nextWaitingSince ?: cardShownSince
        return maxOf(cardShownSince + hold, waiting + settle)
    }

    data class Frame(val text: String, val nextCheckAtMs: Long?, val isLastCard: Boolean)

    companion object {
        const val CARD_BUDGET = 50.0       // 加权字:汉字1、其他0.5
        const val MIN_HOLD_MS = 1_400L
        const val MAX_HOLD_MS = 5_000L
        const val FAST_HOLD_MS = 800L
        const val FAST_BACKLOG = 2
        const val MAX_BACKLOG = 5
        const val SETTLE_MS = 700L
        const val MS_PER_CJK = 165L        // LiveSub:55ms/拉丁字母,汉字顶三个

        fun weight(c: Char): Double = if (c.code > 0x2E7F) 1.0 else 0.5
        fun weightOf(s: String): Double = s.sumOf { weight(it) }

        fun readingHoldMs(card: String): Long {
            var cjk = 0.0
            for (c in card) if (!c.isWhitespace()) cjk += weight(c)
            return (cjk * MS_PER_CJK).toLong().coerceIn(MIN_HOLD_MS, MAX_HOLD_MS)
        }

        /** 按预算切卡;卡满时优先切后半段的句号,其次逗号,句子尽量完整。 */
        fun paginate(text: String): List<String> {
            val t = text.trim().replace(Regex("[ \\t]+"), " ")
            if (t.isEmpty()) return emptyList()
            val cards = ArrayList<String>()
            var start = 0
            while (start < t.length) {
                var end = start; var w = 0.0
                while (end < t.length && w + weight(t[end]) <= CARD_BUDGET) { w += weight(t[end]); end++ }
                if (end == start) end = start + 1
                if (end < t.length) {
                    // 换行是天然段落界,预算内有换行就先在那儿断(段落别糊)
                    val nl = t.lastIndexOf('\n', end - 1)
                    end = when {
                        nl >= start + (end - start) / 3 -> nl
                        else -> preferredBreak(t, start, end)
                    }
                }
                val card = t.substring(start, end).trim()
                if (card.isNotEmpty()) cards.add(card)
                start = end
                while (start < t.length && (t[start] == '\n' || t[start] == ' ')) start++
            }
            return cards.ifEmpty { listOf(t) }
        }

        private fun preferredBreak(t: String, start: Int, end: Int): Int {
            val half = start + (end - start) / 2
            for (i in end - 1 downTo half) if (t[i] in "。！？…") return i + 1
            for (i in end - 1 downTo half) if (t[i] in ".!?") return i + 1
            val clauseMin = start + (end - start) * 7 / 10
            for (i in end - 1 downTo clauseMin) if (t[i] in "，、；：,;:") return i + 1
            return end
        }
    }
}
