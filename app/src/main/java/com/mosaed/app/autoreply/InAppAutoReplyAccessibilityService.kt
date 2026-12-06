package com.mosaed.app.autoreply

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.mosaed.app.BuildConfig
import com.mosaed.app.data.ChatApi
import com.mosaed.app.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * خدمة إمكانية الوصول للرد التلقائي جوا تطبيق SoulChill مباشرة:
 * 1) إذا كنت جوا محادثة: بتقرأ آخر رسالة واردة، بتكتب الرد وبتضغط إرسال لحالها.
 * 2) إذا كنت واقف على قائمة المحادثات (وضع السهر): بتلاقي المحادثة يلي عليها شارة/رسالة غير مقروءة،
 *    بتفتحها لحالها، بترد، وبترجع لقائمة المحادثات تلقائياً!
 * 3) بتعد الردود لكل شخص (مثلاً ١٠ ردود لمهمة الرسائل) وبس تخلص بتوقّف الرد عليه لحالها.
 */
class InAppAutoReplyAccessibilityService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val api by lazy { ChatApi(BuildConfig.BACKEND_URL, BuildConfig.APP_TOKEN) }
    private var debounceJob: Job? = null
    private var isBusy = false
    private var lastHandledSignature: String? = null
    private var lastListScanAt = 0L

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onInterrupt() {
        debounceJob?.cancel()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg != SOULCHILL_PKG) return
        if (isBusy) return

        val store = AutoReplyStore(this)
        val cfg = store.config()
        if (!cfg.enabled || !cfg.inAppEnabled || pkg !in cfg.targets) return

        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(450)
            processActiveWindow(store)
        }
    }

    private suspend fun processActiveWindow(store: AutoReplyStore) {
        if (isBusy) return
        val root = rootInActiveWindow ?: return
        val cfg = store.config()
        if (!cfg.enabled || !cfg.inAppEnabled) return

        val inputNode = findChatInput(root)
        if (inputNode == null) {
            if (cfg.autoOpenUnread) {
                tryOpenUnreadChatFromList(root, store, cfg)
            }
            return
        }

        val currentDraft = inputNode.text?.toString()?.trim().orEmpty()
        val hint = inputNode.hintText?.toString()?.trim().orEmpty()
        if (currentDraft.isNotEmpty() && currentDraft != hint) return

        val inputRect = Rect().also { inputNode.getBoundsInScreen(it) }
        val visibleMessages = collectVisibleMessagesAbove(root, inputRect.top)
        val incoming = InAppChatLogic.pickLatestIncoming(
            visibleLines = visibleMessages,
            label = cfg.label,
            recentlySent = store.recentlySentTexts(),
        )
        val chatTitle = findChatHeader(root, inputRect.top) ?: "soulchill"
        val chatKey = "inapp:$chatTitle"

        if (incoming == null) {
            if (shouldAutoBackNow()) {
                delay(400)
                performGlobalAction(GLOBAL_ACTION_BACK)
                clearAutoBack()
            }
            return
        }

        val signature = "$chatKey|${InAppChatLogic.normalize(incoming)}"
        if (signature == lastHandledSignature) return

        val now = System.currentTimeMillis()
        val history = store.history()
        if (!InAppChatLogic.canReplyInApp(cfg, history, chatKey, now)) {
            if (shouldAutoBackNow()) {
                delay(400)
                performGlobalAction(GLOBAL_ACTION_BACK)
                clearAutoBack()
            }
            return
        }

        isBusy = true
        lastHandledSignature = signature
        try {
            val smart = if (cfg.aiMode) aiReply(incoming) else null
            val replyText = AutoReplyDecider.composeReply(smart ?: cfg.text, cfg.label)
            val kind = if (smart != null) "رد ذكي" else "رد ثابت"

            val freshRoot = rootInActiveWindow ?: return
            val freshInput = findChatInput(freshRoot) ?: return
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, replyText)
            }
            if (!freshInput.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                store.log("SoulChill (جوا التطبيق): ما قدرنا نكتب بحقل الدردشة")
                return
            }

            delay(250)
            val afterSetRoot = rootInActiveWindow ?: freshRoot
            val sendBtn = findSendButton(afterSetRoot, inputRect)
            if (sendBtn != null && sendBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                store.recordSentText(replyText)
                val info = NotificationInfo(
                    pkg = SOULCHILL_PKG,
                    key = chatKey,
                    postTime = now,
                    isOngoing = false,
                    isGroupSummary = false,
                    isMessageCategory = true,
                    hasReplyAction = true,
                )
                val updated = AutoReplyDecider.record(store.history(), info, now)
                store.saveHistory(updated)
                val count = updated.countByKey[chatKey] ?: 1
                val progress = if (cfg.maxRepliesPerChat > 0) " ($count/${cfg.maxRepliesPerChat})" else " (#$count)"
                store.log("SoulChill ($chatTitle): انبعت $kind$progress ✓")
                if (cfg.maxRepliesPerChat > 0 && count >= cfg.maxRepliesPerChat) {
                    store.log("SoulChill ($chatTitle): خلّصت مهمة الـ ${cfg.maxRepliesPerChat} ردود، رح يوقف الرد عليه ✓")
                }

                if (shouldAutoBackNow()) {
                    delay(650)
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    clearAutoBack()
                }
            } else {
                store.log("SoulChill ($chatTitle): انكتب الرد بس ما لقينا زر الإرسال")
            }
        } finally {
            delay(500)
            isBusy = false
        }
    }

    private suspend fun tryOpenUnreadChatFromList(
        root: AccessibilityNodeInfo,
        store: AutoReplyStore,
        cfg: AutoReplyConfig,
    ) {
        val now = System.currentTimeMillis()
        if (now - lastListScanAt < 1200L) return
        lastListScanAt = now

        val listNode = findScrollableList(root) ?: return
        val history = store.history()
        for (i in 0 until listNode.childCount) {
            val row = listNode.getChild(i) ?: continue
            if (!row.isVisibleToUser || !row.isClickable) continue
            if (!hasUnreadIndicator(row)) continue

            val rowTexts = collectAllTexts(row)
            val title = InAppChatLogic.extractChatRowTitle(rowTexts) ?: "chat_$i"
            val chatKey = "inapp:$title"
            if (!InAppChatLogic.canReplyInApp(cfg, history, chatKey, now)) continue

            isBusy = true
            try {
                requestAutoBack()
                if (row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    store.log("SoulChill: فتحنا محادثة غير مقروءة ($title)")
                    delay(900)
                } else {
                    clearAutoBack()
                }
            } finally {
                isBusy = false
            }
            return
        }
    }

    private fun findScrollableList(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var found: AccessibilityNodeInfo? = null
        walk(root) { node ->
            if (found != null || !node.isVisibleToUser) return@walk
            val cls = node.className?.toString().orEmpty()
            if ((cls.contains("RecyclerView") || cls.contains("ListView")) && node.childCount > 0) {
                found = node
            }
        }
        return found
    }

    private fun hasUnreadIndicator(row: AccessibilityNodeInfo): Boolean {
        var unread = false
        walk(row) { node ->
            if (unread || !node.isVisibleToUser) return@walk
            val id = node.viewIdResourceName.orEmpty().lowercase()
            if ("unread" in id || "badge" in id || "red_dot" in id || "dot" in id || "msg_num" in id) {
                unread = true
                return@walk
            }
            val cls = node.className?.toString().orEmpty()
            if (cls.endsWith("TextView")) {
                val txt = node.text?.toString().orEmpty()
                if (InAppChatLogic.isUnreadBadgeText(txt)) {
                    unread = true
                }
            }
        }
        return unread
    }

    private fun collectAllTexts(root: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        walk(root) { node ->
            if (!node.isVisibleToUser) return@walk
            val txt = node.text?.toString()?.trim().orEmpty()
            if (txt.isNotEmpty()) out.add(txt)
        }
        return out
    }

    private suspend fun aiReply(message: String): String? {
        if (BuildConfig.BACKEND_URL.isBlank()) return null
        return try {
            withContext(Dispatchers.IO) {
                withTimeout(12_000) {
                    val persona = SettingsRepository(this@InAppAutoReplyAccessibilityService)
                        .settings.first().persona
                    api.autoReply(message, persona).takeIf { it.isNotBlank() }?.take(400)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun findChatInput(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        walk(root) { node ->
            val cls = node.className?.toString().orEmpty()
            if (node.isVisibleToUser && (node.isEditable || cls.endsWith("EditText"))) {
                candidates.add(node)
            }
        }
        return candidates.maxByOrNull { n ->
            Rect().also { n.getBoundsInScreen(it) }.bottom
        }
    }

    private fun collectVisibleMessagesAbove(root: AccessibilityNodeInfo, inputTop: Int): List<String> {
        val minTop = (inputTop * 0.14f).toInt()
        val items = mutableListOf<Pair<Int, String>>()
        walk(root) { node ->
            if (!node.isVisibleToUser || node.isEditable) return@walk
            val cls = node.className?.toString().orEmpty()
            if (!cls.endsWith("TextView")) return@walk
            val txt = node.text?.toString()?.trim().orEmpty()
            if (txt.isEmpty()) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            if (r.top >= minTop && r.bottom <= inputTop - 8) {
                items.add(r.bottom to txt)
            }
        }
        return items.sortedBy { it.first }.map { it.second }
    }

    private fun findChatHeader(root: AccessibilityNodeInfo, inputTop: Int): String? {
        val maxTop = (inputTop * 0.14f).toInt()
        var best: Pair<Int, String>? = null
        walk(root) { node ->
            if (!node.isVisibleToUser || node.isEditable) return@walk
            val cls = node.className?.toString().orEmpty()
            if (!cls.endsWith("TextView")) return@walk
            val txt = node.text?.toString()?.trim().orEmpty()
            if (txt.length < 2) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            if (r.top in 1..maxTop) {
                if (best == null || r.top < best!!.first) best = r.top to txt
            }
        }
        return best?.second
    }

    private fun findSendButton(root: AccessibilityNodeInfo, inputRect: Rect): AccessibilityNodeInfo? {
        val near = mutableListOf<Pair<Int, AccessibilityNodeInfo>>()
        walk(root) { node ->
            if (!node.isVisibleToUser || node.isEditable || !node.isClickable) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            if (r.bottom < inputRect.top - 90 || r.top > inputRect.bottom + 90) return@walk

            val desc = node.contentDescription?.toString().orEmpty().lowercase()
            val txt = node.text?.toString().orEmpty().lowercase()
            val id = node.viewIdResourceName.orEmpty().lowercase()
            val score = when {
                "send" in id || "إرسال" in txt || "ارسال" in txt || "send" in txt || "send" in desc || "إرسال" in desc -> 100
                r.left >= inputRect.right - 20 || r.right <= inputRect.left + 20 -> 50
                else -> 10
            }
            near.add(score to node)
        }
        return near.maxByOrNull { it.first }?.second
    }

    private inline fun walk(node: AccessibilityNodeInfo, visitor: (AccessibilityNodeInfo) -> Unit) {
        visitor(node)
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { walk(it, visitor) }
        }
    }

    companion object {
        @Volatile private var autoBackUntilMs = 0L

        fun requestAutoBack(windowMs: Long = 10_000L) {
            autoBackUntilMs = System.currentTimeMillis() + windowMs
        }

        fun shouldAutoBackNow(): Boolean = System.currentTimeMillis() <= autoBackUntilMs

        fun clearAutoBack() {
            autoBackUntilMs = 0L
        }
    }
}
