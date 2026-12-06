package com.mosaed.app.autoreply

import android.app.Activity
import android.app.ActivityOptions
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast

/** شاشة شفافة لحظية: بتنسخ الرد، بتفتح المحادثة الأصلية، وبتسكّر. */
class ReplyTrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        val pkg = intent.getStringExtra(EXTRA_PKG)
        getSystemService(NotificationManager::class.java).cancel(intent.getIntExtra(EXTRA_NOTIF_ID, 0))

        if (text.isNotEmpty()) {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("رد", text))
            Toast.makeText(this, "انسخ الرد ✓ الصقه واضغط إرسال", Toast.LENGTH_LONG).show()
        }

        @Suppress("DEPRECATION")
        val original: PendingIntent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_ORIGINAL, PendingIntent::class.java)
        else intent.getParcelableExtra(EXTRA_ORIGINAL)

        val opened = original?.let {
            try {
                val opts = ActivityOptions.makeBasic()
                if (Build.VERSION.SDK_INT >= 34) {
                    opts.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                }
                it.send(this, 0, null, null, null, null, opts.toBundle())
                true
            } catch (e: Exception) { false }
        } ?: false

        if (!opened && pkg != null) {
            packageManager.getLaunchIntentForPackage(pkg)?.let { startActivity(it) }
        }
        finish()
    }

    companion object {
        const val EXTRA_TEXT = "text"
        const val EXTRA_PKG = "pkg"
        const val EXTRA_NOTIF_ID = "notif_id"
        const val EXTRA_ORIGINAL = "original"
    }
}
