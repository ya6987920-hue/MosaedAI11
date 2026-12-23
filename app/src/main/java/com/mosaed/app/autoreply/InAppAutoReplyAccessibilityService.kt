package com.mosaed.app.autoreply

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * خدمة إمكانية الوصول للرد التلقائي جوا SoulChill:
 * - حلقة مراقبة مستمرة كل 3 ثواني تمنع أي تعليق أو توقف بسبب الشبكة أو بطء الشاشة.
 * - ترد على المحادثات الجديدة والقديمة حتى يخلص الشخص الرسائل الستة بالترتيب (1 -> 2 -> ... -> 6).
 * - تتابع الشخص بالرسالة 4+ وتتأكد من الضغط.
 * - كل ثلث ساعة (20 د): كسب الجوائز -> إرسال تحية -> أرسل تحية الآن -> تم -> رجوع للمحادثات.
 */
class InAppAutoReplyAccessibilityService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val api by lazy { ChatApi(BuildConfig.BACKEND_URL, BuildConfig.APP_TOKEN) }
    private var debounceJob: Job? = null
    private var watchdogJob: Job? = null
    private var isBusy = false
    private var busySinceMs = 0L
    private var lastListScanAt = 0L
    private var lastOpenedChatTitle: String? = null
    private var scrollDownAttempts = 0
    private var greetStage = 0 // 0=idle, 1=opened SoulMate, 2=clicked إرسال تحية, 3=clicked أرسل تحية الآن (waiting تم)
    private var greetStageSinceMs = 0L
    private var lastPrizeClickMs = 0L
    private var lastTypedReply: String? = null
    private var lastTypedAtMs = 0L
    private var chatEnteredSinceMs = 0L
    private var downSweepStep = 0 // 0=at top, 1..MAX=sweeping down
    private var lastListSignature = ""
    private var sameListCount = 0
    private var lastTopReturnMs = 0L
    private val followedInSession = mutableSetOf<String>()
    private val checkedOldChats = mutableSetOf<String>()
    private val skipUntilByKey = mutableMapOf<String, Long>()
    private var followPausedUntilMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        startWatchdog()
    }

    override fun onDestroy() {
        watchdogJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onInterrupt() {
        debounceJob?.cancel()
        isBusy = false
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(1200)
                try {
                    val now = System.currentTimeMillis()
                    // إذا علقت أي خطوة أكتر من 10 ثواني (بسبب شبكة أو تحميل)، نفك التعليق فوراً ونكمل
                    if (isBusy && now - busySinceMs > 10_000L) {
                        isBusy = false
                    }
                    if (greetStage > 0 && now - greetStageSinceMs > 18_000L) {
                        greetStage = 0
                        if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                            performGlobalAction(GLOBAL_ACTION_BACK)
                        }
                    }
                    if (chatEnteredSinceMs > 0L && now - chatEnteredSinceMs > 14_000L && !isBusy) {
                        val curRoot = rootInActiveWindow
                        if (curRoot?.packageName?.toString() == SOULCHILL_PKG && findChatInput(curRoot) != null) {
                            lastTypedReply = null
                            // نتخطى المحادثة المعلّقة دقيقتين حتى ما يرجع يعلّق فيها بنفس اللحظة
                            lastOpenedChatTitle?.takeIf { it.isNotBlank() }?.let { stuckTitle ->
                                skipUntilByKey["inapp:$stuckTitle"] = now + 2 * 60_000L
                            }
                            AutoReplyStore(this@InAppAutoReplyAccessibilityService)
                                .log("SoulChill: تعلقت المحادثة أكتر من 14 ث، عم نرجع لقائمة «رسائل» ونتجاوزها دقيقتين")
                            setBusy(true)
                            try {
                                withTimeout(6_000L) {
                                    exitChatToList()
                                }
                            } finally {
                                setBusy(false)
                            }
                        } else {
                            chatEnteredSinceMs = 0L
                            clearAutoBack()
                        }
                    }
                    val root = rootInActiveWindow ?: continue
                    if (root.packageName?.toString() == SOULCHILL_PKG && !isBusy) {
                        withTimeout(12_000L) {
                            processActiveWindow(AutoReplyStore(this@InAppAutoReplyAccessibilityService))
                        }
                    }
                } catch (_: Exception) {
                    // أي خطأ عابر أو مهلة منتهية ما بتقتل المراقب أبداً — يفك الانشغال ويكمل
                    isBusy = false
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg != SOULCHILL_PKG) return
        if (isBusy) return
        if (!LicenseManager.isActivated(this)) return

        val store = AutoReplyStore(this)
        val cfg = store.config()
        if (!cfg.enabled || !cfg.inAppEnabled || pkg !in cfg.targets) return

        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(450)
            try {
                withTimeout(12_000L) {
                    processActiveWindow(store)
                }
            } catch (_: Exception) {
                isBusy = false
            }
        }
    }

    private suspend fun processActiveWindow(store: AutoReplyStore) {
        if (isBusy) return
        if (!LicenseManager.isActivated(this)) return
        val masterEnabled = runCatching {
            SettingsRepository(this@InAppAutoReplyAccessibilityService).settings.first().enabled
        }.getOrDefault(true)
        if (!masterEnabled) return

        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != SOULCHILL_PKG) return

        val cfg = store.config()
        if (!cfg.enabled || !cfg.inAppEnabled) return

        // أولاً وقبل فحص حقل الكتابة: دورة التحية (لأن نافذة «تحية اليوم» فيها مربع كتابة!)
        if (cfg.autoGreetEnabled && tryHandleGreetFlow(root, store)) {
            return
        }

        val inputNode = findChatInput(root)
        if (inputNode == null) {
            chatEnteredSinceMs = 0L
            if (shouldAutoBackNow() && looksLikeRoomScreen(root)) {
                delay(300)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                clearAutoBack()
                return
            }

            // إذا دخل على شاشة «دعوة للغرفة» أو «تنبيه» -> يرجع لورا
            if (isNonMessagesSubScreen(root)) {
                delay(350)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                return
            }

            // إذا رجع التطبيق على تبويب «الكوكب» أو «حفلة» أو غيره -> يلمس تبويب «رسائل» ويرجع
            if (ensureOnMessagesTab(root, store)) {
                return
            }

            // فتح المحادثات غير المقروءة بأول القائمة فقط
            if (isOnMessagesListScreen(root)) {
                if (cfg.autoOpenUnread) {
                    tryOpenChatFromList(root, store, cfg)
                }
            } else if (!hasBottomNavBar(root)) {
                // أي شاشة فرعية غير الرسائل بدون شريط سفلي -> يرجع خطوة لورا
                delay(350)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
            }
            return
        }

        // نحن داخل شاشة المحادثة
        val draftPreview = inputNode.text?.toString()?.trim().orEmpty()
        val hintPreview = inputNode.hintText?.toString()?.trim().orEmpty()
        val userTypingManually = draftPreview.isNotEmpty() && draftPreview != hintPreview &&
            (lastTypedReply == null || draftPreview != lastTypedReply!!.trim())
        if (!userTypingManually && chatEnteredSinceMs == 0L) {
            chatEnteredSinceMs = System.currentTimeMillis()
        }
        val currentDraft = inputNode.text?.toString()?.trim().orEmpty()
        val hint = inputNode.hintText?.toString()?.trim().orEmpty()
        if (currentDraft.isNotEmpty() && currentDraft != hint) {
            val isStuckBotDraft = lastTypedReply != null &&
                currentDraft == lastTypedReply!!.trim() &&
                (System.currentTimeMillis() - lastTypedAtMs) < 35_000L
            if (!isStuckBotDraft) return

            setBusy(true)
            try {
                val stuckRect = Rect().also { inputNode.getBoundsInScreen(it) }
                val retriedOk = clickSendAndVerify(currentDraft, stuckRect)
                if (retriedOk) {
                    lastTypedReply = null
                    store.log("SoulChill: تم إرسال الرد المعلّق بنجاح ✓")
                    if (shouldAutoBackNow()) {
                        exitChatToList()
                    } else {
                        chatEnteredSinceMs = 0L
                    }
                } else {
                    val emptyArgs = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                    }
                    findChatInput(rootInActiveWindow ?: root)?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, emptyArgs)
                    lastTypedReply = null
                    store.log("SoulChill: مسحنا الرد المعلّق ورجعنا لقائمة «رسائل»")
                    if (shouldAutoBackNow()) {
                        exitChatToList()
                    } else {
                        chatEnteredSinceMs = 0L
                    }
                }
            } finally {
                delay(400)
                setBusy(false)
            }
            return
        }

        var activeRoot = root
        val chatRecycler = findChatMessagesList(activeRoot)
        if (chatRecycler != null && chatRecycler.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            delay(300)
            activeRoot = rootInActiveWindow ?: activeRoot
            if (activeRoot.packageName?.toString() != SOULCHILL_PKG) return
        }

        val activeInput = findChatInput(activeRoot) ?: return
        val inputRect = Rect().also { activeInput.getBoundsInScreen(it) }
        val headerTitle = findChatHeader(activeRoot, inputRect.top)
        val chatTitle = (if (shouldAutoBackNow()) lastOpenedChatTitle else null)
            ?: headerTitle?.takeIf { it != "soulchill" }
            ?: lastOpenedChatTitle
            ?: "soulchill"
        val chatKey = "inapp:$chatTitle"

        if (InAppChatLogic.isIgnoredAccount(chatTitle, cfg.ignoredNames)) {
            if (shouldAutoBackNow()) exitChatToList()
            return
        }

        val now = System.currentTimeMillis()
        val history = store.history()
        if (!InAppChatLogic.canReplyInApp(cfg, history, chatKey, now)) {
            if (shouldAutoBackNow()) exitChatToList()
            return
        }

        // لا ترد أبداً إذا ما في شريط «إتمام 10 جولات من الرسائل» — بس انتظر لحد ~3 ثواني لتتحمل الرسائل والشريط لو النت بطيء
        var allChatTexts = collectAllTexts(activeRoot)
        if (allChatTexts.any { "الحد المتاح من المتابعات" in it }) {
            followPausedUntilMs = now + 2 * 60 * 60_000L
        }
        var activeRecycler = chatRecycler
        var hasQuest = InAppChatLogic.hasTenRoundsQuestBanner(allChatTexts)
        var bubbles = collectChatBubblesAbove(activeRecycler ?: activeRoot, inputRect.top)
        var incoming = InAppChatLogic.findUnrepliedIncoming(bubbles, cfg.label, store.recentlySentTexts())

        var loadAttempt = 0
        while ((!hasQuest || incoming == null) && loadAttempt < 4) {
            val isMicQuest = allChatTexts.any { "صعد على المايك" in it || "دخل غرفتي" in it }
            if (isMicQuest) break
            loadAttempt++
            delay(650)
            val retryRoot = rootInActiveWindow ?: break
            if (retryRoot.packageName?.toString() != SOULCHILL_PKG) return
            activeRoot = retryRoot
            activeRecycler = findChatMessagesList(activeRoot)
            activeRecycler?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            val retryInput = findChatInput(activeRoot) ?: return
            val retryInputRect = Rect().also { retryInput.getBoundsInScreen(it) }
            allChatTexts = collectAllTexts(activeRoot)
            if (allChatTexts.any { "الحد المتاح من المتابعات" in it }) {
                followPausedUntilMs = now + 2 * 60 * 60_000L
            }
            hasQuest = InAppChatLogic.hasTenRoundsQuestBanner(allChatTexts)
            bubbles = collectChatBubblesAbove(activeRecycler ?: activeRoot, retryInputRect.top)
            incoming = InAppChatLogic.findUnrepliedIncoming(bubbles, cfg.label, store.recentlySentTexts())
        }

        if (!hasQuest) {
            val isMicQuest = allChatTexts.any { "صعد على المايك" in it || "دخل غرفتي" in it }
            // إذا الشاشة لسا فاضية تماماً من الرسائل، ما نتخطى المحادثة 10 دقايق (غالباً لسا عم تحمل)
            if (isMicQuest || bubbles.isNotEmpty()) {
                checkedOldChats.add(chatKey)
                skipUntilByKey[chatKey] = now + 10 * 60_000L
                store.log("SoulChill ($chatTitle): ما في مهمة 10 جولات، تم التخطي")
            } else {
                store.log("SoulChill ($chatTitle): المحادثة ما تحمّلت، رح نرجع نشيّك عليها")
            }
            if (shouldAutoBackNow()) exitChatToList()
            return
        }

        // لا ترد إذا آخر رسالة بالمحادثة هي رسالتنا (ننتظر حتى يرد الشخص أولاً!)
        if (incoming == null) {
            checkedOldChats.add(chatKey)
            if (shouldAutoBackNow()) exitChatToList()
            return
        }

        setBusy(true)
        try {
            val smart = if (cfg.aiMode) aiReply(incoming) else null
            val storedCount = history.countByKey[chatKey] ?: 0
            val myVisibleCount = bubbles.count { it.fromMe && !InAppChatLogic.isUiNoiseOrTimestamp(it.text, cfg.label) }
            val currentCount = maxOf(storedCount, myVisibleCount)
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
            lastTypedReply = replyText
            lastTypedAtMs = System.currentTimeMillis()

            delay(450)
            var sentOk = clickSendAndVerify(replyText, inputRect)
            if (!sentOk) {
                delay(450)
                sentOk = clickSendAndVerify(replyText, inputRect)
            }

            if (sentOk) {
                lastTypedReply = null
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
                val rawUpdated = AutoReplyDecider.record(store.history(), info, now)
                val syncedCount = maxOf(rawUpdated.countByKey[chatKey] ?: 1, currentCount + 1)
                val updated = rawUpdated.copy(countByKey = rawUpdated.countByKey + (chatKey to syncedCount))
                store.saveHistory(updated)
                val count = syncedCount
                val progress = if (cfg.maxRepliesPerChat > 0) " ($count/${cfg.maxRepliesPerChat})" else " (#$count)"
                store.log("SoulChill ($chatTitle): انبعت $kind$progress ✓")

                if (count >= 4) {
                    val followRoot = rootInActiveWindow
                    if (followRoot != null && followRoot.packageName?.toString() == SOULCHILL_PKG) {
                        tryClickFollowInHeader(followRoot, inputRect.top, chatKey, store)
                    }
                }

                if (shouldAutoBackNow()) {
                    exitChatToList()
                } else {
                    chatEnteredSinceMs = 0L
                }
            } else {
                store.log("SoulChill ($chatTitle): ما تأكد إرسال «نشر»، رح نمسح ونرجع للمحادثات")
                val clearArgs = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                val curRoot = rootInActiveWindow
                if (curRoot?.packageName?.toString() == SOULCHILL_PKG) {
                    findChatInput(curRoot)?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
                }
                lastTypedReply = null
                if (shouldAutoBackNow()) {
                    exitChatToList()
                } else {
                    chatEnteredSinceMs = 0L
                }
            }
        } finally {
            delay(500)
            setBusy(false)
        }
    }

    private fun setBusy(v: Boolean) {
        isBusy = v
        if (v) busySinceMs = System.currentTimeMillis()
    }

    private suspend fun exitChatToList() {
        delay(450)
        repeat(2) { attempt ->
            val cur = rootInActiveWindow
            if (cur == null || cur.packageName?.toString() != SOULCHILL_PKG || findChatInput(cur) == null) {
                chatEnteredSinceMs = 0L
                clearAutoBack()
                return
            }
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(if (attempt == 0) 650L else 550L)
        }
        // إذا زر الرجوع النظامي ما طلعنا من المحادثة، ندور على زر سهم الرجوع الحقيقي بأعلى اليمين ونكبس عليه
        val stillInChat = rootInActiveWindow
        if (stillInChat != null && stillInChat.packageName?.toString() == SOULCHILL_PKG && findChatInput(stillInChat) != null) {
            val dm = resources.displayMetrics
            val screenW = dm.widthPixels
            val screenH = dm.heightPixels
            var backNode: AccessibilityNodeInfo? = null
            var backRect: Rect? = null
            walk(stillInChat) { node ->
                if (!node.isVisibleToUser || !node.isClickable) return@walk
                val r = Rect().also { node.getBoundsInScreen(it) }
                if (r.top in 1..(screenH * 0.14f).toInt() && r.left >= (screenW * 0.80f).toInt() && r.width() in 30..(screenW * 0.22f).toInt()) {
                    if (backRect == null || r.right > backRect!!.right) {
                        backNode = node
                        backRect = r
                    }
                }
            }
            val clicked = backNode?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            if (!clicked) {
                val tapX = backRect?.centerX()?.toFloat() ?: (screenW * 0.935f)
                val tapY = backRect?.centerY()?.toFloat() ?: (screenH * 0.068f)
                tapScreenPoint(tapX, tapY)
            }
            delay(650)
        }
        val afterTap = rootInActiveWindow
        if (afterTap == null || afterTap.packageName?.toString() != SOULCHILL_PKG || findChatInput(afterTap) == null) {
            chatEnteredSinceMs = 0L
            clearAutoBack()
        }
    }

    private suspend fun clickSendAndVerify(replyText: String, fallbackRect: Rect): Boolean {
        val afterSetRoot = rootInActiveWindow ?: return false
        if (afterSetRoot.packageName?.toString() != SOULCHILL_PKG) return false
        val currentInput = findChatInput(afterSetRoot)
        val currentInputRect = currentInput?.let { Rect().also { r -> it.getBoundsInScreen(r) } } ?: fallbackRect
        val (sendBtn, btnRect) = findSendButtonWithRect(afterSetRoot, currentInputRect) ?: return false

        val clicked = sendBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clicked && !btnRect.isEmpty) {
            tapScreenPoint(btnRect.centerX().toFloat(), btnRect.centerY().toFloat())
        }

        delay(500)
        var verifyRoot = rootInActiveWindow ?: return true
        var verifyInput = findChatInput(verifyRoot) ?: return true
        var remaining = verifyInput.text?.toString()?.trim().orEmpty()
        var hint = verifyInput.hintText?.toString()?.trim().orEmpty()
        if (remaining.isEmpty() || remaining == hint || remaining != replyText.trim()) {
            return true
        }

        // إذا ضلت الرسالة بالمربع بعد ACTION_CLICK، نلمس زر «نشر» لمسة حقيقية على الشاشة
        if (!btnRect.isEmpty) {
            tapScreenPoint(btnRect.centerX().toFloat(), btnRect.centerY().toFloat())
            delay(550)
            verifyRoot = rootInActiveWindow ?: return true
            verifyInput = findChatInput(verifyRoot) ?: return true
            remaining = verifyInput.text?.toString()?.trim().orEmpty()
            hint = verifyInput.hintText?.toString()?.trim().orEmpty()
            return remaining.isEmpty() || remaining == hint || remaining != replyText.trim()
        }
        return false
    }

    private fun isOnMessagesListScreen(root: AccessibilityNodeInfo): Boolean {
        val screenH = resources.displayMetrics.heightPixels
        var hasTopMessages = false
        var hasBottomMessagesTab = false
        walk(root) { node ->
            if (!node.isVisibleToUser) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            val txt = node.text?.toString()?.trim().orEmpty()
            if (r.top < (screenH * 0.25f).toInt() && ("كسب الجوائز" in txt || txt == "رسائل")) {
                hasTopMessages = true
            }
            if (r.top >= (screenH * 0.76f).toInt() && txt == "رسائل") {
                hasBottomMessagesTab = true
            }
        }
        return hasTopMessages && hasBottomMessagesTab
    }

    private fun isNonMessagesSubScreen(root: AccessibilityNodeInfo): Boolean {
        if (isOnMessagesListScreen(root)) return false
        val texts = collectAllTexts(root)
        return texts.any {
            val t = it.trim()
            t == "دعوة للغرفة" || "أنت مدعو للدخول إلى الغرفة" in t || t == "تنبيه" || ("قام " in t && "بمتابعتك" in t)
        }
    }

    private fun hasBottomNavBar(root: AccessibilityNodeInfo): Boolean {
        val screenH = resources.displayMetrics.heightPixels
        var found = false
        walk(root) { node ->
            if (found || !node.isVisibleToUser) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            val txt = node.text?.toString()?.trim().orEmpty()
            if (r.top >= (screenH * 0.76f).toInt() && txt in setOf("رسائل", "الكوكب", "حفلة", "المنشورات", "أنت")) {
                found = true
            }
        }
        return found
    }

    private fun tapScreenPoint(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private suspend fun ensureOnMessagesTab(root: AccessibilityNodeInfo, store: AutoReplyStore): Boolean {
        if (isOnMessagesListScreen(root)) return false
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        var msgTabRect: Rect? = null
        var msgClickable: AccessibilityNodeInfo? = null
        var anyBottomTabRect: Rect? = null
        var isOtherMainTab = false

        walk(root) { node ->
            if (!node.isVisibleToUser) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if ("رفيق الروح" in txt || "مكالمة صوتية" in txt || "غرف الدردشة" in txt || "مركز المهام" in txt) {
                isOtherMainTab = true
            }
            if (r.top >= (screenH * 0.76f).toInt()) {
                if (txt in setOf("رسائل", "الكوكب", "حفلة", "المنشورات", "أنت")) {
                    anyBottomTabRect = r
                }
                if (msgTabRect == null && (txt == "رسائل" || desc == "رسائل")) {
                    msgTabRect = r
                    msgClickable = findClickableUpwards(node)
                }
            }
        }

        val targetX: Float
        val targetY: Float
        if (msgTabRect != null) {
            targetX = msgTabRect!!.centerX().toFloat()
            targetY = (msgTabRect!!.top - 15).coerceAtLeast(10).toFloat()
        } else if (anyBottomTabRect != null || isOtherMainTab) {
            targetX = screenW * 0.30f
            targetY = anyBottomTabRect?.let { (it.top - 15).toFloat() } ?: (screenH * 0.90f)
        } else {
            return false
        }

        setBusy(true)
        return try {
            tapScreenPoint(targetX, targetY)
            delay(150)
            msgClickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            store.log("SoulChill: رجعنا تلقائياً لقائمة «رسائل» ✓")
            delay(850)
            true
        } finally {
            setBusy(false)
        }
    }

    private suspend fun tryHandleGreetFlow(root: AccessibilityNodeInfo, store: AutoReplyStore): Boolean {
        val now = System.currentTimeMillis()
        val screenH = resources.displayMetrics.heightPixels

        var doneBtn: AccessibilityNodeInfo? = null
        var confirmNowBtn: AccessibilityNodeInfo? = null
        var greetBtn: AccessibilityNodeInfo? = null
        var isOnSoulMateScreen = false

        walk(root) { node ->
            if (!node.isVisibleToUser) return@walk
            val txt = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            if ("توأم روح" in txt || "SoulMate" == txt.trim() || "تحية اليوم" in txt || "تم الانتهاء من الانتشار" in txt) isOnSoulMateScreen = true
            if (doneBtn == null && (InAppChatLogic.isDoneButtonText(txt) || InAppChatLogic.isDoneButtonText(desc))) {
                doneBtn = findClickableUpwards(node) ?: node
            }
            if (confirmNowBtn == null && (InAppChatLogic.isGreetConfirmNowText(txt) || InAppChatLogic.isGreetConfirmNowText(desc))) {
                confirmNowBtn = findClickableUpwards(node) ?: node
            }
            if (greetBtn == null && (InAppChatLogic.isGreetButtonText(txt) || InAppChatLogic.isGreetButtonText(desc))) {
                greetBtn = findClickableUpwards(node) ?: node
            }
        }

        // خطوة 4: إذا طلع زر «تم» («تم الانتهاء من الانتشار») -> نكبسه ونرجع لقائمة المحادثات
        if ((greetStage >= 2 || isOnSoulMateScreen) && doneBtn != null) {
            setBusy(true)
            return try {
                doneBtn!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                store.setLastGreetMs(now)
                store.log("SoulChill: تمت التحية بنجاح (تم) ✓")
                greetStage = 0
                delay(650)
                // نرجع من شاشة SoulMate إلى قائمة المحادثات (مرة أو مرتين إذا لزم)
                repeat(2) {
                    val cur = rootInActiveWindow ?: return@repeat
                    if (cur.packageName?.toString() != SOULCHILL_PKG) return@repeat
                    val texts = collectAllTexts(cur)
                    if (texts.any { "توأم روح" in it || "SoulMate" == it.trim() || "تحية اليوم" in it }) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        delay(500)
                    }
                }
                true
            } finally {
                setBusy(false)
            }
        }

        // خطوة 3: إذا طلع زر «أرسل تحية الآن» -> نكبسه وننتظر شوي ليطلع «تم»
        if ((greetStage == 2 || isOnSoulMateScreen) && confirmNowBtn != null) {
            setBusy(true)
            return try {
                if (confirmNowBtn!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    greetStage = 3
                    greetStageSinceMs = now
                    store.log("SoulChill: ضغطنا «أرسل تحية الآن»...")
                    delay(1800)
                }
                true
            } finally {
                setBusy(false)
            }
        }

        // إذا كبسنا «إرسال تحية» وما فتحت نافذة «أرسل الآن» (خلص الحد اليومي: حاول غداً) -> نوقف التحية ونرجع للمحادثات
        if (isOnSoulMateScreen && greetStage >= 2 && confirmNowBtn == null && doneBtn == null) {
            store.setLastGreetMs(now + 2 * 60 * 60_000L)
            greetStage = 0
            store.log("SoulChill: خلص حد التحية اليوم، رجعنا للمحادثات ✓")
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(550)
            return true
        }

        // خطوة 2: إذا نحن جوا شاشة SoulMate وشايفين «إرسال تحية»
        if (greetBtn != null && greetStage < 2 && (now - store.lastGreetMs() >= GREET_COOLDOWN_MS || greetStage == 1)) {
            setBusy(true)
            return try {
                if (greetBtn!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    greetStage = 2
                    greetStageSinceMs = now
                    store.log("SoulChill: ضغطنا «إرسال تحية»...")
                    delay(1100)
                }
                true
            } finally {
                setBusy(false)
            }
        }

        // إذا نحن بشاشة SoulMate والزر عليه مؤقت أو خلصنا -> نسجل الوقت حتى ما يرجع يفوت بلوب ونرجع
        if (isOnSoulMateScreen && greetStage > 0) {
            store.setLastGreetMs(now)
            if (greetStage == 3) {
                store.log("SoulChill: تمت التحية ✓")
            } else {
                store.log("SoulChill: التحية عليها مؤقت حالياً، رح نكمل المحادثات")
            }
            greetStage = 0
            if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            return true
        }

        // خطوة 1: كل ثلث ساعة (20 د) نضغط «كسب الجوائز» (مع حماية إضافية 5 د ضد التكرار)
        if (now - store.lastGreetMs() < GREET_COOLDOWN_MS || now - lastPrizeClickMs < 5 * 60_000L) return false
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
        setBusy(true)
        return try {
            if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                lastPrizeClickMs = now
                greetStage = 1
                greetStageSinceMs = now
                delay(900)
                true
            } else false
        } finally {
            setBusy(false)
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

    private suspend fun tryOpenChatFromList(
        root: AccessibilityNodeInfo,
        store: AutoReplyStore,
        cfg: AutoReplyConfig,
    ) {
        val now = System.currentTimeMillis()
        if (now - lastListScanAt < 450L) return
        lastListScanAt = now

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val minRowTop = (screenH * 0.22f).toInt()
        val maxRowBottom = (screenH * 0.89f).toInt()
        val minRowWidth = (screenW * 0.62f).toInt()

        val listNode = findMainVerticalChatList(root, screenH) ?: return
        val history = store.history()

        // نجمع كل المحادثات الظاهرة اللي عليها إشعار غير مقروء ونرتبها حرفياً من فوق لتحت
        val candidates = mutableListOf<Triple<String, AccessibilityNodeInfo, Rect>>()
        val visibleTitles = mutableListOf<String>()

        for (i in 0 until listNode.childCount) {
            val row = listNode.getChild(i) ?: continue
            if (!row.isVisibleToUser) continue
            val r = Rect().also { row.getBoundsInScreen(it) }
            if (r.top < minRowTop || r.bottom > maxRowBottom) continue
            if (r.width() < minRowWidth || r.height() !in 65..560) continue

            val rowTexts = collectAllTexts(row)
            val title = InAppChatLogic.extractChatRowTitle(rowTexts) ?: continue
            visibleTitles.add(title)

            if (!hasUnreadIndicator(row)) continue
            val titleLow = title.lowercase()
            val joined = rowTexts.joinToString(" ").lowercase()
            if ("غرفة" in titleLow || "حفلة" in titleLow || "بث" in titleLow || "room" in titleLow || "party" in titleLow || "live" in titleLow) {
                continue
            }
            if ("داعمين" in joined || "كسب الجوائز" in joined) continue
            if (InAppChatLogic.isIgnoredAccount(joined, cfg.ignoredNames) || InAppChatLogic.isIgnoredAccount(title, cfg.ignoredNames)) continue

            val chatKey = "inapp:$title"
            checkedOldChats.remove(chatKey)
            if (skipUntilByKey[chatKey]?.let { now < it } == true) continue
            if (!InAppChatLogic.canReplyInApp(cfg, history, chatKey, now)) continue

            val clickTarget = findClickableNode(row) ?: row
            candidates.add(Triple(title, clickTarget, r))
        }

        val unreadCandidate = candidates.minByOrNull { it.third.top }
        if (unreadCandidate != null) {
            val (title, clickTarget, rowRect) = unreadCandidate
            sameListCount = 0
            setBusy(true)
            try {
                lastOpenedChatTitle = title
                requestAutoBack()
                val clicked = clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (!clicked) {
                    tapScreenPoint(rowRect.centerX().toFloat(), rowRect.centerY().toFloat())
                }
                delay(900)
                val afterOpen = rootInActiveWindow
                if (afterOpen != null && afterOpen.packageName?.toString() == SOULCHILL_PKG && findChatInput(afterOpen) == null) {
                    tapScreenPoint(rowRect.centerX().toFloat(), rowRect.centerY().toFloat())
                    delay(900)
                }
                val finalRoot = rootInActiveWindow
                if (finalRoot != null && findChatInput(finalRoot) != null) {
                    chatEnteredSinceMs = System.currentTimeMillis()
                    store.log("SoulChill: فتحنا محادثة ($title)")
                } else if (finalRoot != null && isOnMessagesListScreen(finalRoot)) {
                    clearAutoBack()
                } else {
                    chatEnteredSinceMs = System.currentTimeMillis()
                }
            } finally {
                setBusy(false)
            }
            return
        }

        // ما في ولا إشعار غير مقروء ظاهر بهالشاشة -> نمشي تدريجياً لتحت خطوة خطوة، ولما نخلص نرجع للأعلى بالكامل
        val sig = visibleTitles.joinToString("|")
        if (sig.isNotEmpty() && sig == lastListSignature) {
            sameListCount++
        } else {
            lastListSignature = sig
            sameListCount = 0
        }

        if (downSweepStep == 0) {
            setBusy(true)
            try {
                downSweepStep = 1
                scrollChatList(listNode, forward = true)
                store.log("SoulChill: نزّلنا خطوة لتحت نشوف الـ 5–6 محادثات اللي بعدها...")
                delay(800)
            } finally {
                setBusy(false)
            }
        } else {
            setBusy(true)
            try {
                scrollBackToVeryTop(screenH)
                downSweepStep = 0
                sameListCount = 0
                lastListSignature = ""
                lastTopReturnMs = System.currentTimeMillis()
                store.log("SoulChill: رجعنا لأول القائمة فوق ✓")
                delay(800)
            } finally {
                setBusy(false)
            }
        }
    }

    private suspend fun scrollBackToVeryTop(screenH: Int) {
        var prevSig = ""
        var unchanged = 0
        repeat(3) {
            val cur = rootInActiveWindow ?: return
            if (cur.packageName?.toString() != SOULCHILL_PKG) return
            val curList = findMainVerticalChatList(cur, screenH) ?: return
            val curTexts = mutableListOf<String>()
            for (i in 0 until curList.childCount.coerceAtMost(5)) {
                curList.getChild(i)?.let { row ->
                    if (row.isVisibleToUser) {
                        InAppChatLogic.extractChatRowTitle(collectAllTexts(row))?.let { curTexts.add(it) }
                    }
                }
            }
            val sig = curTexts.joinToString("|")
            if (it >= 2 && sig.isNotEmpty() && sig == prevSig) {
                unchanged++
                if (unchanged >= 2) return
            } else {
                unchanged = 0
                prevSig = sig
            }
            scrollChatList(curList, forward = false)
            delay(320)
        }
    }

    private fun scrollChatList(listNode: AccessibilityNodeInfo, forward: Boolean) {
        val action = if (forward) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        if (listNode.performAction(action)) return
        val r = Rect().also { listNode.getBoundsInScreen(it) }
        if (r.isEmpty) return
        val x = r.centerX().toFloat()
        val startY = if (forward) (r.top + r.height() * 0.78f) else (r.top + r.height() * 0.28f)
        val endY = if (forward) (r.top + r.height() * 0.28f) else (r.top + r.height() * 0.78f)
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 260L)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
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

    private fun findChatMessagesList(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val screenH = resources.displayMetrics.heightPixels
        return findMainVerticalChatList(root, screenH)
    }

    private fun findClickableNode(row: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (row.isClickable) return row
        val rowRect = Rect().also { row.getBoundsInScreen(it) }
        val minClickWidth = (rowRect.width() * 0.45f).toInt()
        var best: Pair<Int, AccessibilityNodeInfo>? = null
        walk(row) { node ->
            if (!node.isVisibleToUser || !node.isClickable) return@walk
            val cls = node.className?.toString().orEmpty()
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
                "point" in id || "dot" in id || "msg_num" in id || "msg_count" in id ||
                "count" in id || "num" in id || "red" in id || "tip" in id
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

    private fun collectChatBubblesAbove(root: AccessibilityNodeInfo, inputTop: Int): List<ChatBubble> {
        val screenW = resources.displayMetrics.widthPixels
        val minTop = (inputTop * 0.14f).toInt()
        val items = mutableListOf<Pair<Int, ChatBubble>>()
        walk(root) { node ->
            if (!node.isVisibleToUser || node.isEditable) return@walk
            val cls = node.className?.toString().orEmpty()
            if (!cls.endsWith("TextView")) return@walk
            val txt = node.text?.toString()?.trim().orEmpty()
            if (txt.isEmpty()) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            if (r.top >= minTop && r.bottom <= inputTop - 8) {
                val isMyLeftBubble = r.left < (screenW * 0.18f).toInt() && r.right < (screenW * 0.74f).toInt()
                items.add(r.bottom to ChatBubble(txt, isMyLeftBubble))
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

    private fun findSendButtonWithRect(root: AccessibilityNodeInfo, inputRect: Rect): Pair<AccessibilityNodeInfo, Rect>? {
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val near = mutableListOf<Triple<Int, AccessibilityNodeInfo, Rect>>()
        walk(root) { node ->
            if (!node.isVisibleToUser || node.isEditable) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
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
            if (score > 0) {
                val target = findClickableUpwards(node) ?: node
                val targetRect = Rect().also { target.getBoundsInScreen(it) }
                // إذا الأب أوسع من اللازم (شريط الكتابة كلو)، نلمس إحداثيات زر «نشر» نفسو!
                val tapRect = if (!r.isEmpty && (targetRect.isEmpty || targetRect.width() > (screenW * 0.35f).toInt())) r else targetRect
                near.add(Triple(score, target, tapRect))
            }
        }
        val best = near.maxByOrNull { it.first } ?: return null
        return best.second to best.third
    }

    private suspend fun tryClickFollowInHeader(root: AccessibilityNodeInfo, inputTop: Int, chatKey: String, store: AutoReplyStore) {
        if (chatKey in followedInSession) return
        if (System.currentTimeMillis() < followPausedUntilMs) return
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
            delay(250)
            followedInSession.add(chatKey)
            store.log("SoulChill ($chatKey): تمت المتابعة ✓")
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

        fun requestAutoBack(windowMs: Long = 25_000L) {
            autoBackUntilMs = System.currentTimeMillis() + windowMs
        }

        fun shouldAutoBackNow(): Boolean = System.currentTimeMillis() <= autoBackUntilMs

        fun clearAutoBack() {
            autoBackUntilMs = 0L
        }
    }
}
