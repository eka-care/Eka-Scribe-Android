package com.eka.scribesdk.session

import android.content.Context
import com.eka.scribesdk.api.EkaScribeCallback
import com.eka.scribesdk.api.EkaScribeConfig
import com.eka.scribesdk.api.models.AudioQualityMetrics
import com.eka.scribesdk.api.models.EventType
import com.eka.scribesdk.api.models.ScribeError
import com.eka.scribesdk.api.models.SessionConfig
import com.eka.scribesdk.api.models.SessionEventName
import com.eka.scribesdk.api.models.SessionState
import com.eka.scribesdk.api.models.VoiceActivityData
import com.eka.scribesdk.common.error.ErrorCode
import com.eka.scribesdk.common.error.ScribeException
import com.eka.scribesdk.common.logging.Logger
import com.eka.scribesdk.common.util.IdGenerator
import com.eka.scribesdk.common.util.TimeProvider
import com.eka.scribesdk.common.util.canRecordAudio
import com.eka.scribesdk.data.DataManager
import com.eka.scribesdk.data.local.db.entity.ApiFlow
import com.eka.scribesdk.data.local.db.entity.SessionEntity
import com.eka.scribesdk.data.local.db.entity.TransactionStage
import com.eka.scribesdk.data.remote.models.requests.InitTransactionRequest
import com.eka.scribesdk.data.remote.models.requests.OutputFormatTemplate
import com.eka.scribesdk.data.remote.models.requests.PatientDetails
import com.eka.scribesdk.data.remote.models.responses.toOutputTemplatesResult
import com.eka.scribesdk.data.remote.models.responses.toSessionResult
import com.eka.scribesdk.data.remote.models.responses.toTranscriptResult
import com.eka.scribesdk.data.remote.upload.ChunkUploader
import com.eka.scribesdk.data.remote.upload.UploadMetadata
import com.eka.scribesdk.data.remote.upload.UploadResult
import com.eka.scribesdk.pipeline.FullAudioResult
import com.eka.scribesdk.pipeline.Pipeline
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal class SessionManager(
    private val ekaScribeConfig: EkaScribeConfig,
    private val dataManager: DataManager,
    private val pipelineFactory: Pipeline.Factory,
    private val transactionManager: TransactionManager,
    private val chunkUploader: ChunkUploader,
    private val timeProvider: TimeProvider,
    private val logger: Logger,
    /** Whether the phone is online now; decides if a failed End waits for the network. */
    private val isOnline: () -> Boolean = { true }
) {
    companion object {
        private const val TAG = "SessionManager"
        /** While recording offline, how often to try creating the session on the server. */
        internal var OFFLINE_CREATE_RETRY_MS = 15_000L
        internal const val PENDING_UPLOAD_MESSAGE =
            "Couldn't upload now. The recording is saved and will upload when you're back online."
        private val deferredUploadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    private val _stateFlow = MutableStateFlow(SessionState.IDLE)
    val stateFlow: StateFlow<SessionState> = _stateFlow.asStateFlow()

    // Stable shared flows that survive pipeline lifecycle
    private val _voiceActivityFlow =
        MutableSharedFlow<VoiceActivityData>(replay = 1, extraBufferCapacity = 640)
    val voiceActivityFlow: Flow<VoiceActivityData> = _voiceActivityFlow.asSharedFlow()

    private val _audioQualityFlow =
        MutableSharedFlow<AudioQualityMetrics>(replay = 1, extraBufferCapacity = 160)
    val audioQualityFlow: Flow<AudioQualityMetrics> = _audioQualityFlow.asSharedFlow()

    private var activeSessionId: String? = null
    private var activeSessionConfig: SessionConfig? = null

    /** Config of the session being recorded or processed now (patient, templates). */
    internal val currentSessionConfig: SessionConfig? get() = activeSessionConfig
    private var pipeline: Pipeline? = null
    private var callback: EkaScribeCallback? = null
    private var eventEmitter: SessionEventEmitter? = null
    private var sessionScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val currentState: SessionState get() = _stateFlow.value

    private val _pauseReason = MutableStateFlow<PauseReason?>(null)
    /** Why the session is paused; null while it isn't. */
    val pauseReason: StateFlow<PauseReason?> = _pauseReason.asStateFlow()

    /** The session being recorded or processed now; null when idle. */
    internal val currentSessionId: String? get() = activeSessionId

    fun setCallback(callback: EkaScribeCallback) {
        this.callback = callback
    }

    suspend fun start(
        context: Context,
        sessionConfig: SessionConfig = SessionConfig(),
        onStart: (String) -> Unit = {},
        onError: (ScribeError) -> Unit = {}
    ) {
        if (!canRecordAudio(context = context)) {
            onError(ScribeError(ErrorCode.MIC_PERMISSION_DENIED, "No audio record permission!"))
            cleanup()
            return
        }
        val currentState = _stateFlow.value
        if (currentState != SessionState.IDLE) {
            if (currentState == SessionState.COMPLETED || currentState == SessionState.ERROR) {
                // Previous session ended — clean up and reset
                cleanup()
                _stateFlow.value = SessionState.IDLE
            } else {
                throw ScribeException(
                    ErrorCode.INVALID_STATE_TRANSITION,
                    "Cannot start new session from state: $currentState. Stop the current session first."
                )
            }
        }

        transition(SessionState.STARTING)

        val sessionId = IdGenerator.sessionId(forSessionsApi = ekaScribeConfig.useSessionsApi)
        activeSessionId = sessionId
        activeSessionConfig = sessionConfig
        sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val emitter = SessionEventEmitter(callback, sessionId)
        eventEmitter = emitter

        emitter.emit(
            SessionEventName.SESSION_START_INITIATED,
            EventType.INFO,
            "Session start initiated"
        )

        val scope = sessionScope

        withContext(Dispatchers.IO) {
            try {
                val folderName = SimpleDateFormat("yyMMdd", Locale.getDefault()).format(Date())

                // Build the init request and serialize metadata upfront
                // so it can be included in the initial INSERT (avoids a separate UPDATE)
                val bucketName = transactionManager.bucketName
                val s3Url = "s3://$bucketName/$folderName/$sessionId"
                val initRequest = InitTransactionRequest(
                    inputLanguage = sessionConfig.languages,
                    mode = sessionConfig.mode,
                    outputFormatTemplate = sessionConfig.outputTemplates?.map {
                        OutputFormatTemplate(
                            templateId = it.templateId,
                            type = it.templateType,
                            name = it.templateName
                        )
                    },
                    s3Url = s3Url,
                    section = sessionConfig.section,
                    speciality = sessionConfig.speciality,
                    modelType = sessionConfig.modelType,
                    patientDetails = sessionConfig.patientDetails?.let {
                        PatientDetails(
                            age = it.age,
                            biologicalSex = it.biologicalSex,
                            name = it.name,
                            patientId = it.patientId,
                            visitId = it.visitId,
                            mobile = it.mobile
                        )
                    },
                    additionalData = sessionConfig.additionalData
                )
                val metadataJson = Gson().toJson(initRequest)

                // DB CALL #1: Single INSERT with ALL pre-API data
                val session = SessionEntity(
                    sessionId = sessionId,
                    createdAt = timeProvider.nowMillis(),
                    updatedAt = timeProvider.nowMillis(),
                    state = SessionState.RECORDING.name,
                    uploadStage = TransactionStage.INIT.name,
                    folderName = folderName,
                    sessionMetadata = metadataJson,
                    ownerId = ekaScribeConfig.ownerId(),
                    apiFlow = ApiFlow.forNewSession(ekaScribeConfig.useSessionsApi)
                )
                dataManager.saveSession(session)

                // Call init transaction API before starting recording
                val sessionsApi = transactionManager.usesSessionsApi(sessionId)
                val createLabel = SessionLifecycleEvents.createLabel(sessionsApi)
                val initResult =
                    transactionManager.initTransaction(sessionId, sessionConfig, folderName)
                // Sessions API, no network: record anyway. The session is created on the server
                // (and the plan/free limit checked) once the phone is back online.
                val offline = sessionsApi && initResult is TransactionResult.Error &&
                    initResult.isNetworkError
                if (initResult is TransactionResult.Error && !offline) {
                    logger.error(TAG, "Init transaction failed: ${initResult.message}")
                    emitter.emit(
                        SessionLifecycleEvents.createSession(sessionsApi, success = false),
                        EventType.ERROR,
                        "$createLabel failed: ${initResult.message}",
                        mapOf("error" to initResult.message)
                    )
                    transitionToErrorIfAllowed()
                    callback?.onError(
                        ScribeError(ErrorCode.INIT_TRANSACTION_FAILED, initResult.message)
                    )
                    onError(ScribeError(ErrorCode.INIT_TRANSACTION_FAILED, initResult.message))
                    return@withContext
                }

                // Extract folderName and bid from init response (Sessions API has no bid)
                val bid = (initResult as? TransactionResult.Success)?.bid ?: ""
                if (offline) {
                    val message = (initResult as TransactionResult.Error).message
                    logger.warn(TAG, "No network, recording offline: $sessionId - $message")
                    emitter.emit(
                        SessionEventName.SESSION_STARTED_OFFLINE,
                        EventType.INFO,
                        "Recording offline; the session is created when back online",
                        mapOf("error" to message)
                    )
                    scope.launch(Dispatchers.IO) {
                        createWhenOnline(sessionId, sessionConfig, folderName, emitter)
                    }
                } else {
                    emitter.emit(
                        SessionLifecycleEvents.createSession(sessionsApi, success = true),
                        EventType.SUCCESS,
                        "$createLabel succeeded",
                        mapOf("folderName" to folderName, "bid" to bid)
                    )
                }

                // Start pipeline after init succeeds
                val newPipeline = pipelineFactory.create(
                    sessionId, folderName, bid, scope
                ) { eventName, eventType, message, metadata ->
                    emitter.emit(eventName, eventType, message, metadata)
                }
                pipeline = newPipeline

                newPipeline.start()

                // Defer flow collection to after start — non-blocking
                startFlowCollection(newPipeline, emitter, scope)

                transition(SessionState.RECORDING)
                callback?.onSessionStarted(sessionId)
                emitter.emit(
                    SessionEventName.RECORDING_STARTED,
                    EventType.SUCCESS,
                    "Recording started"
                )
                logger.info(TAG, "Session started: $sessionId")
                onStart(sessionId)
            } catch (e: Exception) {
                logger.error(TAG, "Failed to start session", e)
                emitter.emit(
                    SessionEventName.SESSION_START_FAILED, EventType.ERROR,
                    "Session start failed: ${e.message}",
                    mapOf("error" to (e.message ?: "unknown"))
                )
                transitionToErrorIfAllowed()
                val error = ScribeError(ErrorCode.UNKNOWN, e.message ?: "Failed to start session")
                callback?.onError(
                    error
                )
                onError(error)
                return@withContext
            }
        }
    }

    fun pause(reason: PauseReason = PauseReason.USER) {
        val current = _stateFlow.value
        if (current == SessionState.PAUSED) {
            logger.info(TAG, "pause() called while already PAUSED — no-op")
            return
        }
        if (current != SessionState.RECORDING) {
            throw ScribeException(
                ErrorCode.INVALID_STATE_TRANSITION,
                "Cannot pause from state: $current"
            )
        }
        pipeline?.pause()
        _pauseReason.value = reason
        transition(SessionState.PAUSED)
        activeSessionId?.let { callback?.onSessionPaused(it) }
        eventEmitter?.emit(
            SessionEventName.SESSION_PAUSED, EventType.INFO, "Session paused",
            mapOf("reason" to reason.name)
        )
        logger.info(TAG, "Session paused: $activeSessionId")
    }

    fun resume() {
        val current = _stateFlow.value
        if (current == SessionState.RECORDING) {
            logger.info(TAG, "resume() called while already RECORDING — no-op")
            return
        }
        if (current != SessionState.PAUSED) {
            throw ScribeException(
                ErrorCode.INVALID_STATE_TRANSITION,
                "Cannot resume from state: $current"
            )
        }
        pipeline?.resume()
        _pauseReason.value = null
        transition(SessionState.RECORDING)
        activeSessionId?.let { callback?.onSessionResumed(it) }
        eventEmitter?.emit(SessionEventName.SESSION_RESUMED, EventType.INFO, "Session resumed")
        logger.info(TAG, "Session resumed: $activeSessionId")
        // Resumed while the other app still holds the mic: it would only record silence
        if (pipeline?.micSilenced?.value == true) pause(PauseReason.MIC_IN_USE)
    }

    fun stop() {
        val currentState = _stateFlow.value
        if (currentState == SessionState.STOPPING || currentState == SessionState.PROCESSING) {
            logger.info(TAG, "stop() called while already $currentState — no-op")
            return
        }
        if (currentState != SessionState.RECORDING && currentState != SessionState.PAUSED) {
            throw ScribeException(
                ErrorCode.INVALID_STATE_TRANSITION,
                "Cannot stop from state: $currentState"
            )
        }

        transition(SessionState.STOPPING)
        _pauseReason.value = null
        val sessionId = activeSessionId ?: return
        val emitter = eventEmitter

        emitter?.emit(
            SessionEventName.SESSION_STOP_INITIATED,
            EventType.INFO,
            "Session stop initiated"
        )

        sessionScope.launch(Dispatchers.IO) {
            try {
                // Ended on purpose: not an unfinished recording any more (see EkaScribe.getUnfinishedSessions)
                dataManager.updateSessionState(sessionId, SessionState.PROCESSING.name)
                // 1. Stop the audio pipeline
                val fullAudioResult = pipeline?.stop()

                val chunkCount = dataManager.getChunkCount(sessionId)
                callback?.onSessionStopped(sessionId, chunkCount)
                emitter?.emit(
                    SessionEventName.PIPELINE_STOPPED, EventType.SUCCESS,
                    "Pipeline stopped, chunks=$chunkCount",
                    mapOf("chunkCount" to chunkCount.toString())
                )
                logger.info(TAG, "Pipeline stopped: $sessionId, chunks=$chunkCount")

                // Ended before any audio was recorded: the server has nothing to transcribe and
                // would only fail the session after the full poll. Fail it now and cancel it on
                // the server so it doesn't sit in "processing" or show up in history.
                if (chunkCount == 0) {
                    logger.warn(TAG, "No audio captured, session failed: $sessionId")
                    emitter?.emit(
                        SessionEventName.SESSION_FAILED, EventType.ERROR,
                        "No audio captured",
                        mapOf("errorCode" to ErrorCode.NO_AUDIO_CAPTURED.name)
                    )
                    try {
                        transactionManager.cancelSession(sessionId)
                    } catch (e: Exception) {
                        logger.warn(TAG, "Server cancel failed for $sessionId", e)
                    }
                    handleTransactionError(
                        sessionId,
                        ErrorCode.NO_AUDIO_CAPTURED,
                        "No audio was recorded. Record the visit again."
                    )
                    return@launch
                }

                // 2. Transition to PROCESSING for API calls
                transition(SessionState.PROCESSING)

                // 2b. Started offline and still not created on the server: create it first
                val stored = dataManager.getSession(sessionId)
                if (stored?.uploadStage == TransactionStage.INIT.name) {
                    val config = activeSessionConfig ?: SessionConfig()
                    val folder = stored.folderName
                        ?: SimpleDateFormat("yyMMdd", Locale.getDefault()).format(Date())
                    if (!createOnServer(sessionId, config, folder, emitter)) return@launch
                }

                // 3. Retry any failed uploads — block if not all uploaded
                emitter?.emit(
                    SessionEventName.UPLOAD_RETRY_STARTED, EventType.INFO,
                    "Retrying failed chunk uploads"
                )
                val allUploaded = transactionManager.retryFailedUploads(sessionId)
                emitter?.emit(
                    SessionEventName.UPLOAD_RETRY_COMPLETED,
                    if (allUploaded) EventType.SUCCESS else EventType.ERROR,
                    if (allUploaded) "All chunks uploaded" else "Some chunks still failed after retry",
                    mapOf("allUploaded" to allUploaded.toString())
                )

                // 4. Check uploads BEFORE calling stop API to avoid server-side inconsistency
                // Audio that can still be sent waits, also when the phone says it's online (Wi-Fi
                // without internet, a weak signal): a note from part of the audio is worse
                val canStillSend = !allUploaded && transactionManager.usesSessionsApi(sessionId) &&
                    transactionManager.hasAudioToSend(sessionId)
                if (!allUploaded && (canStillSend || !isOnline())) {
                    pendingUpload(sessionId, emitter)
                    return@launch
                }
                if (!allUploaded) {
                    logger.error(
                        TAG,
                        "Not all chunks uploaded for session: $sessionId"
                    )
                    emitter?.emit(
                        SessionEventName.SESSION_FAILED, EventType.ERROR,
                        "Not all chunks uploaded",
                        mapOf("errorCode" to ErrorCode.RETRY_EXHAUSTED.name)
                    )
                    handleTransactionError(
                        sessionId,
                        ErrorCode.RETRY_EXHAUSTED,
                        "Not all audio chunks were uploaded. Use retrySession() to retry or forceCommit to proceed."
                    )
                    return@launch
                }

                // 5. Stop transaction API (only after all chunks uploaded)
                val sessionsApi = transactionManager.usesSessionsApi(sessionId)
                val endLabel = SessionLifecycleEvents.endLabel(sessionsApi)
                val stopResult = transactionManager.stopTransaction(sessionId)
                if (stopResult is TransactionResult.Error && stopResult.isNetworkError) {
                    pendingUpload(sessionId, emitter)
                    return@launch
                }
                if (stopResult is TransactionResult.Error) {
                    logger.error(TAG, "Stop transaction failed: ${stopResult.message}")
                    emitter?.emit(
                        SessionLifecycleEvents.endSession(sessionsApi, success = false),
                        EventType.ERROR,
                        "$endLabel failed: ${stopResult.message}",
                        mapOf("error" to stopResult.message)
                    )
                    handleTransactionError(
                        sessionId,
                        ErrorCode.STOP_TRANSACTION_FAILED,
                        stopResult.message
                    )
                    return@launch
                }
                emitter?.emit(
                    SessionLifecycleEvents.endSession(sessionsApi, success = true),
                    EventType.SUCCESS,
                    "$endLabel succeeded"
                )

                // 6. Commit transaction API
                val commitResult = transactionManager.commitTransaction(sessionId)
                if (commitResult is TransactionResult.Error) {
                    logger.error(TAG, "Commit transaction failed: ${commitResult.message}")
                    emitter?.emit(
                        SessionEventName.COMMIT_TRANSACTION_FAILED, EventType.ERROR,
                        "Commit transaction failed: ${commitResult.message}",
                        mapOf("error" to commitResult.message)
                    )
                    handleTransactionError(
                        sessionId,
                        ErrorCode.COMMIT_TRANSACTION_FAILED,
                        commitResult.message
                    )
                    return@launch
                }
                // The Sessions API has no commit call, so there is nothing to report for it
                if (!sessionsApi) {
                    emitter?.emit(
                        SessionEventName.COMMIT_TRANSACTION_SUCCESS, EventType.SUCCESS,
                        "Commit transaction succeeded"
                    )
                }

                // 6. Poll for transcript (Phase 1)
                val transcriptPollResult =
                    transactionManager.pollResult(sessionId, templateId = "transcript")
                when (transcriptPollResult) {
                    is TransactionPollResult.Success -> {
                        val transcriptResult =
                            transcriptPollResult.result.toTranscriptResult(sessionId)
                        callback?.onTranscriptReady(sessionId, transcriptResult)
                        emitter?.emit(
                            SessionEventName.TRANSCRIPT_READY, EventType.SUCCESS,
                            "Transcript ready"
                        )
                        logger.info(TAG, "Transcript ready: $sessionId")

                        // Mark session COMPLETED after transcript so client can start a new session
                        dataManager.updateSessionState(sessionId, SessionState.COMPLETED.name)
                        transition(SessionState.COMPLETED)
                        emitter?.emit(
                            SessionEventName.SESSION_COMPLETED, EventType.SUCCESS,
                            "Session completed successfully"
                        )
                        logger.info(TAG, "Session completed: $sessionId")
                    }

                    is TransactionPollResult.Failed -> {
                        emitter?.emit(
                            SessionEventName.POLL_RESULT_FAILED, EventType.ERROR,
                            "Transcript poll failed: ${transcriptPollResult.error}",
                            mapOf("error" to transcriptPollResult.error, "phase" to "transcript")
                        )
                        handleTransactionError(
                            sessionId,
                            ErrorCode.TRANSCRIPTION_FAILED,
                            transcriptPollResult.error
                        )
                        logger.warn(
                            TAG,
                            "Transcript poll failed: ${transcriptPollResult.error}, session failed: $sessionId"
                        )
                    }

                    is TransactionPollResult.Timeout -> {
                        emitter?.emit(
                            SessionEventName.POLL_RESULT_TIMEOUT, EventType.ERROR,
                            "Transcript poll timed out",
                            mapOf("phase" to "transcript")
                        )
                        handleTransactionError(
                            sessionId,
                            ErrorCode.POLL_TIMEOUT,
                            "Result timeout!"
                        )
                        logger.warn(
                            TAG,
                            "Transcript poll timeout, session failed: $sessionId"
                        )
                    }
                }
                if (transcriptPollResult !is TransactionPollResult.Success) {
                    return@launch
                }

                // 7. Poll for full output (Phase 2 — may be cancelled if new session starts)
                val fullPollResult = transactionManager.pollResult(sessionId)
                when (fullPollResult) {
                    is TransactionPollResult.Success -> {
                        val outputResult = fullPollResult.result.toOutputTemplatesResult(sessionId)
                        callback?.onOutputReady(sessionId, outputResult)
                        emitter?.emit(
                            SessionEventName.OUTPUT_READY, EventType.SUCCESS,
                            "Output templates ready"
                        )
                        logger.info(TAG, "Output templates ready: $sessionId")

                        // If not already COMPLETED (transcript failed/timed out), mark now
                        dataManager.updateSessionState(sessionId, SessionState.COMPLETED.name)
                        transition(SessionState.COMPLETED)
                        val sessionResult = fullPollResult.result.toSessionResult(sessionId)
                        callback?.onSessionCompleted(sessionId, sessionResult)
                        emitter?.emit(
                            SessionEventName.SESSION_COMPLETED, EventType.SUCCESS,
                            "Session completed successfully"
                        )
                        logger.info(TAG, "Session completed with full output: $sessionId")
                    }

                    is TransactionPollResult.Failed -> {
                        emitter?.emit(
                            SessionEventName.POLL_RESULT_FAILED, EventType.ERROR,
                            "Poll result failed: ${fullPollResult.error}",
                            mapOf("error" to fullPollResult.error, "phase" to "output")
                        )
                        // If transcript succeeded, session is already COMPLETED — only fire failure callback
                        // If transcript also failed, handle as full error
                        handleTransactionError(
                            sessionId,
                            ErrorCode.TRANSCRIPTION_FAILED,
                            fullPollResult.error
                        )
                    }

                    is TransactionPollResult.Timeout -> {
                        // If transcript succeeded, session is already COMPLETED — just log
                        handleTransactionError(
                            sessionId,
                            ErrorCode.POLL_TIMEOUT,
                            "Result timeout!"
                        )
                        emitter?.emit(
                            SessionEventName.POLL_RESULT_TIMEOUT, EventType.ERROR,
                            "Poll timed out, output may complete later",
                            mapOf("phase" to "output")
                        )
                        logger.warn(TAG, "Full output poll timeout: $sessionId")
                    }
                }

                // Launch deferred full audio upload (fire-and-forget, survives session cleanup)
                if (fullAudioResult != null && EkaScribeConfig.FULL_AUDIO_OUTPUT &&
                    !transactionManager.usesSessionsApi(sessionId)
                ) {
                    launchDeferredFullAudioUpload(fullAudioResult)
                }
            } catch (e: CancellationException) {
                // cancel()/destroy()/start() already reset the state; don't move to ERROR
                logger.info(TAG, "stop() for $sessionId cancelled in state ${_stateFlow.value}")
                throw e
            } catch (e: Exception) {
                logger.error(TAG, "Error stopping session", e)
                emitter?.emit(
                    SessionEventName.SESSION_FAILED, EventType.ERROR,
                    "Session failed with exception: ${e.message}",
                    mapOf("error" to (e.message ?: "unknown"))
                )
                transitionToErrorIfAllowed()
                callback?.onError(
                    ScribeError(ErrorCode.UNKNOWN, e.message ?: "Failed to stop session")
                )
            } finally {
                // A new session may have started meanwhile; don't tear it down
                if (activeSessionId == sessionId) {
                    cleanup()
                }
            }
        }
    }

    fun cancel() {
        val current = _stateFlow.value
        if (current == SessionState.IDLE || current == SessionState.COMPLETED || current == SessionState.ERROR) {
            logger.info(TAG, "cancel() called in state $current — no-op")
            return
        }
        val sessionId = activeSessionId
        val activePipeline = pipeline
        sessionScope.cancel()
        cleanup()
        forceTransition(SessionState.IDLE)
        sessionId?.let { id ->
            callback?.onSessionCancelled(id)
            deferredUploadScope.launch { runCatching { dataManager.updateSessionState(id, SessionState.ERROR.name) } }
        }
        logger.info(TAG, "Session cancelled from state: $current")
        // Fire-and-forget pipeline stop on a dedicated scope
        deferredUploadScope.launch {
            try {
                withTimeoutOrNull(5_000L) { activePipeline?.stop() }
            } catch (e: Exception) {
                logger.warn(TAG, "Pipeline stop failed during cancel", e)
            }
        }
        // Sessions API: mark the session cancelled on the server (no-op for legacy sessions)
        sessionId?.let { id ->
            deferredUploadScope.launch {
                try {
                    transactionManager.cancelSession(id)
                } catch (e: Exception) {
                    logger.warn(TAG, "Server cancel failed for $id", e)
                }
            }
        }
    }

    fun destroy() {
        val activePipeline = pipeline
        sessionScope.cancel()
        cleanup()
        forceTransition(SessionState.IDLE)
        logger.info(TAG, "SessionManager destroyed")
        // Fire-and-forget pipeline stop on a dedicated scope
        deferredUploadScope.launch {
            try {
                withTimeoutOrNull(10_000L) { activePipeline?.stop() }
            } catch (e: Exception) {
                logger.warn(TAG, "Pipeline stop failed during destroy", e)
            }
        }
    }

    /**
     * Creates a session that was started offline. Returns false (and fails the session or leaves
     * it pending upload) when that didn't work.
     */
    private suspend fun createOnServer(
        sessionId: String,
        config: SessionConfig,
        folderName: String,
        emitter: SessionEventEmitter?
    ): Boolean {
        val sessionsApi = transactionManager.usesSessionsApi(sessionId)
        val createLabel = SessionLifecycleEvents.createLabel(sessionsApi)
        val result = transactionManager.initTransaction(sessionId, config, folderName)
        if (result is TransactionResult.Error && (result.isNetworkError || result.isRetryable)) {
            pendingUpload(sessionId, emitter)
            return false
        }
        if (result is TransactionResult.Error) {
            // The server refused it, e.g. no plan or free sessions left: keep its message
            logger.error(TAG, "Create after offline start failed: ${result.message}")
            emitter?.emit(
                SessionLifecycleEvents.createSession(sessionsApi, success = false),
                EventType.ERROR,
                "$createLabel failed: ${result.message}",
                mapOf("error" to result.message, "offlineStart" to "true")
            )
            handleTransactionError(sessionId, ErrorCode.INIT_TRANSACTION_FAILED, result.message)
            return false
        }
        emitter?.emit(
            SessionLifecycleEvents.createSession(sessionsApi, success = true),
            EventType.SUCCESS,
            "$createLabel succeeded",
            mapOf("folderName" to folderName, "offlineStart" to "true")
        )
        return true
    }

    /**
     * While an offline-started session records, create it on the server as soon as the network
     * is back so its audio uploads during the visit. stop() creates it too if this didn't.
     */
    private suspend fun createWhenOnline(
        sessionId: String,
        config: SessionConfig,
        folderName: String,
        emitter: SessionEventEmitter
    ) {
        while (true) {
            delay(OFFLINE_CREATE_RETRY_MS)
            val state = _stateFlow.value
            if (activeSessionId != sessionId ||
                (state != SessionState.RECORDING && state != SessionState.PAUSED)
            ) return
            if (dataManager.getSession(sessionId)?.uploadStage != TransactionStage.INIT.name) return
            if (!isOnline()) continue
            val result = transactionManager.initTransaction(sessionId, config, folderName)
            when {
                result is TransactionResult.Success -> {
                    logger.info(TAG, "Back online, session created: $sessionId")
                    emitter.emit(
                        SessionLifecycleEvents.createSession(transactionManager.usesSessionsApi(sessionId), success = true),
                        EventType.SUCCESS,
                        "Session created after offline start",
                        mapOf("folderName" to folderName, "offlineStart" to "true")
                    )
                    // Chunks recorded while offline
                    transactionManager.retryFailedUploads(sessionId)
                    return
                }
                // Refused by the server: stop() reports it when the doctor ends the visit
                result is TransactionResult.Error && !result.isNetworkError && !result.isRetryable -> return
            }
        }
    }

    /** Ended without internet: keep everything on the phone and report it as pending upload. */
    private fun pendingUpload(sessionId: String, emitter: SessionEventEmitter?) {
        logger.warn(TAG, "No network, session pending upload: $sessionId")
        emitter?.emit(
            SessionEventName.SESSION_PENDING_UPLOAD, EventType.INFO,
            "Recording saved; uploads when back online",
            mapOf("errorCode" to ErrorCode.PENDING_UPLOAD.name)
        )
        handleTransactionError(sessionId, ErrorCode.PENDING_UPLOAD, PENDING_UPLOAD_MESSAGE)
    }

    private fun handleTransactionError(sessionId: String, errorCode: ErrorCode, message: String) {
        transitionToErrorIfAllowed()
        callback?.onSessionFailed(sessionId, ScribeError(errorCode, message))
    }

    /** Error paths can run after the state was reset (IDLE) or finished (COMPLETED). */
    private fun transitionToErrorIfAllowed() {
        val current = _stateFlow.value
        if (current == SessionState.ERROR) return
        if (current.canTransitionTo(SessionState.ERROR)) {
            logger.debug(TAG, "State: $current -> ${SessionState.ERROR}")
            _stateFlow.value = SessionState.ERROR
        } else {
            logger.warn(TAG, "Skipping $current -> ${SessionState.ERROR}: not allowed from $current")
        }
    }

    private fun transition(newState: SessionState) {
        val current = _stateFlow.value
        if (current == newState) return

        if (!current.canTransitionTo(newState)) {
            logger.warn(TAG, "Invalid transition: $current -> $newState")
            throw ScribeException(
                ErrorCode.INVALID_STATE_TRANSITION,
                "Invalid state transition: $current -> $newState"
            )
        }

        logger.debug(TAG, "State: $current -> $newState")
        _stateFlow.value = newState
    }

    private fun forceTransition(newState: SessionState) {
        val current = _stateFlow.value
        if (current == newState) return
        logger.info(TAG, "Force state: $current -> $newState")
        _stateFlow.value = newState
    }

    /**
     * Launches flow collectors in the given scope, non-blocking.
     * Called after pipeline.start() so it doesn't delay session startup.
     */
    private fun startFlowCollection(
        activePipeline: Pipeline,
        emitter: SessionEventEmitter,
        scope: CoroutineScope
    ) {
        activePipeline.voiceActivityFlow?.let { flow ->
            scope.launch { flow.collect { _voiceActivityFlow.emit(it) } }
        }
        activePipeline.audioQualityFlow?.let { flow ->
            scope.launch { flow.collect { _audioQualityFlow.emit(it) } }
        }
        // Another app took the mic: pause rather than record minutes of silence
        scope.launch {
            activePipeline.micSilenced.collect { silenced ->
                if (!silenced) return@collect
                when {
                    _stateFlow.value == SessionState.RECORDING -> {
                        runCatching { pause(PauseReason.MIC_IN_USE) }
                        emitter.emit(SessionEventName.SESSION_PAUSED, EventType.INFO, "Paused: mic taken by another app")
                    }
                    // The other app usually takes audio focus first, which already paused us: say why
                    _stateFlow.value == SessionState.PAUSED && _pauseReason.value == PauseReason.AUDIO_FOCUS ->
                        _pauseReason.value = PauseReason.MIC_IN_USE
                }
            }
        }
        scope.launch {
            activePipeline.audioFocusFlow.collect { hasFocus ->
                if (!hasFocus && _stateFlow.value == SessionState.RECORDING) {
                    pause(PauseReason.AUDIO_FOCUS)
                }
                emitter.emit(
                    SessionEventName.AUDIO_FOCUS_CHANGED, EventType.INFO,
                    if (hasFocus) "Audio focus gained" else "Audio focus lost",
                    mapOf("hasFocus" to hasFocus.toString())
                )
                callback?.onAudioFocusChanged(hasFocus)
            }
        }
    }

    private fun cleanup() {
        _pauseReason.value = null
        pipeline = null
        activeSessionId = null
        activeSessionConfig = null
        eventEmitter = null
        sessionScope.cancel()
    }

    private fun launchDeferredFullAudioUpload(result: FullAudioResult) {
        val emitter = eventEmitter
        deferredUploadScope.launch {
            try {
                val file = File(result.filePath)
                if (!file.exists()) {
                    logger.warn(TAG, "Full audio file not found: ${result.filePath}")
                    return@launch
                }

                val metadata = UploadMetadata(
                    chunkId = "${result.sessionId}_full_audio",
                    sessionId = result.sessionId,
                    chunkIndex = -1,
                    fileName = "full_audio.${EkaScribeConfig.AUDIO_FORMAT.extension}_",
                    folderName = result.folderName,
                    bid = result.bid,
                    mimeType = EkaScribeConfig.AUDIO_FORMAT.mimeType
                )

                when (val uploadResult = chunkUploader.upload(file, metadata)) {
                    is UploadResult.Success -> {
                        logger.info(TAG, "Full audio uploaded & cleaned: ${result.sessionId}")
                        emitter?.emit(
                            SessionEventName.FULL_AUDIO_UPLOADED, EventType.SUCCESS,
                            "Full audio uploaded successfully"
                        )
                    }

                    is UploadResult.Failure -> {
                        logger.warn(
                            TAG,
                            "Full audio upload failed: ${result.sessionId} - ${uploadResult.error}"
                        )
                        emitter?.emit(
                            SessionEventName.FULL_AUDIO_UPLOAD_FAILED, EventType.ERROR,
                            "Full audio upload failed: ${uploadResult.error}",
                            mapOf("error" to uploadResult.error)
                        )
                    }
                }
            } catch (e: Exception) {
                logger.error(TAG, "Deferred full audio upload failed", e)
                emitter?.emit(
                    SessionEventName.FULL_AUDIO_UPLOAD_FAILED, EventType.ERROR,
                    "Full audio upload exception: ${e.message}",
                    mapOf("error" to (e.message ?: "unknown"))
                )
            }
        }
    }
}
