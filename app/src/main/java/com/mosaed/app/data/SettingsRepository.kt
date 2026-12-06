package com.mosaed.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

const val DEFAULT_PERSONA =
    "إنت مساعد شخصي ودود، بتحكي باللهجة السورية الشامية بشكل طبيعي وعفوي. " +
    "ردودك واضحة ومتنوعة، وما بتكرر نفس العبارات."

/** شخصيات جاهزة بالإعدادات (المستخدم بيقدر يعدّل عليها بحرية). */
val PERSONA_PRESETS: List<Pair<String, String>> = listOf(
    "افتراضي" to DEFAULT_PERSONA,
    "صاحب مزوح" to "إنت صاحبي المقرّب، دمك خفيف وبتحب النكتة والتعليقات الظريفة، بس بتعرف إمتى تجدّ. بتحكي شامي عفوي متل الشباب.",
    "هادي ورزين" to "إنت شخص هادي ورزين، بتسمع منيح وبترد بلطف واحترام، وبتعطي نصيحة صادقة بدون فلسفة.",
    "مهذب ومختصر" to "إنت مهذب ومحترم، ردودك مختصرة وعملية ومرتبة، بتحكي شامي مهذب بدون مزح كتير.",
)

/** طول الرد. key هو نفس القيمة يلي بيفهمها الـ backend. */
enum class ReplyStyle(val key: String, val label: String) {
    SHORT("short", "قصير"),
    NORMAL("normal", "عادي"),
    LONG("long", "مفصّل");

    companion object {
        fun fromKey(key: String?) = entries.firstOrNull { it.key == key } ?: NORMAL
    }
}

data class AssistantSettings(
    val enabled: Boolean = true,
    val persona: String = DEFAULT_PERSONA,
    val style: ReplyStyle = ReplyStyle.NORMAL,
)

class SettingsRepository(private val context: Context) {
    private val enabledKey = booleanPreferencesKey("enabled")
    private val personaKey = stringPreferencesKey("persona")
    private val styleKey = stringPreferencesKey("style")

    val settings: Flow<AssistantSettings> = context.dataStore.data.map {
        AssistantSettings(
            enabled = it[enabledKey] ?: true,
            persona = it[personaKey] ?: DEFAULT_PERSONA,
            style = ReplyStyle.fromKey(it[styleKey]),
        )
    }

    suspend fun setEnabled(value: Boolean) { context.dataStore.edit { it[enabledKey] = value } }
    suspend fun setPersona(value: String) { context.dataStore.edit { it[personaKey] = value } }
    suspend fun setStyle(value: ReplyStyle) { context.dataStore.edit { it[styleKey] = value.key } }
}
