package com.eka.scribesdk.session

import com.eka.scribesdk.api.models.PendingUploadResult
import com.eka.scribesdk.api.models.SessionState
import com.eka.scribesdk.common.logging.Logger
import com.eka.scribesdk.common.util.TimeProvider
import com.eka.scribesdk.data.DataManager
import com.eka.scribesdk.data.local.db.entity.AudioChunkEntity
import com.eka.scribesdk.data.local.db.entity.SessionEntity
import com.eka.scribesdk.data.local.db.entity.TransactionStage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

internal class PendingUploadsTest {

    private val hour = 60 * 60 * 1000L
    private val now = 100 * hour
    private val sessions = mutableMapOf<String, SessionEntity>()
    private val chunks = mutableMapOf<String, List<AudioChunkEntity>>()
    private val dm = mockk<DataManager>(relaxed = true).also { dm ->
        coEvery { dm.getAllSessions() } answers { sessions.values.toList() }
        coEvery { dm.getSession(any()) } answers { sessions[firstArg()] }
        coEvery { dm.getAllChunks(any()) } answers { chunks[firstArg()].orEmpty() }
        coEvery { dm.updateUploadStage(any(), any()) } answers {
            sessions[firstArg()] = sessions.getValue(firstArg()).copy(uploadStage = secondArg())
        }
        coEvery { dm.updateSessionState(any(), any()) } answers {
            sessions[firstArg()] = sessions.getValue(firstArg()).copy(state = secondArg())
        }
    }
    private val tm = mockk<TransactionManager>(relaxed = true)
    private var signedIn: String? = null
    private val pending = PendingUploads(
        dm, tm, object : TimeProvider { override fun nowMillis() = now }, NoOpLogger, { signedIn }
    )

    private fun session(
        id: String,
        ageHours: Long = 1,
        state: SessionState = SessionState.PROCESSING,
        stage: TransactionStage = TransactionStage.INIT
    ): SessionEntity {
        val session = SessionEntity(
            sessionId = id, createdAt = now - ageHours * hour, updatedAt = 0,
            state = state.name, uploadStage = stage.name
        )
        sessions[id] = session
        val file = File.createTempFile("chunk_$id", ".m4a").apply { deleteOnExit() }
        chunks[id] = listOf(
            AudioChunkEntity(
                chunkId = "${id}_1", sessionId = id, chunkIndex = 0, filePath = file.path,
                fileName = file.name, startTimeMs = 0, endTimeMs = 1000, durationMs = 1000, createdAt = 0
            )
        )
        return session
    }

    @Test
    fun `lists ended recordings waiting to be sent or for their note, not live, done or expired ones`() = runTest {
        session("offline")
        session("created-not-ended", stage = TransactionStage.STOP)
        session("live", state = SessionState.RECORDING)
        session("analyzing", stage = TransactionStage.ANALYZING)
        session("server-failed", stage = TransactionStage.FAILURE)
        session("done", state = SessionState.COMPLETED, stage = TransactionStage.COMPLETED)
        session("old", ageHours = 49)
        session("active")

        val ids = pending.list(activeSessionId = "active").map { it.sessionId }.toSet()

        assertEquals(setOf("offline", "created-not-ended", "analyzing"), ids)
    }

    @Test
    fun `retry from INIT that goes through is ready`() = runTest {
        session("a")
        coEvery { tm.checkAndProgress("a", any(), false) } answers {
            sessions["a"] = sessions.getValue("a").copy(uploadStage = TransactionStage.COMPLETED.name)
            TransactionResult.Success()
        }

        assertEquals(PendingUploadResult.Ready, pending.retry("a"))
        assertEquals(SessionState.COMPLETED.name, sessions.getValue("a").state)
        coVerify(exactly = 0) { tm.checkAndProgress(any(), any(), true) }
    }

    @Test
    fun `retry still offline keeps waiting`() = runTest {
        session("a")
        coEvery { tm.checkAndProgress("a", any(), any()) } returns
            TransactionResult.Error("Network error", isNetworkError = true)

        assertTrue(pending.retry("a") is PendingUploadResult.Waiting)
        assertEquals(SessionState.PROCESSING.name, sessions.getValue("a").state)
    }

    @Test
    fun `server refusing the create fails it with the server message`() = runTest {
        session("a")
        coEvery { tm.checkAndProgress("a", any(), any()) } returns
            TransactionResult.Error("No free sessions left")

        val result = pending.retry("a")

        assertEquals(PendingUploadResult.Failed("No free sessions left"), result)
        assertEquals(SessionState.ERROR.name, sessions.getValue("a").state)
        assertEquals(TransactionStage.FAILURE.name, sessions.getValue("a").uploadStage)
    }

    @Test
    fun `chunks still failing after the create keeps waiting`() = runTest {
        session("a")
        coEvery { tm.checkAndProgress("a", any(), any()) } answers {
            sessions["a"] = sessions.getValue("a").copy(uploadStage = TransactionStage.STOP.name)
            TransactionResult.Error("Not all audio chunks were uploaded.")
        }

        assertTrue(pending.retry("a") is PendingUploadResult.Waiting)
    }

    @Test
    fun `retry after 48 hours expires it and deletes the audio`() = runTest {
        session("a", ageHours = 49)
        val file = File(chunks.getValue("a").single().filePath)

        val result = pending.retry("a")

        assertEquals(PendingUploadResult.Failed(PendingUploads.EXPIRED_MESSAGE, expired = true), result)
        assertFalse(file.exists())
        assertEquals(SessionState.ERROR.name, sessions.getValue("a").state)
        coVerify(exactly = 0) { tm.checkAndProgress(any(), any(), any()) }
    }

    @Test
    fun `expireStale deletes old unsent audio and reports only ended recordings`() = runTest {
        session("old-pending", ageHours = 49)
        session("old-crashed", ageHours = 54, state = SessionState.RECORDING, stage = TransactionStage.STOP)
        session("fresh", ageHours = 47)
        session("old-done", ageHours = 96, state = SessionState.COMPLETED, stage = TransactionStage.COMPLETED)
        val oldFiles = listOf("old-pending", "old-crashed").map { File(chunks.getValue(it).single().filePath) }
        val keptFiles = listOf("fresh", "old-done").map { File(chunks.getValue(it).single().filePath) }

        val expired = pending.expireStale(activeSessionId = null).map { it.sessionId }

        assertEquals(listOf("old-pending"), expired)
        assertTrue(oldFiles.none { it.exists() })
        assertTrue(keptFiles.all { it.exists() })
        assertEquals(SessionState.ERROR.name, sessions.getValue("old-crashed").state)
        assertEquals(SessionState.PROCESSING.name, sessions.getValue("fresh").state)
    }

    @Test
    fun `a recording is only listed for and sent by the doctor who made it`() = runTest {
        session("riya")
        sessions["riya"] = sessions.getValue("riya").copy(ownerId = "doctor-a")
        coEvery { tm.checkAndProgress("riya", any(), any()) } returns TransactionResult.Success()

        for (other in listOf("doctor-b", null)) {
            signedIn = other
            assertTrue(pending.list(null).isEmpty())
            assertTrue(pending.retry("riya") is PendingUploadResult.Waiting)
        }
        coVerify(exactly = 0) { tm.checkAndProgress(any(), any(), any()) }

        signedIn = "doctor-a"
        assertEquals(listOf("riya"), pending.list(null).map { it.sessionId })
        assertEquals(PendingUploadResult.Ready, pending.retry("riya"))
    }

    @Test
    fun `a server that is down at the create keeps the recording waiting`() = runTest {
        session("a")
        coEvery { tm.checkAndProgress("a", any(), any()) } returns
            TransactionResult.Error("Create session failed", isRetryable = true)

        assertTrue(pending.retry("a") is PendingUploadResult.Waiting)
        assertEquals(listOf("a"), pending.list(null).map { it.sessionId })
    }

    private object NoOpLogger : Logger {
        override fun debug(tag: String, message: String) {}
        override fun info(tag: String, message: String) {}
        override fun warn(tag: String, message: String, throwable: Throwable?) {}
        override fun error(tag: String, message: String, throwable: Throwable?) {}
    }
}
