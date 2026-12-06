package com.mosaed.app.domain

import com.mosaed.app.data.ChatMessage
import java.text.Normalizer

/** أدوات نص بدون أي اعتماد على Android، لحتى تنختبر بـ JUnit. */
object TextTools {
    // علامات اتجاه مخفية بتجي مع النسخ/المشاركة من بعض التطبيقات وبتخرب عرض العربي
    private val bidiControls = Regex("[\u200E\u200F\u202A-\u202E\u2066-\u2069\uFEFF]")
    private val trailingSpaces = Regex("[ \t]+\n")
    private val manyNewlines = Regex("\n{3,}")

    fun normalizeIncoming(raw: CharSequence?, maxLen: Int = 4000): String {
        if (raw == null) return ""
        var s = Normalizer.normalize(raw.toString(), Normalizer.Form.NFC)
        s = s.replace("\r\n", "\n").replace('\r', '\n')
            .replace(bidiControls, "")
            .replace(trailingSpaces, "\n")
            .replace(manyNewlines, "\n\n")
            .trim()
        return if (s.length > maxLen) s.take(maxLen).trimEnd() else s
    }

    /**
     * أحدث الرسائل ضمن ميزانية أحرف وعدد. آخر رسالة دايماً موجودة،
     * والسياق بيبلّش برسالة مستخدم (نفس منطق الـ backend).
     */
    fun trimHistory(messages: List<ChatMessage>, maxChars: Int = 12000, maxCount: Int = 30): List<ChatMessage> {
        val out = ArrayDeque<ChatMessage>()
        var used = 0
        for (m in messages.asReversed()) {
            if (out.size >= maxCount) break
            if (out.isNotEmpty() && used + m.text.length > maxChars) break
            out.addFirst(m)
            used += m.text.length
        }
        while (out.size > 1 && !out.first().fromUser) out.removeFirst()
        return out.toList()
    }
}
