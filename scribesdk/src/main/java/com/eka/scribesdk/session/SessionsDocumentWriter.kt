package com.eka.scribesdk.session

import com.eka.scribesdk.api.models.PublishException
import com.eka.scribesdk.api.models.PublishFailureReason
import com.eka.scribesdk.api.models.PublishState
import com.eka.scribesdk.api.models.PublishStatus
import com.eka.scribesdk.api.models.PublishDocumentType
import com.eka.scribesdk.api.models.EventType
import com.eka.scribesdk.api.models.SessionEvent
import com.eka.scribesdk.api.models.SessionEventName
import com.eka.scribesdk.api.models.SessionData
import com.eka.scribesdk.common.logging.Logger
import com.eka.scribesdk.data.remote.models.requests.UpsertDocumentRequest
import com.eka.scribesdk.data.remote.models.responses.AndroidBase64Codec
import com.eka.scribesdk.data.remote.models.responses.Base64Codec
import com.eka.scribesdk.data.remote.models.responses.CONTEXT
import com.eka.scribesdk.data.remote.models.responses.CONTEXT_NAME
import com.eka.scribesdk.data.remote.models.responses.contextPlaceholderId
import com.eka.scribesdk.data.remote.models.responses.DocumentEnvelopeResponse
import com.eka.scribesdk.data.remote.models.responses.readableMessage
import com.eka.scribesdk.data.remote.services.SessionsApiService
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.haroldadmin.cnradapter.NetworkResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Saves edited documents for Sessions API sessions:
 * `POST /voice/api/v1/documents {session_id, document_id}` -> pre-signed URL -> PUT the content.
 *
 * Mirrors the web client: the content is stored base64-encoded with `Content-Type: text/plain`
 * (that is how the web editor and GET /sessions read it back). [SessionData.data] is already base64.
 * On a failed PUT it fetches a fresh URL once and retries.
 *
 * Like the web editor, a note already published to the EMR (`publish.emr_webhook.status ==
 * "success"`) is marked unpublished before its content changes, so the EMR is not left holding
 * a version that no longer matches the note.
 *
 * A session without a context document shows an empty Context note ([contextPlaceholderId]);
 * saving it first creates the document (`type: context`, as the web does), then saves the text.
 */
internal class SessionsDocumentWriter(
    private val apiService: SessionsApiService,
    private val logger: Logger,
    /** Publish events for the app's analytics (the same steps web tracks). */
    private val onEvent: (SessionEvent) -> Unit = {},
    /** POSTs the PDF to a signed S3 form; returns the HTTP status (0 if the request failed). Replaceable in tests. */
    private val postPdf: suspend (url: String, fields: Map<String, String>, pdf: ByteArray) -> Int =
        { url, fields, pdf -> defaultPostPdf(url, fields, pdf) },
    /** PUTs [body] to a pre-signed URL; returns true on 2xx. Replaceable in tests. */
    private val putContent: suspend (url: String, body: String) -> Boolean = { url, body -> defaultPut(url, body) }
) {
    companion object {
        private const val TAG = "SessionsDocumentWriter"
        private const val CONTENT_TYPE = "text/plain"
        private const val STATUS_PUBLISHED = "success"
        private const val STATUS_UNPUBLISHED = "unpublished"
        private val STATUSES_IN_PROGRESS = setOf("in_progress", "in-progress", "pending", "processing", "queued")
        private val STATUSES_FAILED = setOf("failed", "failure", "error")

        private const val PDF_FILE_NAME = "document.pdf"
        private const val PDF_CONTENT_TYPE = "application/pdf"

        /** S3 answers 403 when the signed upload form has expired; the web fetches a new form once. */
        private const val VAULT_FORM_EXPIRED = 403

        /** Below this a timestamp is in seconds (the web and [unpublish] write seconds). */
        private const val MILLIS_THRESHOLD = 100_000_000_000L

        /** Reads `{"emr_webhook": {"status": ..., "updated_at": ...}}`; a missing block is not published. */
        internal fun parsePublishStatus(publish: JsonObject?): PublishStatus {
            val webhook = publish?.get("emr_webhook")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: return PublishStatus(PublishState.NOT_PUBLISHED, updatedAtMs = null, rawStatus = null)
            val raw = webhook.get("status")?.takeIf { it.isJsonPrimitive }?.asString
            val state = when {
                raw == null -> PublishState.NOT_PUBLISHED
                raw.equals(STATUS_PUBLISHED, ignoreCase = true) -> PublishState.PUBLISHED
                raw.lowercase() in STATUSES_IN_PROGRESS -> PublishState.IN_PROGRESS
                raw.lowercase() in STATUSES_FAILED -> PublishState.FAILED
                else -> PublishState.NOT_PUBLISHED
            }
            val updatedAt = webhook.epochMs("updated_at")
            // Web's getLastPublishedAt: the publish time, kept in published_at once an edit unpublishes
            val lastPublishedAt = if (state == PublishState.PUBLISHED) updatedAt else webhook.epochMs("published_at")
            return PublishStatus(state, updatedAt, raw, lastPublishedAt)
        }

        /** An epoch field in seconds or millis (the web writes seconds), as millis. */
        private fun JsonObject.epochMs(field: String): Long? =
            get(field)
                ?.takeIf { it.isJsonPrimitive }
                ?.asString
                ?.toDoubleOrNull()
                ?.toLong()
                ?.takeIf { it > 0 }
                ?.let { if (it < MILLIS_THRESHOLD) it * 1000 else it }

        /**
         * The sections to publish, with `payload.ai_suggestions` removed (as the web does before
         * publishing). Null when [json] is not a JSON array or holds no sections.
         */
        internal fun parseSections(json: String): JsonArray? {
            val parsed = try {
                JsonParser.parseString(json)
            } catch (e: Exception) {
                return null
            }
            if (!parsed.isJsonArray || parsed.asJsonArray.size() == 0) return null
            val sections = JsonArray()
            parsed.asJsonArray.forEach { element ->
                val section = element.deepCopy()
                if (section.isJsonObject) {
                    section.asJsonObject.get("payload")
                        ?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.remove("ai_suggestions")
                }
                sections.add(section)
            }
            return sections
        }

        /** Reads `{"data": {"upload": {"url": ..., "fields": {...}}}}`; null when the URL is missing. */
        internal fun parseVaultUploadForm(body: JsonObject): VaultUploadForm? {
            val upload = body.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("upload")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: return null
            val url = upload.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotBlank() }
                ?: return null
            // Gson keeps the server's field order; S3 needs the signed fields before the file
            val fields = LinkedHashMap<String, String>()
            upload.get("fields")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (key, value) ->
                if (value.isJsonPrimitive) fields[key] = value.asString
            }
            return VaultUploadForm(url, fields)
        }

        // Plain client: pre-signed URLs carry their own auth and reject an extra Authorization header
        private val plainClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
        }

        private suspend fun defaultPut(url: String, body: String): Boolean = withContext(Dispatchers.IO) {
            // Bytes, not String: a String body would send "text/plain; charset=utf-8" and could
            // break a URL signed for exactly "text/plain"
            val request = Request.Builder()
                .url(url)
                .put(body.toByteArray(Charsets.UTF_8).toRequestBody(CONTENT_TYPE.toMediaType()))
                .build()
            plainClient.newCall(request).execute().use { it.isSuccessful }
        }

        /** Signed fields first, then the PDF as `file`, like the web's vault upload. */
        private suspend fun defaultPostPdf(url: String, fields: Map<String, String>, pdf: ByteArray): Int =
            withContext(Dispatchers.IO) {
                val body = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .apply {
                        fields.forEach { (key, value) -> addFormDataPart(key, value) }
                        addFormDataPart("file", PDF_FILE_NAME, pdf.toRequestBody(PDF_CONTENT_TYPE.toMediaType()))
                    }
                    .build()
                try {
                    plainClient.newCall(Request.Builder().url(url).post(body).build()).execute().use { it.code }
                } catch (e: IOException) {
                    0
                }
            }
    }

    /** Signed S3 form for a note's PDF copy in the vault. */
    internal data class VaultUploadForm(val url: String, val fields: Map<String, String>)

    private val gson = Gson()

    /** sessionId -> context document created here, so a second save does not create another. */
    private val createdContexts = ConcurrentHashMap<String, String>()
    private val createContextLock = Mutex()

    /** Saves each item; fails on the first document that can't be saved. */
    suspend fun save(sessionId: String, updatedData: List<SessionData>): Result<Boolean> {
        for (item in updatedData) {
            if (item.documentId.isBlank()) {
                return Result.failure(IllegalArgumentException("documentId is required to save ${item.templateId}"))
            }
            val target = if (item.documentId == contextPlaceholderId(sessionId)) {
                val documentId = contextDocumentId(sessionId).getOrElse { return Result.failure(it) }
                item.copy(documentId = documentId)
            } else {
                item
            }
            val saved = saveOne(sessionId, target)
            if (saved.isFailure) return saved
        }
        return Result.success(true)
    }

    /**
     * Saves the doctor's free-text context for the session (its `context` document), creating the
     * document on first save. The session must already exist on the server.
     */
    suspend fun saveContextText(
        sessionId: String,
        text: String,
        tiptapJson: String? = null,
        codec: Base64Codec = AndroidBase64Codec
    ): Result<Boolean> = save(
        sessionId,
        listOf(
            SessionData(
                templateId = CONTEXT,
                documentId = contextPlaceholderId(sessionId),
                data = codec.encode(text),
                tiptapJson = tiptapJson,
            )
        )
    )

    /** The context document made for [sessionId] here, created on first use. */
    private suspend fun contextDocumentId(sessionId: String): Result<String> = createContextLock.withLock {
        createdContexts[sessionId]?.let { return Result.success(it) }
        val request = UpsertDocumentRequest(sessionId = sessionId, type = CONTEXT, documentName = CONTEXT_NAME)
        when (val response = apiService.upsertDocument(gson.toJsonTree(request).asJsonObject)) {
            is NetworkResponse.Success -> {
                val documentId = response.body.data?.documentId
                    ?: return Result.failure(Exception("No context document returned for $sessionId"))
                logger.info(TAG, "Context document created: $documentId (session $sessionId)")
                createdContexts[sessionId] = documentId
                Result.success(documentId)
            }

            is NetworkResponse.ServerError ->
                Result.failure(Exception(response.body.readableMessage("Create context failed (HTTP ${response.code})")))

            is NetworkResponse.NetworkError -> Result.failure(response.error)
            is NetworkResponse.UnknownError -> Result.failure(response.error)
        }
    }

    private suspend fun saveOne(sessionId: String, item: SessionData): Result<Boolean> {
        repeat(2) { attempt ->
            val document = fetchDocument(sessionId, item.documentId).getOrElse { return Result.failure(it) }
            val url = document.presignedUrl
            if (url.isNullOrBlank()) return Result.failure(Exception("No upload URL returned for ${item.documentId}"))
            if (attempt == 0 && document.isPublishedToEmr()) unpublish(sessionId, item.documentId, document.publish)
            val ok = try {
                putContent(url, item.data)
            } catch (e: Exception) {
                logger.warn(TAG, "PUT failed for ${item.documentId}: ${e.message}", e)
                false
            }
            if (ok) {
                val json = item.tiptapJson
                if (!json.isNullOrBlank()) {
                    val formatted = saveTiptap(sessionId, item.documentId, json)
                    if (formatted.isFailure) return formatted
                }
                logger.info(TAG, "Document saved: ${item.documentId} (session $sessionId)")
                return Result.success(true)
            }
            logger.warn(TAG, "PUT rejected for ${item.documentId}, attempt ${attempt + 1}/2")
        }
        return Result.failure(Exception("Failed to upload document content for ${item.documentId}"))
    }

    /**
     * Publishes the note to the EMR the way the web app does. Two steps run together:
     * 1. `POST /sessions/{id}/documents/{doc}/publish` with `{"sections": [...]}`, the doctor's final
     *    note. The backend requires the sections.
     * 2. The reviewed [pdf] goes to the vault: `GET .../vault-upload` returns a signed S3 form and
     *    the PDF is posted to it. An expired form (403) is fetched again once.
     *
     * If either step fails, the result is a [PublishException] naming the step. Otherwise it is
     * the new state; [PublishState.IN_PROGRESS] when the EMR has not confirmed yet (call
     * [publishStatus] later to refresh it).
     */
    suspend fun publish(
        sessionId: String,
        documentId: String,
        sectionsJson: String,
        pdf: ByteArray,
        documentType: PublishDocumentType? = null
    ): Result<PublishStatus> {
        event(
            sessionId, documentId, SessionEventName.PUBLISH_REQUESTED, EventType.INFO, "Publish requested",
            *listOfNotNull(documentType?.let { "document_type" to it.id }).toTypedArray()
        )
        val sections = parseSections(sectionsJson)
            ?: return publishBlocked(sessionId, documentId, PublishFailureReason.NO_SECTIONS, "There is nothing to publish yet")
        if (pdf.isEmpty()) {
            return publishBlocked(sessionId, documentId, PublishFailureReason.PDF_GENERATION_FAILED, "The PDF copy of the note is empty")
        }
        val body = JsonObject().apply {
            add("sections", sections)
            documentType?.let { addProperty("publish_document_type", it.id) }
        }

        // The publish call and the PDF upload don't depend on each other, so they run together
        val (response, pdfUpload) = coroutineScope {
            val publishCall = async { apiService.publishDocument(sessionId, documentId, body) }
            val pdfCall = async { uploadPdf(sessionId, documentId, pdf, documentType) }
            publishCall.await() to pdfCall.await()
        }

        val accepted: JsonObject? = when (response) {
            is NetworkResponse.Success -> response.body
            is NetworkResponse.ServerError -> return publishFailed(
                sessionId, documentId,
                publishFailure(
                    PublishFailureReason.PUBLISH_REJECTED,
                    response.body.readableMessage("Publish failed (HTTP ${response.code})")
                ),
                statusCode = response.code
            )

            is NetworkResponse.NetworkError -> return publishFailed(
                sessionId, documentId,
                publishFailure(PublishFailureReason.NETWORK_ERROR, "Couldn't reach the server", response.error)
            )

            // A 2xx with an empty body (the 202 the backend sends) lands here; that is still accepted
            is NetworkResponse.UnknownError ->
                if (response.response?.isSuccessful == true) null
                else return publishFailed(
                    sessionId, documentId,
                    publishFailure(PublishFailureReason.NETWORK_ERROR, "Couldn't reach the server", response.error)
                )
        }
        pdfUpload.exceptionOrNull()?.let { return publishFailed(sessionId, documentId, Result.failure(it)) }

        logger.info(TAG, "Published $documentId (session $sessionId) with ${sections.size()} sections and the PDF")
        val fromResponse = accepted?.get("data")
            ?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("publish")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.let { parsePublishStatus(it) }
        val status = (fromResponse?.takeIf { it.state != PublishState.NOT_PUBLISHED }
            ?: publishStatus(documentId).getOrNull()).afterAcceptedPublish()
            .let { if (it.documentType == null && documentType != null) it.copy(documentType = documentType) else it }
        event(
            sessionId, documentId, SessionEventName.PUBLISH_SUCCESS, EventType.SUCCESS, "Published",
            "state" to status.state.name, "section_count" to sections.size().toString()
        )
        return Result.success(status)
    }

    private fun <T> publishBlocked(
        sessionId: String,
        documentId: String,
        reason: PublishFailureReason,
        message: String
    ): Result<T> {
        event(sessionId, documentId, SessionEventName.PUBLISH_BLOCKED, EventType.ERROR, message, "reason" to reason.name)
        return publishFailure(reason, message)
    }

    /** Sends PUBLISH_FAILED for [result] (a failure) with its reason, and returns it. */
    private fun <T> publishFailed(
        sessionId: String,
        documentId: String,
        result: Result<T>,
        statusCode: Int? = null
    ): Result<T> {
        val error = result.exceptionOrNull()
        val reason = (error as? PublishException)?.reason ?: PublishFailureReason.NETWORK_ERROR
        val extra = buildList {
            add("reason" to reason.name)
            statusCode?.let { add("status_code" to it.toString()) }
        }
        event(sessionId, documentId, SessionEventName.PUBLISH_FAILED, EventType.ERROR, error?.message ?: "Publish failed", *extra.toTypedArray())
        return result
    }

    private fun event(
        sessionId: String,
        documentId: String,
        name: SessionEventName,
        type: EventType,
        message: String,
        vararg metadata: Pair<String, String>
    ) {
        try {
            onEvent(SessionEvent(sessionId, name, type, message, mapOf("document_id" to documentId, *metadata)))
        } catch (e: Exception) {
            logger.warn(TAG, "Publish event listener failed", e)
        }
    }

    /** Gets the vault form and posts the PDF to it, fetching a fresh form once if it expired. */
    private suspend fun uploadPdf(
        sessionId: String,
        documentId: String,
        pdf: ByteArray,
        documentType: PublishDocumentType?
    ): Result<Unit> {
        val form = vaultUploadForm(sessionId, documentId, documentType)
            ?: return publishFailure(PublishFailureReason.PDF_UPLOAD_REJECTED, "Couldn't get the upload form for the PDF")
        var status = postPdf(form.url, form.fields, pdf)
        if (status == VAULT_FORM_EXPIRED) {
            logger.info(TAG, "Vault upload form expired for $documentId, fetching a new one")
            event(sessionId, documentId, SessionEventName.PUBLISH_VAULT_FORM_EXPIRED, EventType.INFO, "Vault upload form expired")
            vaultUploadForm(sessionId, documentId, documentType)?.let { status = postPdf(it.url, it.fields, pdf) }
        }
        return if (status in 200..399) {
            Result.success(Unit)
        } else {
            publishFailure(PublishFailureReason.PDF_UPLOAD_REJECTED, "The PDF copy failed to upload (HTTP $status)")
        }
    }

    private suspend fun vaultUploadForm(
        sessionId: String,
        documentId: String,
        documentType: PublishDocumentType?
    ): VaultUploadForm? =
        when (val response = apiService.getVaultUploadForm(sessionId, documentId, documentType?.id)) {
            is NetworkResponse.Success -> parseVaultUploadForm(response.body).also {
                if (it == null) logger.warn(TAG, "Vault upload form missing in the response for $documentId")
            }

            is NetworkResponse.ServerError -> {
                logger.warn(TAG, "Vault upload form failed for $documentId: ${response.body.readableMessage("HTTP ${response.code}")}")
                null
            }

            is NetworkResponse.NetworkError -> {
                logger.warn(TAG, "Vault upload form failed for $documentId", response.error)
                null
            }

            is NetworkResponse.UnknownError -> {
                logger.warn(TAG, "Vault upload form failed for $documentId", response.error)
                null
            }
        }

    private fun <T> publishFailure(
        reason: PublishFailureReason,
        message: String,
        cause: Throwable? = null
    ): Result<T> {
        logger.warn(TAG, "Publish failed ($reason): $message", cause)
        return Result.failure(PublishException(reason, message, cause))
    }

    /** The note's current publish state, from Get Document. */
    suspend fun publishStatus(documentId: String): Result<PublishStatus> =
        when (val response = apiService.getDocument(documentId)) {
            is NetworkResponse.Success -> {
                val data = response.body.data
                if (data == null) Result.failure(Exception("No document returned for $documentId"))
                else Result.success(
                    parsePublishStatus(data.publish).copy(documentType = PublishDocumentType.fromId(data.publishDocumentType))
                )
            }

            is NetworkResponse.ServerError ->
                Result.failure(Exception(response.body.readableMessage("Get document failed (HTTP ${response.code})")))

            is NetworkResponse.NetworkError -> Result.failure(response.error)
            is NetworkResponse.UnknownError -> Result.failure(response.error)
        }

    /** The publish call succeeded, so "not published" (or no read-back) means the EMR has not confirmed yet. */
    private fun PublishStatus?.afterAcceptedPublish(): PublishStatus =
        if (this == null || state == PublishState.NOT_PUBLISHED) {
            PublishStatus(PublishState.IN_PROGRESS, updatedAtMs = this?.updatedAtMs, rawStatus = this?.rawStatus)
        } else {
            this
        }

    private fun DocumentEnvelopeResponse.DocumentData.isPublishedToEmr(): Boolean {
        val webhook = publish?.get("emr_webhook")?.takeIf { it.isJsonObject }?.asJsonObject ?: return false
        val status = webhook.get("status")?.takeIf { it.isJsonPrimitive }?.asString
        return status.equals(STATUS_PUBLISHED, ignoreCase = true)
    }

    /**
     * Mirrors the web's unpublish; a failure is logged and the edit is still saved. Like web it keeps
     * the last publish time in `published_at`, so "Last published" survives the edit.
     */
    private suspend fun unpublish(sessionId: String, documentId: String, current: JsonObject?) {
        val lastPublishedSec = parsePublishStatus(current).lastPublishedAtMs?.let { it / 1000 }
        val publish = JsonObject().apply {
            add("emr_webhook", JsonObject().apply {
                addProperty("status", STATUS_UNPUBLISHED)
                addProperty("updated_at", System.currentTimeMillis() / 1000)
                lastPublishedSec?.let { addProperty("published_at", it) }
            })
        }
        val request = UpsertDocumentRequest(sessionId = sessionId, documentId = documentId, publish = publish)
        val body = gson.toJsonTree(request).asJsonObject
        when (val response = apiService.upsertDocument(body)) {
            is NetworkResponse.Success -> logger.info(TAG, "Unpublished $documentId before saving the edit")
            is NetworkResponse.ServerError ->
                logger.warn(TAG, "Unpublish failed for $documentId: ${response.body.readableMessage("HTTP ${response.code}")}")

            is NetworkResponse.NetworkError -> logger.warn(TAG, "Unpublish failed for $documentId", response.error)
            is NetworkResponse.UnknownError -> logger.warn(TAG, "Unpublish failed for $documentId", response.error)
        }
    }

    /** The formatted note, or null when this document has none. */
    suspend fun readTiptap(documentId: String): Result<String?> =
        when (val response = apiService.getDocument(documentId)) {
            is NetworkResponse.Success -> {
                val json = response.body.data?.tiptapJson
                val text = when {
                    json == null || json.isJsonNull -> null
                    json.isJsonObject -> json.toString()
                    json.isJsonPrimitive && json.asJsonPrimitive.isString -> json.asString
                    else -> null
                }
                Result.success(text)
            }

            is NetworkResponse.ServerError ->
                Result.failure(Exception(response.body.readableMessage("Get document failed (HTTP ${response.code})")))

            is NetworkResponse.NetworkError -> Result.failure(response.error)
            is NetworkResponse.UnknownError -> Result.failure(response.error)
        }

    /** Writes the copy the website opens. The markdown PUT is a separate call. */
    private suspend fun saveTiptap(sessionId: String, documentId: String, json: String): Result<Boolean> {
        val parsed = try {
            JsonParser.parseString(json)
        } catch (e: Exception) {
            return Result.failure(Exception("Couldn't save the formatted note"))
        }
        if (!parsed.isJsonObject) return Result.failure(Exception("Couldn't save the formatted note"))
        val request = JsonObject().apply {
            addProperty("session_id", sessionId)
            addProperty("document_id", documentId)
            add("tiptap_json", parsed)
        }
        return when (val response = apiService.saveTiptapDocument("true", request)) {
            is NetworkResponse.Success -> Result.success(true)
            is NetworkResponse.ServerError ->
                Result.failure(Exception(response.body.readableMessage("Save formatted note failed (HTTP ${response.code})")))

            is NetworkResponse.NetworkError -> Result.failure(response.error)
            is NetworkResponse.UnknownError -> Result.failure(response.error)
        }
    }

    private suspend fun fetchDocument(
        sessionId: String,
        documentId: String
    ): Result<DocumentEnvelopeResponse.DocumentData> {
        val body = gson.toJsonTree(UpsertDocumentRequest(sessionId = sessionId, documentId = documentId)).asJsonObject
        return when (val response = apiService.upsertDocument(body)) {
            is NetworkResponse.Success -> {
                val data = response.body.data
                if (data == null) Result.failure(Exception("No document returned for $documentId"))
                else Result.success(data)
            }

            is NetworkResponse.ServerError ->
                Result.failure(Exception(response.body.readableMessage("Update document failed (HTTP ${response.code})")))

            is NetworkResponse.NetworkError -> Result.failure(response.error)
            is NetworkResponse.UnknownError -> Result.failure(response.error)
        }
    }
}
