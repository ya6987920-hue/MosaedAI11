package com.mosaed.app.autoreply

import android.app.Notification
import android.content.Context
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.mosaed.app.BuildConfig
import com.mosaed.app.data.ChatApi
import com.mosaed.app.data.SettingsRepository
import com.mosaed.app.domain.TextTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * بيكتشف إشعارات التطبيقات المختارة (حتى لو المحتوى مخفي) وبيرد بنص ثابت.
 * وإذا كان وضع السهر شغّال لـ SoulChill والشاشة ضاوية، بيقدر يفتح الإشعار ليرد ويرجع تلقائياً.
 */
class AutoReplyService : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val api by lazy { ChatApi(BuildConfig.BACKEND_URL, BuildConfig.APP_TOKEN) }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val store = AutoReplyStore(this)
        val cfg = store.config()
        if (!cfg.enabled || sbn.packageName !in cfg.targets) return

        val n = sbn.notification
        val replyAction = RemoteReply.findReplyAction(n)
        val info = NotificationInfo(
            pkg = sbn.packageName,
            key = sbn.key,
            postTime = sbn.postTime,
            isOngoing = sbn.isOngoing || (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0,
            isGroupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            isMessageCategory = n.category == Notification.CATEGORY_MESSAGE,
            hasReplyAction = replyAction != null,
        )
        if (!info.isOngoing && !info.isGroupSummary) {
            store.saveCapability(info.pkg, NotifCapability(
                hasReplyAction = info.hasReplyAction,
                messagingStyle = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n) != null,
                textVisible = messageText(n) != null,
                actionsCount = n.actions?.size ?: 0,
                category = n.category,
            ))
        }

        val now = System.currentTimeMillis()
        val history = store.history()
        val label = appLabel(this, info.pkg)
        val d = AutoReplyDecider.decide(info, cfg, history, now)
        if (d is Decision.Ignore) return
        store.saveHistory(AutoReplyDecider.record(history, info, now))

        val original = n.contentIntent
        // إذا إشعار SoulChill وصل بدون زر رد مباشر، والشاشة ضاوية، ووضع السهر مفعّل: نفتح المحادثة ليرد ويرجع
        if (info.pkg == SOULCHILL_PKG && d == Decision.Fallback && cfg.inAppEnabled && cfg.autoOpenUnread && original != null && isScreenOn()) {
            try {
                InAppAutoReplyAccessibilityService.requestAutoBack()
                original.send()
                store.log("SoulChill: وصل إشعار، فتحنا المحادثة للرد التلقائي")
                return
            } catch (_: Exception) {
                InAppAutoReplyAccessibilityService.clearAutoBack()
            }
        }

        val incoming = if (cfg.aiMode) messageText(n) else null
        scope.launch {
            val smart = incoming?.let { aiReply(it) }
            val text = AutoReplyDecider.composeReply(smart ?: cfg.text, cfg.label)
            val kind = if (smart != null) "رد ذكي" else "رد ثابت"
            if (d == Decision.Reply) {
                val ok = RemoteReply.send(this@AutoReplyService, replyAction!!, text)
                if (ok) store.recordSentText(text)
                store.log(if (ok) "$label: انبعت $kind ✓" else "$label: فشل إرسال الرد (زر الرد ما عاد صالح)")
            } else {
                FallbackNotifier.show(this@AutoReplyService, info, label, original, text)
                store.log("$label: ما في رد مباشر، طلّعنا تنبيه «انسخ وافتح» مع $kind")
            }
        }
    }

    private fun isScreenOn(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        return pm?.isInteractive == true
    }

    private fun messageText(n: Notification): String? {
        val last = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
            ?.messages?.lastOrNull()?.text
        val raw = last
            ?: n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: n.extras.getCharSequence(Notification.EXTRA_TEXT)
        return TextTools.normalizeIncoming(raw, 2000).takeIf { it.isNotEmpty() }
    }

    private suspend fun aiReply(message: String): String? {
        if (BuildConfig.BACKEND_URL.isBlank()) return null
        return try {
            withTimeout(15_000) {
                val persona = SettingsRepository(this@AutoReplyService).settings.first().persona
                api.autoReply(message, persona).takeIf { it.isNotBlank() }?.take(400)
            }
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        fun appLabel(context: Context, pkg: String): String = try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) { pkg }
    }
}
