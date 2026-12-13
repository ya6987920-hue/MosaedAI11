package com.mosaed.app.autoreply

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * نظام حماية وتفعيل التطبيق بكود مرتبط بمعرّف الجهاز (ANDROID_ID) فقط.
 * لا يعمل التطبيق أو خدمة الرد التلقائي إلا بكود صالح لهذا الجهاز ولم ينتهِ تاريخه.
 */
object LicenseManager {
    const val OWNER_PIN = "202699"
    private const val PREFS = "mosaed_license_prefs"
    private const val KEY_CODE = "license_code"
    private const val SECRET = "MosaedAI#SoulChill@2026!LockKey_932"

    @SuppressLint("HardwareIds")
    fun getDeviceCode(context: Context): String {
        val rawId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty().ifBlank { "FALLBACK_DEVICE" }
        val digest = MessageDigest.getInstance("SHA-256").digest(rawId.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02X".format(it) }.take(6)
        return "MS-$hex"
    }

    fun generateCode(deviceCode: String, days: Int): String {
        val cleanDevice = deviceCode.trim().uppercase(Locale.US)
        val expiryTag = if (days <= 0) {
            "PERM"
        } else {
            val cal = Calendar.getInstance()
            cal.add(Calendar.DAY_OF_YEAR, days)
            SimpleDateFormat("yyyyMMdd", Locale.US).format(cal.time)
        }
        val sig = hmac8("$cleanDevice:$expiryTag")
        return "$expiryTag-$sig"
    }

    fun verifyCodeForDevice(deviceCode: String, rawCode: String): Pair<Boolean, String> {
        val cleanDevice = deviceCode.trim().uppercase(Locale.US)
        val cleanCode = rawCode.trim().uppercase(Locale.US)
        val parts = cleanCode.split("-")
        if (parts.size != 2) return false to "صيغة الكود غير صحيحة"
        val expiryTag = parts[0]
        val sig = parts[1]
        if (sig.length != 8) return false to "الكود غير مكتمل"

        val expected = hmac8("$cleanDevice:$expiryTag")
        if (sig != expected) return false to "الكود غير صالح لهذا الجهاز"

        if (expiryTag == "PERM") return true to "تم التفعيل الدائم ✓"

        if (!Regex("""^\d{8}$""").matches(expiryTag)) return false to "تاريخ الكود غير صالح"
        val today = SimpleDateFormat("yyyyMMdd", Locale.US).format(Calendar.getInstance().time)
        if (expiryTag < today) return false to "انتهت صلاحية هذا الكود ($expiryTag)"
        return true to "تم التفعيل حتى ${formatDate(expiryTag)} ✓"
    }

    fun verifyAndActivate(context: Context, rawCode: String): Pair<Boolean, String> {
        val device = getDeviceCode(context)
        val (ok, msg) = verifyCodeForDevice(device, rawCode)
        if (ok) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_CODE, rawCode.trim().uppercase(Locale.US))
                .apply()
        }
        return ok to msg
    }

    fun activateOwnerSelf(context: Context) {
        val device = getDeviceCode(context)
        val code = generateCode(device, 0)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CODE, code)
            .apply()
    }

    fun isActivated(context: Context): Boolean {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CODE, null)
            ?.trim()
            .orEmpty()
        if (saved.isEmpty()) return false
        return verifyCodeForDevice(getDeviceCode(context), saved).first
    }

    fun expiryLabel(context: Context): String {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CODE, null)
            ?.trim()
            ?.uppercase(Locale.US)
            .orEmpty()
        val tag = saved.substringBefore("-", "")
        return when {
            tag == "PERM" -> "مفعّل (دائم)"
            Regex("""^\d{8}$""").matches(tag) -> "مفعّل حتى ${formatDate(tag)}"
            else -> "غير مفعّل"
        }
    }

    private fun formatDate(yyyymmdd: String): String =
        if (yyyymmdd.length == 8) "${yyyymmdd.substring(0, 4)}-${yyyymmdd.substring(4, 6)}-${yyyymmdd.substring(6, 8)}" else yyyymmdd

    private fun hmac8(data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SECRET.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val raw = mac.doFinal(data.toByteArray(Charsets.UTF_8))
        return raw.joinToString("") { "%02X".format(it) }.take(8)
    }
}
