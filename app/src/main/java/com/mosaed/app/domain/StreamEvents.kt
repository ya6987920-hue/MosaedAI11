package com.mosaed.app.domain

import org.json.JSONException
import org.json.JSONObject

/** حدث من بث الـ backend (سطر JSON بكل مرة). */
sealed interface StreamEvent {
    data class Text(val text: String) : StreamEvent
    data object Done : StreamEvent
    data class Error(val message: String) : StreamEvent
    data object Ignore : StreamEvent
}

object StreamEvents {
    fun parse(line: String): StreamEvent {
        val l = line.trim()
        if (l.isEmpty()) return StreamEvent.Ignore
        val j = try { JSONObject(l) } catch (e: JSONException) { return StreamEvent.Ignore }
        return when {
            j.has("t") -> j.optString("t").let { if (it.isEmpty()) StreamEvent.Ignore else StreamEvent.Text(it) }
            j.optBoolean("done") -> StreamEvent.Done
            j.has("error") -> StreamEvent.Error(
                j.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() } ?: "خطأ من المزوّد"
            )
            else -> StreamEvent.Ignore
        }
    }
}
