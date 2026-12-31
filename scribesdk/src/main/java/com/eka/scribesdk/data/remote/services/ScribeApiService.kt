package com.eka.scribesdk.data.remote.services

import com.eka.scribesdk.data.remote.models.AwsS3ConfigResponse
import com.eka.scribesdk.data.remote.models.requests.InitTransactionRequest
import com.eka.scribesdk.data.remote.models.requests.SessionContextRequest
import com.eka.scribesdk.data.remote.models.requests.StopTransactionRequest
import com.eka.scribesdk.data.remote.models.requests.UpdateSessionRequest
import com.eka.scribesdk.data.remote.models.requests.UpdateTemplatesRequest
import com.eka.scribesdk.data.remote.models.requests.UpdateUserConfigRequest
import com.eka.scribesdk.data.remote.models.responses.GetConfigResponse
import com.eka.scribesdk.data.remote.models.responses.HistoryResponse
import com.eka.scribesdk.data.remote.models.responses.InitTransactionResponse
import com.eka.scribesdk.data.remote.models.responses.ScribeResultResponse
import com.eka.scribesdk.data.remote.models.responses.StopTransactionResponse
import com.eka.scribesdk.data.remote.models.responses.TemplateConversionResponse
import com.eka.scribesdk.data.remote.models.responses.TemplatesResponse
import com.eka.scribesdk.data.remote.models.responses.UpdateSessionResponse
import com.eka.scribesdk.data.remote.models.responses.UpdateTemplateResponse
import com.eka.scribesdk.data.remote.models.responses.UpdateUserConfigResponse
import com.google.gson.JsonObject
import com.haroldadmin.cnradapter.NetworkResponse
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.HTTP
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.QueryMap
import retrofit2.http.Url

internal interface ScribeApiService {
    @GET
    suspend fun getS3Config(
        @Url url: String
    ): NetworkResponse<AwsS3ConfigResponse, AwsS3ConfigResponse>

    @POST("voice/api/v2/transaction/init/{session_id}")
    suspend fun initTransaction(
        @Path("session_id") sessionId: String,
        @Body request: InitTransactionRequest
    ): NetworkResponse<InitTransactionResponse, InitTransactionResponse>

    @POST("voice/api/v2/transaction/stop/{session_id}")
    suspend fun stopTransaction(
        @Path("session_id") sessionId: String,
        @Body request: StopTransactionRequest
    ): NetworkResponse<StopTransactionResponse, StopTransactionResponse>

    @POST("voice/api/v2/transaction/commit/{session_id}")
    suspend fun commitTransaction(
        @Path("session_id") sessionId: String,
        @Body request: StopTransactionRequest
    ): NetworkResponse<StopTransactionResponse, StopTransactionResponse>

    @GET("voice/api/v3/status/{session_id}")
    suspend fun getTransactionResult(
        @Path("session_id") sessionId: String,
        @Query("template_id") templateId: String? = null
    ): NetworkResponse<ScribeResultResponse, ScribeResultResponse>

    @POST("voice/api/v1/transaction/{session_id}/convert-to-template/{template_id}")
    suspend fun convertTransactionResult(
        @Path("session_id") sessionId: String,
        @Path("template_id") templateId: String,
    ): NetworkResponse<TemplateConversionResponse, TemplateConversionResponse>

    @PATCH("voice/api/v3/status/{session_id}")
    suspend fun updateSessionOutput(
        @Path("session_id") sessionId: String,
        @Body request: UpdateSessionRequest
    ): NetworkResponse<UpdateSessionResponse, UpdateSessionResponse>

    @GET("voice/api/v1/template")
    suspend fun getTemplates(): NetworkResponse<TemplatesResponse, TemplatesResponse>

    // The config address needs its last slash, as web has it: without it the server answers 404
    @PUT("voice/api/v2/config/")
    suspend fun updateTemplates(
        @Body requestBody: UpdateTemplatesRequest
    ): NetworkResponse<UpdateTemplateResponse, UpdateTemplateResponse>

    @GET("voice/api/v2/config/")
    suspend fun getUserConfig(): NetworkResponse<GetConfigResponse, GetConfigResponse>

    @PUT("voice/api/v2/config/")
    suspend fun updateUserConfig(
        @Body request: UpdateUserConfigRequest
    ): NetworkResponse<UpdateUserConfigResponse, UpdateUserConfigResponse>

    /** Starts the doctor's one Ask AI trial: `{request_type: "user", data: {start_ask_ai_trial: true}}`. */
    @PUT("voice/api/v2/config/")
    suspend fun startAskAiTrial(@Body request: JsonObject): NetworkResponse<JsonObject, JsonObject>

    /** Today's AI note allowance: `{status, data: {plan, used_tokens, limit_tokens, ...}}`. */
    @GET("voice/api/v2/config/token-usage")
    suspend fun getTokenUsage(): NetworkResponse<JsonObject, JsonObject>

    @GET("voice/api/v2/transaction/history")
    suspend fun getHistory(
        @QueryMap queries: Map<String, String>
    ): NetworkResponse<HistoryResponse, HistoryResponse>

    /** Adds past sessions / attachments to the session context (same as ekascribe-ts-sdk). */
    @PATCH("voice/api/v1/sessions/{session_id}/context")
    suspend fun addSessionContext(
        @Path("session_id") sessionId: String,
        @Body request: SessionContextRequest
    ): NetworkResponse<JsonObject, JsonObject>

    /** Removes past sessions / attachments from the session context. */
    @HTTP(method = "DELETE", path = "voice/api/v1/sessions/{session_id}/context", hasBody = true)
    suspend fun removeSessionContext(
        @Path("session_id") sessionId: String,
        @Body request: SessionContextRequest
    ): NetworkResponse<JsonObject, JsonObject>

    /** Doctors whose name matches [name], for a referral (`{"doctors": [{doctor_id, name, ...}]}`). */
    @GET("voice/api/v1/doctors/suggest")
    suspend fun suggestDoctors(
        @Query("name") name: String,
        @Query("specialization") specialization: String? = null
    ): NetworkResponse<JsonObject, JsonObject>

    /**
     * The doctor's usual values for a concept (`{"sig": {...}, "medications": [...]}`), as web's
     * "Suggested values": body `{concept_type, id, context_ids?, diagnosis_ids?}`.
     */
    @POST("voice/api/v1/memory/suggest")
    suspend fun memorySuggest(@Body body: JsonObject): NetworkResponse<JsonObject, JsonObject>

    /** Deletes the session and its output on the server (same as deleteSession in the web SDK). */
    @DELETE("voice/api/v2/transaction/{session_id}")
    suspend fun deleteSession(
        @Path("session_id") sessionId: String
    ): NetworkResponse<JsonObject, JsonObject>
}
