package com.mosaed.app.autoreply

/**
 * منطق تحليل رسائل الدردشة وقائمة المحادثات جوا التطبيق بدون اعتماد على Android (بينختبر بـ JUnit).
 */
object InAppChatLogic {
    private val TIME_ONLY = Regex("""^\d{1,2}:\d{2}(\s?[APap][Mm])?$""")
    private val UNREAD_BADGE = Regex("""^([1-9]\d{0,2}|99\+)$""")
    private val NOISE_WORDS = setOf(
        "send", "إرسال", "ارسال", "نشر", "today", "yesterday", "اليوم", "أمس", "امس",
        "online", "متصل", "اونلاين", "ماذا تعمل؟", "السلام عليكم", "قُل شيء...", "قل شيء...", "typing...", "يكتب...", "يكتب الآن", "say hi", "قل مرحبا",
        "اكتب رسالة", "اكتب رسالتك", "type a message", "message", "رسالة",
    )

    fun pickCustomReply(customReplies: List<String>, fallbackText: String, replyIndex: Int): String {
        val clean = customReplies.map { it.trim() }.filter { it.isNotEmpty() }
        val pool = if (clean.isNotEmpty()) {
            clean
        } else {
            val lines = fallbackText.split('\n', '|').map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isNotEmpty()) lines else DEFAULT_CUSTOM_REPLIES
        }
        return pool[replyIndex.coerceAtLeast(0) % pool.size]
    }

    fun isIgnoredAccount(nameOrTexts: String, ignoredNames: Set<String>): Boolean {
        val low = nameOrTexts.lowercase()
        return ignoredNames.any { it.isNotBlank() && it.trim().lowercase() in low }
    }

    fun isFollowButtonText(raw: String): Boolean {
        val t = raw.trim().replace("+", "").trim()
        val low = t.lowercase()
        return t == "متابعة" || low == "follow"
    }

    fun isGreetButtonText(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty() || t.length > 25) return false
        if (Regex("""\d+:\d+""").containsMatchIn(t)) return false // لا تضغط إذا عليه مؤقت عد تنازلي
        val low = t.lowercase()
        return "إرسال تحية" in t || "ارسال تحيه" in t || "إرسال تحيّة" in t || "say hi" in low || low == "تحية"
    }

    fun isUiNoiseOrTimestamp(raw: String, label: String): Boolean {
        val text = raw.trim()
        if (text.length < 2) return true
        if (TIME_ONLY.matches(text)) return true
        if (text.lowercase() in NOISE_WORDS) return true
        if ("إتمام 10 جولات" in text || "المتبقي :" in text || "قم بمتابعته" in text || Regex("""^\d+\+$""").matches(text) || text.startsWith("قبل ")) return true
        if (label.isNotBlank() && text.contains(label.trim())) return true
        return false
    }

    fun pickLatestIncoming(
        visibleLines: List<String>,
        label: String,
        recentlySent: Set<String>,
    ): String? {
        val lastMeaningful = visibleLines
            .map { it.trim() }
            .lastOrNull { !isUiNoiseOrTimestamp(it, label) }
            ?: return null
        val normalized = normalize(lastMeaningful)
        if (recentlySent.any { normalize(it) == normalized }) return null
        return lastMeaningful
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
        if (!cfg.enabled || !cfg.inAppEnabled) return false
        if (cfg.customReplies.all { it.isBlank() } && cfg.text.isBlank()) return false
        if (cfg.maxRepliesPerChat > 0 && (history.countByKey[chatKey] ?: 0) >= cfg.maxRepliesPerChat) return false
        if (history.lastByKey[chatKey]?.let { now - it < cfg.cooldownMs } == true) return false
        if (cfg.maxPerHour < Int.MAX_VALUE && history.recent.count { now - it < HOUR_MS } >= cfg.maxPerHour) return false
        return true
    }

    fun normalize(s: String): String = s.trim().replace(Regex("\\s+"), " ")
}
