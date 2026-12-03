package com.eka.scribesdk.data.remote.services

import com.eka.scribesdk.data.remote.models.responses.CreateSessionResponse
import com.eka.scribesdk.data.remote.models.responses.DocumentEnvelopeResponse
import com.eka.scribesdk.data.remote.models.responses.EndSessionResponse
import com.eka.scribesdk.data.remote.models.responses.GetSessionResponse
import com.eka.scribesdk.data.remote.models.responses.PatchSessionResponse
import com.eka.scribesdk.data.remote.models.responses.ProcessTemplateResponse
import com.eka.scribesdk.data.remote.models.responses.SessionAudioResponse
import com.eka.scribesdk.data.remote.models.responses.SessionsErrorResponse
import com.eka.scribesdk.data.remote.models.responses.UploadAudioResponse
import com.google.gson.JsonObject
import com.haroldadmin.cnradapter.NetworkResponse
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.Header
import retrofit2.http.Streaming
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * EkaScribe Sessions API (`/voice/v1/sessions`).
 * Docs: https://developer.eka.care/ekascribe/api-reference/sessions/overview
 *
 * Bodies are sent as [JsonObject] so optional fields are omitted instead of sent as null.
 */
internal interface SessionsApiService {

    @POST("voice/v1/sessions")
    suspend fun createSession(
        @Body request: JsonObject
    ): NetworkResponse<CreateSessionResponse, SessionsErrorResponse>

    @PATCH("voice/v1/sessions/{session_id}")
    suspend fun patchSession(
        @Path("session_id") sessionId: String,
        @Body request: JsonObject
    ): NetworkResponse<PatchSessionResponse, SessionsErrorResponse>

    /** Raw audio bytes. Content-Type is left unset; the server infers it from the file extension. */
    @POST("voice/v1/sessions/{session_id}/audio/{file_sequence}")
    suspend fun uploadAudio(
        @Path("session_id") sessionId: String,
        @Path("file_sequence") fileSequence: String,
        @Body audio: RequestBody
    ): NetworkResponse<UploadAudioResponse, SessionsErrorResponse>

    @POST("voice/v1/sessions/{session_id}/end")
    suspend fun endSession(
        @Path("session_id") sessionId: String,
        @Body request: JsonObject
    ): NetworkResponse<EndSessionResponse, SessionsErrorResponse>

    /**
     * Create (no document_id) or update (with document_id) a document. The response carries a
     * pre-signed PUT URL for the content. Docs: /ekascribe/api-reference/documents/create-update-document
     */
    @POST("voice/api/v1/documents")
    suspend fun upsertDocument(
        @Body request: JsonObject
    ): NetworkResponse<DocumentEnvelopeResponse, SessionsErrorResponse>

    /**
     * Same update as [upsertDocument], with `?tiptap_json=true` and `tiptap_json` in the body.
     * That is the formatted copy the website opens.
     */
    @POST("voice/api/v1/documents")
    suspend fun saveTiptapDocument(
        @Query("tiptap_json") tiptapJson: String,
        @Body request: JsonObject
    ): NetworkResponse<DocumentEnvelopeResponse, SessionsErrorResponse>

    /**
     * Get Document: metadata plus `presigned_url`, a GET URL for the stored text.
     * Docs: /ekascribe/api-reference/documents/get-document
     */
    @GET("voice/api/v1/documents/{document_id}")
    suspend fun getDocument(
        @Path("document_id") documentId: String
    ): NetworkResponse<DocumentEnvelopeResponse, SessionsErrorResponse>

    /**
     * "List Session Documents": the session's notes with their current names (`document_name`,
     * renames included), which [getSession] does not return. Used only for note titles; content
     * still comes from [getSession]. Spec: developer.eka.care/ekascribe/api-reference/openapi.yaml
     */
    /**
     * Runs a template's AG-UI agent for the session (`thread_id` = session id), as ekascribe-web
     * does after recording: the response is a `text/event-stream` of AG-UI events whose state
     * ends with the note's sections. [documentId] targets the note to (re)generate.
     */
    @Streaming
    @POST("voice/v1/scribe/agent/runs/{template_id}")
    suspend fun runAgent(
        @Path("template_id") templateId: String,
        @Query("document_id") documentId: String?,
        @Body body: JsonObject,
        @Header("Accept") accept: String,
        @Header("x-protocol") protocol: String,
    ): Response<ResponseBody>

    @GET("voice/api/v1/sessions/{session_id}")
    suspend fun listSessionDocuments(
        @Path("session_id") sessionId: String
    ): NetworkResponse<JsonObject, SessionsErrorResponse>

    /**
     * Process Template: generate another note for an ended session (async). Returns the new
     * `document_id`; poll [getSessionDocument] until it is done.
     * Docs: /ekascribe/api-reference/sessions/process-template
     */
    @POST("voice/v1/sessions/{session_id}/process/template/{template_id}")
    suspend fun processTemplate(
        @Path("session_id") sessionId: String,
        @Path("template_id") templateId: String
    ): NetworkResponse<ProcessTemplateResponse, SessionsErrorResponse>

    /**
     * Get Session Audio: a fresh presigned URL for the combined recording (MP3). 403
     * `audio_not_enabled` when full-audio access is off for the business; 404 `audio_not_available`
     * while it is still being combined (or after retention), `resource_not_found` for unknown sessions.
     * Docs: developer.eka.care/ekascribe/api-reference/openapi.yaml
     */
    @GET("voice/v1/sessions/{session_id}/audio")
    suspend fun getSessionAudio(
        @Path("session_id") sessionId: String
    ): NetworkResponse<SessionAudioResponse, SessionsErrorResponse>

    /** Get Session filtered to one document (documented `document_id` query parameter). */
    @GET("voice/v1/sessions/{session_id}")
    suspend fun getSessionDocument(
        @Path("session_id") sessionId: String,
        @Query("document_id") documentId: String
    ): NetworkResponse<GetSessionResponse, SessionsErrorResponse>

    /** 202 = still processing, 200 = completed, 206 = partial; 410 (expired) arrives as ServerError. */
    @GET("voice/v1/sessions/{session_id}")
    suspend fun getSession(
        @Path("session_id") sessionId: String
    ): NetworkResponse<GetSessionResponse, SessionsErrorResponse>

    /**
     * Publish Document: sends the note to the EMR. The body is `{"sections": [...]}`, which the
     * backend requires (the web app sends the same). The response is read loosely; the publish
     * state is read back with [getDocument] if needed.
     */
    @POST("voice/api/v1/sessions/{session_id}/documents/{document_id}/publish")
    suspend fun publishDocument(
        @Path("session_id") sessionId: String,
        @Path("document_id") documentId: String,
        @Body request: JsonObject
    ): NetworkResponse<JsonObject, SessionsErrorResponse>

    /**
     * Signed S3 form for the note's PDF copy in the vault: `{"data": {"upload": {"url", "fields"}}}`.
     * Same call the web app makes before uploading the reviewed PDF.
     */
    @GET("voice/api/v1/sessions/{session_id}/documents/{document_id}/vault-upload")
    suspend fun getVaultUploadForm(
        @Path("session_id") sessionId: String,
        @Path("document_id") documentId: String,
        /** The type the note is filed as (web sends it too); omitted when null. */
        @retrofit2.http.Query("publish_document_type") publishDocumentType: String? = null
    ): NetworkResponse<JsonObject, SessionsErrorResponse>
}
