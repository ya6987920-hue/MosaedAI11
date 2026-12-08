package com.mosaed.app.autoreply

data class ChatBubble(
    val text: String,
    val fromMe: Boolean,
)

/**
 * منطق تحليل رسائل الدردشة وقائمة المحادثات جوا التطبيق بدون اعتماد على Android (بينختبر بـ JUnit).
 */
object InAppChatLogic {
    private val TIME_ONLY = Regex("""^\d{1,2}:\d{2}(\s?[APap][Mm])?$""")
    private val UNREAD_BADGE = Regex("""^([1-9]\d{0,2}|99\+)$""")
    private val NOISE_WORDS = setOf(
        "send", "إرسال", "ارسال", "نشر", "today", "yesterday", "اليوم", "أمس", "امس",
        "online", "متصل", "اونلاين", "ماذا تعمل؟", "السلام عليكم", "قُل شيء...", "قل شيء...", "typing...", "يكتب...", "يكتب الآن", "say hi", "قل مرحبا",
        "اكتب رسالة", "اكتب رسالتك", "type a message", "message", "رسالة", "ادخل", "الطقس جميل اليوم، هل نتحاور قليلاً؟", "مرحبا، هل يمكن أن نتحدث قليلاً؟", "مرحبا، أشعر أنك شخص مميز جدًا!",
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

    fun isIncomingCallScreen(allTexts: List<String>): Boolean {
        val joined = allTexts.joinToString(" ").lowercase()
        return "يتصل بك" in joined || "مكالمة واردة" in joined || "incoming call" in joined ||
            ("مكالمة صوتية" in joined && ("رفض" in joined || "قبول" in joined || "رد" in joined)) ||
            ("مكالمة فيديو" in joined && ("رفض" in joined || "قبول" in joined || "رد" in joined))
    }

    fun isRejectCallButton(text: String, desc: String, viewId: String): Boolean {
        val t = text.trim().lowercase()
        val d = desc.trim().lowercase()
        val id = viewId.trim().lowercase()
        return t in setOf("رفض", "إنهاء", "انهاء", "إغلاق", "decline", "reject", "hang up", "end") ||
            "reject" in id || "decline" in id || "refuse" in id || "hangup" in id || "end_call" in id ||
            "رفض" in d || "decline" in d || "reject" in d
    }

    fun isFollowButtonText(raw: String): Boolean {
        val t = raw.trim().replace("+", "").trim()
        val low = t.lowercase()
        return t == "متابعة" || low == "follow"
    }

    fun isGreetConfirmNowText(raw: String): Boolean {
        val t = raw.trim()
        return "أرسل الآن" in t || "ارسل الان" in t || "أرسل الان" in t || "ارسل الآن" in t ||
            "أرسل تحية الآن" in t || "ارسل تحية الان" in t || "ارسل تحيه الان" in t || "أرسل تحيّة الآن" in t
    }

    fun isDoneButtonText(raw: String): Boolean {
        val t = raw.trim()
        return t == "تم" || t == "حسناً" || t == "حسنا" || t == "موافق" || t.equals("OK", ignoreCase = true)
    }

    fun isGreetButtonText(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty() || t.length > 25) return false
        if (Regex("""\d+:\d+""").containsMatchIn(t)) return false // لا تضغط إذا عليه مؤقت عد تنازلي
        val low = t.lowercase()
        return "إرسال تحية" in t || "ارسال تحيه" in t || "إرسال تحيّة" in t || "say hi" in low || low == "تحية"
    }

    fun hasTenRoundsQuestBanner(allTexts: List<String>): Boolean =
        allTexts.any {
            "إتمام 10 جولات" in it || "جولات من الرسائل" in it ||
                "الرد على الرسالة الأولى" in it || "في غضون ثلاثة دقائق" in it
        }

    fun isUiNoiseOrTimestamp(raw: String, label: String): Boolean {
        val text = raw.trim()
        if (text.length < 2) return true
        if (TIME_ONLY.matches(text)) return true
        if (text.lowercase() in NOISE_WORDS) return true
        if ("إتمام 10 جولات" in text || "المتبقي :" in text || "قم بمتابعته" in text || "تحية من روح اليوم" in text || "ما هو اللون المفضل" in text || Regex("""^\d+\+$""").matches(text) || text.startsWith("قبل ")) return true
        if (label.isNotBlank() && text.contains(label.trim())) return true
        return false
    }

    /**
     * يقرأ تسلسل المحادثة (رسائلي vs رسائل الطرف الآخر):
     * - يتجاهل شريط المهمة والتوقيت والأزرار.
     * - إذا وجد رسائل للطرف الآخر بعد آخر رسالة لي، يرجع آخر رسالة لم يُرد عليها (حتى لو كرر نفس الكلمة مثل "مرحبا").
     * - إذا لم يكن هناك رسالة لي ظاهرة بالشاشة، يرجع آخر رسالة للطرف الآخر.
     */
    fun findUnrepliedIncoming(
        bubbles: List<ChatBubble>,
        label: String,
        recentlySent: Set<String>,
    ): String? {
        val meaningful = bubbles
            .map { it.copy(text = it.text.trim()) }
            .filter { !isUiNoiseOrTimestamp(it.text, label) }
        if (meaningful.isEmpty()) return null

        val isMine: (ChatBubble) -> Boolean = { b ->
            b.fromMe || recentlySent.any { normalize(it) == normalize(b.text) }
        }
        val lastMyIdx = meaningful.indexOfLast { isMine(it) }
        val afterMine = if (lastMyIdx >= 0) meaningful.drop(lastMyIdx + 1) else meaningful
        val lastIncoming = afterMine.lastOrNull { !isMine(it) } ?: return null
        return lastIncoming.text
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
