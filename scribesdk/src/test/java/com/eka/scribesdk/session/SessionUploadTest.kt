package com.eka.scribesdk.session

import com.eka.scribesdk.common.logging.NoOpLogger
import com.eka.scribesdk.data.DataManager
import com.eka.scribesdk.data.local.db.entity.ApiFlow
import com.eka.scribesdk.data.local.db.entity.AudioChunkEntity
import com.eka.scribesdk.data.local.db.entity.SessionEntity
import com.eka.scribesdk.data.local.db.entity.TransactionStage
import com.eka.scribesdk.data.local.db.entity.UploadState
import com.eka.scribesdk.data.remote.models.responses.SessionsErrorResponse
import com.eka.scribesdk.data.remote.services.SessionsApiService
import com.eka.scribesdk.data.remote.upload.ChunkUploader
import com.eka.scribesdk.data.remote.upload.UploadMetadata
import com.eka.scribesdk.data.remote.upload.UploadResult
import com.google.gson.JsonObject
import com.haroldadmin.cnradapter.NetworkResponse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Sending a Sessions API recording's audio: one upload at a time, and never a note from part of it. */
internal class SessionUploadTest {

    private val id = "a-1"
    private var stage = TransactionStage.STOP.name
    private val chunks = ConcurrentHashMap<String, AudioChunkEntity>()
    private val dm = mockk<DataManager>(relaxed = true).also { dm ->
        coEvery { dm.getSession(id) } answers {
            SessionEntity(
                sessionId = id, createdAt = 0, updatedAt = 0, state = "PROCESSING", uploadStage = stage,
                apiFlow = ApiFlow.SESSIONS_V1,
                sessionMetadata = """{"mode":"dictation","model_type":"pro","s3_url":""}"""
            )
        }
        coEvery { dm.getAllChunks(id) } answers { chunks.values.sortedBy { it.chunkIndex } }
        coEvery { dm.getUploadedChunks(id) } answers { chunks.values.filter { it.uploadState == "SUCCESS" } }
        coEvery { dm.areAllChunksUploaded(id) } answers { chunks.values.all { it.uploadState == "SUCCESS" } }
        coEvery { dm.markUploaded(any()) } answers { mark(firstArg(), UploadState.SUCCESS) }
        coEvery { dm.markFailed(any()) } answers { mark(firstArg(), UploadState.FAILED) }
    }
    private val api = mockk<SessionsApiService>(relaxed = true).also {
        coEvery { it.endSession(any(), any()) } returns error(500)
    }

    private fun mark(chunkId: String, state: UploadState) {
        chunks.computeIfPresent(chunkId) { _, c -> c.copy(uploadState = state.name) }
    }

    private fun <T> error(code: Int): NetworkResponse<T, SessionsErrorResponse> = NetworkResponse.ServerError(
        null, Response.error<Any>(code, "{}".toResponseBody("application/json".toMediaType()))
    )

    private fun record(count: Int) = repeat(count) { i ->
        val file = File.createTempFile("chunk", ".mp3").apply { deleteOnExit() }
        chunks["c$i"] = AudioChunkEntity(
            chunkId = "c$i", sessionId = id, chunkIndex = i, filePath = file.path, fileName = file.name,
            startTimeMs = 0, endTimeMs = 1000, durationMs = 1000, uploadState = "FAILED", createdAt = 0
        )
    }

    private fun manager(upload: suspend (UploadMetadata) -> UploadResult) = TransactionManager(
        apiService = mockk(relaxed = true), dataManager = dm,
        chunkUploader = object : ChunkUploader {
            override suspend fun upload(file: File, metadata: UploadMetadata) = upload(metadata)
        },
        bucketName = "b", maxUploadRetries = 2, pollMaxRetries = 1, pollDelayMs = 0, logger = NoOpLogger(),
        sessionsApiFlow = SessionsApiFlow(api, dm, "android", NoOpLogger()), useSessionsApi = true
    )

    @Test
    fun `back online during the visit and End at once upload each chunk once, one at a time`() = runBlocking {
        record(20)
        val running = AtomicInteger()
        val most = AtomicInteger()
        val sent = ConcurrentHashMap<String, AtomicInteger>()
        val manager = manager {
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            sent.getOrPut(it.chunkId) { AtomicInteger() }.incrementAndGet()
            delay(5)
            running.decrementAndGet()
            UploadResult.Success("u")
        }

        val results = List(2) { async(Dispatchers.IO) { manager.retryFailedUploads(id) } }.awaitAll()

        assertEquals(listOf(true, true), results)
        assertEquals(1, most.get())
        assertTrue(sent.size == 20 && sent.values.all { it.get() == 1 })
    }

    @Test
    fun `force waits for audio that can still be sent`() = runBlocking {
        record(3)
        val manager = manager {
            if (it.chunkIndex == 1) UploadResult.Failure("timeout", isRetryable = true) else UploadResult.Success("u")
        }

        val result = manager.checkAndProgress(id, force = true) as TransactionResult.Error

        assertTrue(result.isRetryable)
        coVerify(exactly = 0) { api.endSession(any(), any()) }
    }

    @Test
    fun `force leaves out only audio the server refused`() = runBlocking {
        record(3)
        var body: JsonObject? = null
        coEvery { api.endSession(any(), any()) } answers { body = secondArg(); error(500) }
        val manager = manager {
            if (it.chunkIndex == 1) UploadResult.Failure("too large", isRetryable = false) else UploadResult.Success("u")
        }

        assertFalse(manager.retryFailedUploads(id))
        assertFalse(manager.hasAudioToSend(id))
        manager.checkAndProgress(id, force = true)

        assertEquals(2, body?.get("audio_files_sent")?.asInt)
    }

    @Test
    fun `create fails for good only when the server refuses it`() = runBlocking {
        stage = TransactionStage.INIT.name
        val manager = manager { UploadResult.Success("u") }
        for ((code, temporary) in mapOf(500 to true, 503 to true, 429 to true, 401 to true, 402 to false, 403 to false)) {
            coEvery { api.createSession(any()) } returns error(code)
            assertEquals("HTTP $code", temporary, (manager.checkAndProgress(id) as TransactionResult.Error).isRetryable)
        }
    }
}
