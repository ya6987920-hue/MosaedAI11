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
 * خدمة إمكانية الوصول للرد التلقائي جوا SoulChill (النسخة المستقرة للعمل المتواصل للصبح):
 * - ترفض المكالمات الواردة جوا التطبيق فوراً وترجع للمحادثات.
 * - تخرج تلقائياً من «دعوة للغرفة»، «تنبيه»، الغرف، أو أي شاشة غريبة وترجع لتبويب «رسائل».
 * - إذا علقت جوا أي محادثة >15 ثانية أو علق العداد بعد «تم»، تفك التعليق وترجع لحالها.
 * - تركز على أول القائمة فقط (أول 5-6 أسماء)، وما تحكي حدا ما بعت رسالة، وتكمل حتى يخلص شريط 10 جولات.
 * - كل ثلث ساعة (20 د): كسب الجوائز -> إرسال تحية -> أرسل الآن -> تم -> ترجع مرتين لقائمة رسائل.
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
    private var enteredChatAtMs = 0L
    private var greetStage = 0
    private var greetStageSinceMs = 0L
    private var lastPrizeClickMs = 0L
    private var unknownScreenHits = 0
    private val followedInSession = mutableSetOf<String>()
    private val checkedOldChats = mutableSetOf<String>()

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
                delay(2200)
                runCatching {
                    val now = System.currentTimeMillis()
                    if (isBusy && now - busySinceMs > 12_000L) {
                        isBusy = false
                    }
                    if (greetStage > 0 && now - greetStageSinceMs > 18_000L) {
                        greetStage = 0
                        if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                            performGlobalAction(GLOBAL_ACTION_BACK)
                        }
                    }
                    val root = rootInActiveWindow ?: return@runCatching
                    if (root.packageName?.toString() == SOULCHILL_PKG && !isBusy) {
                        processActiveWindow(AutoReplyStore(this@InAppAutoReplyAccessibilityService))
                    }
                }
            }
        }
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
            runCatching { processActiveWindow(store) }
        }
    }

    private suspend fun processActiveWindow(store: AutoReplyStore) {
        if (isBusy) return
        val masterEnabled = runCatching {
            SettingsRepository(this@InAppAutoReplyAccessibilityService).settings.first().enabled
        }.getOrDefault(true)
        if (!masterEnabled) return

        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != SOULCHILL_PKG) return

        val cfg = store.config()
        if (!cfg.enabled || !cfg.inAppEnabled) return

        // 0) رفض أي مكالمة واردة جوا التطبيق فوراً
        if (tryRejectIncomingCall(root, store)) {
            return
        }

        // 1) دورة التحية قبل فحص حقل الكتابة (لأن نافذة «تحية اليوم» فيها مربع كتابة)
        if (cfg.autoGreetEnabled && tryHandleGreetFlow(root, store)) {
            return
        }

        val inputNode = findChatInput(root)
        if (inputNode == null) {
            enteredChatAtMs = 0L

            // إذا دخل على «دعوة للغرفة» أو «تنبيه» أو غرفة صوتية أو أي شاشة غريبة -> ارجع فوراً
            if (isTrapOrSubScreen(root) || (shouldAutoBackNow() && looksLikeRoomScreen(root))) {
                delay(350)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                clearAutoBack()
                return
            }

            // إذا رجع على «الكوكب» أو «حفلة» أو غيره -> اكبس «رسائل» تحت
            if (ensureOnMessagesTab(root, store)) {
                unknownScreenHits = 0
                return
            }

            // فتح المحادثات غير المقروءة بأول القائمة فقط
            if (isOnMessagesListScreen(root)) {
                unknownScreenHits = 0
                if (cfg.autoOpenUnread) {
                    tryOpenChatFromList(root, store, cfg)
                }
            } else if (!hasBottomNavBar(root)) {
                // حماية شاملة لأي شاشة فرعية: بعد محاولتين ارجع لورا (بس لا ترجع لو الشريط السفلي ظاهر)
                unknownScreenHits++
                if (unknownScreenHits >= 2) {
                    unknownScreenHits = 0
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
            }
            return
        }

        // داخل شاشة محادثة
        unknownScreenHits = 0
        val now = System.currentTimeMillis()
        if (enteredChatAtMs == 0L) enteredChatAtMs = now
        // إذا علق جوا محادثة أكتر من 16 ثانية بدون ما يخلص، ارجع لقائمة المحادثات
        if (shouldAutoBackNow() && now - enteredChatAtMs > 16_000L) {
            enteredChatAtMs = 0L
            clearAutoBack()
            performGlobalAction(GLOBAL_ACTION_BACK)
            return
        }

        val currentDraft = inputNode.text?.toString()?.trim().orEmpty()
        val hint = inputNode.hintText?.toString()?.trim().orEmpty()
        if (currentDraft.isNotEmpty() && currentDraft != hint) return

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
            if (shouldAutoBackNow()) {
                delay(350)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) performGlobalAction(GLOBAL_ACTION_BACK)
                clearAutoBack()
            }
            return
        }

        val history = store.history()
        if (!InAppChatLogic.canReplyInApp(cfg, history, chatKey, now)) {
            if (shouldAutoBackNow()) {
                delay(350)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                clearAutoBack()
            }
            return
        }

        // لا ترد إذا ما في شريط «إتمام 10 جولات» أو «ثلاثة دقائق» (مع فحص تاني بعد 350ms لو النت بطيء)
        var allChatTexts = collectAllTexts(activeRoot)
        if (!InAppChatLogic.hasTenRoundsQuestBanner(allChatTexts)) {
            delay(350)
            val retryRoot = rootInActiveWindow
            if (retryRoot != null && retryRoot.packageName?.toString() == SOULCHILL_PKG) {
                activeRoot = retryRoot
                allChatTexts = collectAllTexts(activeRoot)
            }
        }
        if (!InAppChatLogic.hasTenRoundsQuestBanner(allChatTexts)) {
            checkedOldChats.add(chatKey)
            store.log("SoulChill ($chatTitle): ما في شريط المهمة، تم التخطي")
            if (shouldAutoBackNow()) {
                delay(350)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                clearAutoBack()
            }
            return
        }

        // لا ترد إذا آخر رسالة هي رسالتنا (ننتظر رد الشخص أولاً)
        val bubbles = collectChatBubblesAbove(activeRoot, inputRect.top)
        val incoming = InAppChatLogic.findUnrepliedIncoming(bubbles, cfg.label, store.recentlySentTexts())
        if (incoming == null) {
            checkedOldChats.add(chatKey)
            if (shouldAutoBackNow()) {
                delay(350)
                if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
                clearAutoBack()
            }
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

            delay(450)
            var sentOk = clickSendAndVerify(replyText, inputRect)
            if (!sentOk) {
                delay(400)
                sentOk = clickSendAndVerify(replyText, inputRect)
            }

            if (sentOk) {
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
                    delay(650)
                    if (rootInActiveWindow?.packageName?.toString() == SOULCHILL_PKG) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    }
                    clearAutoBack()
                    enteredChatAtMs = 0L
                }
            } else {
                store.log("SoulChill ($chatTitle): انكتب الرد بس ما تأكد إرسال «نشر»")
                if (shouldAutoBackNow()) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    clearAutoBack()
                    enteredChatAtMs = 0L
                }
            }
        } finally {
            delay(450)
            setBusy(false)
        }
    }

    private suspend fun tryRejectIncomingCall(root: AccessibilityNodeInfo, store: AutoReplyStore): Boolean {
        val allTexts = collectAllTexts(root)
        if (!InAppChatLogic.isIncomingCallScreen(allTexts)) return false

        var rejectBtn: AccessibilityNodeInfo? = null
        walk(root) { node ->
            if (rejectBtn != null || !node.isVisibleToUser) return@walk
            val txt = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            val id = node.viewIdResourceName.orEmpty()
            if (InAppChatLogic.isRejectCallButton(txt, desc, id)) {
                rejectBtn = findClickableUpwards(node) ?: node
            }
        }
        setBusy(true)
        return try {
            val clicked = rejectBtn?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            if (!clicked) {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            store.log("SoulChill: تم فصل مكالمة واردة تلقائياً ✓")
            delay(700)
            true
        } finally {
            setBusy(false)
        }
    }

    private fun isTrapOrSubScreen(root: AccessibilityNodeInfo): Boolean {
        val texts = collectAllTexts(root)
        if (isOnMessagesListScreen(root)) return false
        return texts.any {
            val t = it.trim()
            t == "دعوة للغرفة" || "أنت مدعو للدخول إلى الغرفة" in t || t == "تنبيه" ||
                "قام " in t && "بمتابعتك" in t
        }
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
            if (r.top >= (screenH * 0.78f).toInt() && txt == "رسائل") {
                hasBottomMessagesTab = true
            }
        }
        return hasTopMessages && hasBottomMessagesTab
    }

    private fun setBusy(v: Boolean) {
        isBusy = v
        if (v) busySinceMs = System.currentTimeMillis()
    }

    private suspend fun clickSendAndVerify(replyText: String, fallbackRect: Rect): Boolean {
        val afterSetRoot = rootInActiveWindow ?: return false
        if (afterSetRoot.packageName?.toString() != SOULCHILL_PKG) return false
        val currentInput = findChatInput(afterSetRoot)
        val currentInputRect = currentInput?.let { Rect().also { r -> it.getBoundsInScreen(r) } } ?: fallbackRect
        val sendBtn = findSendButton(afterSetRoot, currentInputRect) ?: return false
        if (!sendBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return false

        delay(450)
        val verifyRoot = rootInActiveWindow ?: return true
        val verifyInput = findChatInput(verifyRoot) ?: return true
        val remaining = verifyInput.text?.toString()?.trim().orEmpty()
        val hint = verifyInput.hintText?.toString()?.trim().orEmpty()
        return remaining.isEmpty() || remaining == hint || remaining != replyText.trim()
    }

    private fun hasBottomNavBar(root: AccessibilityNodeInfo): Boolean {
        val screenH = resources.displayMetrics.heightPixels
        var found = false
        walk(root) { node ->
            if (found || !node.isVisibleToUser) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            val txt = node.text?.toString()?.trim().orEmpty()
            if (r.top >= (screenH * 0.78f).toInt() && txt in setOf("رسائل", "الكوكب", "حفلة", "المنشورات")) {
                found = true
            }
        }
        return found
    }

    private fun tapScreenPoint(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    private suspend fun ensureOnMessagesTab(root: AccessibilityNodeInfo, store: AutoReplyStore): Boolean {
        if (isOnMessagesListScreen(root)) return false
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        var msgTabRect: Rect? = null
        var msgClickable: AccessibilityNodeInfo? = null
        var anyBottomTabRect: Rect? = null
        var isPlanetOrOtherMainTab = false

        walk(root) { node ->
            if (!node.isVisibleToUser) return@walk
            val r = Rect().also { node.getBoundsInScreen(it) }
            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if ("رفيق الروح" in txt || "مكالمة صوتية" in txt || "غرف الدردشة" in txt || "مركز المهام" in txt) {
                isPlanetOrOtherMainTab = true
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
        } else if (anyBottomTabRect != null || isPlanetOrOtherMainTab) {
            // في شاشة SoulChill العربية: تبويب «رسائل» دايماً التاني من اليسار (30% من العرض)
            targetX = screenW * 0.30f
            targetY = anyBottomTabRect?.let { (it.top - 15).toFloat() } ?: (screenH * 0.90f)
        } else {
            return false
        }

        setBusy(true)
        return try {
            // نلمس الشاشة لمس حقيقي دائماً + نجرب ACTION_CLICK لحتى نضمن الانتقال 100%
            tapScreenPoint(targetX, targetY)
            delay(150)
            msgClickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            store.log("SoulChill: ضغطنا تبويب «رسائل» ✓")
            delay(900)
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
            if ("توأم روح" in txt || "SoulMate" == txt.trim() || "تحية اليوم" in txt || "تم الانتهاء من الانتشار" in txt) {
                isOnSoulMateScreen = true
            }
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

        // خطوة 4: كبس «تم» ثم الرجوع مرتين حتى نوصل لقائمة «رسائل» (لا يوقف عند العداد!)
        if ((greetStage >= 2 || isOnSoulMateScreen) && doneBtn != null) {
            setBusy(true)
            return try {
                doneBtn!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                store.setLastGreetMs(now)
                store.log("SoulChill: تمت التحية بنجاح (تم) ✓")
                greetStage = 0
                delay(700)
                repeat(2) {
                    val cur = rootInActiveWindow ?: return@repeat
                    if (cur.packageName?.toString() != SOULCHILL_PKG) return@repeat
                    if (!isOnMessagesListScreen(cur)) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        delay(600)
                    }
                }
                true
            } finally {
                setBusy(false)
            }
        }

        // خطوة 3: كبس «أرسل الآن» والانتظار ليطلع «تم»
        if ((greetStage == 2 || isOnSoulMateScreen) && confirmNowBtn != null) {
            setBusy(true)
            return try {
                if (confirmNowBtn!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    greetStage = 3
                    greetStageSinceMs = now
                    store.log("SoulChill: ضغطنا «أرسل الآن»...")
                    delay(1800)
                }
                true
            } finally {
                setBusy(false)
            }
        }

        // إذا كبسنا «إرسال تحية» (greetStage == 2) وما فتحت نافذة «أرسل الآن» (مثلاً خلص الحد اليومي: حاول غداً) -> نرجع فوراً للمحادثات
        if (isOnSoulMateScreen && greetStage >= 2 && confirmNowBtn == null && doneBtn == null) {
            store.setLastGreetMs(now + 2 * 60 * 60_000L) // نستنى ساعتين لو خلص الحد اليومي
            greetStage = 0
            store.log("SoulChill: انتهى حد التحية اليوم، رجعنا للمحادثات ✓")
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(550)
            return true
        }

        // خطوة 2: كبس «إرسال تحية» بشاشة SoulMate (فقط إذا ما سبق كبسناها بهالجولة)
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

        // إذا شاشة SoulMate واقفة عند العداد (مثل 19:47) أو بدون حاجة للتحية -> سجل الوقت وارجع لقائمة «رسائل» فوراً
        if (isOnSoulMateScreen) {
            store.setLastGreetMs(now)
            greetStage = 0
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(550)
            return true
        }

        // خطوة 1: كل ثلث ساعة (20 د) نضغط «كسب الجوائز» أعلى قائمة المحادثات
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
                delay(1000)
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
        if (now - lastListScanAt < 700L) return
        lastListScanAt = now

        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val minRowTop = (screenH * 0.36f).toInt()
        val maxRowBottom = (screenH * 0.86f).toInt()
        val minRowWidth = (screenW * 0.65f).toInt()

        val listNode = findMainVerticalChatList(root, screenH) ?: return
        val history = store.history()

        var unreadCandidate: Pair<String, AccessibilityNodeInfo>? = null

        for (i in 0 until listNode.childCount) {
            val row = listNode.getChild(i) ?: continue
            if (!row.isVisibleToUser) continue
            val r = Rect().also { row.getBoundsInScreen(it) }
            if (r.top < minRowTop || r.bottom > maxRowBottom) continue
            if (r.width() < minRowWidth || r.height() !in 70..550) continue
            if (!hasUnreadIndicator(row)) continue

            val rowTexts = collectAllTexts(row)
            if (rowTexts.size < 2 || rowTexts.none { "قبل " in it || "دقيقة" in it || "ساعة" in it || "ثانية" in it || "أمس" in it || "اليوم" in it }) continue
            val joined = rowTexts.joinToString(" ").lowercase()
            if ("غرفة" in joined || "حفلة" in joined || "بث" in joined || "room" in joined || "party" in joined || "live" in joined) {
                continue
            }

            val title = InAppChatLogic.extractChatRowTitle(rowTexts) ?: continue
            if (InAppChatLogic.isIgnoredAccount(joined, cfg.ignoredNames) || InAppChatLogic.isIgnoredAccount(title, cfg.ignoredNames)) continue
            val chatKey = "inapp:$title"
            checkedOldChats.remove(chatKey)
            if (!InAppChatLogic.canReplyInApp(cfg, history, chatKey, now)) continue

            val clickTarget = findClickableNode(row) ?: continue
            unreadCandidate = title to clickTarget
            break
        }

        if (unreadCandidate != null) {
            val (title, clickTarget) = unreadCandidate
            setBusy(true)
            try {
                lastOpenedChatTitle = title
                enteredChatAtMs = now
                requestAutoBack(25_000L)
                if (clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    store.log("SoulChill: فتحنا محادثة ($title)")
                    delay(900)
                } else {
                    clearAutoBack()
                    enteredChatAtMs = 0L
                }
            } finally {
                setBusy(false)
            }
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
            if (score > 0) {
                val target = findClickableUpwards(node) ?: node
                near.add(score to target)
            }
        }
        return near.maxByOrNull { it.first }?.second
    }

    private suspend fun tryClickFollowInHeader(root: AccessibilityNodeInfo, inputTop: Int, chatKey: String, store: AutoReplyStore) {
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
