package com.mosaed.app.domain

import com.mosaed.app.data.ChatMessage
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * حفظ المحادثة مؤقتاً بـ SavedStateHandle، لحتى ما تضيع إذا أندرويد سكّر التطبيق
 * بالخلفية. ما في حفظ دائم على القرص (خصوصية).
 */
object MessageCodec {
    fun encode(messages: List<ChatMessage>): String {
        val arr = JSONArray()
        TextTools.trimHistory(messages, maxChars = 20000, maxCount = 40).forEach {
            arr.put(JSONObject().put("t", it.text).put("u", it.fromUser).put("id", it.id).put("f", it.failed || it.pending))
        }
        return arr.toString()
    }

    fun decode(raw: String?): List<ChatMessage> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                ChatMessage(
                    text = o.optString("t"),
                    fromUser = o.optBoolean("u"),
                    id = o.optLong("id", i.toLong()),
                    failed = o.optBoolean("f"),
                )
            }.filter { it.text.isNotEmpty() }
        } catch (e: JSONException) {
            emptyList()
        }
    }
}
