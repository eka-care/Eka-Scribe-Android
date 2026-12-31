package com.eka.scribesdk.data

import com.eka.scribesdk.api.models.AskAiTrial
import com.eka.scribesdk.api.models.DoctorSuggestion
import com.eka.scribesdk.api.models.TokenUsage
import com.eka.scribesdk.data.remote.models.responses.planExceptionOf
import com.eka.scribesdk.data.remote.models.responses.toAskAiTrial
import com.eka.scribesdk.data.remote.models.responses.toTokenUsage
import com.eka.scribesdk.api.models.PublishStatus
import com.eka.scribesdk.api.models.ScribeHistoryItem
import com.eka.scribesdk.api.models.SelectedUserPreferences
import com.eka.scribesdk.api.models.SessionAttachment
import com.eka.scribesdk.api.models.SessionData
import com.eka.scribesdk.api.models.SessionResult
import com.eka.scribesdk.api.models.TemplateItem
import com.eka.scribesdk.api.models.UserConfigs
import com.eka.scribesdk.common.logging.Logger
import com.google.gson.JsonObject
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import com.eka.scribesdk.data.remote.JsonPatch
import com.eka.scribesdk.data.remote.models.requests.SessionContextRequest
import com.eka.scribesdk.data.remote.models.requests.UpdateSessionRequest
import com.eka.scribesdk.data.remote.models.requests.UpdateTemplatesRequest
import com.eka.scribesdk.data.remote.models.requests.UpdateUserConfigRequest
import com.eka.scribesdk.data.remote.models.responses.ScribeResultResponse
import com.eka.scribesdk.data.remote.models.responses.toScribeHistoryItem
import com.eka.scribesdk.data.remote.models.responses.toSessionResult
import com.eka.scribesdk.data.remote.models.responses.toTemplateItem
import com.eka.scribesdk.data.remote.models.responses.toTranscriptResult
import com.eka.scribesdk.data.remote.models.responses.toUserConfigs
import com.eka.scribesdk.data.remote.models.responses.toPrintHeaderFooter
import com.eka.scribesdk.api.models.PrintHeaderFooter
import com.eka.scribesdk.data.remote.services.ScribeApiService
import com.eka.scribesdk.session.SessionApiRouter
import com.eka.scribesdk.session.SessionFetchState
import com.eka.scribesdk.session.SessionsDocumentWriter
import com.eka.scribesdk.session.SessionsResultFetcher
import com.eka.scribesdk.session.SessionsTemplateProcessor
import com.haroldadmin.cnradapter.NetworkResponse
import kotlinx.coroutines.delay
import com.eka.scribesdk.data.remote.services.SessionsApiService
import com.eka.scribesdk.data.remote.models.responses.toSessionDetails
import com.eka.scribesdk.api.models.SessionDetails

internal class ScribeRepository(
    private val apiService: ScribeApiService,
    private val logger: Logger,
    /** Reads results for Sessions API sessions; legacy sessions keep using v3/status. */
    private val sessionsResultFetcher: SessionsResultFetcher? = null,
    /** Which backend each session uses; null = legacy for every session. */
    private val sessionApiRouter: SessionApiRouter? = null,
    /** Saves edits for Sessions API sessions via the Documents API; legacy sessions use PATCH v3/status. */
    private val sessionsDocumentWriter: SessionsDocumentWriter? = null,
    /** Convert-to-template for Sessions API sessions via Process Template; legacy keeps convert-to-template. */
    private val sessionsTemplateProcessor: SessionsTemplateProcessor? = null,
    /** Get Session Details (patient, context) for Sessions API sessions. */
    private val sessionsApiService: SessionsApiService? = null,
    /** Streams the note agent without the shared client's body logging. */
    private val agentStreamClient: com.eka.scribesdk.data.remote.AgentStreamClient? = null,
) {
    companion object {
        private const val TAG = "ScribeRepository"
    }

    // ---- Session output APIs ----

    suspend fun getSessionOutput(sessionId: String): Result<SessionResult> {
        return fetchResult(sessionId, templateId = null) { it.toSessionResult(sessionId) }
    }

    suspend fun pollSessionResult(
        sessionId: String,
        pollMaxRetries: Int,
        pollDelayMs: Long
    ): Result<SessionResult> {
        return pollResult(sessionId, templateId = null, pollMaxRetries, pollDelayMs) {
            it.toSessionResult(sessionId)
        }
    }

    suspend fun getTranscriptOutput(sessionId: String): Result<SessionResult> {
        return fetchResult(
            sessionId,
            templateId = "transcript"
        ) { it.toTranscriptResult(sessionId) }
    }

    suspend fun pollTranscriptResult(
        sessionId: String,
        pollMaxRetries: Int,
        pollDelayMs: Long
    ): Result<SessionResult> {
        return pollResult(sessionId, templateId = "transcript", pollMaxRetries, pollDelayMs) {
            it.toTranscriptResult(sessionId)
        }
    }

    // ---- Convert / Update session output ----

    suspend fun convertTransactionResult(
        sessionId: String,
        templateId: String
    ): Result<Boolean> {
        return try {
            val processor = sessionsTemplateProcessor
            if (processor != null && usesSessionsApi(sessionId)) {
                return processor.process(sessionId, templateId)
            }
            when (val response = apiService.convertTransactionResult(sessionId, templateId)) {
                is NetworkResponse.Success -> {
                    if (response.body.status == "success") {
                        Result.success(true)
                    } else {
                        Result.failure(Exception("Something went wrong"))
                    }
                }

                is NetworkResponse.ServerError -> {
                    Result.failure(
                        Exception(response.body?.error?.displayMessage ?: "Server error")
                    )
                }

                is NetworkResponse.NetworkError -> Result.failure(response.error)
                is NetworkResponse.UnknownError -> Result.failure(response.error)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getNoteFormatting(sessionId: String, documentId: String): Result<String?> {
        val writer = sessionsDocumentWriter
        if (writer == null || !usesSessionsApi(sessionId)) {
            return Result.failure(UnsupportedOperationException("Formatted notes need the Sessions API"))
        }
        return try {
            writer.readTiptap(documentId)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateSessionResult(
        sessionId: String,
        updatedData: List<SessionData>
    ): Result<Boolean> {
        return try {
            val writer = sessionsDocumentWriter
            if (writer != null && usesSessionsApi(sessionId)) {
                return writer.save(sessionId, updatedData)
            }
            val request = UpdateSessionRequest()
            request.addAll(updatedData.map {
                UpdateSessionRequest.UpdateSessionRequestItem(
                    data = it.data,
                    documentId = it.documentId
                )
            })
            when (val response = apiService.updateSessionOutput(sessionId, request)) {
                is NetworkResponse.Success -> {
                    if (response.body.status == "success") {
                        Result.success(true)
                    } else {
                        Result.failure(Exception("Something went wrong"))
                    }
                }

                is NetworkResponse.ServerError -> {
                    Result.failure(
                        Exception(response.body?.error?.displayMessage ?: "Server error")
                    )
                }

                is NetworkResponse.NetworkError -> Result.failure(response.error)
                is NetworkResponse.UnknownError -> Result.failure(response.error)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- Template APIs ----

    suspend fun getTemplates(): Result<List<TemplateItem>> {
        return try {
            when (val response = apiService.getTemplates()) {
                is NetworkResponse.Success -> {
                    Result.success(
                        response.body.items?.mapNotNull { it?.toTemplateItem() } ?: emptyList()
                    )
                }

                is NetworkResponse.ServerError -> {
                    Result.failure(Exception("Error fetching templates"))
                }

                is NetworkResponse.NetworkError -> Result.failure(response.error)
                is NetworkResponse.UnknownError -> Result.failure(response.error)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateTemplates(favouriteTemplates: List<String>): Result<Unit> {
        return try {
            val request = UpdateTemplatesRequest(
                data = UpdateTemplatesRequest.Data(myTemplates = favouriteTemplates)
            )
            when (val response = apiService.updateTemplates(request)) {
                is NetworkResponse.Success -> Result.success(Unit)
                is NetworkResponse.ServerError -> {
                    Result.failure(Exception("Error updating templates"))
                }

                is NetworkResponse.NetworkError -> Result.failure(response.error)
                is NetworkResponse.UnknownError -> Result.failure(response.error)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- User config APIs ----

    /** The print header and footer from the user's EkaScribe config; empty when none is set. */
    suspend fun getPrintHeaderFooter(): Result<PrintHeaderFooter> = try {
        when (val response = apiService.getUserConfig()) {
            is NetworkResponse.Success ->
                Result.success(response.body.data?.toPrintHeaderFooter() ?: PrintHeaderFooter())

            is NetworkResponse.ServerError -> Result.failure(Exception("Error fetching print settings"))
            is NetworkResponse.NetworkError -> Result.failure(response.error)
            is NetworkResponse.UnknownError -> Result.failure(response.error)
        }
    } catch (e: Exception) {
        Result.failure(e)
    }

    suspend fun getUserConfigs(): Result<UserConfigs> {
        return try {
            when (val response = apiService.getUserConfig()) {
                is NetworkResponse.Success -> {
                    val data = response.body.data?.toUserConfigs()
                    if (data != null) {
                        Result.success(data)
                    } else {
                        Result.failure(Exception("Error fetching config"))
                    }
                }

                is NetworkResponse.ServerError -> {
                    Result.failure(Exception("Error fetching config"))
                }

                is NetworkResponse.NetworkError -> Result.failure(response.error)
                is NetworkResponse.UnknownError -> Result.failure(response.error)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** The doctor's Ask AI trial; null when it was never started. */
    suspend fun getAskAiTrial(): Result<AskAiTrial?> = planCall { apiService.getUserConfig() }
        .mapCatching { body -> (body.data ?: throw Exception("Error fetching config")).askAiTrial.toAskAiTrial() }

    suspend fun startAskAiTrial(): Result<Unit> = planCall {
        apiService.startAskAiTrial(JsonObject().apply {
            addProperty("request_type", "user")
            add("data", JsonObject().apply { addProperty("start_ask_ai_trial", true) })
        })
    }.map { }

    suspend fun getTokenUsage(): Result<TokenUsage> = planCall { apiService.getTokenUsage() }
        .mapCatching { it.get("data").toTokenUsage() ?: throw Exception("Error reading today's usage") }

    private suspend fun <T : Any> planCall(call: suspend () -> NetworkResponse<T, *>): Result<T> = try {
        when (val response = call()) {
            is NetworkResponse.Success -> Result.success(response.body)
            is NetworkResponse.ServerError ->
                Result.failure(planExceptionOf(response.body as? JsonObject) ?: Exception("Plan request failed: HTTP ${response.code}"))
            is NetworkResponse.NetworkError -> Result.failure(response.error)
            is NetworkResponse.UnknownError -> Result.failure(response.error)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    suspend fun updateUserConfigs(
        selectedUserPreferences: SelectedUserPreferences
    ): Result<Boolean> {
        return try {
            val request = UpdateUserConfigRequest(
                data = UpdateUserConfigRequest.Data(
                    consultationMode = selectedUserPreferences.consultationMode?.id,
                    inputLanguages = selectedUserPreferences.languages.map {
                        UpdateUserConfigRequest.Data.InputLanguage(id = it.id, name = it.name)
                    },
                    modelType = selectedUserPreferences.modelType?.id,
                    outputFormatTemplate = selectedUserPreferences.outputTemplates.map {
                        UpdateUserConfigRequest.Data.OutputFormatTemplate(
                            id = it.id,
                            name = it.name,
                            templateType = "custom"
                        )
                    }
                )
            )
            when (val response = apiService.updateUserConfig(request)) {
                is NetworkResponse.Success -> Result.success(true)
                is NetworkResponse.ServerError -> {
                    Result.failure(Exception("Error updating config"))
                }

                is NetworkResponse.NetworkError -> Result.failure(response.error)
                is NetworkResponse.UnknownError -> Result.failure(response.error)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- History API ----

    suspend fun getHistory(count: Int? = null, patientOid: String? = null): List<ScribeHistoryItem> {
        return try {
            val queryMap = buildMap {
                count?.let { put("count", it.toString()) }
                patientOid?.let { put("oid", it) }
            }
            when (val response = apiService.getHistory(queryMap)) {
                is NetworkResponse.Success -> {
                    response.body.data?.map { it.toScribeHistoryItem() } ?: emptyList()
                }

                is NetworkResponse.ServerError -> emptyList()
                is NetworkResponse.NetworkError -> emptyList()
                is NetworkResponse.UnknownError -> emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // ---- Session context (linked past sessions / attachments) ----

    /** PATCH adds to the session context, DELETE removes from it; same body for both. */
    suspend fun updateSessionContext(
        add: Boolean,
        sessionId: String,
        pastSessionIds: List<String>,
        attachments: List<SessionAttachment>,
    ): Result<Unit> {
        if (pastSessionIds.isEmpty() && attachments.isEmpty()) return Result.success(Unit)
        val request = SessionContextRequest(
            SessionContextRequest.Context(
                pastSessions = pastSessionIds.takeIf { it.isNotEmpty() },
                attachments = attachments.takeIf { it.isNotEmpty() }
                    ?.map { SessionContextRequest.Attachment(it.documentId, it.patientOid) },
            )
        )
        return try {
            val response = if (add) {
                apiService.addSessionContext(sessionId, request)
            } else {
                apiService.removeSessionContext(sessionId, request)
            }
            when (response) {
                is NetworkResponse.Success -> Result.success(Unit)
                is NetworkResponse.ServerError ->
                    Result.failure(Exception("Error updating session context: HTTP ${response.code}"))
                is NetworkResponse.NetworkError -> Result.failure(response.error)
                is NetworkResponse.UnknownError -> Result.failure(response.error)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- Context text (Sessions API only) ----

    suspend fun setSessionContextText(sessionId: String, text: String, tiptapJson: String? = null): Result<Unit> {
        val writer = sessionsDocumentWriter
        if (writer == null || !usesSessionsApi(sessionId)) {
            return Result.failure(UnsupportedOperationException("Context text is only supported for Sessions API sessions"))
        }
        return try {
            writer.saveContextText(sessionId, text, tiptapJson).map { }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- Publish (Sessions API only) ----

    suspend fun publishNote(
        sessionId: String,
        documentId: String,
        sectionsJson: String,
        pdf: ByteArray,
        documentType: com.eka.scribesdk.api.models.PublishDocumentType? = null
    ): Result<PublishStatus> =
        withDocumentWriter(sessionId) { it.publish(sessionId, documentId, sectionsJson, pdf, documentType) }

    suspend fun getPublishStatus(sessionId: String, documentId: String): Result<PublishStatus> =
        withDocumentWriter(sessionId) { it.publishStatus(documentId) }

    private suspend fun withDocumentWriter(
        sessionId: String,
        block: suspend (SessionsDocumentWriter) -> Result<PublishStatus>
    ): Result<PublishStatus> {
        val writer = sessionsDocumentWriter
        if (writer == null || !usesSessionsApi(sessionId)) {
            return Result.failure(UnsupportedOperationException("Publishing is only supported for Sessions API sessions"))
        }
        return try {
            block(writer)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- Session details (patient + context) ----

    suspend fun getSessionDetails(sessionId: String): Result<SessionDetails> {
        val service = sessionsApiService
            ?: return Result.failure(UnsupportedOperationException("Session details need the Sessions API"))
        return try {
            when (val response = service.listSessionDocuments(sessionId)) {
                is NetworkResponse.Success -> Result.success(response.body.toSessionDetails(sessionId))
                is NetworkResponse.ServerError ->
                    Result.failure(Exception("Error reading session details: HTTP ${response.code}"))
                is NetworkResponse.NetworkError -> Result.failure(response.error)
                is NetworkResponse.UnknownError -> Result.failure(response.error)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- Delete session ----

    /** Deletes the session on the server. A 404 counts as success: it is already gone. */
    /**
     * Runs [templateId]'s AG-UI agent for the session and returns its final state (with the note's
     * `sections`), as ekascribe-web's agent run: STATE_SNAPSHOT replaces the state, STATE_DELTA
     * patches it, RUN_FINISHED ends it, RUN_ERROR fails it.
     */
    suspend fun runNoteAgent(
        sessionId: String,
        templateId: String,
        documentId: String?,
        onState: ((JsonObject) -> Unit)? = null,
        onTokenUsage: ((TokenUsage) -> Unit)? = null,
    ): Result<JsonObject> = withContext(Dispatchers.IO) {
        val client = agentStreamClient
            ?: return@withContext Result.failure(UnsupportedOperationException("The note agent needs the Sessions API"))
        try {
            val body = JsonObject().apply {
                addProperty("thread_id", sessionId)
                addProperty("run_id", java.util.UUID.randomUUID().toString())
                add("state", JsonObject())
                add("messages", com.google.gson.JsonArray())
                add("tools", com.google.gson.JsonArray())
                add("context", com.google.gson.JsonArray())
                add("forwarded_props", JsonObject())
            }.toString()
            var response = client.open(templateId, documentId, body)
            if (response.code == 401) {
                // An expired token: one call through the shared client refreshes it, then retry once
                response.close()
                runCatching { sessionsApiService?.listSessionDocuments(sessionId) }
                response = client.open(templateId, documentId, body)
            }
            response.use { res ->
                if (!res.isSuccessful) {
                    val error = runCatching { res.body?.string() }.getOrNull().orEmpty()
                    planExceptionOf(error)?.let { return@withContext Result.failure(it) }
                    val detail = error.take(300)
                    return@withContext Result.failure(Exception("Note agent failed: HTTP ${res.code} $detail".trim()))
                }
                val source = res.body?.source() ?: return@withContext Result.failure(Exception("Note agent sent no body"))
                var state = JsonObject()
                var finished = false
                val data = StringBuilder()
                fun event(): String? = data.toString().takeIf { it.isNotBlank() }.also { data.setLength(0) }
                fun handle(payload: String): Result<JsonObject>? {
                    val ev = runCatching { com.google.gson.JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: return null
                    when (ev.get("type")?.takeIf { it.isJsonPrimitive }?.asString) {
                        "STATE_SNAPSHOT" -> ev.get("snapshot")?.takeIf { it.isJsonObject }?.let {
                            state = it.asJsonObject.deepCopy(); onState?.invoke(state)
                        }
                        "STATE_DELTA" -> ev.get("delta")?.takeIf { it.isJsonArray }?.let {
                            state = JsonPatch.apply(state, it.asJsonArray); onState?.invoke(state)
                        }
                        // Sent just before RUN_FINISHED, with this run already counted
                        "CUSTOM" -> if (ev.get("name")?.takeIf { it.isJsonPrimitive }?.asString == "token_usage") {
                            ev.get("value").toTokenUsage()?.let { onTokenUsage?.invoke(it) }
                        }
                        "RUN_FINISHED" -> finished = true
                        "RUN_ERROR" -> return Result.failure(
                            Exception("Note agent error: " + (ev.get("message")?.takeIf { it.isJsonPrimitive }?.asString ?: "unknown"))
                        )
                    }
                    return null
                }
                while (!finished) {
                    coroutineContext.ensureActive()
                    val line = source.readUtf8Line() ?: break
                    if (line.isEmpty()) {
                        event()?.let { payload -> handle(payload)?.let { return@withContext it } }
                    } else if (line.startsWith("data:")) {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(line.removePrefix("data:").trimStart())
                    }
                }
                // A stream that closes without a final blank line still carries its last event
                event()?.let { payload -> handle(payload)?.let { return@withContext it } }
                if (finished) Result.success(state)
                else Result.failure(Exception("Note agent stream closed before RUN_FINISHED"))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun suggestDoctors(name: String, specialization: String?): Result<List<DoctorSuggestion>> {
        return try {
            when (val response = apiService.suggestDoctors(name, specialization?.takeIf { it.isNotBlank() })) {
                is NetworkResponse.Success -> {
                    val body = response.body
                    // {"doctors": [...]} or the same inside "data"
                    val doctors = (body.getAsJsonObject("data")?.getAsJsonArray("doctors")
                        ?: body.getAsJsonArray("doctors"))
                    val list = doctors?.mapNotNull { element ->
                        val o = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                        fun field(key: String) = o.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                        val id = field("doctor_id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                        val doctorName = field("name")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                        DoctorSuggestion(id, doctorName, field("specialization")?.ifEmpty { null }, field("city")?.ifEmpty { null })
                    }.orEmpty()
                    Result.success(list)
                }
                is NetworkResponse.ServerError -> Result.failure(Exception("Doctor suggestions failed: HTTP ${response.code}"))
                is NetworkResponse.NetworkError -> Result.failure(response.error)
                is NetworkResponse.UnknownError -> Result.failure(response.error)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun suggestValues(
        conceptType: String,
        id: String,
        contextIds: List<String>,
        diagnosisIds: List<String>,
    ): Result<Map<String, String>> {
        return try {
            val body = JsonObject().apply {
                addProperty("concept_type", conceptType)
                addProperty("id", id)
                if (contextIds.isNotEmpty()) add("context_ids", com.google.gson.JsonArray().apply { contextIds.forEach { add(it) } })
                if (diagnosisIds.isNotEmpty()) add("diagnosis_ids", com.google.gson.JsonArray().apply { diagnosisIds.forEach { add(it) } })
            }
            when (val response = apiService.memorySuggest(body)) {
                is NetworkResponse.Success -> {
                    val sig = response.body.get("sig")?.takeIf { it.isJsonObject }?.asJsonObject
                        ?: response.body.getAsJsonObject("data")?.get("sig")?.takeIf { it.isJsonObject }?.asJsonObject
                    // Only plain values are suggestions (web drops objects, nulls and blanks)
                    val values = sig?.entrySet()?.mapNotNull { (key, value) ->
                        val text = value.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
                            ?.takeUnless { it.isBoolean }?.asString?.trim()
                        text?.takeIf { it.isNotEmpty() }?.let { key to it }
                    }?.toMap().orEmpty()
                    Result.success(values)
                }
                is NetworkResponse.ServerError -> Result.failure(Exception("Suggested values failed: HTTP ${response.code}"))
                is NetworkResponse.NetworkError -> Result.failure(response.error)
                is NetworkResponse.UnknownError -> Result.failure(response.error)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteSession(sessionId: String): Result<Unit> {
        return try {
            when (val response = apiService.deleteSession(sessionId)) {
                is NetworkResponse.Success -> Result.success(Unit)
                is NetworkResponse.ServerError ->
                    if (response.code == 404) {
                        logger.info(TAG, "Delete session: $sessionId not found on server, treating as deleted")
                        Result.success(Unit)
                    } else {
                        Result.failure(Exception("Error deleting session: HTTP ${response.code}"))
                    }
                is NetworkResponse.NetworkError -> Result.failure(response.error)
                is NetworkResponse.UnknownError -> Result.failure(response.error)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- Private helpers ----

    private suspend fun usesSessionsApi(sessionId: String): Boolean =
        sessionApiRouter?.usesSessionsApi(sessionId) ?: false

    private suspend fun sessionsFetcherFor(sessionId: String): SessionsResultFetcher? {
        val fetcher = sessionsResultFetcher ?: return null
        return if (usesSessionsApi(sessionId)) fetcher else null
    }

    /** A session from another client that the Sessions API does not know: read it the legacy way. */
    private suspend fun SessionFetchState?.shouldFallBackToLegacy(sessionId: String): Boolean =
        this is SessionFetchState.Error && notOnSessionsApi &&
                sessionApiRouter?.fallBackToLegacy(sessionId) == true

    private fun SessionFetchState?.toResult(
        mapper: (ScribeResultResponse) -> SessionResult
    ): Result<SessionResult> = when (this) {
        is SessionFetchState.Done -> Result.success(mapper(result))
        is SessionFetchState.Processing -> Result.failure(Exception("Session still processing"))
        is SessionFetchState.Expired -> Result.failure(Exception("Session expired"))
        is SessionFetchState.Error -> Result.failure(Exception(message))
        null -> Result.failure(Exception("Failed to get output"))
    }

    private suspend fun fetchResult(
        sessionId: String,
        templateId: String?,
        mapper: (ScribeResultResponse) -> SessionResult
    ): Result<SessionResult> {
        return try {
            sessionsFetcherFor(sessionId)?.let { fetcher ->
                val state = fetcher.fetch(sessionId)
                if (!state.shouldFallBackToLegacy(sessionId)) return state.toResult(mapper)
                logger.info(TAG, "Not on the Sessions API, reading legacy: $sessionId")
            }
            when (val response = apiService.getTransactionResult(sessionId, templateId)) {
                is NetworkResponse.Success -> {
                    if (response.code == 202) {
                        Result.failure(Exception("Session still processing"))
                    } else {
                        Result.success(mapper(response.body))
                    }
                }

                is NetworkResponse.ServerError -> {
                    Result.failure(Exception(response.body?.toString() ?: "Server error"))
                }

                is NetworkResponse.NetworkError -> Result.failure(response.error)
                is NetworkResponse.UnknownError -> Result.failure(response.error)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun pollResult(
        sessionId: String,
        templateId: String?,
        pollMaxRetries: Int,
        pollDelayMs: Long,
        mapper: (ScribeResultResponse) -> SessionResult
    ): Result<SessionResult> {
        return try {
            sessionsFetcherFor(sessionId)?.let { fetcher ->
                val state = fetcher.poll(sessionId, pollMaxRetries, pollDelayMs)
                if (!state.shouldFallBackToLegacy(sessionId)) return state.toResult(mapper)
                logger.info(TAG, "Not on the Sessions API, polling legacy: $sessionId")
            }
            repeat(pollMaxRetries) {
                when (val response = apiService.getTransactionResult(sessionId, templateId)) {
                    is NetworkResponse.Success -> {
                        if (response.code != 202) {
                            return Result.success(mapper(response.body))
                        }
                    }

                    is NetworkResponse.ServerError -> {
                        logger.warn(TAG, "Poll server error: ${response.body}")
                    }

                    is NetworkResponse.NetworkError -> {
                        logger.warn(TAG, "Poll network error: ${response.error.message}")
                    }

                    is NetworkResponse.UnknownError -> {
                        logger.warn(TAG, "Poll unknown error: ${response.error.message}")
                    }
                }
                delay(pollDelayMs)
            }
            Result.failure(Exception("Failed to get output"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
