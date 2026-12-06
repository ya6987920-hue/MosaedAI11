package com.mosaed.app.autoreply

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.app.Notification
import android.content.pm.PackageManager
import android.os.Build
import com.mosaed.app.R

/**
 * إذا التطبيق ما بيحط زر «رد»: منطلّع تنبيه منّا. الضغط عليه بينسخ الرد
 * وبيفتح المحادثة الأصلية، وإنت بتلصق وبتبعت بإيدك.
 */
object FallbackNotifier {
    private const val CHANNEL = "auto_reply_fallback"

    fun show(context: Context, info: NotificationInfo, label: String, original: PendingIntent?, text: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            AutoReplyStore(context).log("$label: ما قدرنا نطلّع تنبيه (إذن الإشعارات مسكّر)")
            return
        }
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "رد تلقائي (يدوي)", NotificationManager.IMPORTANCE_HIGH)
                .apply { description = "تنبيهات لنسخ الرد الجاهز لما التطبيق ما بيدعم الرد المباشر" }
        )
        val id = info.key.hashCode()
        val open = Intent(context, ReplyTrampolineActivity::class.java)
            .putExtra(ReplyTrampolineActivity.EXTRA_TEXT, text)
            .putExtra(ReplyTrampolineActivity.EXTRA_PKG, info.pkg)
            .putExtra(ReplyTrampolineActivity.EXTRA_NOTIF_ID, id)
            .putExtra(ReplyTrampolineActivity.EXTRA_ORIGINAL, original)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(
            context, id, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_reply)
            .setContentTitle("رسالة جديدة من $label")
            .setContentText("اضغط لنسخ ردك الجاهز وفتح المحادثة، وبعدين الصق وابعت")
            .setContentIntent(pi)
            .addAction(Notification.Action.Builder(null, "انسخ الرد وافتح", pi).build())
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .build()
        nm.notify(id, n)
    }
}
