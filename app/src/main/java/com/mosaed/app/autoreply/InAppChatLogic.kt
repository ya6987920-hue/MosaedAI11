package com.mosaed.app.autoreply

/**
 * منطق تحليل رسائل الدردشة وقائمة المحادثات جوا التطبيق بدون اعتماد على Android (بينختبر بـ JUnit).
 * بيمنع الرد على الوقت/التاريخ، أزرار الواجهة، أو رسائلنا المرسلة.
 */
object InAppChatLogic {
    private val TIME_ONLY = Regex("""^\d{1,2}:\d{2}(\s?[APap][Mm])?$""")
    private val UNREAD_BADGE = Regex("""^([1-9]\d{0,2}|99\+)$""")
    private val NOISE_WORDS = setOf(
        "send", "إرسال", "ارسال", "today", "yesterday", "اليوم", "أمس", "امس",
        "online", "متصل", "typing...", "يكتب...", "يكتب الآن", "say hi", "قل مرحبا",
        "اكتب رسالة", "اكتب رسالتك", "type a message", "message", "رسالة",
    )

    private val VARIED_REPLIES = listOf(
        "أهلين 👋 كيفك؟",
        "هلا والله، شو الأخبار؟",
        "منور يا غالي ✨",
        "يسعد أوقاتك 🌸",
        "أهلين فيك، تمام الحمدلله وإنت؟",
        "هلا بك، شو عامل اليوم؟",
        "تشرفنا يا طيب 🙏",
        "مساء الخير، كيف أمورك؟",
        "الله يسعدك، كله تمام 🙌",
        "أهلين، سررت بالحكي معك 😊",
    )

    fun pickVariedReply(fallbackText: String, replyIndex: Int): String {
        val pool = if (fallbackText.isNotBlank() && fallbackText != DEFAULT_AUTO_REPLY) {
            listOf(fallbackText.trim()) + VARIED_REPLIES
        } else {
            VARIED_REPLIES
        }
        return pool[replyIndex.coerceAtLeast(0) % pool.size]
    }

    fun isIgnorableMessage(raw: String, label: String, recentlySent: Set<String>): Boolean {
        val text = raw.trim()
        if (text.length < 2) return true
        if (TIME_ONLY.matches(text)) return true
        if (text.lowercase() in NOISE_WORDS) return true
        if (text.contains(DEFAULT_LABEL) || text.contains("🤖") || (label.isNotBlank() && text.contains(label.trim()))) {
            return true
        }
        val normalized = normalize(text)
        return recentlySent.any { normalize(it) == normalized }
    }

    fun pickLatestIncoming(
        visibleLines: List<String>,
        label: String,
        recentlySent: Set<String>,
    ): String? {
        val last = visibleLines.lastOrNull()?.trim() ?: return null
        if (isIgnorableMessage(last, label, recentlySent)) return null
        return last
    }

    fun isUnreadBadgeText(raw: String): Boolean {
        val t = raw.trim()
        return UNREAD_BADGE.matches(t)
    }

    fun extractChatRowTitle(rowTexts: List<String>): String? {
        return rowTexts.firstOrNull { raw ->
            val t = raw.trim()
            t.length >= 2 && !TIME_ONLY.matches(t) && !isUnreadBadgeText(t) && t.lowercase() !in NOISE_WORDS
        }?.trim()
    }

    fun canReplyInApp(
        cfg: AutoReplyConfig,
        history: ReplyHistory,
        chatKey: String,
        now: Long,
    ): Boolean {
        if (!cfg.enabled || !cfg.inAppEnabled || cfg.text.isBlank()) return false
        if (cfg.maxRepliesPerChat > 0 && (history.countByKey[chatKey] ?: 0) >= cfg.maxRepliesPerChat) return false
        if (history.lastByKey[chatKey]?.let { now - it < cfg.cooldownMs } == true) return false
        if (cfg.maxPerHour < Int.MAX_VALUE && history.recent.count { now - it < HOUR_MS } >= cfg.maxPerHour) return false
        return true
    }

    fun normalize(s: String): String = s.trim().replace(Regex("\\s+"), " ")
}
