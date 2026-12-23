package com.eka.scribesdk.session

import com.eka.scribesdk.api.models.PendingUploadResult
import com.eka.scribesdk.api.models.SessionState
import com.eka.scribesdk.common.logging.Logger
import com.eka.scribesdk.common.util.TimeProvider
import com.eka.scribesdk.data.DataManager
import com.eka.scribesdk.data.local.db.entity.SessionEntity
import com.eka.scribesdk.data.local.db.entity.TransactionStage
import com.eka.scribesdk.data.local.db.entity.belongsTo
import java.io.File

/**
 * Recordings that ended without internet (or started without it) and wait on the phone to be
 * sent. They are retried until [maxAgeMs] after they were created; then they fail and their
 * audio is deleted.
 */
internal class PendingUploads(
    private val dataManager: DataManager,
    private val transactionManager: TransactionManager,
    private val timeProvider: TimeProvider,
    private val logger: Logger,
    /** The user signed in now, see [com.eka.scribesdk.api.EkaScribeConfig.ownerId]. */
    private val ownerId: () -> String? = { null },
    private val maxAgeMs: Long = MAX_AGE_MS
) {
    companion object {
        private const val TAG = "PendingUploads"
        const val MAX_AGE_MS = 48 * 60 * 60 * 1000L
        const val EXPIRED_MESSAGE =
            "The recording could not be uploaded within 48 hours and was deleted."

        /** Not yet ended on the server: created (STOP/COMMIT) or not even created (INIT). */
        private val WAITING_STAGES = setOf(
            TransactionStage.INIT.name,
            TransactionStage.STOP.name,
            TransactionStage.COMMIT.name
        )
    }

    /**
     * Ended by the doctor (PROCESSING), younger than [maxAgeMs]: audio not sent yet, or sent and
     * ended but the note not fetched (ANALYZING, e.g. the network dropped while waiting for it).
     */
    suspend fun list(activeSessionId: String?): List<SessionEntity> {
        val owner = ownerId()
        return dataManager.getAllSessions().filter {
            it.sessionId != activeSessionId && it.belongsTo(owner) &&
                it.state == SessionState.PROCESSING.name &&
                !isExpired(it) &&
                (it.uploadStage == TransactionStage.ANALYZING.name ||
                    (it.uploadStage in WAITING_STAGES && dataManager.getAllChunks(it.sessionId).isNotEmpty()))
        }
    }

    /** Sends a pending recording again: create (if needed), upload, end, wait for the note. */
    suspend fun retry(sessionId: String): PendingUploadResult {
        val session = dataManager.getSession(sessionId)
            ?: return PendingUploadResult.Failed("Session not found")
        // Sent with the login of whoever is signed in: another user's recording would end up in their account
        if (!session.belongsTo(ownerId())) return PendingUploadResult.Waiting("Recorded by another user")
        when (session.uploadStage) {
            TransactionStage.COMPLETED.name -> return PendingUploadResult.Ready
            TransactionStage.FAILURE.name, TransactionStage.ERROR.name ->
                return PendingUploadResult.Failed("Processing failed")
        }
        if (isExpired(session)) {
            expire(session)
            return PendingUploadResult.Failed(EXPIRED_MESSAGE, expired = true)
        }

        // Never force: a note made from part of the audio is worse than waiting for the rest
        val result = transactionManager.checkAndProgress(sessionId, force = false)
        val stage = dataManager.getSession(sessionId)?.uploadStage
        return when {
            stage == TransactionStage.FAILURE.name -> PendingUploadResult.Failed(
                (result as? TransactionResult.Error)?.message ?: "Processing failed"
            )

            result is TransactionResult.Success -> {
                dataManager.updateSessionState(sessionId, SessionState.COMPLETED.name)
                PendingUploadResult.Ready
            }

            // The server refused to create it (e.g. no plan or free sessions left). A server that is
            // down or busy didn't: the recording keeps waiting
            result is TransactionResult.Error && !result.isNetworkError && !result.isRetryable &&
                stage == TransactionStage.INIT.name -> {
                logger.warn(TAG, "Server refused pending session $sessionId: ${result.message}")
                dataManager.updateUploadStage(sessionId, TransactionStage.FAILURE.name)
                dataManager.updateSessionState(sessionId, SessionState.ERROR.name)
                PendingUploadResult.Failed(result.message)
            }

            else -> PendingUploadResult.Waiting((result as? TransactionResult.Error)?.message ?: "")
        }
    }

    /**
     * Fails recordings that were never sent within [maxAgeMs] and deletes their audio files.
     * Returns the ones the signed-in doctor had ended (pending uploads), to tell them.
     */
    suspend fun expireStale(activeSessionId: String?): List<SessionEntity> {
        val unsent = setOf(
            SessionState.RECORDING.name, SessionState.PAUSED.name, SessionState.PROCESSING.name
        )
        return dataManager.getAllSessions()
            .filter {
                it.sessionId != activeSessionId && it.state in unsent &&
                    it.uploadStage in WAITING_STAGES && isExpired(it)
            }
            .onEach { expire(it) }
            .filter { it.state == SessionState.PROCESSING.name && it.belongsTo(ownerId()) }
    }

    private suspend fun expire(session: SessionEntity) {
        dataManager.getAllChunks(session.sessionId).forEach { File(it.filePath).delete() }
        dataManager.updateUploadStage(session.sessionId, TransactionStage.FAILURE.name)
        dataManager.updateSessionState(session.sessionId, SessionState.ERROR.name)
        logger.warn(TAG, "Pending recording expired, audio deleted: ${session.sessionId}")
    }

    private fun isExpired(session: SessionEntity) =
        timeProvider.nowMillis() - session.createdAt > maxAgeMs
}
