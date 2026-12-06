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
        assertTrue(AutoReplyDecider.decide(info(), cfg.copy(text = "  "), ReplyHistory(), 0) is Decision.Ignore)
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
        // خلّصنا ١٠ ردود مع أحمد -> منوقف الرد عليه
        assertTrue(AutoReplyDecider.decide(info(key = "ahmad", time = 99), questCfg, h, now = 20_000L) is Decision.Ignore)
        // بس شخص تاني لسا منرد عليه عادي
        assertEquals(Decision.Reply, AutoReplyDecider.decide(info(key = "sara", time = 99), questCfg, h, now = 20_000L))
    }

    @Test fun historyIsPruned() {
        var h = ReplyHistory()
        repeat(300) { i -> h = AutoReplyDecider.record(h, info(key = "c$i", time = i.toLong()), now = 0) }
        assertEquals(200, h.handledPosts.size)
        h = AutoReplyDecider.record(h, info(key = "late"), now = 25 * HOUR_MS)
        assertEquals(setOf("late"), h.lastByKey.keys)
    }

    @Test fun labelIsAlwaysAdded() {
        assertEquals("تسلم\n🤖 رد تلقائي", AutoReplyDecider.composeReply(" تسلم ", DEFAULT_LABEL))
        assertEquals("تسلم\n(رد تلقائي)", AutoReplyDecider.composeReply("تسلم", "(رد تلقائي)"))
    }

    @Test fun labelCannotBeRemovedOrDisguised() {
        assertEquals("تسلم\n$DEFAULT_LABEL", AutoReplyDecider.composeReply("تسلم", ""))
        assertEquals("تسلم\n$DEFAULT_LABEL", AutoReplyDecider.composeReply("تسلم", "أحمد"))
    }

    @Test fun labelNotDuplicated() =
        assertEquals("تسلم\n$DEFAULT_LABEL", AutoReplyDecider.composeReply("تسلم\n$DEFAULT_LABEL", DEFAULT_LABEL))
}

class InAppChatLogicTest {
    @Test fun ignoresTimestampsOwnRepliesAndNoise() {
        val sent = setOf("أهلين 👋 هلق مو فاضي\n🤖 رد تلقائي")
        assertNull(InAppChatLogic.pickLatestIncoming(listOf("مرحبا", "10:42 PM"), DEFAULT_LABEL, sent))
        assertNull(InAppChatLogic.pickLatestIncoming(listOf("مرحبا", "أهلين 👋 هلق مو فاضي\n🤖 رد تلقائي"), DEFAULT_LABEL, sent))
        assertNull(InAppChatLogic.pickLatestIncoming(listOf("إرسال"), DEFAULT_LABEL, sent))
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
