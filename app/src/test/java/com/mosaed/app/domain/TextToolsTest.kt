package com.mosaed.app.domain

import com.mosaed.app.data.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextToolsTest {
    @Test fun keepsArabicAndEmoji() {
        assertEquals("شلونك يا غالي 😄", TextTools.normalizeIncoming("  شلونك يا غالي 😄  "))
    }

    @Test fun removesHiddenDirectionMarks() {
        assertEquals("مرحبا Ahmad", TextTools.normalizeIncoming("\u200Fمرحبا \u202AAhmad\u202C\uFEFF"))
    }

    @Test fun normalizesNewlines() {
        assertEquals("سطر 1\nسطر 2\n\nسطر 3", TextTools.normalizeIncoming("سطر 1  \r\nسطر 2\r\n\n\n\nسطر 3"))
    }

    @Test fun composesArabicToNfc() {
        // ألف + همزة مركّبة = أ
        assertEquals("\u0623", TextTools.normalizeIncoming("\u0627\u0654"))
    }

    @Test fun nullAndLimit() {
        assertEquals("", TextTools.normalizeIncoming(null))
        assertEquals(10, TextTools.normalizeIncoming("أ".repeat(50), maxLen = 10).length)
    }

    private fun u(t: String) = ChatMessage(t, fromUser = true)
    private fun a(t: String) = ChatMessage(t, fromUser = false)

    @Test fun trimHistoryKeepsNewestWithinBudget() {
        val list = listOf(u("x".repeat(5000)), a("y".repeat(5000)), u("z".repeat(5000)), a("ok"), u("آخر"))
        val out = TextTools.trimHistory(list, maxChars = 12000)
        assertEquals("آخر", out.last().text)
        assertTrue(out.first().fromUser)
        assertTrue(out.sumOf { it.text.length } <= 12000)
    }

    @Test fun trimHistoryAlwaysKeepsLastMessage() {
        assertEquals(1, TextTools.trimHistory(listOf(u("x".repeat(50000))), maxChars = 100).size)
    }

    @Test fun trimHistoryRespectsCount() {
        val list = (1..50).map { if (it % 2 == 1) u("$it") else a("$it") } + u("end")
        assertTrue(TextTools.trimHistory(list, maxCount = 30).size <= 30)
    }
}
