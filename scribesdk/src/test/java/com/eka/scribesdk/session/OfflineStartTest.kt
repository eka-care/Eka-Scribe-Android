package com.eka.scribesdk.session

import android.content.Context
import com.eka.scribesdk.api.EkaScribeCallback
import com.eka.scribesdk.api.EkaScribeConfig
import com.eka.scribesdk.api.models.ScribeError
import com.eka.scribesdk.api.models.SessionEvent
import com.eka.scribesdk.api.models.SessionEventName
import com.eka.scribesdk.api.models.SessionState
import com.eka.scribesdk.common.error.ErrorCode
import com.eka.scribesdk.common.logging.Logger
import com.eka.scribesdk.common.util.TimeProvider
import com.eka.scribesdk.common.util.canRecordAudio
import com.eka.scribesdk.data.DataManager
import com.eka.scribesdk.data.local.db.entity.SessionEntity
import com.eka.scribesdk.data.local.db.entity.TransactionStage
import com.eka.scribesdk.pipeline.Pipeline
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Starting and ending a Sessions API recording without internet. */
internal class OfflineStartTest {

    private val context: Context = mockk(relaxed = true)
    private val networkError = TransactionResult.Error("Network error: no host", isNetworkError = true)
    private val events = mutableListOf<SessionEvent>()
    private val callback = mockk<EkaScribeCallback>(relaxed = true).also {
        every { it.onSessionEvent(any()) } answers { events.add(firstArg()) }
    }
    private val tm = mockk<TransactionManager>(relaxed = true)
    private val dm = mockk<DataManager>(relaxed = true)
    private val pipeline = mockk<Pipeline>(relaxed = true)
    private val pipelineFactory = mockk<Pipeline.Factory>(relaxed = true)
    private var stage = TransactionStage.INIT.name
    private var online = false

    @Before
    fun setUp() {
        mockkStatic(::canRecordAudio)
        every { canRecordAudio(any()) } returns true
        coEvery { tm.usesSessionsApi(any()) } returns true
        coEvery { dm.getChunkCount(any()) } returns 3
        coEvery { dm.getSession(any()) } answers {
            SessionEntity(
                sessionId = firstArg(), createdAt = 0, updatedAt = 0,
                state = SessionState.PROCESSING.name, uploadStage = stage, folderName = "241214"
            )
        }
        every { pipelineFactory.create(any(), any(), any(), any(), any()) } returns pipeline
        every { pipeline.voiceActivityFlow } returns emptyFlow()
        every { pipeline.audioQualityFlow } returns emptyFlow()
        every { pipeline.audioFocusFlow } returns emptyFlow()
        every { pipeline.micSilenced } returns MutableStateFlow(false)
    }

    @After
    fun tearDown() {
        SessionManager.OFFLINE_CREATE_RETRY_MS = 15_000L
    }

    private fun manager() = SessionManager(
        ekaScribeConfig = EkaScribeConfig(clientId = "test", networkConfig = mockk()),
        dataManager = dm,
        pipelineFactory = pipelineFactory,
        transactionManager = tm,
        chunkUploader = mockk(relaxed = true),
        timeProvider = object : TimeProvider { override fun nowMillis() = System.currentTimeMillis() },
        logger = NoOpLogger,
        isOnline = { online }
    ).also { it.setCallback(callback) }

    private fun failure(): ScribeError {
        val error = slot<ScribeError>()
        verify(timeout = 2_000) { callback.onSessionFailed(any(), capture(error)) }
        return error.captured
    }

    @Test
    fun `start without network records anyway`() = runTest {
        coEvery { tm.initTransaction(any(), any(), any()) } returns networkError
        val manager = manager()
        var started = ""
        manager.start(context, onStart = { started = it })

        assertEquals(SessionState.RECORDING, manager.currentState)
        assertTrue(started.isNotEmpty())
        verify { pipeline.start() }
        assertTrue(events.any { it.eventName == SessionEventName.SESSION_STARTED_OFFLINE })
        verify(exactly = 0) { callback.onError(any()) }
    }

    @Test
    fun `start refused by the server still fails`() = runTest {
        coEvery { tm.initTransaction(any(), any(), any()) } returns TransactionResult.Error("No free sessions left")
        val manager = manager()
        var error: ScribeError? = null
        manager.start(context, onError = { error = it })

        assertEquals(SessionState.ERROR, manager.currentState)
        assertEquals(ErrorCode.INIT_TRANSACTION_FAILED, error?.code)
        verify(exactly = 0) { pipeline.start() }
    }

    @Test
    fun `legacy flow without network keeps failing at start`() = runTest {
        coEvery { tm.usesSessionsApi(any()) } returns false
        coEvery { tm.initTransaction(any(), any(), any()) } returns networkError
        val manager = manager()
        manager.start(context)

        assertEquals(SessionState.ERROR, manager.currentState)
        verify(exactly = 0) { pipeline.start() }
    }

    @Test
    fun `end while still offline leaves the recording pending upload`() = runTest {
        coEvery { tm.initTransaction(any(), any(), any()) } returns networkError
        val manager = manager()
        manager.start(context)
        manager.stop()

        val error = failure()
        assertEquals(ErrorCode.PENDING_UPLOAD, error.code)
        assertTrue(events.any { it.eventName == SessionEventName.SESSION_PENDING_UPLOAD })
        coVerify(exactly = 0) { tm.retryFailedUploads(any()) }
        coVerify(exactly = 0) { tm.stopTransaction(any()) }
        coVerify(exactly = 0) { tm.cancelSession(any()) }
        assertEquals(SessionState.ERROR, manager.currentState)
    }

    @Test
    fun `end online after offline start creates the session first, then uploads and ends`() = runTest {
        coEvery { tm.initTransaction(any(), any(), any()) } returnsMany listOf(
            networkError, TransactionResult.Success()
        )
        coEvery { tm.retryFailedUploads(any()) } returns true
        coEvery { tm.stopTransaction(any()) } returns TransactionResult.Success()
        coEvery { tm.commitTransaction(any()) } returns TransactionResult.Success()
        val manager = manager()
        manager.start(context)
        online = true
        manager.stop()

        coVerify(timeout = 2_000) { tm.stopTransaction(any()) }
        coVerify(exactly = 2) { tm.initTransaction(any(), any(), any()) }
        coVerify { tm.retryFailedUploads(any()) }
    }

    @Test
    fun `end online after offline start reports a server refusal`() = runTest {
        coEvery { tm.initTransaction(any(), any(), any()) } returnsMany listOf(
            networkError, TransactionResult.Error("No free sessions left")
        )
        val manager = manager()
        manager.start(context)
        online = true
        manager.stop()

        val error = failure()
        assertEquals(ErrorCode.INIT_TRANSACTION_FAILED, error.code)
        assertEquals("No free sessions left", error.message)
        coVerify(exactly = 0) { tm.stopTransaction(any()) }
    }

    @Test
    fun `chunks not uploaded and offline at end leaves it pending, online it is retry exhausted`() = runTest {
        stage = TransactionStage.STOP.name
        coEvery { tm.initTransaction(any(), any(), any()) } returns TransactionResult.Success()
        coEvery { tm.retryFailedUploads(any()) } returns false
        val manager = manager()
        manager.start(context)
        manager.stop()
        assertEquals(ErrorCode.PENDING_UPLOAD, failure().code)

        io.mockk.clearMocks(callback, answers = false)
        online = true
        manager.start(context)
        manager.stop()
        assertEquals(ErrorCode.RETRY_EXHAUSTED, failure().code)
    }

    @Test
    fun `end session network error leaves it pending`() = runTest {
        stage = TransactionStage.STOP.name
        online = true
        coEvery { tm.initTransaction(any(), any(), any()) } returns TransactionResult.Success()
        coEvery { tm.retryFailedUploads(any()) } returns true
        coEvery { tm.stopTransaction(any()) } returns networkError
        val manager = manager()
        manager.start(context)
        manager.stop()

        assertEquals(ErrorCode.PENDING_UPLOAD, failure().code)
    }

    @Test
    fun `back online while recording creates the session and sends the saved chunks`() = runTest {
        SessionManager.OFFLINE_CREATE_RETRY_MS = 50
        coEvery { tm.initTransaction(any(), any(), any()) } returnsMany listOf(
            networkError, TransactionResult.Success()
        )
        val manager = manager()
        manager.start(context)
        online = true

        coVerify(timeout = 2_000) { tm.retryFailedUploads(any()) }
        coVerify(exactly = 2) { tm.initTransaction(any(), any(), any()) }
        assertEquals(SessionState.RECORDING, manager.currentState)
    }

    @Test
    fun `audio left to send at end waits, also when the phone says it is online`() = runTest {
        stage = TransactionStage.STOP.name
        online = true
        coEvery { tm.initTransaction(any(), any(), any()) } returns TransactionResult.Success()
        coEvery { tm.retryFailedUploads(any()) } returns false
        coEvery { tm.hasAudioToSend(any()) } returns true
        val manager = manager()
        manager.start(context)
        manager.stop()

        assertEquals(ErrorCode.PENDING_UPLOAD, failure().code)
        coVerify(exactly = 0) { tm.stopTransaction(any()) }
    }

    @Test
    fun `server down at end after an offline start leaves it pending`() = runTest {
        coEvery { tm.initTransaction(any(), any(), any()) } returnsMany listOf(
            networkError, TransactionResult.Error("Create session failed", isRetryable = true)
        )
        val manager = manager()
        manager.start(context)
        online = true
        manager.stop()

        assertEquals(ErrorCode.PENDING_UPLOAD, failure().code)
    }

    private object NoOpLogger : Logger {
        override fun debug(tag: String, message: String) {}
        override fun info(tag: String, message: String) {}
        override fun warn(tag: String, message: String, throwable: Throwable?) {}
        override fun error(tag: String, message: String, throwable: Throwable?) {}
    }
}
