package com.mosaed.app.autoreply

/**
 * منطق القرار بدون أي اعتماد على Android (بينختبر بـ JUnit).
 */
data class NotificationInfo(
    val pkg: String,
    val key: String,
    val postTime: Long,
    val isOngoing: Boolean,
    val isGroupSummary: Boolean,
    val isMessageCategory: Boolean,
    val hasReplyAction: Boolean,
)

data class AutoReplyConfig(
    val enabled: Boolean = true,
    val targets: Set<String> = setOf(SOULCHILL_PKG),
    val text: String = DEFAULT_AUTO_REPLY,
    val customReplies: List<String> = DEFAULT_CUSTOM_REPLIES,
    val strict: Boolean = false,
    val cooldownMs: Long = 5_000L,
    val fallback: Boolean = true,
    val maxPerHour: Int = Int.MAX_VALUE,
    val maxRepliesPerChat: Int = DEFAULT_QUEST_LIMIT,
    val aiMode: Boolean = false,
    val label: String = DEFAULT_LABEL,
    val inAppEnabled: Boolean = true,
    val autoOpenUnread: Boolean = true,
    val autoGreetEnabled: Boolean = true,
    val ignoredNames: Set<String> = DEFAULT_IGNORED_NAMES,
)

data class ReplyHistory(
    val lastByKey: Map<String, Long> = emptyMap(),
    val recent: List<Long> = emptyList(),
    val handledPosts: Set<String> = emptySet(),
    val countByKey: Map<String, Int> = emptyMap(),
)

sealed interface Decision {
    data object Reply : Decision
    data object Fallback : Decision
    data class Ignore(val reason: String) : Decision
}

const val DEFAULT_AUTO_REPLY = "أهلين 👋 كيفك؟"
val DEFAULT_CUSTOM_REPLIES = listOf(
    "أهلين يعمري 🥺🥺",
    "كيفك؟",
    "منين انت؟ 🙂",
    "انا من سوريا",
    "قدي عمرك 💫",
    "العمر كله يقلبي",
)
const val HOUR_MS = 60 * 60_000L
const val GREET_COOLDOWN_MS = 20 * 60_000L
const val DEFAULT_LABEL = ""
const val DEFAULT_QUEST_LIMIT = 0

val DEFAULT_IGNORED_NAMES = setOf("soulchill", "سوشيل", "سول شيل", "مكافآت", "rewards", "official", "system", "النظام", "الرسمي", "تنبيه", "تحيات جديدة", "دعوة للغرفة", "أنت مدعو")
const val SOULCHILL_PKG = "com.live.soulchill"
const val SOULCHILL_SUPPORT_EMAIL = "support@soulchill.live"

data class NotifCapability(
    val hasReplyAction: Boolean,
    val messagingStyle: Boolean,
    val textVisible: Boolean,
    val actionsCount: Int,
    val category: String?,
) {
    fun summary(): List<String> = listOf(
        if (hasReplyAction) "✅ فيه زر رد رسمي (RemoteInput): الرد التلقائي الكامل ممكن"
        else "❌ ما فيه زر رد بالإشعار: لهيك فعلّنا الرد جوا التطبيق مباشرة (Accessibility)",
        if (textVisible) "✅ نص الرسالة ظاهر بالإشعار" else "⚠️ نص الرسالة مخفي بالإشعار: الرد جوا التطبيق بيقرأ الشاشة مباشرة",
        if (messagingStyle) "• نوع الإشعار: محادثة (MessagingStyle)" else "• نوع الإشعار: عادي",
        "• عدد الأزرار بالإشعار: $actionsCount" + (category?.let { " • التصنيف: $it" } ?: ""),
    )
}

object AutoReplyDecider {
    fun postId(info: NotificationInfo) = "${info.key}@${info.postTime}"

    fun decide(info: NotificationInfo, cfg: AutoReplyConfig, history: ReplyHistory, now: Long): Decision = when {
        !cfg.enabled -> Decision.Ignore("الرد التلقائي موقّف")
        info.pkg !in cfg.targets -> Decision.Ignore("تطبيق مو مختار")
        cfg.customReplies.all { it.isBlank() } && cfg.text.isBlank() -> Decision.Ignore("نص الرد فاضي")
        info.isOngoing -> Decision.Ignore("إشعار دائم")
        info.isGroupSummary -> Decision.Ignore("ملخص مجموعة")
        cfg.strict && !info.isMessageCategory && !info.hasReplyAction -> Decision.Ignore("مو إشعار رسالة")
        postId(info) in history.handledPosts -> Decision.Ignore("نفس الإشعار")
        cfg.maxRepliesPerChat > 0 && (history.countByKey[info.key] ?: 0) >= cfg.maxRepliesPerChat ->
            Decision.Ignore("تمت مهمة الـ ${cfg.maxRepliesPerChat} ردود مع هالشخص")
        history.lastByKey[info.key]?.let { now - it < cfg.cooldownMs } == true -> Decision.Ignore("رديت على هالمحادثة من شوي")
        cfg.maxPerHour < Int.MAX_VALUE && history.recent.count { now - it < HOUR_MS } >= cfg.maxPerHour ->
            Decision.Ignore("وصلنا السقف بالساعة")
        info.hasReplyAction -> Decision.Reply
        cfg.fallback -> Decision.Fallback
        else -> Decision.Ignore("التطبيق ما بيدعم رد مباشر")
    }

    fun composeReply(body: String, label: String): String {
        val tag = label.trim()
        val b = body.trim()
        return if (tag.isEmpty() || b.endsWith(tag)) b else "$b\n$tag"
    }

    fun record(history: ReplyHistory, info: NotificationInfo, now: Long): ReplyHistory {
        val nextCount = (history.countByKey[info.key] ?: 0) + 1
        return ReplyHistory(
            lastByKey = (history.lastByKey + (info.key to now)).filterValues { now - it < 24 * HOUR_MS },
            recent = (history.recent + now).filter { now - it < HOUR_MS },
            handledPosts = (history.handledPosts + postId(info)).toList().takeLast(200).toSet(),
            countByKey = history.countByKey + (info.key to nextCount),
        )
    }
}
