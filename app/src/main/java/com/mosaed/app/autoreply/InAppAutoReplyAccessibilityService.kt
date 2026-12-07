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
 * خدمة إمكانية الوصول للرد التلقائي جوا تطبيق SoulChill فقط:
 * - تتوقف فوراً إذا أوقف المستخدم زر المساعد الرئيسي أو زر الرد التلقائي.
 * - جوا المحادثة: تبعت رسالة واحدة فقط من الـ 6 رسائل بالترتيب.
 * - بقائمة المحادثات: ما بتكبس عالصور/الغرف فوق أبداً (محصورة بصفوف المحادثات العرضية الوسطى)،
 *   وبتضغط زر «إرسال تحية» كل 20 دقيقة إذا متاح.
 */
class InAppAutoReplyAccessibilityService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val api by lazy { ChatApi(BuildConfig.BACKEND_URL, BuildConfig.APP_TOKEN) }
    private var debounceJob: Job? = null
    private var isBusy = false
    private var lastHandledSignature: String? = null
    private var lastListScanAt = 0L
    private var lastOpenedChatTitle: String? = null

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
        // تحقق مزدوج من زر إيقاف المساعد الرئيسي
        val masterEnabled = runCatching {
            SettingsRepository(this@InAppAutoReplyAccessibilityService).settings.first().enabled
        }.getOrDefault(true)
        if (!masterEnabled) return

        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != SOULCHILL_PKG) return

        val cfg = store.config()
        if (!cfg.enabled || !cfg.inAppEnabled) return

        val inputNode = findChatInput(root)
        if (inputNode == null) {
            // إذا دخلنا بالغلط على شاشة غرفة صوتية/لايف، نرجع فوراً
            if (shouldAutoBackNow() && looksLikeRoomScreen(root)) {
                delay(300)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                clearAutoBack()
                return
            }

            // أولاً: زر «إرسال تحية» كل ثلث ساعة (20 دقيقة)
            if (cfg.autoGreetEnabled && tryClickGreetButton(root, store)) {
                return
            }

            // ثانياً: فتح محادثة غير مقروءة من قائمة المحادثات فقط (بدون الصور يلي فوق)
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
        val headerTitle = findChatHeader(root, inputRect.top)
        val chatTitle = (if (shouldAutoBackNow()) lastOpenedChatTitle else null)
            ?: headerTitle?.takeIf { it != "soulchill" }
            ?: lastOpenedChatTitle
            ?: "soulchill"
        val chatKey = "inapp:$chatTitle"
        if (InAppChatLogic.isIgnoredAccount(chatTitle, cfg.ignoredNames)) {
            if (shouldAutoBackNow()) {
                delay(350)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) performGlobalAction(GLOBAL_ACTION_BACK)
                clearAutoBack()
            }
            return
        }

        if (incoming == null) {
            if (shouldAutoBackNow()) {
                delay(400)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                clearAutoBack()
            }
            return
        }

        val normIncoming = InAppChatLogic.normalize(incoming)
        val signature = "$chatKey|$normIncoming"
        if (signature == lastHandledSignature || store.lastIncomingFor(chatKey) == normIncoming) {
            if (shouldAutoBackNow()) {
                delay(350)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) performGlobalAction(GLOBAL_ACTION_BACK)
                clearAutoBack()
            }
            return
        }

        val now = System.currentTimeMillis()
        val history = store.history()
        if (!InAppChatLogic.canReplyInApp(cfg, history, chatKey, now)) {
            if (shouldAutoBackNow()) {
                delay(400)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                clearAutoBack()
            }
            return
        }

        isBusy = true
        lastHandledSignature = signature
        try {
            val smart = if (cfg.aiMode) aiReply(incoming) else null
            val currentCount = history.countByKey[chatKey] ?: 0
            val baseBody = smart ?: InAppChatLogic.pickCustomReply(cfg.customReplies, cfg.text, currentCount)
            val replyText = AutoReplyDecider.composeReply(baseBody, cfg.label)
            val kind = if (smart != null) "رد ذكي" else "رسالة"

            val freshRoot = rootInActiveWindow ?: return
            if (freshRoot.packageName?.toString() != SOULCHILL_PKG) return
            val freshInput = findChatInput(freshRoot) ?: return
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, replyText)
            }
            if (!freshInput.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                store.log("SoulChill ($chatTitle): ما قدرنا نكتب بحقل الدردشة")
                return
            }

            delay(450)
            val afterSetRoot = rootInActiveWindow ?: freshRoot
            if (afterSetRoot.packageName?.toString() != SOULCHILL_PKG) return
            val currentInputRect = findChatInput(afterSetRoot)?.let { Rect().also { r -> it.getBoundsInScreen(r) } } ?: inputRect
            val sendBtn = findSendButton(afterSetRoot, currentInputRect)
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
                store.setLastIncomingFor(chatKey, normIncoming)
                val count = updated.countByKey[chatKey] ?: 1
                if (count >= 4) {
                    tryClickFollowInHeader(afterSetRoot, inputRect.top, chatKey, store)
                }
                val progress = if (cfg.maxRepliesPerChat > 0) " ($count/${cfg.maxRepliesPerChat})" else " (#$count)"
                store.log("SoulChill ($chatTitle): انبعت $kind$progress ✓")

                if (shouldAutoBackNow()) {
                    delay(650)
                    if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    }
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

    private var openedSoulMateForGreet = false

    private suspend fun tryClickGreetButton(root: AccessibilityNodeInfo, store: AutoReplyStore): Boolean {
        val now = System.currentTimeMillis()
        val screenH = resources.displayMetrics.heightPixels

        // 1) إذا نحن جوا شاشة SoulMate، مندوّر على زر «إرسال تحية» تحت
        var greetNode: AccessibilityNodeInfo? = null
        var isOnSoulMateScreen = false
        walk(root) { node ->
            if (!node.isVisibleToUser) return@walk
            val txt = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            if ("توأم روح" in txt || "SoulMate" == txt.trim()) isOnSoulMateScreen = true
            if (greetNode == null && (InAppChatLogic.isGreetButtonText(txt) || InAppChatLogic.isGreetButtonText(desc))) {
                greetNode = findClickableUpwards(node) ?: node
            }
        }
        if (greetNode != null && (now - store.lastGreetMs() >= GREET_COOLDOWN_MS || openedSoulMateForGreet)) {
            isBusy = true
            return try {
                if (greetNode!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    store.setLastGreetMs(now)
                    store.log("SoulChill: ضغطنا «إرسال تحية» (كل ثلث ساعة) ✓")
                    delay(700)
                }
                if (openedSoulMateForGreet && rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                    openedSoulMateForGreet = false
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                true
            } finally {
                isBusy = false
            }
        }
        if (isOnSoulMateScreen && openedSoulMateForGreet) {
            // الزر لسا عليه مؤقت: نرجع فوراً لقائمة المحادثات ونستنى 20 دقيقة
            store.setLastGreetMs(now)
            openedSoulMateForGreet = false
            performGlobalAction(GLOBAL_ACTION_BACK)
            return true
        }

        // 2) إذا مرّت 20 دقيقة ونحن بقائمة المحادثات، نضغط «كسب الجوائز» أعلى الشاشة
        if (now - store.lastGreetMs() < GREET_COOLDOWN_MS) return false
        var prizeBtn: AccessibilityNodeInfo? = null
        walk(root) { node ->
            if (prizeBtn != null || !node.isVisibleToUser) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            if (r.top > (screenH * 0.22f).toInt()) return@walk
            val txt = node.text?.toString().orEmpty()
            if ("كسب الجوائز" in txt || "Soulmate" in txt) {
                prizeBtn = findClickableUpwards(node) ?: node
            }
        }
        val target = prizeBtn ?: return false
        isBusy = true
        return try {
            if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                openedSoulMateForGreet = true
                delay(800)
                true
            } else false
        } finally {
            isBusy = false
        }
    }

    private fun findClickableUpwards(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        repeat(4) {
            if (cur == null) return null
            if (cur!!.isClickable) return cur
            cur = cur!!.parent
        }
        return null
    }

    private suspend fun tryOpenUnreadChatFromList(
        root: AccessibilityNodeInfo,
        store: AutoReplyStore,
        cfg: AutoReplyConfig,
    ) {
        val now = System.currentTimeMillis()
        if (now - lastListScanAt < 1200L) return
        lastListScanAt = now

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        // نحصر البحث بالمنطقة الوسطى لقائمة المحادثات فقط (مستحيل يكبس على صور الغلاف/الغرف يلي فوق)
        val minRowTop = (screenH * 0.38f).toInt()
        val maxRowBottom = (screenH * 0.86f).toInt()
        val minRowWidth = (screenW * 0.65f).toInt()

        val listNode = findMainVerticalChatList(root, screenH) ?: return
        val history = store.history()
        for (i in 0 until listNode.childCount) {
            val row = listNode.getChild(i) ?: continue
            if (!row.isVisibleToUser) continue
            val r = Rect().also { row.getBoundsInScreen(it) }
            // تجاهل أي عنصر فوق (شريط الصور/الغرف) أو عنصر ضيق مو صف محادثة كامل
            if (r.top < minRowTop || r.bottom > maxRowBottom) continue
            if (r.width() < minRowWidth || r.height() !in 70..550) continue
            if (!hasUnreadIndicator(row)) continue

            val rowTexts = collectAllTexts(row)
            if (rowTexts.size < 2 || rowTexts.none { "قبل " in it || "دقيقة" in it || "ساعة" in it || "ثانية" in it || "أمس" in it || "اليوم" in it }) continue
            val joined = rowTexts.joinToString(" ").lowercase()
            if ("غرفة" in joined || "حفلة" in joined || "بث" in joined || "room" in joined || "party" in joined || "live" in joined) {
                continue
            }

            val title = InAppChatLogic.extractChatRowTitle(rowTexts) ?: "chat_$i"
            if (InAppChatLogic.isIgnoredAccount(joined, cfg.ignoredNames) || InAppChatLogic.isIgnoredAccount(title, cfg.ignoredNames)) continue
            val chatKey = "inapp:$title"
            if (!InAppChatLogic.canReplyInApp(cfg, history, chatKey, now)) continue

            val clickTarget = findClickableNode(row) ?: continue
            isBusy = true
            try {
                lastOpenedChatTitle = title
                requestAutoBack()
                if (clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    store.log("SoulChill: فتحنا محادثة ($title)")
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

    private fun looksLikeRoomScreen(root: AccessibilityNodeInfo): Boolean {
        var roomSignals = 0
        walk(root) { node ->
            if (!node.isVisibleToUser) return@walk
            val txt = node.text?.toString().orEmpty().lowercase()
            val desc = node.contentDescription?.toString().orEmpty().lowercase()
            val combined = "$txt $desc"
            if ("هدية" in combined || "gift" in combined || "مايك" in combined || "mic" in combined || "مغادرة" in combined) {
                roomSignals++
            }
        }
        return roomSignals >= 2
    }

    private fun findMainVerticalChatList(root: AccessibilityNodeInfo, screenH: Int): AccessibilityNodeInfo? {
        val lists = mutableListOf<Pair<Int, AccessibilityNodeInfo>>()
        walk(root) { node ->
            if (!node.isVisibleToUser || node.childCount <= 0) return@walk
            val cls = node.className?.toString().orEmpty()
            if (cls.contains("RecyclerView") || cls.contains("ListView")) {
                val r = Rect().also { node.getBoundsInScreen(it) }
                if (r.height() > (screenH * 0.35f).toInt()) {
                    lists.add(r.height() to node)
                }
            }
        }
        return lists.maxByOrNull { it.first }?.second
    }

    private fun findClickableNode(row: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (row.isClickable) return row
        val rowRect = Rect().also { row.getBoundsInScreen(it) }
        val minClickWidth = (rowRect.width() * 0.45f).toInt()
        var best: Pair<Int, AccessibilityNodeInfo>? = null
        walk(row) { node ->
            if (!node.isVisibleToUser || !node.isClickable) return@walk
            val cls = node.className?.toString().orEmpty()
            // تجاهل صور البروفايل المربعة حتى ما يفتح حساب الشخص بدل المحادثة
            if (cls.endsWith("ImageView") || cls.endsWith("ImageButton")) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            if (r.width() >= minClickWidth) {
                if (best == null || r.width() > best!!.first) best = r.width() to node
            }
        }
        return best?.second
    }

    private fun hasUnreadIndicator(row: AccessibilityNodeInfo): Boolean {
        var unread = false
        walk(row) { node ->
            if (unread || !node.isVisibleToUser) return@walk
            val id = node.viewIdResourceName.orEmpty().lowercase()
            if ("unread" in id || "badge" in id || "red_dot" in id || "red_point" in id ||
                "point" in id || "dot" in id || "msg_num" in id || "count" in id || "tip" in id
            ) {
                unread = true
                return@walk
            }
            val desc = node.contentDescription?.toString().orEmpty().lowercase()
            if ("unread" in desc || "غير مقروء" in desc) {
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
        val screenW = resources.displayMetrics.widthPixels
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
                // في واجهة SoulChill العربية: رسائلنا البنفسجية بتكون على اليسار
                val isMyLeftBubble = r.left < (screenW * 0.18f).toInt() && r.right < (screenW * 0.74f).toInt()
                if (!isMyLeftBubble) {
                    items.add(r.bottom to txt)
                }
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
            if (txt.length < 2 || InAppChatLogic.isFollowButtonText(txt) || txt.lowercase() in setOf("متصل", "اونلاين", "online", "يكتب...", "typing...")) return@walk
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
            if (!node.isVisibleToUser || node.isEditable) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            val screenH = resources.displayMetrics.heightPixels
            if (r.top < (screenH * 0.30f).toInt()) return@walk
            if (r.bottom < inputRect.top - 400 || r.top > inputRect.bottom + 400) return@walk

            val desc = node.contentDescription?.toString().orEmpty().lowercase()
            val txt = node.text?.toString().orEmpty().lowercase()
            val id = node.viewIdResourceName.orEmpty().lowercase()
            val score = when {
                "نشر" in txt || "نشر" in desc -> 200
                "إرسال" in txt || "ارسال" in txt || "send" in txt || "send" in desc || "إرسال" in desc || "send" in id -> 100
                else -> 0
            }
            // إذا كلمة «نشر» جوا حاوية قابلة للضغط (Parent)، منلاقي الأب القابل للضغط
            if (score > 0) {
                val target = findClickableUpwards(node) ?: node
                near.add(score to target)
            }
        }
        return near.maxByOrNull { it.first }?.second
    }

    private val followedInSession = mutableSetOf<String>()

    private fun tryClickFollowInHeader(root: AccessibilityNodeInfo, inputTop: Int, chatKey: String, store: AutoReplyStore) {
        if (chatKey in followedInSession) return
        val maxHeaderBottom = (resources.displayMetrics.heightPixels * 0.24f).toInt().coerceAtMost(inputTop - 80)
        var followTarget: AccessibilityNodeInfo? = null
        walk(root) { node ->
            if (followTarget != null || !node.isVisibleToUser || node.isEditable) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            if (r.bottom > maxHeaderBottom) return@walk
            val txt = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            if (InAppChatLogic.isFollowButtonText(txt) || InAppChatLogic.isFollowButtonText(desc)) {
                followTarget = findClickableUpwards(node)
            }
        }
        val btn = followTarget ?: return
        if (btn.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            followedInSession.add(chatKey)
            store.log("SoulChill: ضغطنا «متابعة» ✓")
        }
    }

    private fun walk(node: AccessibilityNodeInfo, visitor: (AccessibilityNodeInfo) -> Unit) {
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
