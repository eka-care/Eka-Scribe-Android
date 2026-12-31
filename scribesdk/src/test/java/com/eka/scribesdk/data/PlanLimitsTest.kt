package com.eka.scribesdk.data

import com.eka.scribesdk.api.models.AskAiTrial
import com.eka.scribesdk.api.models.ScribePlanException
import com.eka.scribesdk.api.models.TokenUsage
import com.eka.scribesdk.data.remote.AgentStreamClient
import com.eka.scribesdk.data.remote.models.responses.GetConfigResponse
import com.eka.scribesdk.data.remote.models.responses.planException
import com.eka.scribesdk.data.remote.services.ScribeApiService
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.haroldadmin.cnradapter.NetworkResponse
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

/** The answers as backend documented them on 30 Dec 2026. */
internal class PlanLimitsTest {

    private val server = ServerSocket(0)
    private val api = mockk<ScribeApiService>()

    @After
    fun stop() = server.close()

    /** Answers one request with [body]. */
    private fun repository(status: Int = 200, body: String = ""): ScribeRepository {
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    val request = socket.getInputStream().bufferedReader()
                    var length = 0
                    while (true) {
                        val line = request.readLine()
                        if (line.isNullOrEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
                    }
                    repeat(length) { request.read() }
                    val bytes = body.toByteArray()
                    socket.getOutputStream().run {
                        write("HTTP/1.1 $status X\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(bytes)
                        flush()
                    }
                }
            }
        }
        return ScribeRepository(
            api, mockk(relaxed = true),
            agentStreamClient = AgentStreamClient("http://127.0.0.1:${server.localPort}", { emptyMap() }, { "token" }),
        )
    }

    private fun json(text: String): JsonObject = JsonParser.parseString(text).asJsonObject

    private fun <T : Any> success(body: T): NetworkResponse<T, T> =
        NetworkResponse.Success(body, retrofit2.Response.success(body))

    @Test
    fun `a run refused by the daily limit carries the usage`() = runBlocking {
        // Padding: the code must be read from the whole body, not its first 300 characters
        val message = "You have used today's AI note limit on your plan. ".repeat(10)
        val result = repository(
            429,
            """{"status":"failed","error":{"message":"$message","code":"daily_token_limit_reached","details":{"plan":"P","used_tokens":2004310,"limit_tokens":2000000,"resets_at":1798655400}},"txn_id":"s","b_id":"b"}""",
        ).runNoteAgent("s", "t", null)

        val error = result.exceptionOrNull() as ScribePlanException
        assertEquals(ScribePlanException.Reason.DAILY_LIMIT, error.reason)
        assertEquals(message, error.message)
        assertEquals(TokenUsage("P", 2004310, 2000000, true, 1798655400), error.usage)
    }

    @Test
    fun `any other refused run stays an ordinary failure`() = runBlocking {
        val error = repository(429, "slow down").runNoteAgent("s", "t", null).exceptionOrNull()
        assertTrue(error !is ScribePlanException && "HTTP 429" in error!!.message!!)
    }

    @Test
    fun `a run reports its token usage and still finishes`() = runBlocking {
        var usage: TokenUsage? = null
        val result = repository(
            body = """
                data: {"type":"STATE_SNAPSHOT","snapshot":{"sections":[]}}

                data: {"type":"CUSTOM","name":"something_else","value":{}}

                data: {"type":"CUSTOM","name":"token_usage","value":{"plan":"F","used_tokens":412300,"limit_tokens":500000,"remaining_tokens":87700,"limit_reached":false,"resets_at":1798655400,"timezone":"Asia/Kolkata"}}

                data: {"type":"RUN_FINISHED"}

            """.trimIndent(),
        ).runNoteAgent("s", "t", null, onTokenUsage = { usage = it })

        assertTrue(result.getOrThrow().has("sections"))
        assertEquals(TokenUsage("F", 412300, 500000, false, 1798655400), usage)
    }

    @Test
    fun `usage without a limit`() = runBlocking {
        coEvery { api.getTokenUsage() } returns success(
            json("""{"status":"success","data":{"plan":"E","used_tokens":9,"limit_tokens":null,"remaining_tokens":null,"limit_reached":false,"resets_at":1798655400}}""")
        )
        assertEquals(TokenUsage("E", 9, null, false, 1798655400), repository().getTokenUsage().getOrThrow())
    }

    @Test
    fun `a blocked seat is told apart from usage that can't be read`() = runBlocking {
        fun refused(code: String) = NetworkResponse.ServerError<JsonObject, JsonObject>(json("""{"error":{"code":"$code","message":"m","details":{}}}"""), null)
        coEvery { api.getTokenUsage() } returns refused("scribe_blocked")
        val repository = repository()
        assertEquals(ScribePlanException.Reason.BLOCKED, (repository.getTokenUsage().exceptionOrNull() as ScribePlanException).reason)

        coEvery { api.getTokenUsage() } returns refused("token_usage_unavailable")
        assertTrue(repository.getTokenUsage().exceptionOrNull() !is ScribePlanException)
    }

    @Test
    fun `a failed document says why`() {
        val error = listOf(
            json("""{"type":"error","code":"daily_token_limit_reached","msg":"Not generated","detail":"x","details":{"plan":"F","used_tokens":503120,"limit_tokens":500000,"resets_at":1798655400}}""")
        ).planException()
        assertEquals("Not generated", error?.message)
        assertEquals(1798655400L, error?.usage?.resetsAt)
        assertNull(listOf(json("""{"code":"other","msg":"x"}""")).planException())
    }

    @Test
    fun `the Ask AI trial, started or not`() = runBlocking {
        fun config(trial: String) = success(Gson().fromJson("""{"data":{"ask_ai_trial":$trial}}""", GetConfigResponse::class.java))
        val repository = repository()
        coEvery { api.getUserConfig() } returns config("null")
        assertNull(repository.getAskAiTrial().getOrThrow())
        coEvery { api.getUserConfig() } returns config("""{"started_at":1,"ends_at":2}""")
        assertEquals(AskAiTrial(1, 2), repository.getAskAiTrial().getOrThrow())
    }
}
