package com.eka.scribesdk.session

import com.eka.scribesdk.BuildConfig
import com.eka.scribesdk.api.models.EventType
import com.eka.scribesdk.api.models.PatientDetail
import com.eka.scribesdk.api.models.SessionConfig
import com.eka.scribesdk.api.models.SessionEvent
import com.eka.scribesdk.api.models.SessionEventName
import com.eka.scribesdk.common.logging.Logger
import com.eka.scribesdk.common.util.isTemporaryError
import com.eka.scribesdk.data.DataManager
import com.eka.scribesdk.data.local.db.entity.TransactionStage
import com.eka.scribesdk.data.remote.models.requests.CreateSessionRequest
import com.eka.scribesdk.data.remote.models.requests.EndSessionRequest
import com.eka.scribesdk.data.remote.models.requests.PatchSessionRequest
import com.eka.scribesdk.data.remote.models.responses.ResultStatus
import com.eka.scribesdk.data.remote.models.responses.ScribeResultResponse
import com.eka.scribesdk.data.remote.models.responses.readableMessage
import com.eka.scribesdk.data.remote.services.SessionsApiService
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.haroldadmin.cnradapter.NetworkResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.util.concurrent.ConcurrentHashMap

/**
 * Session lifecycle on the EkaScribe Sessions API (`/voice/v1/sessions`):
 * create -> (chunks via SessionsChunkUploader; PATCH session_mode in the background) -> end.
 *
 * Maps onto the existing [TransactionStage] machine so recovery works unchanged:
 * INIT --create--> STOP --end--> COMMIT --(no API)--> ANALYZING --GET /sessions--> COMPLETED.
 */
internal class SessionsApiFlow(
    private val apiService: SessionsApiService,
    private val dataManager: DataManager,
    private val flavour: String,
    private val logger: Logger,
    private val resultFetcher: SessionsResultFetcher? = null,
    /** Host app version, saved on the session so we know which app build recorded it. */
    private val appVersion: String? = null,
    /** Runs the session_mode PATCH, so recording doesn't wait for it. */
    private val backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Reports the session_mode and audio_duration PATCH outcomes to the host app's onSessionEvent. */
    private val onEvent: ((SessionEvent) -> Unit)? = null
) {
    companion object {
        private const val TAG = "SessionsApiFlow"
        private const val UPLOAD_TYPE_CHUNKED = "chunked"
        private const val MAX_TEMPLATES = 2
        private const val AUTO_DETECT = "auto_detect"
        private const val STATUS_CANCELLED = "cancelled"
        private const val USER_STATUS_RECORDING_STARTED = "recording_started"
        private const val AUDIO_DURATION = "audio_duration"
        private const val VISIT_ID = "visit_id"

        private const val APPOINTMENT_ID = "a_id"
        private const val SOURCE_EMR = "emr"
        private const val SOURCE_SCRIBE = "scribe"

        // Same cadence as the web client: every 2s; give up after 2 minutes
        private const val POLL_INTERVAL_MS = 2_000L
        private const val POLL_TIMEOUT_MS = 120_000L
        private const val POLL_MAX_ATTEMPTS = (POLL_TIMEOUT_MS / POLL_INTERVAL_MS).toInt()
        private val USABLE_STATES = setOf(ResultStatus.SUCCESS, ResultStatus.PARTIAL_COMPLETED)
    }

    // Default Gson drops null fields, so optional values are omitted from request bodies
    private val gson = Gson()

    /** The session_mode PATCH sent at create; End waits for it. */
    private class ModePatch(val request: PatchSessionRequest, val result: Deferred<TransactionResult>)

    private val modePatches = ConcurrentHashMap<String, ModePatch>()

    /**
     * Patients set with [updatePatientDetails] while the session may not exist on the server yet.
     * createSession sends the latest one, and the PATCH after create carries it too, so an update
     * made while create is in flight is not lost.
     */
    private val pendingPatients = ConcurrentHashMap<String, PatientDetail>()

    /** `POST /sessions`; `PATCH session_mode` follows in the background. On success the stage moves to STOP. */
    suspend fun createSession(sessionId: String, sessionConfig: SessionConfig): TransactionResult {
        val appointmentId = (sessionConfig.additionalData?.get(APPOINTMENT_ID) as? String)?.takeIf { it.isNotBlank() }
        val request = CreateSessionRequest(
            uploadType = UPLOAD_TYPE_CHUNKED,
            sessionId = sessionId,
            templates = toTemplateIds(sessionConfig),
            model = sessionConfig.modelType,
            languageHint = toLanguageHint(sessionConfig.languages),
            source = if (appointmentId != null) SOURCE_EMR else SOURCE_SCRIBE,
            sourceId = appointmentId ?: sessionId,
            patientDetails = toPatientDetails(pendingPatients[sessionId] ?: sessionConfig.patientDetails),
            additionalData = toAdditionalData(sessionConfig)
        )

        when (val response = apiService.createSession(request.toJson())) {
            is NetworkResponse.Success -> {
                val serverSessionId = response.body.sessionId
                if (!serverSessionId.isNullOrBlank() && serverSessionId != sessionId) {
                    // The local DB is keyed by our id; continuing would upload to the wrong session
                    logger.error(TAG, "Server returned a different session id: $serverSessionId (sent $sessionId)")
                    return TransactionResult.Error("Server returned a different session id")
                }
                logger.info(
                    TAG,
                    "Session created: $sessionId, storage=${response.body.storageProvider}, expires=${response.body.expiresAt}"
                )
            }

            is NetworkResponse.ServerError -> {
                // 409: already created by an earlier attempt (e.g. recovery after a crash) — continue
                if (response.code == 409) {
                    logger.info(TAG, "Session already exists, continuing: $sessionId")
                } else {
                    val message = response.body.readableMessage("Create session failed")
                    logger.error(TAG, "Create session server error ${response.code}: $sessionId - $message")
                    return TransactionResult.Error(message, isRetryable = isTemporaryError(response.code))
                }
            }

            is NetworkResponse.NetworkError -> {
                logger.error(TAG, "Create session network error: $sessionId", response.error)
                return TransactionResult.Error("Network error: ${response.error.message}", isNetworkError = true)
            }

            is NetworkResponse.UnknownError -> {
                // Not a reply from our server (e.g. a Wi-Fi login page): it refused nothing
                logger.error(TAG, "Create session unknown error: $sessionId", response.error)
                return TransactionResult.Error("Unknown error: ${response.error.message}", isRetryable = true)
            }
        }

        dataManager.updateUploadStage(sessionId, TransactionStage.STOP.name)

        // session_mode is not part of the create body; it can only be set by PATCH before end.
        // Sent in the background so recording starts after one call; endSession waits for it.
        // user_status = recording_started as the web sends it, so a session that never reaches
        // End shows on web as "recording started" (recommit offered), not as a fresh session
        // Read after the stage moved to STOP: an updatePatientDetails that saw INIT is picked up here
        val pendingPatient = pendingPatients[sessionId]
        val modeRequest = PatchSessionRequest(
            sessionMode = sessionConfig.mode,
            userStatus = USER_STATUS_RECORDING_STARTED,
            patientDetails = pendingPatient?.let { toPatientDetails(it) },
            additionalData = pendingPatient?.visitId?.takeIf { it.isNotBlank() }
                ?.let { toAdditionalData(sessionConfig) + (VISIT_ID to it) }
        )
        modePatches[sessionId] = ModePatch(
            modeRequest,
            backgroundScope.async { patchSessionMode(sessionId, modeRequest, retry = false) }
        )
        return TransactionResult.Success()
    }

    /**
     * `additional_data.audio_duration` (seconds), as the web sends after End, so web can show the
     * recording length. The PATCH replaces additional_data, so everything saved at create goes with
     * it. Best effort: failures are only logged.
     */
    private suspend fun reportAudioDuration(sessionId: String) {
        try {
            val seconds = recordedSeconds(sessionId) ?: return
            val result = patchSession(
                sessionId,
                PatchSessionRequest(additionalData = savedAdditionalData(sessionId) + (AUDIO_DURATION to seconds))
            )
            if (result is TransactionResult.Error) {
                logger.warn(TAG, "audio_duration not saved for $sessionId: ${result.message}")
                report(
                    sessionId, SessionEventName.UPDATE_AUDIO_DURATION_FAILED, EventType.ERROR,
                    "Update audio duration failed: ${result.message}",
                    mapOf("durationSeconds" to seconds.toString(), "error" to result.message)
                )
            } else {
                report(
                    sessionId, SessionEventName.UPDATE_AUDIO_DURATION_SUCCESS, EventType.SUCCESS,
                    "Audio duration updated",
                    mapOf("durationSeconds" to seconds.toString())
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(TAG, "audio_duration not saved for $sessionId", e)
            report(
                sessionId, SessionEventName.UPDATE_AUDIO_DURATION_FAILED, EventType.ERROR,
                "Update audio duration failed: ${e.message}",
                mapOf("error" to (e.message ?: "unknown"))
            )
        }
    }

    private suspend fun recordedSeconds(sessionId: String): Long? =
        dataManager.getAllChunks(sessionId).sumOf { it.durationMs }.takeIf { it > 0 }?.let { (it + 500) / 1000 }

    /** What create sent in additional_data, from the session saved on this device. */
    private suspend fun savedAdditionalData(sessionId: String): Map<String, Any> =
        deserializeSessionConfig(dataManager.getSession(sessionId)?.sessionMetadata, logger)
            ?.let { toAdditionalData(it) }.orEmpty()

    /** `POST /sessions/{id}/end`. Starts server-side processing; the stage moves to COMMIT. */
    suspend fun endSession(sessionId: String): TransactionResult {
        // session_mode must be set before End: wait for the PATCH, resend once if it failed
        modePatches[sessionId]?.let { pending ->
            if (pending.result.await() is TransactionResult.Error) {
                val retry = patchSessionMode(sessionId, pending.request, retry = true)
                if (retry is TransactionResult.Error) return retry // End is retried later, mode first
            }
            modePatches.remove(sessionId)
            // The create body and its PATCH carried any patient set before the session existed
            pendingPatients.remove(sessionId)
        }

        val uploadedCount = dataManager.getUploadedChunks(sessionId).size
        val request = EndSessionRequest(audioFilesSent = uploadedCount)

        return when (val response = apiService.endSession(sessionId, request.toJson())) {
            is NetworkResponse.Success -> {
                dataManager.updateUploadStage(sessionId, TransactionStage.COMMIT.name)
                logger.info(
                    TAG,
                    "Session ended: $sessionId, sent=$uploadedCount, received=${response.body.audioFilesReceived}"
                )
                reportAudioDuration(sessionId)
                TransactionResult.Success()
            }

            is NetworkResponse.ServerError -> {
                val message = response.body.readableMessage("End session failed")
                // 400 "session already ended": an earlier end call succeeded (e.g. before a crash)
                if (response.code == 400 && message.contains("ended", ignoreCase = true)) {
                    dataManager.updateUploadStage(sessionId, TransactionStage.COMMIT.name)
                    logger.info(TAG, "Session already ended, continuing: $sessionId")
                    TransactionResult.Success()
                } else {
                    logger.error(TAG, "End session server error ${response.code}: $sessionId - $message")
                    TransactionResult.Error(message)
                }
            }

            is NetworkResponse.NetworkError -> {
                logger.error(TAG, "End session network error: $sessionId", response.error)
                TransactionResult.Error("Network error: ${response.error.message}", isNetworkError = true)
            }

            is NetworkResponse.UnknownError -> {
                logger.error(TAG, "End session unknown error: $sessionId", response.error)
                TransactionResult.Error("Unknown error: ${response.error.message}")
            }
        }
    }

    /**
     * Polls `GET /sessions/{id}` until processing finishes. 200 and 206 both complete the session
     * (206 = some templates failed); 410 means it expired. Moves the stage to COMPLETED or FAILURE.
     */
    suspend fun pollResult(sessionId: String): TransactionPollResult {
        val fetcher = resultFetcher
            ?: return TransactionPollResult.Failed("Sessions API result fetcher not configured")

        return when (val state = fetcher.poll(sessionId, POLL_MAX_ATTEMPTS, POLL_INTERVAL_MS)) {
            is SessionFetchState.Done -> {
                if (state.result.hasUsableOutput()) {
                    dataManager.updateUploadStage(sessionId, TransactionStage.COMPLETED.name)
                    logger.info(TAG, "Result ready: $sessionId (partial=${state.partial})")
                    TransactionPollResult.Success(state.result)
                } else {
                    dataManager.updateUploadStage(sessionId, TransactionStage.FAILURE.name)
                    logger.warn(TAG, "Session finished without usable output: $sessionId")
                    TransactionPollResult.Failed("Processing finished without any output")
                }
            }

            is SessionFetchState.Expired -> {
                dataManager.updateUploadStage(sessionId, TransactionStage.FAILURE.name)
                logger.warn(TAG, "Session expired: $sessionId")
                TransactionPollResult.Failed("Session expired before processing")
            }

            is SessionFetchState.Error -> {
                logger.error(TAG, "Result fetch failed: $sessionId - ${state.message}")
                // The server failed the session (or refused the id): final, unlike a network error
                if (!state.retryable) dataManager.updateUploadStage(sessionId, TransactionStage.FAILURE.name)
                TransactionPollResult.Failed(state.message)
            }

            // poll() never returns Processing; null means it timed out
            SessionFetchState.Processing, null -> TransactionPollResult.Timeout
        }
    }

    private fun ScribeResultResponse.hasUsableOutput(): Boolean {
        val results = data?.templateResults ?: return false
        return !results.transcript.isNullOrEmpty() ||
            results.custom.orEmpty().any { it?.status in USABLE_STATES } ||
            results.integration.orEmpty().any { it?.status in USABLE_STATES }
    }

    /**
     * Sets or replaces the session's patient (`PATCH /sessions/{id}` with patient_details), e.g. a
     * patient picked during or after a recording started without one. An empty [PatientDetail]
     * removes the patient.
     *
     * Before the session exists on the server (stage INIT: create not done yet, offline, or
     * pending recovery) the patient is kept and sent by createSession / its follow-up PATCH.
     *
     * The visit id is only sent for a session recorded on this device: the PATCH replaces
     * additional_data, and the other keys of a session from elsewhere aren't known here.
     */
    suspend fun updatePatientDetails(sessionId: String, patient: PatientDetail): TransactionResult {
        // Empty patient = clear it, sent as patient_details: {} like the web SDK's remove
        val details = toPatientDetails(patient) ?: emptyMap()

        // Order matters: record first, then read the stage (createSession does the reverse)
        pendingPatients[sessionId] = patient
        val stage = dataManager.getSession(sessionId)?.uploadStage
        if (stage == TransactionStage.INIT.name) {
            logger.info(TAG, "Patient for $sessionId kept until the session is created")
            return TransactionResult.Success()
        }

        val result = patchSession(
            sessionId,
            PatchSessionRequest(
                patientDetails = details,
                additionalData = patient.visitId?.takeIf { it.isNotBlank() && stage != null }?.let { visitId ->
                    buildMap {
                        putAll(savedAdditionalData(sessionId))
                        put(VISIT_ID, visitId)
                        // Already saved once the session has ended
                        if (stage != TransactionStage.STOP.name) recordedSeconds(sessionId)?.let { put(AUDIO_DURATION, it) }
                    }
                }
            )
        )
        if (result is TransactionResult.Success) pendingPatients.remove(sessionId, patient)
        return result
    }

    /** Marks the session cancelled on the server. Best effort: failures are only logged. */
    suspend fun cancelSession(sessionId: String) {
        val result = patchSession(
            sessionId,
            PatchSessionRequest(userStatus = STATUS_CANCELLED, processingStatus = STATUS_CANCELLED)
        )
        if (result is TransactionResult.Error) {
            logger.warn(TAG, "Cancel session failed (ignored): $sessionId - ${result.message}")
        }
    }

    /** The session_mode PATCH, reported to the host app. [retry] marks the resend made just before End. */
    private suspend fun patchSessionMode(
        sessionId: String,
        request: PatchSessionRequest,
        retry: Boolean
    ): TransactionResult {
        val result = patchSession(sessionId, request)
        val metadata = buildMap<String, String> {
            request.sessionMode?.let { put("mode", it) }
            put("retry", retry.toString())
            if (result is TransactionResult.Error) put("error", result.message)
        }
        if (result is TransactionResult.Error) {
            report(
                sessionId, SessionEventName.UPDATE_SESSION_MODE_FAILED, EventType.ERROR,
                "Update session mode failed: ${result.message}", metadata
            )
        } else {
            report(
                sessionId, SessionEventName.UPDATE_SESSION_MODE_SUCCESS, EventType.SUCCESS,
                "Session mode updated", metadata
            )
        }
        return result
    }

    /** A host app callback that throws must never break the session flow (or fail End's await). */
    private fun report(
        sessionId: String,
        name: SessionEventName,
        type: EventType,
        message: String,
        metadata: Map<String, String> = emptyMap()
    ) {
        val sink = onEvent ?: return
        try {
            sink(SessionEvent(sessionId, name, type, message, metadata))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(TAG, "Event listener threw for $name", e)
        }
    }

    private suspend fun patchSession(sessionId: String, request: PatchSessionRequest): TransactionResult {
        return when (val response = apiService.patchSession(sessionId, request.toJson())) {
            is NetworkResponse.Success -> TransactionResult.Success()
            is NetworkResponse.ServerError -> {
                val message = response.body.readableMessage("Update session failed")
                logger.error(TAG, "Patch session server error ${response.code}: $sessionId - $message")
                TransactionResult.Error(message)
            }

            is NetworkResponse.NetworkError -> {
                logger.error(TAG, "Patch session network error: $sessionId", response.error)
                TransactionResult.Error("Network error: ${response.error.message}", isNetworkError = true)
            }

            is NetworkResponse.UnknownError -> {
                logger.error(TAG, "Patch session unknown error: $sessionId", response.error)
                TransactionResult.Error("Unknown error: ${response.error.message}")
            }
        }
    }

    private fun Any.toJson(): JsonObject = gson.toJsonTree(this).asJsonObject

    /** Template IDs, capped at the documented max of 2. */
    private fun toTemplateIds(sessionConfig: SessionConfig): List<String>? {
        val ids = sessionConfig.outputTemplates
            ?.map { it.templateId.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            .orEmpty()
        if (ids.size > MAX_TEMPLATES) {
            logger.warn(TAG, "Sessions API allows $MAX_TEMPLATES templates, dropping: ${ids.drop(MAX_TEMPLATES)}")
        }
        return ids.take(MAX_TEMPLATES).ifEmpty { null }
    }

    /** ISO 639-1 codes as documented: "en-IN" -> "en", "hi" -> "hi"; "auto_detect" is kept. */
    private fun toLanguageHint(languages: List<String>): List<String>? =
        languages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map {
                if (it.equals(AUTO_DETECT, ignoreCase = true)) {
                    AUTO_DETECT
                } else {
                    it.substringBefore('-').substringBefore('_').lowercase()
                }
            }
            .distinct()
            .ifEmpty { null }

    /** Same keys the web client sends; `oid` is indexed by the server. */
    private fun toPatientDetails(patient: PatientDetail?): Map<String, Any>? {
        if (patient == null) return null
        return buildMap<String, Any> {
            patient.patientId?.takeIf { it.isNotBlank() }?.let { put("oid", it) }
            patient.name?.takeIf { it.isNotBlank() }?.let { put("name", it) }
            patient.age?.let { put("age", it.toString()) }
            patient.biologicalSex?.takeIf { it.isNotBlank() }?.let { put("gender", it) }
            // A number, as web sends it
            patient.mobile?.takeIf { number -> number.none { it.isLetter() } }
                ?.filter { it.isDigit() }?.toLongOrNull()?.takeIf { it > 0 }?.let { put("mobile", it) }
        }.ifEmpty { null }
    }

    /** Fields with no first-class slot in the create body travel in additional_data. */
    private fun toAdditionalData(sessionConfig: SessionConfig): Map<String, Any> =
        buildMap<String, Any> {
            putAll(sessionConfig.additionalData.orEmpty().filterValues { (it as? String)?.isBlank() != true })
            put("_flavour", flavour)
            put("sdk_version", BuildConfig.SDK_VERSION_NAME)
            appVersion?.takeIf { it.isNotBlank() }?.let { put("app_version", it) }
            sessionConfig.speciality?.takeIf { it.isNotBlank() }?.let { put("speciality", it) }
            sessionConfig.section?.takeIf { it.isNotBlank() }?.let { put("section", it) }
            sessionConfig.patientDetails?.visitId?.takeIf { it.isNotBlank() }?.let { put("visit_id", it) }
        }
}
