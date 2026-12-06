package com.mosaed.app.data

import com.mosaed.app.domain.StreamEvent
import com.mosaed.app.domain.StreamEvents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

data class ChatMessage(
    val text: String,
    val fromUser: Boolean,
    val id: Long = System.nanoTime(),
    val pending: Boolean = false, // الرد عم ينكتب هلق
    val failed: Boolean = false,  // الرد انقطع بالنص
)

data class Suggestion(val tone: String, val text: String)

/** خطأ برسالة عربية واضحة جاهزة للعرض. */
class ApiException(val userMessage: String) : IOException(userMessage)

/**
 * بيحكي مع الـ backend تبعنا فقط. مفتاح الذكاء الصنعي ما بيكون أبداً جوا التطبيق.
 * APP_TOKEN مو سر حقيقي؛ الحماية الأساسية على السيرفر (حد الطلبات).
 */
class ChatApi(backendUrl: String, private val appToken: String) {
    private val baseUrl = backendUrl.trim().trimEnd('/')

    private companion object {
        // عميل واحد مشترك = إعادة استخدام الاتصالات (أسرع بعد أول طلب)
        val client: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        // للبث: المدة الكلية أطول، بس لازم توصل قطعة كل 30 ثانية
        val streamClient: OkHttpClient = client.newBuilder()
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(120, TimeUnit.SECONDS)
            .build()

        val JSON_TYPE = "application/json".toMediaType()
    }

    /** الرد بيوصل قطعة قطعة. بيرمي ApiException برسالة عربية عند أي مشكلة. */
    fun chatStream(history: List<ChatMessage>, persona: String, style: ReplyStyle): Flow<String> = flow {
        val body = chatBody(history, persona, style).put("stream", true)
        val call = streamClient.newCall(request("/chat", body))
        try {
          cancelOnCancellation(call) {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw ApiException(httpMessage(resp.code, jsonOrNull(resp.body?.string())))
                val source = resp.body?.source() ?: throw ApiException("السيرفر رجّع رد فاضي.")
                if (resp.header("content-type")?.contains("ndjson") != true) {
                    // backend قديم بدون بث: منقبل الرد كامل
                    val reply = jsonOrNull(source.readUtf8())?.optString("reply").orEmpty()
                    if (reply.isBlank()) throw ApiException("السيرفر رجّع رد فاضي، جرّب كمان مرة.")
                    emit(reply)
                    return@use
                }
                var finished = false
                while (!finished) {
                    val line = source.readUtf8Line() ?: break
                    when (val ev = StreamEvents.parse(line)) {
                        is StreamEvent.Text -> emit(ev.text)
                        StreamEvent.Done -> finished = true
                        is StreamEvent.Error -> throw ApiException("مزوّد الذكاء الصنعي رجّع خطأ: ${ev.message}")
                        StreamEvent.Ignore -> Unit
                    }
                }
                if (!finished) throw ApiException("انقطع الرد بالنص. جرّب كمان مرة.")
            }
          }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive) throw CancellationException("أُلغي")
            throw networkError(e)
        }
    }.flowOn(Dispatchers.IO)

    /**
     * القراءة من OkHttp blocking وما بتحس بإلغاء الـ coroutine لحالها.
     * هالمراقب بيلغي طلب HTTP لحظة الإلغاء (زر إيقاف، مسح، سكّر الشاشة)،
     * فالقراءة بتوقف فوراً بدل ما نستنى الرد يخلص.
     */
    private suspend fun <T> cancelOnCancellation(call: Call, block: suspend () -> T): T = coroutineScope {
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try { block() } finally { watcher.cancel() }
    }

    suspend fun suggest(
        message: String, goal: String, context: String, persona: String, style: ReplyStyle,
    ): List<Suggestion> {
        val body = JSONObject().put("message", message).put("goal", goal).put("context", context)
            .put("persona", persona).put("style", style.key)
        val json = post("/suggest", body)
        val arr = json.optJSONArray("replies") ?: throw ApiException("السيرفر رجّع رد ناقص، جرّب كمان مرة.")
        return List(arr.length()) { i ->
            when (val item = arr.opt(i)) {
                is JSONObject -> Suggestion(item.optString("tone"), item.optString("text"))
                else -> Suggestion("", item?.toString().orEmpty()) // توافق مع backend قديم
            }
        }.filter { it.text.isNotBlank() }
    }

    /** رد مبدئي قصير لمتابع (الرد التلقائي على الإشعارات). */
    suspend fun autoReply(message: String, persona: String): String =
        post("/autoreply", JSONObject().put("message", message).put("persona", persona)).optString("reply").trim()

    private fun chatBody(history: List<ChatMessage>, persona: String, style: ReplyStyle): JSONObject {
        val msgs = JSONArray()
        history.forEach {
            msgs.put(JSONObject().put("role", if (it.fromUser) "user" else "assistant").put("content", it.text))
        }
        return JSONObject().put("messages", msgs).put("persona", persona).put("style", style.key)
    }

    private fun request(path: String, body: JSONObject): Request {
        if (!isAllowedUrl(baseUrl)) {
            throw ApiException("رابط السيرفر مو مضبوط. حطّ BACKEND_URL (يبلّش بـ https://) بملف local.properties وابنِ التطبيق من جديد.")
        }
        return Request.Builder()
            .url(baseUrl + path)
            .header("Authorization", "Bearer $appToken")
            .post(body.toString().toRequestBody(JSON_TYPE))
            .build()
    }

    // https إلزامي؛ http مسموح بس للجهاز نفسه (اختبارات و wrangler dev)
    private fun isAllowedUrl(url: String): Boolean =
        url.startsWith("https://") ||
            url.startsWith("http://localhost") || url.startsWith("http://127.0.0.1")

    private suspend fun post(path: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val call = client.newCall(request(path, body))
        try {
            cancelOnCancellation(call) {
                call.execute().use { resp ->
                    val json = jsonOrNull(resp.body?.string())
                    if (!resp.isSuccessful) throw ApiException(httpMessage(resp.code, json))
                    json ?: throw ApiException("السيرفر رجّع رد مو مفهوم.")
                }
            }
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            if (!isActive) throw CancellationException("أُلغي")
            throw networkError(e)
        }
    }

    private fun jsonOrNull(text: String?): JSONObject? =
        try { if (text.isNullOrBlank()) null else JSONObject(text) } catch (e: JSONException) { null }

    private fun networkError(e: IOException): ApiException = ApiException(
        when (e) {
            is UnknownHostException -> "ما في اتصال بالإنترنت، أو رابط السيرفر غلط. تأكد من النت وجرّب كمان مرة."
            is ConnectException -> "ما قدرت أتصل بالسيرفر. تأكد من النت وجرّب كمان مرة."
            is NoRouteToHostException -> "ما في اتصال بالإنترنت هلق."
            is SocketTimeoutException -> "السيرفر طوّل بالرد. يمكن النت ضعيف، جرّب كمان مرة."
            is InterruptedIOException -> "الطلب طوّل كتير وانقطع. جرّب كمان مرة."
            is SSLException -> "مشكلة بالاتصال الآمن مع السيرفر (VPN أو شبكة محجوبة؟)."
            else -> "انقطع الاتصال. تأكد من النت وجرّب كمان مرة."
        }
    )

    private fun httpMessage(code: Int, json: JSONObject?): String {
        val detail = json?.optJSONObject("error")?.optString("message").orEmpty()
        return when (code) {
            401 -> "التطبيق مرفوض من السيرفر: APP_TOKEN بالتطبيق ما بيطابق يلي بالسيرفر."
            429 -> "بعتت طلبات كتير ورا بعض. استنى دقيقة وجرّب."
            400 -> "الطلب مو صحيح${if (detail.isNotEmpty()) ": $detail" else "."}"
            404 -> "رابط السيرفر غلط أو الـ backend مو منشور."
            504 -> "مزوّد الذكاء الصنعي طوّل بالرد. جرّب كمان مرة."
            in 500..599 -> "مزوّد الذكاء الصنعي رجّع خطأ${if (detail.isNotEmpty()) ": $detail" else "."}"
            else -> "صار خطأ غير متوقع ($code)."
        }
    }
}
