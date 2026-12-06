package com.mosaed.app.autoreply

/**
 * منطق القرار بدون أي اعتماد على Android (بينختبر بـ JUnit).
 * ما منقرأ نص الإشعار أبداً: بس اسم التطبيق والمفتاح والأعلام وإذا في زر رد.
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
    val strict: Boolean = false,                  // بس إشعارات مصنّفة رسائل أو فيها زر رد
    val cooldownMs: Long = 5_000L,                // مهلة سريعة (5 ثواني) بين الرسائل المختلفة لنفس الشخص
    val fallback: Boolean = true,                 // إذا ما في رد مباشر: تنبيه منّا
    val maxPerHour: Int = Int.MAX_VALUE,          // بدون سقف بالساعة: يرد قد ما فيه
    val maxRepliesPerChat: Int = DEFAULT_QUEST_LIMIT, // سقف الردود لكل شخص (10 لمهمة الرسائل، 0 = بلا حد)
    val aiMode: Boolean = false,                  // رد ذكي حسب الرسالة بدل النص الثابت
    val label: String = DEFAULT_LABEL,            // علامة «رد تلقائي» بآخر كل رد
    val inAppEnabled: Boolean = true,             // الرد التلقائي جوا التطبيق (Accessibility)
    val autoOpenUnread: Boolean = true,           // فتح المحادثات الجديدة من القائمة، الرد، والرجوع تلقائياً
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

const val DEFAULT_AUTO_REPLY = "أهلين 👋 هلق مو فاضي، برجعلك بأقرب وقت 🙏"
const val HOUR_MS = 60 * 60_000L
const val DEFAULT_LABEL = "🤖 رد تلقائي"
const val DEFAULT_QUEST_LIMIT = 10

/** اسم حزمة SoulChill الرسمي على Google Play (تم التحقق منه بالبحث وبملف الـ APK). */
const val SOULCHILL_PKG = "com.live.soulchill"
const val SOULCHILL_SUPPORT_EMAIL = "support@soulchill.live"

/** شو بيعرض إشعار التطبيق تقنياً (بدون حفظ أي نص رسالة). */
data class NotifCapability(
    val hasReplyAction: Boolean,
    val messagingStyle: Boolean,
    val textVisible: Boolean,
    val actionsCount: Int,
    val category: String?,
) {
    fun summary(): List<String> = listOf(
        if (hasReplyAction) "✅ فيه زر رد رسمي (RemoteInput): الرد التلقائي الكامل ممكن"
        else "❌ ما فيه زر رد بالإشعار: لهيك فعلّنا الرد جوا التطبيق مباشرة (Accessibility) + تنبيه «انسخ وافتح»",
        if (textVisible) "✅ نص الرسالة ظاهر بالإشعار: الرد الذكي ممكن"
        else "⚠️ نص الرسالة مخفي بالإشعار: الرد جوا التطبيق بيقرأ الشاشة مباشرة",
        if (messagingStyle) "• نوع الإشعار: محادثة (MessagingStyle)" else "• نوع الإشعار: عادي",
        "• عدد الأزرار بالإشعار: $actionsCount" + (category?.let { " • التصنيف: $it" } ?: ""),
    )
}

object AutoReplyDecider {
    fun postId(info: NotificationInfo) = "${info.key}@${info.postTime}"

    fun decide(info: NotificationInfo, cfg: AutoReplyConfig, history: ReplyHistory, now: Long): Decision = when {
        !cfg.enabled -> Decision.Ignore("الرد التلقائي موقّف")
        info.pkg !in cfg.targets -> Decision.Ignore("تطبيق مو مختار")
        cfg.text.isBlank() -> Decision.Ignore("نص الرد فاضي")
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

    /**
     * الرد النهائي = النص + علامة إنو رد تلقائي. العلامة قابلة للتعديل بس مش للحذف:
     * إذا فضيت أو ما عاد فيها «تلقائي» أو 🤖 منرجع للافتراضية.
     */
    fun composeReply(body: String, label: String): String {
        val tag = label.trim().takeIf { it.contains("تلقائي") || it.contains("🤖") } ?: DEFAULT_LABEL
        val b = body.trim()
        return if (b.endsWith(tag)) b else "$b\n$tag"
    }

    /** بيسجّل إنو تعاملنا مع الإشعار، بيزيد عداد الشخص، وبينضّف القديم. */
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
