package com.mosaed.app.data

import android.content.Intent
import com.mosaed.app.domain.TextTools

/**
 * مصادر الرسائل يلي بدنا نصيغلها رد. كلها بمبادرة من المستخدم.
 * لإضافة مصدر جديد لاحقاً (مثلاً إشعارات SoulChill بإذن صريح):
 * زيد قيمة هون، وابعت IncomingMessage لـ ChatViewModel.receiveIncoming().
 */
enum class IncomingSource(val label: String) {
    SHARE("مشاركة"),
    PROCESS_TEXT("تحديد نص"),
    CLIPBOARD("الحافظة"),
    MANUAL("كتابة"),
}

data class IncomingMessage(
    val text: String,
    val source: IncomingSource,
    val fromPackage: String? = null,
)

object IncomingIntents {
    fun parse(intent: Intent?, referrerPackage: String?): IncomingMessage? {
        if (intent == null) return null
        val (raw, source) = when (intent.action) {
            Intent.ACTION_SEND -> {
                if (intent.type?.startsWith("text/") != true) return null
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
                    ?: intent.getStringExtra(Intent.EXTRA_TEXT)
                    ?: intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)
                text to IncomingSource.SHARE
            }
            Intent.ACTION_PROCESS_TEXT ->
                intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT) to IncomingSource.PROCESS_TEXT
            else -> return null
        }
        val text = TextTools.normalizeIncoming(raw)
        if (text.isEmpty()) return null
        return IncomingMessage(text, source, referrerPackage?.takeIf { it.isNotBlank() })
    }
}
