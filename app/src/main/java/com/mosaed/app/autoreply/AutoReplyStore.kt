package com.mosaed.app.autoreply

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** إعدادات وسجل الرد التلقائي (SharedPreferences: سريع ومتزامن، مناسب للخدمة). */
class AutoReplyStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("auto_reply", Context.MODE_PRIVATE)

    fun config() = AutoReplyConfig(
        enabled = prefs.getBoolean("enabled", true),
        targets = prefs.getStringSet("targets", null)?.toSet() ?: setOf(SOULCHILL_PKG),
        text = prefs.getString("text", DEFAULT_AUTO_REPLY) ?: DEFAULT_AUTO_REPLY,
        customReplies = customReplies(),
        strict = prefs.getBoolean("strict", false),
        cooldownMs = prefs.getLong("cooldown_ms", 5_000L),
        fallback = prefs.getBoolean("fallback", true),
        maxPerHour = Int.MAX_VALUE,
        maxRepliesPerChat = prefs.getInt("max_replies_per_chat", DEFAULT_QUEST_LIMIT),
        aiMode = prefs.getBoolean("ai_mode", false),
        label = prefs.getString("label", DEFAULT_LABEL) ?: DEFAULT_LABEL,
        inAppEnabled = prefs.getBoolean("in_app_enabled", true),
        autoOpenUnread = prefs.getBoolean("auto_open_unread", true),
        autoGreetEnabled = prefs.getBoolean("auto_greet_enabled", true),
        ignoredNames = ignoredNames(),
    )

    fun customReplies(): List<String> {
        val raw = prefs.getString("custom_replies", null) ?: return DEFAULT_CUSTOM_REPLIES
        return try {
            val arr = JSONArray(raw)
            List(6) { i -> if (i < arr.length()) arr.optString(i, "") else "" }
        } catch (_: JSONException) {
            DEFAULT_CUSTOM_REPLIES
        }
    }

    fun setCustomReplies(replies: List<String>) {
        val padded = List(6) { i -> replies.getOrNull(i)?.take(300)?.trim().orEmpty() }
        prefs.edit().putString("custom_replies", JSONArray(padded).toString()).apply()
    }

    fun ignoredNamesRaw(): String = prefs.getString("ignored_names_raw", "") ?: ""
    fun setIgnoredNamesRaw(raw: String) = prefs.edit().putString("ignored_names_raw", raw.take(1000)).apply()
    fun ignoredNames(): Set<String> {
        val user = ignoredNamesRaw().split('\n', ',', '،').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        return DEFAULT_IGNORED_NAMES + user
    }

    fun lastIncomingFor(chatKey: String): String? = prefs.getString("last_in_$chatKey", null)
    fun setLastIncomingFor(chatKey: String, msg: String) = prefs.edit().putString("last_in_$chatKey", msg).apply()

    fun lastGreetMs(): Long = prefs.getLong("last_greet_ms", 0L)
    fun setLastGreetMs(ms: Long) = prefs.edit().putLong("last_greet_ms", ms).apply()

    fun setEnabled(v: Boolean) = prefs.edit().putBoolean("enabled", v).apply()
    fun setTargets(v: Set<String>) = prefs.edit().putStringSet("targets", HashSet(v)).apply()
    fun setText(v: String) = prefs.edit().putString("text", v.take(2500)).apply()
    fun setStrict(v: Boolean) = prefs.edit().putBoolean("strict", v).apply()
    fun setCooldownMs(ms: Long) = prefs.edit().putLong("cooldown_ms", ms).apply()
    fun setMaxRepliesPerChat(limit: Int) = prefs.edit().putInt("max_replies_per_chat", limit).apply()
    fun setFallback(v: Boolean) = prefs.edit().putBoolean("fallback", v).apply()
    fun setAiMode(v: Boolean) = prefs.edit().putBoolean("ai_mode", v).apply()
    fun setLabel(v: String) = prefs.edit().putString("label", v.take(40)).apply()
    fun setInAppEnabled(v: Boolean) = prefs.edit().putBoolean("in_app_enabled", v).apply()
    fun setAutoOpenUnread(v: Boolean) = prefs.edit().putBoolean("auto_open_unread", v).apply()
    fun setAutoGreetEnabled(v: Boolean) = prefs.edit().putBoolean("auto_greet_enabled", v).apply()

    @Synchronized fun recordSentText(text: String) {
        val list = (listOf(text.trim()) + recentlySentTexts()).distinct().take(30)
        prefs.edit().putString("sent_texts", JSONArray(list).toString()).apply()
    }

    fun recentlySentTexts(): Set<String> = try {
        JSONArray(prefs.getString("sent_texts", "[]") ?: "[]").let { a ->
            List(a.length()) { a.getString(it) }.toSet()
        }
    } catch (e: JSONException) { emptySet() }

    @Synchronized fun history(): ReplyHistory = try {
        val o = JSONObject(prefs.getString("history", "{}") ?: "{}")
        val keys = o.optJSONObject("k") ?: JSONObject()
        val counts = o.optJSONObject("c") ?: JSONObject()
        ReplyHistory(
            lastByKey = keys.keys().asSequence().associateWith { keys.getLong(it) },
            recent = o.optJSONArray("r")?.let { a -> List(a.length()) { a.getLong(it) } } ?: emptyList(),
            handledPosts = o.optJSONArray("p")?.let { a -> List(a.length()) { a.getString(it) }.toSet() } ?: emptySet(),
            countByKey = counts.keys().asSequence().associateWith { counts.getInt(it) },
        )
    } catch (e: JSONException) { ReplyHistory() }

    @Synchronized fun saveHistory(h: ReplyHistory) {
        val o = JSONObject()
            .put("k", JSONObject(h.lastByKey as Map<*, *>))
            .put("r", JSONArray(h.recent))
            .put("p", JSONArray(h.handledPosts.toList()))
            .put("c", JSONObject(h.countByKey as Map<*, *>))
        prefs.edit().putString("history", o.toString()).apply()
    }

    @Synchronized fun resetQuestCounts() {
        val h = history()
        saveHistory(h.copy(countByKey = emptyMap()))
        log("تم تصفير عداد مهمة الرسائل للكل ✓")
    }

    @Synchronized fun markSeen(pkg: String, supportsReply: Boolean) {
        val o = seenJson().put(pkg, supportsReply)
        prefs.edit().putString("seen", o.toString()).apply()
    }

    @Synchronized fun saveCapability(pkg: String, c: NotifCapability) {
        val o = capJson().put(pkg, JSONObject()
            .put("reply", c.hasReplyAction).put("ms", c.messagingStyle).put("text", c.textVisible)
            .put("actions", c.actionsCount).put("cat", c.category ?: JSONObject.NULL))
        prefs.edit().putString("caps", o.toString()).apply()
        markSeen(pkg, c.hasReplyAction)
    }

    fun capability(pkg: String): NotifCapability? = capJson().optJSONObject(pkg)?.let {
        NotifCapability(it.optBoolean("reply"), it.optBoolean("ms"), it.optBoolean("text"),
            it.optInt("actions"), if (it.isNull("cat")) null else it.optString("cat"))
    }

    private fun capJson() = try { JSONObject(prefs.getString("caps", "{}") ?: "{}") } catch (e: JSONException) { JSONObject() }

    fun seenApps(): Map<String, Boolean> = seenJson().let { o -> o.keys().asSequence().associateWith { o.getBoolean(it) } }

    private fun seenJson() = try { JSONObject(prefs.getString("seen", "{}") ?: "{}") } catch (e: JSONException) { JSONObject() }

    @Synchronized fun log(line: String) {
        val time = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date())
        val list = (listOf("$time • $line") + logs()).take(30)
        prefs.edit().putString("log", JSONArray(list).toString()).apply()
    }

    fun logs(): List<String> = try {
        JSONArray(prefs.getString("log", "[]") ?: "[]").let { a -> List(a.length()) { a.getString(it) } }
    } catch (e: JSONException) { emptyList() }

    fun clearLogs() = prefs.edit().remove("log").remove("history").remove("sent_texts").apply()
}
