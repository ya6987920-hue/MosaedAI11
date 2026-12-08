package com.mosaed.app.autoreply

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoReplyDeciderTest {
    private val soul = "com.example.soulchill"
    private val cfg = AutoReplyConfig(enabled = true, targets = setOf(soul), cooldownMs = 10 * 60_000L, maxRepliesPerChat = 0)
    private fun info(key: String = "k1", time: Long = 1000, reply: Boolean = true, ongoing: Boolean = false,
                     summary: Boolean = false, msg: Boolean = false, pkg: String = soul) =
        NotificationInfo(pkg, key, time, ongoing, summary, msg, reply)

    @Test fun repliesWhenReplyActionExists() =
        assertEquals(Decision.Reply, AutoReplyDecider.decide(info(), cfg, ReplyHistory(), 0))

    @Test fun worksWithoutReadingContent_fallbackWhenNoReplyAction() =
        assertEquals(Decision.Fallback, AutoReplyDecider.decide(info(reply = false), cfg, ReplyHistory(), 0))

    @Test fun noFallbackWhenDisabled() =
        assertTrue(AutoReplyDecider.decide(info(reply = false), cfg.copy(fallback = false), ReplyHistory(), 0) is Decision.Ignore)

    @Test fun ignoresDisabledOtherAppsOngoingAndSummaries() {
        assertTrue(AutoReplyDecider.decide(info(), cfg.copy(enabled = false), ReplyHistory(), 0) is Decision.Ignore)
        assertTrue(AutoReplyDecider.decide(info(pkg = "other"), cfg, ReplyHistory(), 0) is Decision.Ignore)
        assertTrue(AutoReplyDecider.decide(info(ongoing = true), cfg, ReplyHistory(), 0) is Decision.Ignore)
        assertTrue(AutoReplyDecider.decide(info(summary = true), cfg, ReplyHistory(), 0) is Decision.Ignore)
        assertTrue(AutoReplyDecider.decide(info(), cfg.copy(text = "  ", customReplies = emptyList()), ReplyHistory(), 0) is Decision.Ignore)
    }

    @Test fun strictModeNeedsMessageCategoryOrReplyAction() {
        val strict = cfg.copy(strict = true)
        assertTrue(AutoReplyDecider.decide(info(reply = false, msg = false), strict, ReplyHistory(), 0) is Decision.Ignore)
        assertEquals(Decision.Fallback, AutoReplyDecider.decide(info(reply = false, msg = true), strict, ReplyHistory(), 0))
    }

    @Test fun neverRepliesTwiceToSameNotification() {
        val n = info()
        val h = AutoReplyDecider.record(ReplyHistory(), n, now = 0)
        assertTrue(AutoReplyDecider.decide(n, cfg.copy(cooldownMs = 0), h, now = 1) is Decision.Ignore)
    }

    @Test fun cooldownPerConversation() {
        val h = AutoReplyDecider.record(ReplyHistory(), info(time = 1), now = 0)
        assertTrue(AutoReplyDecider.decide(info(time = 2), cfg, h, now = 5 * 60_000L) is Decision.Ignore)
        assertEquals(Decision.Reply, AutoReplyDecider.decide(info(time = 3), cfg, h, now = 11 * 60_000L))
        assertEquals(Decision.Reply, AutoReplyDecider.decide(info(key = "k2"), cfg, h, now = 1))
    }

    @Test fun unlimitedRepliesPerHourByDefault() {
        var h = ReplyHistory()
        repeat(60) { i -> h = AutoReplyDecider.record(h, info(key = "c$i", time = i.toLong()), now = i * 1000L) }
        assertEquals(Decision.Reply, AutoReplyDecider.decide(info(key = "new"), cfg, h, now = 70_000))
    }

    @Test fun stopsAfterTenRepliesPerPersonQuest() {
        val questCfg = cfg.copy(maxRepliesPerChat = 10, cooldownMs = 0)
        var h = ReplyHistory()
        repeat(10) { i -> h = AutoReplyDecider.record(h, info(key = "ahmad", time = i.toLong()), now = i * 1000L) }
        assertTrue(AutoReplyDecider.decide(info(key = "ahmad", time = 99), questCfg, h, now = 20_000L) is Decision.Ignore)
        assertEquals(Decision.Reply, AutoReplyDecider.decide(info(key = "sara", time = 99), questCfg, h, now = 20_000L))
    }

    @Test fun historyIsPruned() {
        var h = ReplyHistory()
        repeat(300) { i -> h = AutoReplyDecider.record(h, info(key = "c$i", time = i.toLong()), now = 0) }
        assertEquals(200, h.handledPosts.size)
        h = AutoReplyDecider.record(h, info(key = "late"), now = 25 * HOUR_MS)
        assertEquals(setOf("late"), h.lastByKey.keys)
    }

    @Test fun labelIsOptionalAndCleanByDefault() {
        assertEquals("تسلم", AutoReplyDecider.composeReply(" تسلم ", ""))
        assertEquals("تسلم\n❤️❤️", AutoReplyDecider.composeReply("تسلم", "❤️❤️"))
    }
}

class InAppChatLogicTest {
    @Test fun handlesContinuousMultiTurnConversationMsg1To6() {
        val sent = mutableSetOf<String>()
        val six = listOf("أهلين", "كيفك؟", "منين؟", "سوريا", "قدي عمرك", "العمر كله")

        // الرسالة 1 من الشخص
        val b1 = listOf(ChatBubble("مرحبا", fromMe = false), ChatBubble("إتمام 10 جولات", fromMe = false))
        assertEquals("مرحبا", InAppChatLogic.findUnrepliedIncoming(b1, "", sent))
        val r1 = InAppChatLogic.pickCustomReply(six, "", 0)
        assertEquals("أهلين", r1)
        sent.add(r1)

        // إذا لم يرد الشخص بعد (آخر رسالة هي ردي) -> لا يكرر الرد
        val bAfter1 = b1 + ChatBubble(r1, fromMe = true)
        assertNull(InAppChatLogic.findUnrepliedIncoming(bAfter1, "", sent))

        // الرسالة 2 من الشخص (حتى لو كرر نفس الكلمة "مرحبا") -> يرد بالرسالة التانية
        val b2 = bAfter1 + ChatBubble("مرحبا", fromMe = false)
        assertEquals("مرحبا", InAppChatLogic.findUnrepliedIncoming(b2, "", sent))
        val r2 = InAppChatLogic.pickCustomReply(six, "", 1)
        assertEquals("كيفك؟", r2)
        sent.add(r2)

        // الرسالة 3 من الشخص -> يرد بالرسالة التالتة
        val b3 = b2 + ChatBubble(r2, fromMe = true) + ChatBubble("تمام الحمدلله", fromMe = false)
        assertEquals("تمام الحمدلله", InAppChatLogic.findUnrepliedIncoming(b3, "", sent))
        assertEquals("منين؟", InAppChatLogic.pickCustomReply(six, "", 2))
    }

    @Test fun sendsOneCustomReplyAtATimeInOrder() {
        val six = listOf("رسالة 1", "رسالة 2", "رسالة 3", "رسالة 4", "رسالة 5", "رسالة 6")
        assertEquals("رسالة 1", InAppChatLogic.pickCustomReply(six, "", 0))
        assertEquals("رسالة 2", InAppChatLogic.pickCustomReply(six, "", 1))
        assertEquals("رسالة 6", InAppChatLogic.pickCustomReply(six, "", 5))
        assertEquals("رسالة 1", InAppChatLogic.pickCustomReply(six, "", 6))
    }

    @Test fun ignoresBlacklistedAccounts() {
        val ignored = DEFAULT_IGNORED_NAMES + "نور"
        assertTrue(InAppChatLogic.isIgnoredAccount("SoulChill مكافآت", ignored))
        assertTrue(InAppChatLogic.isIgnoredAccount("نور الشام", ignored))
        assertFalse(InAppChatLogic.isIgnoredAccount("أحمد", ignored))
    }

    @Test fun detectsFollowButtonStrictly() {
        assertTrue(InAppChatLogic.isFollowButtonText("متابعة"))
        assertTrue(InAppChatLogic.isFollowButtonText("+ متابعة"))
        assertFalse(InAppChatLogic.isFollowButtonText("تمت المتابعة"))
        assertFalse(InAppChatLogic.isFollowButtonText("إلغاء المتابعة"))
    }

    @Test fun detectsTenRoundsQuestBannerOnly() {
        assertTrue(InAppChatLogic.hasTenRoundsQuestBanner(listOf("5+", "إتمام 10 جولات من الرسائل (المتبقي : 6 يوم)")))
        assertTrue(InAppChatLogic.hasTenRoundsQuestBanner(listOf("2+", "الرد على الرسالة الأولى في غضون ثلاثة دقائق")))
        assertFalse(InAppChatLogic.hasTenRoundsQuestBanner(listOf("10+", "الطرف الآخر دخل غرفتي وصعد على المايك لأكثر من 3 دقائق")))
        assertFalse(InAppChatLogic.hasTenRoundsQuestBanner(listOf("فينك", "كيف كان يومك؟")))
    }

    @Test fun rejectsIncomingCalls() {
        assertTrue(InAppChatLogic.isIncomingCallScreen(listOf("أحمد", "يتصل بك...")))
        assertTrue(InAppChatLogic.isRejectCallButton("رفض", "", ""))
        assertTrue(InAppChatLogic.isRejectCallButton("", "Decline", "btn_reject_call"))
        assertFalse(InAppChatLogic.isRejectCallButton("قبول", "", "btn_accept"))
    }

    @Test fun detectsGreetConfirmAndDone() {
        assertTrue(InAppChatLogic.isGreetConfirmNowText("أرسل تحية الآن"))
        assertTrue(InAppChatLogic.isGreetConfirmNowText("ارسل تحية الان"))
        assertTrue(InAppChatLogic.isDoneButtonText("تم"))
        assertFalse(InAppChatLogic.isDoneButtonText("تمت المتابعة"))
    }

    @Test fun detectsGreetButtonWithoutTimer() {
        assertTrue(InAppChatLogic.isGreetButtonText("إرسال تحية"))
        assertTrue(InAppChatLogic.isGreetButtonText("ارسال تحيه"))
        assertFalse(InAppChatLogic.isGreetButtonText("إرسال تحية 19:45"))
    }

    @Test fun ignoresTimestampsOwnRepliesAndNoise() {
        val sent = setOf("أهلين 👋 كيفك؟")
        assertNull(InAppChatLogic.pickLatestIncoming(listOf("10:42 PM"), DEFAULT_LABEL, sent))
        assertEquals("مرحبا", InAppChatLogic.pickLatestIncoming(listOf("مرحبا", "10:42 PM"), DEFAULT_LABEL, sent))
        assertNull(InAppChatLogic.pickLatestIncoming(listOf("مرحبا", "أهلين 👋 كيفك؟"), DEFAULT_LABEL, sent))
        assertNull(InAppChatLogic.pickLatestIncoming(listOf("إرسال"), DEFAULT_LABEL, sent))
    }

    @Test fun skipsQuestBannerAndQuickRepliesAtBottom() {
        val lines = listOf(
            "عشان انتي عسوله",
            "إتمام 10 جولات من الرسائل (المتبقي : 7 يوم)",
            "3+",
            "السلام عليكم",
            "ماذا تعمل؟",
        )
        assertEquals("عشان انتي عسوله", InAppChatLogic.pickLatestIncoming(lines, DEFAULT_LABEL, emptySet()))
    }

    @Test fun picksRealIncomingMessageAndStopsAfterQuestLimit() {
        val msg = InAppChatLogic.pickLatestIncoming(listOf("10:40", "كيفك اليوم؟"), DEFAULT_LABEL, emptySet())
        assertEquals("كيفك اليوم؟", msg)

        val cfg = AutoReplyConfig(enabled = true, inAppEnabled = true, cooldownMs = 5_000L, maxRepliesPerChat = 10)
        assertTrue(InAppChatLogic.canReplyInApp(cfg, ReplyHistory(), "inapp:Ahmad", 100_000L))
        assertFalse(InAppChatLogic.canReplyInApp(cfg.copy(inAppEnabled = false), ReplyHistory(), "inapp:Ahmad", 100_000L))

        val doneHistory = ReplyHistory(countByKey = mapOf("inapp:Ahmad" to 10))
        assertFalse(InAppChatLogic.canReplyInApp(cfg, doneHistory, "inapp:Ahmad", 100_000L))
        assertTrue(InAppChatLogic.canReplyInApp(cfg, doneHistory, "inapp:Sara", 100_000L))
    }

    @Test fun detectsUnreadBadgesAndExtractsRowTitle() {
        assertTrue(InAppChatLogic.isUnreadBadgeText("1"))
        assertTrue(InAppChatLogic.isUnreadBadgeText("99+"))
        assertFalse(InAppChatLogic.isUnreadBadgeText("10:42"))
        assertEquals("سارة", InAppChatLogic.extractChatRowTitle(listOf("1", "سارة", "مرحبا كيفك", "10:42")))
    }
}

class NotifCapabilityTest {
    @Test fun summaryExplainsEachCase() {
        val full = NotifCapability(true, true, true, 2, "msg").summary()
        assertTrue(full[0].startsWith("✅") && full[1].startsWith("✅"))
        val none = NotifCapability(false, false, false, 0, null).summary()
        assertTrue(none[0].startsWith("❌") && none[1].startsWith("⚠️"))
        assertEquals("com.live.soulchill", SOULCHILL_PKG)
    }
}
