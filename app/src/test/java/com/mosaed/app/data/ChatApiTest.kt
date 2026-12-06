package com.mosaed.app.data

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** اختبارات شبكة حقيقية مقابل سيرفر HTTP محلي (بدون Android ولا إنترنت). */
class ChatApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: ChatApi
    private val history = listOf(ChatMessage("مرحبا", true, id = 1))

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        api = ChatApi("http://127.0.0.1:${server.port}", "tok123")
    }

    @After fun tearDown() { runCatching { server.shutdown() } }

    private fun ndjson(vararg lines: String) = MockResponse()
        .setHeader("content-type", "application/x-ndjson; charset=utf-8")
        .setBody(lines.joinToString("\n", postfix = "\n"))

    private suspend fun expectApiError(block: suspend () -> Unit): String {
        try { block() } catch (e: ApiException) { return e.userMessage }
        fail("كان لازم يرمي ApiException"); return ""
    }

    @Test fun streamCollectsChunksAndSendsCorrectRequest() = runBlocking {
        server.enqueue(ndjson("""{"t":"أهلين "}""", """{"t":"كيفك؟"}""", """{"done":true}"""))
        val chunks = withTimeout(5000) { api.chatStream(history, "ودود", ReplyStyle.SHORT).toList() }
        assertEquals("أهلين كيفك؟", chunks.joinToString(""))
        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/chat", req.path)
        assertEquals("Bearer tok123", req.getHeader("Authorization"))
        val body = JSONObject(req.body.readUtf8())
        assertEquals(true, body.getBoolean("stream"))
        assertEquals("short", body.getString("style"))
        assertEquals("user", body.getJSONArray("messages").getJSONObject(0).getString("role"))
        assertEquals("مرحبا", body.getJSONArray("messages").getJSONObject(0).getString("content"))
    }

    @Test fun streamErrorEventBecomesArabicError() = runBlocking {
        server.enqueue(ndjson("""{"t":"نص"}""", """{"error":{"code":"upstream_error","message":"Overloaded"}}"""))
        val msg = expectApiError { api.chatStream(history, "", ReplyStyle.NORMAL).toList() }
        assertTrue(msg, msg.contains("Overloaded"))
    }

    @Test fun streamWithoutDoneIsReportedAsCut() = runBlocking {
        server.enqueue(ndjson("""{"t":"نص ناقص"}"""))
        val msg = expectApiError { api.chatStream(history, "", ReplyStyle.NORMAL).toList() }
        assertTrue(msg, msg.contains("انقطع"))
    }

    @Test fun legacyNonStreamingBackendStillWorks() = runBlocking {
        server.enqueue(MockResponse().setHeader("content-type", "application/json").setBody("""{"reply":"رد كامل"}"""))
        assertEquals(listOf("رد كامل"), api.chatStream(history, "", ReplyStyle.NORMAL).toList())
    }

    @Test fun httpErrorsMapToClearMessages() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"unauthorized"}}"""))
        assertTrue(expectApiError { api.chatStream(history, "", ReplyStyle.NORMAL).toList() }.contains("APP_TOKEN"))
        server.enqueue(MockResponse().setResponseCode(429))
        assertTrue(expectApiError { api.chatStream(history, "", ReplyStyle.NORMAL).toList() }.contains("استنى"))
        server.enqueue(MockResponse().setResponseCode(502).setBody("""{"error":{"message":"invalid x-api-key"}}"""))
        assertTrue(expectApiError { api.chatStream(history, "", ReplyStyle.NORMAL).toList() }.contains("invalid x-api-key"))
    }

    @Test fun serverDownGivesNetworkMessage() = runBlocking {
        server.shutdown()
        val msg = expectApiError { api.chatStream(history, "", ReplyStyle.NORMAL).toList() }
        assertTrue(msg, msg.contains("اتصال") || msg.contains("النت"))
    }

    @Test fun droppedConnectionMidStreamIsAnError() = runBlocking {
        server.enqueue(ndjson("""{"t":"أول"}""", """{"t":"تاني"}""").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        expectApiError { api.chatStream(history, "", ReplyStyle.NORMAL).toList() }
        Unit
    }

    @Test fun cancellingStopsWithoutWaitingForWholeReply() = runBlocking {
        // السطر الأول بيوصل فوراً، والباقي بطيء جداً: first() لازم يرجع ويلغي الطلب
        server.enqueue(
            ndjson("""{"t":"أول"}""", """{"t":"${"x".repeat(2000)}"}""", """{"done":true}""")
                .throttleBody(16, 1, TimeUnit.SECONDS)
        )
        val first = withTimeout(10_000) { api.chatStream(history, "", ReplyStyle.NORMAL).first() }
        assertEquals("أول", first)
    }

    @Test fun suggestParsesTonesAndLegacyStrings() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"replies":[{"tone":"ودّي","text":"تكرم"},{"tone":"مختصر","text":"ماشي"}]}"""))
        val s = api.suggest("بتجي؟", "وافق", "سياق", "", ReplyStyle.SHORT)
        assertEquals(listOf(Suggestion("ودّي", "تكرم"), Suggestion("مختصر", "ماشي")), s)
        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/suggest", req.path)
        val body = JSONObject(req.body.readUtf8())
        assertEquals("سياق", body.getString("context"))

        server.enqueue(MockResponse().setBody("""{"replies":["أ","ب"]}"""))
        assertEquals(listOf("أ", "ب"), api.suggest("x", "", "", "", ReplyStyle.NORMAL).map { it.text })
    }

    @Test fun missingOrInsecureUrlIsRejected() = runBlocking {
        val msg = expectApiError { ChatApi("", "t").suggest("x", "", "", "", ReplyStyle.NORMAL) }
        assertTrue(msg.contains("BACKEND_URL"))
        val msg2 = expectApiError { ChatApi("http://example.com", "t").chatStream(history, "", ReplyStyle.NORMAL).toList() }
        assertTrue(msg2.contains("BACKEND_URL"))
    }
}
