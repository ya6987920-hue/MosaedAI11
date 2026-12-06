package com.mosaed.app.ui

import android.app.Application
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.mosaed.app.BuildConfig
import com.mosaed.app.data.ApiException
import com.mosaed.app.autoreply.AutoReplyStore
import com.mosaed.app.data.AssistantSettings
import com.mosaed.app.data.ChatApi
import com.mosaed.app.data.ChatMessage
import com.mosaed.app.data.IncomingMessage
import com.mosaed.app.data.IncomingSource
import com.mosaed.app.data.ReplyStyle
import com.mosaed.app.data.SettingsRepository
import com.mosaed.app.data.Suggestion
import com.mosaed.app.domain.MessageCodec
import com.mosaed.app.domain.TextTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

class ChatViewModel(app: Application, private val state: SavedStateHandle) : AndroidViewModel(app) {
    private val repo = SettingsRepository(app)
    private val api = ChatApi(BuildConfig.BACKEND_URL, BuildConfig.APP_TOKEN)

    val settings: StateFlow<AssistantSettings> =
        repo.settings.stateIn(viewModelScope, SharingStarted.Eagerly, AssistantSettings())

    // ---------- المحادثة ----------
    private val _messages = MutableStateFlow(MessageCodec.decode(state.get<String>(KEY_MESSAGES)))
    val messages = _messages.asStateFlow()
    private val _loading = MutableStateFlow(false)
    val loading = _loading.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()
    private var replyJob: Job? = null

    /** منقدر نعيد المحاولة إذا آخر رسالة من المستخدم بلا رد، أو الرد انقطع بالنص. */
    val canRetry: StateFlow<Boolean> = combine(_messages, _loading, _error) { m, l, e ->
        val last = m.lastOrNull()
        !l && e != null && last != null && (last.fromUser || last.failed)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** بترجع true إذا انبعتت الرسالة. ضغطة تانية أثناء الانتظار ما بتبعت شي. */
    fun send(text: String): Boolean {
        val clean = TextTools.normalizeIncoming(text)
        if (clean.isEmpty() || replyJob?.isActive == true) return false
        if (!settings.value.enabled) {
            _error.value = "المساعد موقّف. شغّله من المفتاح فوق."
            return false
        }
        setMessages(_messages.value + ChatMessage(clean, fromUser = true))
        requestReply()
        return true
    }

    fun retry() {
        if (replyJob?.isActive == true) return
        val list = _messages.value.let { m -> if (m.lastOrNull()?.let { !it.fromUser && it.failed } == true) m.dropLast(1) else m }
        if (list.lastOrNull()?.fromUser != true) return
        setMessages(list)
        requestReply()
    }

    /** إيقاف الرد الحالي: يلي انكتب منه بيضل. */
    fun stop() { replyJob?.cancel() }

    private fun requestReply() {
        _error.value = null
        _loading.value = true
        val s = settings.value
        val history = TextTools.trimHistory(_messages.value.filter { it.fromUser || !it.failed })
        val replyId = System.nanoTime()
        _messages.value = _messages.value + ChatMessage("", fromUser = false, id = replyId, pending = true)
        replyJob = viewModelScope.launch {
            val sb = StringBuilder()
            var lastPush = 0L
            try {
                api.chatStream(history, s.persona, s.style).collect { chunk ->
                    sb.append(chunk)
                    // تحديث الواجهة كل 50ms بالأكتر بدل كل قطعة: أنعم وأخف على المعالج
                    val now = SystemClock.uptimeMillis()
                    if (now - lastPush >= 50) {
                        updateReply(replyId, sb.toString(), pending = true)
                        lastPush = now
                    }
                }
                if (sb.isBlank()) throw ApiException("الرد طلع فاضي، جرّب كمان مرة.")
                updateReply(replyId, sb.toString().trim(), pending = false)
            } catch (e: CancellationException) {
                if (sb.isBlank()) removeMessage(replyId) else updateReply(replyId, sb.toString().trim(), pending = false)
                throw e
            } catch (e: ApiException) {
                failReply(replyId, sb, e.userMessage)
            } catch (e: Exception) {
                failReply(replyId, sb, "صار خطأ غير متوقع: ${e.message}")
            } finally {
                // ما منطفّي التحميل إذا في طلب أحدث بلّش بعد ما انلغى هاد
                if (replyJob === coroutineContext[Job]) _loading.value = false
                persist()
            }
        }
    }

    private fun failReply(id: Long, sb: StringBuilder, message: String) {
        _error.value = message
        // ما منضيّع يلي وصل: منخلّيه ومنعلّم إنه ناقص
        if (sb.isBlank()) removeMessage(id) else updateReply(id, sb.toString().trim(), pending = false, failed = true)
    }

    private fun updateReply(id: Long, text: String, pending: Boolean, failed: Boolean = false) {
        _messages.value = _messages.value.map { if (it.id == id) it.copy(text = text, pending = pending, failed = failed) else it }
    }

    private fun removeMessage(id: Long) { _messages.value = _messages.value.filterNot { it.id == id } }

    private fun setMessages(list: List<ChatMessage>) { _messages.value = list; persist() }

    private fun persist() { state[KEY_MESSAGES] = MessageCodec.encode(_messages.value) }

    fun clearChat() {
        replyJob?.cancel()
        setMessages(emptyList())
        _error.value = null
    }

    // ---------- صياغة رد (لـ SoulChill أو أي تطبيق) ----------
    var incoming by mutableStateOf("")
    var goal by mutableStateOf("")
    var suggestContext by mutableStateOf("")
    var incomingSource by mutableStateOf<IncomingMessage?>(null)
        private set
    var suggestions by mutableStateOf<List<Suggestion>>(emptyList())
        private set
    var suggestError by mutableStateOf<String?>(null)
        private set
    var suggestLoading by mutableStateOf(false)
        private set
    private var suggestJob: Job? = null

    /** نص وصل من مشاركة/تحديد نص: منبلّش نصيغ ردود فوراً لنوفّر وقت. */
    fun receiveIncoming(msg: IncomingMessage) {
        suggestJob?.cancel()
        incoming = msg.text
        incomingSource = msg
        suggestions = emptyList()
        suggestError = null
        if (settings.value.enabled) suggest()
    }

    fun pasteIncoming(text: String) {
        val clean = TextTools.normalizeIncoming(text)
        if (clean.isNotEmpty()) {
            incoming = clean
            incomingSource = IncomingMessage(clean, IncomingSource.CLIPBOARD)
        }
    }

    fun suggest() {
        val msg = TextTools.normalizeIncoming(incoming)
        if (msg.isEmpty() || suggestJob?.isActive == true) return
        if (!settings.value.enabled) { suggestError = "المساعد موقّف. شغّله من الإعدادات."; return }
        suggestError = null
        suggestLoading = true
        val s = settings.value
        suggestJob = viewModelScope.launch {
            try {
                val result = api.suggest(msg, goal.trim(), suggestContext.trim(), s.persona, s.style)
                if (result.isEmpty()) suggestError = "ما طلعت ردود، جرّب كمان مرة." else suggestions = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                suggestError = e.userMessage // الردود القديمة بتضل ظاهرة
            } catch (e: Exception) {
                suggestError = "صار خطأ غير متوقع: ${e.message}"
            } finally {
                if (suggestJob === coroutineContext[Job]) suggestLoading = false
            }
        }
    }

    fun cancelSuggest() { suggestJob?.cancel() }

    fun clearSuggest() {
        suggestJob?.cancel()
        incoming = ""; goal = ""; suggestContext = ""; incomingSource = null
        suggestions = emptyList(); suggestError = null
    }

    // ---------- الإعدادات ----------
    fun setEnabled(value: Boolean) { AutoReplyStore(getApplication()).setEnabled(value); viewModelScope.launch { repo.setEnabled(value) } }
    fun setPersona(value: String) { viewModelScope.launch { repo.setPersona(value) } }
    fun setStyle(value: ReplyStyle) { viewModelScope.launch { repo.setStyle(value) } }

    private companion object { const val KEY_MESSAGES = "messages" }
}
