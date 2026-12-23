package com.eka.scribesdk.session

import com.eka.scribesdk.api.models.OutputTemplate
import com.eka.scribesdk.api.models.PatientDetail
import com.eka.scribesdk.api.models.PublishException
import com.eka.scribesdk.api.models.PublishFailureReason
import com.eka.scribesdk.api.models.PublishDocumentType
import com.eka.scribesdk.api.models.PublishState
import com.eka.scribesdk.api.models.SessionConfig
import com.eka.scribesdk.api.models.SessionEvent
import com.eka.scribesdk.api.models.EventType
import com.eka.scribesdk.api.models.SessionEventName
import com.eka.scribesdk.api.models.SessionAudioUnavailableException
import com.eka.scribesdk.api.models.SessionData
import com.eka.scribesdk.common.logging.NoOpLogger
import com.eka.scribesdk.data.DataManager
import com.eka.scribesdk.data.ScribeRepository
import com.eka.scribesdk.data.local.db.entity.ApiFlow
import com.eka.scribesdk.data.local.db.entity.AudioChunkEntity
import com.eka.scribesdk.data.local.db.entity.SessionEntity
import com.eka.scribesdk.data.local.db.entity.TransactionStage
import com.eka.scribesdk.data.remote.models.responses.CreateSessionResponse
import com.eka.scribesdk.data.remote.models.responses.DocumentEnvelopeResponse
import com.eka.scribesdk.data.remote.models.responses.EndSessionResponse
import com.eka.scribesdk.data.remote.models.responses.GetSessionResponse
import com.eka.scribesdk.data.remote.models.responses.PatchSessionResponse
import com.eka.scribesdk.data.remote.models.responses.ProcessTemplateResponse
import com.eka.scribesdk.data.remote.models.responses.SessionAudioResponse
import com.eka.scribesdk.data.remote.models.responses.SessionsApiError
import com.eka.scribesdk.data.remote.models.responses.SessionsErrorResponse
import com.eka.scribesdk.data.remote.models.responses.UploadAudioResponse
import com.eka.scribesdk.data.remote.services.ScribeApiService
import com.eka.scribesdk.data.remote.services.SessionsApiService
import com.eka.scribesdk.data.remote.upload.ChunkUploader
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.haroldadmin.cnradapter.NetworkResponse
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import retrofit2.Response

internal class SessionsApiFlowTest {

    companion object {
        private const val SESSION_ID = "a-0123456789abcdef0123456789abcd"
    }

    // ---- Response builders ----

    private fun <T> okResponse(body: T, code: Int): Response<T> {
        val raw = okhttp3.Response.Builder()
            .code(code)
            .protocol(Protocol.HTTP_1_1)
            .message("OK")
            .request(Request.Builder().url("http://test").build())
            .build()
        return Response.success(body, raw)
    }

    private fun <S, E> netSuccess(body: S, code: Int = 200): NetworkResponse<S, E> =
        NetworkResponse.Success(body, okResponse(body, code))

    private fun <S> netServerError(message: String, code: Int): NetworkResponse<S, SessionsErrorResponse> =
        NetworkResponse.ServerError(
            SessionsErrorResponse(error = SessionsApiError(code = "error", message = message), message = null),
            Response.error<Any>(code, "{}".toResponseBody("application/json".toMediaType()))
        )

    // ---- Fakes ----

    private class FakeSessionsApi : SessionsApiService {
        val createBodies = mutableListOf<JsonObject>()
        val patchBodies = mutableListOf<JsonObject>()
        val endBodies = mutableListOf<JsonObject>()
        val calls = mutableListOf<String>()

        var createResponse: NetworkResponse<CreateSessionResponse, SessionsErrorResponse>? = null
        var patchResponse: NetworkResponse<PatchSessionResponse, SessionsErrorResponse>? = null
        var endResponse: NetworkResponse<EndSessionResponse, SessionsErrorResponse>? = null
        val getResponses = ArrayDeque<NetworkResponse<GetSessionResponse, SessionsErrorResponse>>()
        var getCalls = 0
        val upsertBodies = mutableListOf<JsonObject>()
        val tiptapQueries = mutableListOf<String>()
        val tiptapBodies = mutableListOf<JsonObject>()
        var upsertResponse: NetworkResponse<DocumentEnvelopeResponse, SessionsErrorResponse>? = null
        /** null = the call throws, like a network failure. */
        var documentsResponse: NetworkResponse<JsonObject, SessionsErrorResponse>? = null
        var processResponse: NetworkResponse<ProcessTemplateResponse, SessionsErrorResponse>? = null
        var audioResponse: NetworkResponse<SessionAudioResponse, SessionsErrorResponse>? = null
        var audioCalls = 0
        val processCalls = mutableListOf<Pair<String, String>>()
        val documentQueries = mutableListOf<String>()

        override suspend fun createSession(request: JsonObject) =
            createResponse!!.also { createBodies += request; calls += "create" }

        override suspend fun patchSession(sessionId: String, request: JsonObject) =
            patchResponse!!.also { patchBodies += request; calls += "patch" }

        override suspend fun uploadAudio(sessionId: String, fileSequence: String, audio: RequestBody):
            NetworkResponse<UploadAudioResponse, SessionsErrorResponse> = error("not used")

        override suspend fun endSession(sessionId: String, request: JsonObject) =
            endResponse!!.also { endBodies += request; calls += "end" }

        override suspend fun upsertDocument(request: JsonObject) =
            upsertResponse!!.also { upsertBodies += request }

        override suspend fun saveTiptapDocument(tiptapJson: String, request: JsonObject) =
            upsertResponse!!.also { tiptapQueries += tiptapJson; tiptapBodies += request }

        override suspend fun getSessionAudio(sessionId: String) =
            audioResponse!!.also { audioCalls++ }

        override suspend fun processTemplate(sessionId: String, templateId: String) =
            processResponse!!.also { processCalls += sessionId to templateId }

        override suspend fun getSessionDocument(sessionId: String, documentId: String) =
            getSession(sessionId).also { documentQueries += documentId }

        var getDocumentResponse: NetworkResponse<DocumentEnvelopeResponse, SessionsErrorResponse>? = null
        val getDocumentCalls = mutableListOf<String>()

        override suspend fun getDocument(documentId: String) =
            getDocumentResponse!!.also { getDocumentCalls += documentId }

        override suspend fun listSessionDocuments(sessionId: String) =
            documentsResponse ?: error("documents call failed")

        var publishResponse: NetworkResponse<JsonObject, SessionsErrorResponse>? = null
        val publishCalls = mutableListOf<Pair<String, String>>()
        val publishBodies = mutableListOf<JsonObject>()

        override suspend fun publishDocument(sessionId: String, documentId: String, request: JsonObject) =
            publishResponse!!.also {
                publishCalls += sessionId to documentId
                publishBodies += request
            }

        /** Answered in order; the last one repeats. */
        val vaultFormResponses = ArrayDeque<NetworkResponse<JsonObject, SessionsErrorResponse>>()
        var vaultFormCalls = 0
        val vaultFormTypes = mutableListOf<String?>()

        override suspend fun getVaultUploadForm(
            sessionId: String,
            documentId: String,
            publishDocumentType: String?
        ): NetworkResponse<JsonObject, SessionsErrorResponse> {
            vaultFormCalls++
            vaultFormTypes += publishDocumentType
            return if (vaultFormResponses.size > 1) vaultFormResponses.removeFirst() else vaultFormResponses.first()
        }

        override suspend fun getSession(sessionId: String): NetworkResponse<GetSessionResponse, SessionsErrorResponse> {
            getCalls++
            return if (getResponses.size > 1) getResponses.removeFirst() else getResponses.first()
        }
    }

    private fun createdOk(id: String = SESSION_ID) = netSuccess<CreateSessionResponse, SessionsErrorResponse>(
        CreateSessionResponse(id, "created", null, "backend", null, null), code = 201
    )

    private fun patchOk() = netSuccess<PatchSessionResponse, SessionsErrorResponse>(
        PatchSessionResponse(SESSION_ID, "created", null)
    )

    private fun sessionsEntity(stage: TransactionStage = TransactionStage.INIT) = SessionEntity(
        sessionId = SESSION_ID,
        createdAt = 0L,
        updatedAt = 0L,
        state = "RECORDING",
        uploadStage = stage.name,
        apiFlow = ApiFlow.SESSIONS_V1
    )

    private fun uploadedChunk(index: Int) = AudioChunkEntity(
        chunkId = "${SESSION_ID}_$index",
        sessionId = SESSION_ID,
        chunkIndex = index,
        filePath = "/tmp/$index.mp3",
        fileName = "${index + 1}.mp3",
        startTimeMs = 0L,
        endTimeMs = 0L,
        durationMs = 0L,
        uploadState = "SUCCESS",
        createdAt = 0L
    )

    private fun config() = SessionConfig(
        languages = listOf("en-IN", "hi", "en-US"),
        mode = "consultation",
        modelType = "lite",
        outputTemplates = listOf(
            OutputTemplate(templateId = "t1", templateName = "One"),
            OutputTemplate(templateId = "t2", templateName = "Two"),
            OutputTemplate(templateId = "t3", templateName = "Three")
        ),
        patientDetails = PatientDetail(age = 42, biologicalSex = "F", name = "Asha", patientId = "oid-1", visitId = "v-9"),
        speciality = "cardiology"
    )

    // Unconfined by default: the background session_mode PATCH has run when createSession returns
    private fun flow(
        api: FakeSessionsApi,
        dm: DataManager,
        scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
        onEvent: ((SessionEvent) -> Unit)? = null
    ) = SessionsApiFlow(
        apiService = api,
        dataManager = dm,
        flavour = "android",
        logger = NoOpLogger(),
        appVersion = "4.9.0",
        backgroundScope = scope,
        onEvent = onEvent
    )

    private fun flowWithResults(api: FakeSessionsApi, dm: DataManager) = SessionsApiFlow(
        apiService = api,
        dataManager = dm,
        flavour = "android",
        logger = NoOpLogger(),
        resultFetcher = SessionsResultFetcher(api, NoOpLogger())
    )

    // Failed templates and no transcript: the adapter needs no base64, so it runs on the JVM
    private fun failedOnlyBody() = GetSessionResponse(
        sessionId = SESSION_ID, status = "completed", createdAt = null, languageDetected = null,
        transcript = null, message = null,
        templates = JsonParser.parseString("""[{"soap": {"status": "failure", "document_id": "d1"}}]""")
    )

    private fun processingBody() = GetSessionResponse(
        sessionId = SESSION_ID, status = "processing", createdAt = null, languageDetected = null,
        transcript = null, message = null, templates = null
    )

    // ---- createSession ----

    @Test
    fun `createSession sends documented body, patches session_mode and moves to STOP`() = runTest {
        val api = FakeSessionsApi().apply { createResponse = createdOk(); patchResponse = patchOk() }
        val dm = mockk<DataManager>(relaxed = true)

        val result = flow(api, dm).createSession(SESSION_ID, config())

        assertTrue(result is TransactionResult.Success)
        val body = api.createBodies.single()
        assertEquals("chunked", body["upload_type"].asString)
        assertEquals(SESSION_ID, body["session_id"].asString)
        assertEquals("lite", body["model"].asString)
        assertEquals(listOf("t1", "t2"), body["templates"].asJsonArray.map { it.asString })
        assertEquals(listOf("en", "hi"), body["language_hint"].asJsonArray.map { it.asString })
        val patient = body["patient_details"].asJsonObject
        assertEquals("oid-1", patient["oid"].asString)
        assertEquals("42", patient["age"].asString)
        assertEquals("F", patient["gender"].asString)
        val additional = body["additional_data"].asJsonObject
        assertEquals("android", additional["_flavour"].asString)
        assertEquals("4.9.0", additional["app_version"].asString)
        assertEquals("cardiology", additional["speciality"].asString)
        assertEquals("v-9", additional["visit_id"].asString)
        assertTrue("null section must be omitted", !additional.has("section"))

        val patch = api.patchBodies.single()
        assertEquals("consultation", patch["session_mode"].asString)
        assertEquals("recording_started", patch["user_status"].asString)
        assertEquals(2, patch.size())
        coVerify { dm.updateUploadStage(SESSION_ID, TransactionStage.STOP.name) }
    }

    @Test
    fun `createSession sends the caller's fields in additional_data, without blanks or SDK keys`() = runTest {
        val api = FakeSessionsApi().apply { createResponse = createdOk(); patchResponse = patchOk() }
        val appointment = mapOf(
            "a_id" to "apt-1", "doctor_id" to "doc-1", "doctor_name" to "Dr Asha", "clinic_id" to "", "_flavour" to "x"
        )

        flow(api, mockk(relaxed = true)).createSession(SESSION_ID, config().copy(additionalData = appointment))

        val additional = api.createBodies.single()["additional_data"].asJsonObject
        assertEquals("apt-1", additional["a_id"].asString)
        assertEquals("doc-1", additional["doctor_id"].asString)
        assertEquals("Dr Asha", additional["doctor_name"].asString)
        assertTrue("a blank value must be omitted", !additional.has("clinic_id"))
        assertEquals("android", additional["_flavour"].asString)
        assertEquals("v-9", additional["visit_id"].asString)
    }

    @Test
    fun `createSession fails when server returns a different session id`() = runTest {
        val api = FakeSessionsApi().apply { createResponse = createdOk("other-id"); patchResponse = patchOk() }
        val dm = mockk<DataManager>(relaxed = true)

        val result = flow(api, dm).createSession(SESSION_ID, config())

        assertTrue(result is TransactionResult.Error)
        assertTrue(api.patchBodies.isEmpty())
        coVerify(exactly = 0) { dm.updateUploadStage(any(), any()) }
    }

    @Test
    fun `createSession treats 409 as already created and continues`() = runTest {
        val api = FakeSessionsApi().apply {
            createResponse = netServerError("exists", 409)
            patchResponse = patchOk()
        }
        val dm = mockk<DataManager>(relaxed = true)

        val result = flow(api, dm).createSession(SESSION_ID, config())

        assertTrue(result is TransactionResult.Success)
        assertEquals(1, api.patchBodies.size)
    }

    @Test
    fun `createSession does not wait for session_mode and endSession sends it first`() = runTest {
        val api = FakeSessionsApi().apply {
            createResponse = createdOk()
            patchResponse = patchOk()
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 0, null), code = 202)
        }
        val dm = mockk<DataManager>(relaxed = true)
        val flow = flow(api, dm, scope = this)

        assertTrue(flow.createSession(SESSION_ID, config()) is TransactionResult.Success)
        assertEquals(listOf("create"), api.calls)

        assertTrue(flow.endSession(SESSION_ID) is TransactionResult.Success)
        assertEquals(listOf("create", "patch", "end"), api.calls)
    }

    @Test
    fun `a failed session_mode PATCH is resent before End`() = runTest {
        val api = FakeSessionsApi().apply {
            createResponse = createdOk()
            patchResponse = netServerError("busy", 503)
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 0, null), code = 202)
        }
        val dm = mockk<DataManager>(relaxed = true)
        val flow = flow(api, dm)

        assertTrue(flow.createSession(SESSION_ID, config()) is TransactionResult.Success)
        api.patchResponse = patchOk()

        assertTrue(flow.endSession(SESSION_ID) is TransactionResult.Success)
        assertEquals(listOf("create", "patch", "patch", "end"), api.calls)
    }

    @Test
    fun `End is held back while session_mode keeps failing, and the next End resends it`() = runTest {
        val api = FakeSessionsApi().apply {
            createResponse = createdOk()
            patchResponse = netServerError("busy", 503)
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 0, null), code = 202)
        }
        val dm = mockk<DataManager>(relaxed = true)
        val flow = flow(api, dm)
        flow.createSession(SESSION_ID, config())

        assertTrue(flow.endSession(SESSION_ID) is TransactionResult.Error)
        assertTrue(api.endBodies.isEmpty())

        api.patchResponse = patchOk()
        assertTrue(flow.endSession(SESSION_ID) is TransactionResult.Success)
        assertEquals(listOf("create", "patch", "patch", "patch", "end"), api.calls)
    }

    // ---- endSession ----

    @Test
    fun `endSession reports audio_duration in additional_data like the web`() = runTest {
        val api = FakeSessionsApi().apply {
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 2, null), code = 202)
            patchResponse = patchOk()
        }
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getUploadedChunks(SESSION_ID) } returns listOf(uploadedChunk(0), uploadedChunk(1))
        coEvery { dm.getAllChunks(SESSION_ID) } returns listOf(
            uploadedChunk(0).copy(durationMs = 20_000L),
            uploadedChunk(1).copy(durationMs = 12_600L)
        )

        val result = flow(api, dm).endSession(SESSION_ID)

        assertTrue(result is TransactionResult.Success)
        val additional = api.patchBodies.single()["additional_data"].asJsonObject
        assertEquals(33, additional["audio_duration"].asInt)
    }

    @Test
    fun `createSession says where the session was started`() = runTest {
        val api = FakeSessionsApi().apply { createResponse = createdOk(); patchResponse = patchOk() }
        val flow = flow(api, mockk(relaxed = true))

        flow.createSession(SESSION_ID, config())
        flow.createSession(SESSION_ID, config().copy(additionalData = mapOf("a_id" to "apt-1")))
        flow.createSession(SESSION_ID, config().copy(additionalData = mapOf("a_id" to " ")))

        assertEquals(
            listOf("scribe" to SESSION_ID, "emr" to "apt-1", "scribe" to SESSION_ID),
            api.createBodies.map { it["source"].asString to it["source_id"].asString }
        )
    }

    @Test
    fun `the patient's mobile is sent as a number, and left out when it isn't one`() = runTest {
        val api = FakeSessionsApi().apply { createResponse = createdOk(); patchResponse = patchOk() }
        val flow = flow(api, mockk(relaxed = true))

        listOf("+91 98765-43210", "98XXXXXX10", "", "0", null).forEach { mobile ->
            flow.createSession(SESSION_ID, config().copy(patientDetails = PatientDetail(name = "Asha", mobile = mobile)))
        }

        val sent = api.createBodies.map { it["patient_details"].asJsonObject["mobile"] }
        assertTrue(sent.first().asJsonPrimitive.isNumber)
        assertEquals(919876543210L, sent.first().asLong)
        assertEquals(listOf(null, null, null, null), sent.drop(1))
    }

    @Test
    fun `lists and booleans in additional_data keep their type after a restart`() = runTest {
        val api = FakeSessionsApi().apply {
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 1, null), code = 202)
            patchResponse = patchOk()
        }
        val saved = """{"mode":"consultation","model_type":"pro","additional_data":""" +
            """{"model_training_consent":false,"input_languages":[{"id":"hi","name":"Hindi"}]}}"""
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getSession(SESSION_ID) } returns sessionsEntity(TransactionStage.COMMIT).copy(sessionMetadata = saved)
        coEvery { dm.getAllChunks(SESSION_ID) } returns listOf(uploadedChunk(0).copy(durationMs = 5_000L))

        flow(api, dm).endSession(SESSION_ID)

        val sent = api.patchBodies.single()["additional_data"].asJsonObject
        assertFalse(sent["model_training_consent"].asBoolean)
        assertEquals("""[{"id":"hi","name":"Hindi"}]""", sent["input_languages"].toString())
    }

    /** The server replaces additional_data on a PATCH: whatever is left out is erased there. */
    @Test
    fun `the PATCHes that touch additional_data keep what create sent`() = runTest {
        val api = FakeSessionsApi().apply {
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 1, null), code = 202)
            patchResponse = patchOk()
        }
        val saved = """{"mode":"consultation","model_type":"pro","speciality":"ent","patient_details":{"visit_id":"v-1"},""" +
            """"additional_data":{"a_id":"apt-1","doctor_id":"doc-1"}}"""
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getSession(SESSION_ID) } returns sessionsEntity(TransactionStage.COMMIT).copy(sessionMetadata = saved)
        coEvery { dm.getAllChunks(SESSION_ID) } returns listOf(uploadedChunk(0).copy(durationMs = 5_000L))
        val flow = flow(api, dm)

        flow.endSession(SESSION_ID)
        flow.updatePatientDetails(SESSION_ID, PatientDetail(name = "Asha", visitId = "v-2"))

        val sent = api.patchBodies.map { it["additional_data"].asJsonObject }
        assertEquals(listOf("v-1", "v-2"), sent.map { it["visit_id"].asString })
        sent.forEach {
            assertEquals("apt-1", it["a_id"].asString)
            assertEquals("doc-1", it["doctor_id"].asString)
            assertEquals("ent", it["speciality"].asString)
            assertEquals("android", it["_flavour"].asString)
            assertEquals(5, it["audio_duration"].asInt)
        }
    }

    @Test
    fun `endSession still succeeds when audio_duration cannot be saved`() = runTest {
        val api = FakeSessionsApi().apply {
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 1, null), code = 202)
            patchResponse = netServerError("nope", 500)
        }
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getAllChunks(SESSION_ID) } returns listOf(uploadedChunk(0).copy(durationMs = 5_000L))

        assertTrue(flow(api, dm).endSession(SESSION_ID) is TransactionResult.Success)
    }

    // ---- events for the PATCH calls ----

    @Test
    fun `session_mode PATCH is reported as UPDATE_SESSION_MODE_SUCCESS`() = runTest {
        val api = FakeSessionsApi().apply {
            createResponse = createdOk()
            patchResponse = patchOk()
        }
        val events = mutableListOf<SessionEvent>()

        flow(api, mockk(relaxed = true), onEvent = { events += it }).createSession(SESSION_ID, config())

        val event = events.single()
        assertEquals(SessionEventName.UPDATE_SESSION_MODE_SUCCESS, event.eventName)
        assertEquals(SESSION_ID, event.sessionId)
        assertEquals("false", event.metadata["retry"])
        assertEquals(config().mode, event.metadata["mode"])
    }

    @Test
    fun `a failed session_mode PATCH is reported, and so is the resend before End`() = runTest {
        val api = FakeSessionsApi().apply {
            createResponse = createdOk()
            patchResponse = netServerError("busy", 503)
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 0, null), code = 202)
        }
        val events = mutableListOf<SessionEvent>()
        val flow = flow(api, mockk(relaxed = true), onEvent = { events += it })

        flow.createSession(SESSION_ID, config())
        api.patchResponse = patchOk()
        flow.endSession(SESSION_ID)

        assertEquals(
            listOf(SessionEventName.UPDATE_SESSION_MODE_FAILED, SessionEventName.UPDATE_SESSION_MODE_SUCCESS),
            events.map { it.eventName }
        )
        assertEquals("false", events[0].metadata["retry"])
        assertEquals("busy", events[0].metadata["error"])
        assertEquals("true", events[1].metadata["retry"])
    }

    @Test
    fun `audio_duration PATCH is reported with the seconds that were sent`() = runTest {
        val api = FakeSessionsApi().apply {
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 2, null), code = 202)
            patchResponse = patchOk()
        }
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getAllChunks(SESSION_ID) } returns listOf(
            uploadedChunk(0).copy(durationMs = 20_000L),
            uploadedChunk(1).copy(durationMs = 12_600L)
        )
        val events = mutableListOf<SessionEvent>()

        flow(api, dm, onEvent = { events += it }).endSession(SESSION_ID)

        val event = events.single()
        assertEquals(SessionEventName.UPDATE_AUDIO_DURATION_SUCCESS, event.eventName)
        assertEquals("33", event.metadata["durationSeconds"])
    }

    @Test
    fun `a failed audio_duration PATCH is reported but does not fail End`() = runTest {
        val api = FakeSessionsApi().apply {
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 1, null), code = 202)
            patchResponse = netServerError("nope", 500)
        }
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getAllChunks(SESSION_ID) } returns listOf(uploadedChunk(0).copy(durationMs = 5_000L))
        val events = mutableListOf<SessionEvent>()

        val result = flow(api, dm, onEvent = { events += it }).endSession(SESSION_ID)

        assertTrue(result is TransactionResult.Success)
        val event = events.single()
        assertEquals(SessionEventName.UPDATE_AUDIO_DURATION_FAILED, event.eventName)
        assertEquals("5", event.metadata["durationSeconds"])
        assertEquals("nope", event.metadata["error"])
    }

    @Test
    fun `a host callback that throws does not break Create or End`() = runTest {
        val api = FakeSessionsApi().apply {
            createResponse = createdOk()
            patchResponse = patchOk()
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 0, null), code = 202)
        }
        val flow = flow(api, mockk(relaxed = true), onEvent = { throw IllegalStateException("host bug") })

        assertTrue(flow.createSession(SESSION_ID, config()) is TransactionResult.Success)
        assertTrue(flow.endSession(SESSION_ID) is TransactionResult.Success)
    }

    @Test
    fun `endSession sends uploaded count and moves to COMMIT`() = runTest {
        val api = FakeSessionsApi().apply {
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 2, null), code = 202)
        }
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getUploadedChunks(SESSION_ID) } returns listOf(uploadedChunk(0), uploadedChunk(1))

        val result = flow(api, dm).endSession(SESSION_ID)

        assertTrue(result is TransactionResult.Success)
        assertEquals(2, api.endBodies.single()["audio_files_sent"].asInt)
        coVerify { dm.updateUploadStage(SESSION_ID, TransactionStage.COMMIT.name) }
    }

    @Test
    fun `endSession treats already-ended as success`() = runTest {
        val api = FakeSessionsApi().apply { endResponse = netServerError("Session already ended", 400) }
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getUploadedChunks(SESSION_ID) } returns emptyList()

        val result = flow(api, dm).endSession(SESSION_ID)

        assertTrue(result is TransactionResult.Success)
        coVerify { dm.updateUploadStage(SESSION_ID, TransactionStage.COMMIT.name) }
    }

    // ---- TransactionManager routing ----

    @Test
    fun `TransactionManager routes Sessions API sessions and skips commit`() = runTest {
        val api = FakeSessionsApi().apply {
            endResponse = netSuccess(EndSessionResponse(SESSION_ID, "processing", null, 0, null), code = 202)
        }
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getSession(SESSION_ID) } returns sessionsEntity(TransactionStage.STOP)
        coEvery { dm.getUploadedChunks(SESSION_ID) } returns emptyList()
        // Strict mock: any legacy API call fails the test
        val legacyApi = mockk<ScribeApiService>()
        val manager = TransactionManager(
            apiService = legacyApi,
            dataManager = dm,
            chunkUploader = mockk<ChunkUploader>(relaxed = true),
            bucketName = "bucket",
            maxUploadRetries = 2,
            pollMaxRetries = 1,
            pollDelayMs = 0L,
            logger = NoOpLogger(),
            sessionsApiFlow = flow(api, dm),
            useSessionsApi = true
        )

        assertTrue(manager.stopTransaction(SESSION_ID) is TransactionResult.Success)
        assertTrue(manager.commitTransaction(SESSION_ID) is TransactionResult.Success)

        assertEquals(1, api.endBodies.size)
        coVerify { dm.updateUploadStage(SESSION_ID, TransactionStage.ANALYZING.name) }
    }

    @Test
    fun `a create that runs later sends the additional data saved with the session`() = runTest {
        // The create fails here so the recovery stops after it; only the body it sent matters
        val api = FakeSessionsApi().apply { createResponse = netServerError("down", 500) }
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getSession(SESSION_ID) } returns sessionsEntity().copy(
            sessionMetadata = """{"mode":"consultation","model_type":"pro","additional_data":{"a_id":"apt-1","doctor_id":"doc-1"}}"""
        )
        val manager = TransactionManager(
            apiService = mockk<ScribeApiService>(),
            dataManager = dm,
            chunkUploader = mockk<ChunkUploader>(relaxed = true),
            bucketName = "bucket",
            maxUploadRetries = 2,
            pollMaxRetries = 1,
            pollDelayMs = 0L,
            logger = NoOpLogger(),
            sessionsApiFlow = flow(api, dm),
            useSessionsApi = true
        )

        manager.checkAndProgress(SESSION_ID)

        val additional = api.createBodies.first()["additional_data"].asJsonObject
        assertEquals("apt-1", additional["a_id"].asString)
        assertEquals("doc-1", additional["doctor_id"].asString)
    }

    // ---- pollResult ----

    @Test
    fun `pollResult keeps polling on 202 and fails when processing produced no output`() = runTest {
        val api = FakeSessionsApi().apply {
            getResponses.addLast(netSuccess(processingBody(), code = 202))
            getResponses.addLast(netSuccess(failedOnlyBody(), code = 200))
        }
        val dm = mockk<DataManager>(relaxed = true)

        val result = flowWithResults(api, dm).pollResult(SESSION_ID)

        assertEquals(2, api.getCalls)
        assertTrue(result is TransactionPollResult.Failed)
        coVerify { dm.updateUploadStage(SESSION_ID, TransactionStage.FAILURE.name) }
    }

    // ---- recording download (Get Session Audio) ----

    private fun audioOk() = netSuccess<SessionAudioResponse, SessionsErrorResponse>(
        SessionAudioResponse(SESSION_ID, "success", "https://s3.example/audio.mp3?sig", 86_400, 1_800_086_400)
    )

    private fun audioError(code: Int, errorCode: String) = NetworkResponse.ServerError<SessionAudioResponse, SessionsErrorResponse>(
        SessionsErrorResponse(error = SessionsApiError(code = errorCode, message = errorCode), message = null),
        Response.error<Any>(code, "{}".toResponseBody("application/json".toMediaType()))
    )

    private fun downloader(
        api: FakeSessionsApi,
        streamed: MutableList<String> = mutableListOf(),
        succeeds: Boolean = true
    ) = SessionAudioDownloader(api, NoOpLogger()) { url, destination ->
        streamed += url
        destination.write("mp3-bytes".toByteArray())
        succeeds
    }

    private fun <T> Result<T>.reason() = (exceptionOrNull() as SessionAudioUnavailableException).reason

    @Test
    fun `link comes straight from Get Session Audio`() = runTest {
        val api = FakeSessionsApi().apply { audioResponse = audioOk() }

        val link = downloader(api).link(SESSION_ID).getOrThrow()

        assertEquals("https://s3.example/audio.mp3?sig", link.url)
        assertEquals(1_800_086_400_000L, link.expiresAtMillis)
        assertEquals(1, api.audioCalls)
        assertEquals(0, api.getCalls)
    }

    @Test
    fun `audio API errors map to clear reasons`() = runTest {
        val cases = listOf(
            audioError(403, "audio_not_enabled") to SessionAudioUnavailableException.Reason.NOT_ENABLED,
            audioError(404, "audio_not_available") to SessionAudioUnavailableException.Reason.NOT_READY,
            audioError(404, "resource_not_found") to SessionAudioUnavailableException.Reason.NOT_FOUND,
            audioError(410, "expired") to SessionAudioUnavailableException.Reason.EXPIRED
        )
        for ((response, reason) in cases) {
            val api = FakeSessionsApi().apply { audioResponse = response }
            assertEquals(reason, downloader(api).link(SESSION_ID).reason())
        }
    }

    @Test
    fun `download streams the recording into the destination`() = runTest {
        val api = FakeSessionsApi().apply { audioResponse = audioOk() }
        val streamed = mutableListOf<String>()
        val destination = java.io.ByteArrayOutputStream()

        val result = downloader(api, streamed).download(SESSION_ID, destination)

        assertTrue(result.isSuccess)
        assertEquals(listOf("https://s3.example/audio.mp3?sig"), streamed)
        assertEquals("mp3-bytes", destination.toString())
    }

    @Test
    fun `download fails cleanly when the transfer fails or there is no recording`() = runTest {
        val failing = FakeSessionsApi().apply { audioResponse = audioOk() }
        val failed = downloader(failing, succeeds = false).download(SESSION_ID, java.io.ByteArrayOutputStream())
        assertEquals(SessionAudioUnavailableException.Reason.FAILED, failed.reason())

        val missing = FakeSessionsApi().apply { audioResponse = audioError(404, "resource_not_found") }
        val streamed = mutableListOf<String>()
        val result = downloader(missing, streamed).download(SESSION_ID, java.io.ByteArrayOutputStream())
        assertEquals(SessionAudioUnavailableException.Reason.NOT_FOUND, result.reason())
        assertTrue(streamed.isEmpty())
    }

    // ---- convert to another template (Process Template) ----

    private fun processStarted(documentId: String? = "d9") = netSuccess<ProcessTemplateResponse, SessionsErrorResponse>(
        ProcessTemplateResponse(SESSION_ID, "t-9", documentId, "in-progress", "Template generation in progress"),
        code = 202
    )

    private fun documentBody(status: String, documentId: String = "d9") = GetSessionResponse(
        sessionId = SESSION_ID, status = "completed", createdAt = null, languageDetected = null,
        transcript = null, message = null,
        templates = JsonParser.parseString("""[{"t-9": {"status": "$status", "document_id": "$documentId"}}]""")
    )

    private fun processor(api: FakeSessionsApi, maxAttempts: Int = 5) =
        SessionsTemplateProcessor(api, NoOpLogger(), maxAttempts = maxAttempts, intervalMs = 10)

    @Test
    fun `convert starts Process Template and waits for the new note`() = runTest {
        val api = FakeSessionsApi().apply {
            processResponse = processStarted()
            getResponses.addLast(netSuccess(processingBody(), code = 202))
            getResponses.addLast(netSuccess(documentBody("in-progress")))
            getResponses.addLast(netSuccess(documentBody("success")))
        }

        val result = processor(api).process(SESSION_ID, "t-9")

        assertTrue(result.isSuccess)
        assertEquals(listOf(SESSION_ID to "t-9"), api.processCalls)
        assertEquals(listOf("d9", "d9", "d9"), api.documentQueries)
    }

    @Test
    fun `convert polls the whole session when no document id comes back`() = runTest {
        val api = FakeSessionsApi().apply {
            processResponse = processStarted(documentId = null)
            getResponses.addLast(netSuccess(documentBody("success")))
        }

        val result = processor(api).process(SESSION_ID, "t-9")

        assertTrue(result.isSuccess)
        assertTrue(api.documentQueries.isEmpty())
        assertEquals(1, api.getCalls)
    }

    @Test
    fun `convert fails when the new note fails`() = runTest {
        val api = FakeSessionsApi().apply {
            processResponse = processStarted()
            getResponses.addLast(netSuccess(documentBody("failure")))
        }

        val result = processor(api).process(SESSION_ID, "t-9")

        assertTrue(result.isFailure)
        assertEquals(1, api.getCalls)
    }

    @Test
    fun `convert fails at once when the document query says failed and lists no note`() = runTest {
        // What the server returned for a failed clinical_notes_template note (a-813083f5..., 29 Oct)
        val failedDocument = GetSessionResponse(
            sessionId = SESSION_ID, status = "failed", createdAt = null, languageDetected = null,
            transcript = null, message = null, templates = null
        )
        val api = FakeSessionsApi().apply {
            processResponse = processStarted()
            getResponses.addLast(netSuccess(failedDocument))
        }

        val result = processor(api).process(SESSION_ID, "t-9")

        assertEquals("Template generation failed", result.exceptionOrNull()?.message)
        assertEquals(1, api.getCalls)
    }

    @Test
    fun `convert keeps polling while the note isn't listed and nothing failed`() = runTest {
        val notListedYet = GetSessionResponse(
            sessionId = SESSION_ID, status = "completed", createdAt = null, languageDetected = null,
            transcript = null, message = null, templates = null
        )
        val api = FakeSessionsApi().apply {
            processResponse = processStarted()
            getResponses.addLast(netSuccess(notListedYet))
            getResponses.addLast(netSuccess(documentBody("success")))
        }

        val result = processor(api).process(SESSION_ID, "t-9")

        assertTrue(result.isSuccess)
        assertEquals(2, api.getCalls)
    }

    @Test
    fun `convert fails without polling when Process Template is refused`() = runTest {
        val api = FakeSessionsApi().apply { processResponse = netServerError("Session not found", 404) }

        val result = processor(api).process(SESSION_ID, "t-9")

        assertEquals("Session not found", result.exceptionOrNull()?.message)
        assertEquals(0, api.getCalls)
    }

    @Test
    fun `convert keeps polling through server errors and gives up after the budget`() = runTest {
        val api = FakeSessionsApi().apply {
            processResponse = processStarted()
            getResponses.addLast(netServerError("busy", 503))
            getResponses.addLast(netSuccess(documentBody("in-progress")))
        }

        val result = processor(api, maxAttempts = 3).process(SESSION_ID, "t-9")

        assertTrue(result.isFailure)
        assertEquals(3, api.getCalls)
    }

    @Test
    fun `repository converts Sessions API sessions with Process Template, legacy with convert-to-template`() = runTest {
        val api = FakeSessionsApi().apply {
            processResponse = processStarted()
            getResponses.addLast(netSuccess(documentBody("success")))
        }
        val legacyApi = mockk<ScribeApiService>()
        coEvery { legacyApi.convertTransactionResult("legacy-session", "t-9") } returns
            NetworkResponse.NetworkError(IOException("legacy endpoint called"))
        val repository = ScribeRepository(
            apiService = legacyApi,
            logger = NoOpLogger(),
            sessionApiRouter = SessionApiRouter(
                sessionsApiEnabled = false,
                recordedOnSessionsApi = { sessionId -> if (sessionId == SESSION_ID) true else null }
            ),
            sessionsTemplateProcessor = processor(api)
        )

        assertTrue(repository.convertTransactionResult(SESSION_ID, "t-9").isSuccess)
        assertEquals(listOf(SESSION_ID to "t-9"), api.processCalls)

        val legacy = repository.convertTransactionResult("legacy-session", "t-9")
        assertEquals("legacy endpoint called", legacy.exceptionOrNull()?.message)
        assertEquals(1, api.processCalls.size)
    }

    // ---- sessions recorded on another client (web, extension, another phone) ----

    @Test
    fun `repository reads a session from another client on the Sessions API when enabled`() = runTest {
        val api = FakeSessionsApi().apply { getResponses.addLast(netSuccess(documentBody("success"))) }
        val repository = ScribeRepository(
            apiService = mockk(),
            logger = NoOpLogger(),
            sessionsResultFetcher = SessionsResultFetcher(api, NoOpLogger()),
            sessionApiRouter = SessionApiRouter(sessionsApiEnabled = true, recordedOnSessionsApi = { null })
        )

        assertTrue(repository.getSessionOutput("sc-web0123456789abcdef0123456789").isSuccess)
        assertEquals(1, api.getCalls)
    }

    @Test
    fun `repository falls back to legacy when the Sessions API does not know a remote session`() = runTest {
        val api = FakeSessionsApi().apply {
            getResponses.addLast(netServerError("not found", 404))
            processResponse = processStarted()
        }
        val legacyApi = mockk<ScribeApiService>()
        coEvery { legacyApi.getTransactionResult("old-session", null) } returns
            NetworkResponse.NetworkError(IOException("legacy read called"))
        coEvery { legacyApi.convertTransactionResult("old-session", "t-9") } returns
            NetworkResponse.NetworkError(IOException("legacy convert called"))
        val repository = ScribeRepository(
            apiService = legacyApi,
            logger = NoOpLogger(),
            sessionsResultFetcher = SessionsResultFetcher(api, NoOpLogger()),
            sessionApiRouter = SessionApiRouter(sessionsApiEnabled = true, recordedOnSessionsApi = { null }),
            sessionsTemplateProcessor = processor(api)
        )

        val read = repository.getSessionOutput("old-session")
        assertEquals("legacy read called", read.exceptionOrNull()?.message)

        // Remembered: convert for the same session goes to legacy without asking the Sessions API again
        val convert = repository.convertTransactionResult("old-session", "t-9")
        assertEquals("legacy convert called", convert.exceptionOrNull()?.message)
        assertTrue(api.processCalls.isEmpty())
        assertEquals(1, api.getCalls)
    }

    @Test
    fun `repository does not fall back to legacy for a Sessions API session recorded on this device`() = runTest {
        val api = FakeSessionsApi().apply { getResponses.addLast(netServerError("not found", 404)) }
        val repository = ScribeRepository(
            apiService = mockk(),
            logger = NoOpLogger(),
            sessionsResultFetcher = SessionsResultFetcher(api, NoOpLogger()),
            sessionApiRouter = SessionApiRouter(sessionsApiEnabled = true, recordedOnSessionsApi = { true })
        )

        val read = repository.getSessionOutput(SESSION_ID)
        assertEquals("not found", read.exceptionOrNull()?.message)
    }

    // ---- note titles ----

    private fun fetcher(api: FakeSessionsApi, templateNameCalls: MutableList<List<String>>) =
        SessionsResultFetcher(api, NoOpLogger()) { _, ids ->
            templateNameCalls += ids
            mapOf("soap" to "SOAP Note")
        }

    private fun SessionFetchState?.noteName(): String? =
        (this as SessionFetchState.Done).result.data!!.templateResults!!.custom!!.single()!!.name

    @Test
    fun `fetch titles notes with their own name and skips the template lookup`() = runTest {
        val api = FakeSessionsApi().apply {
            getResponses.addLast(netSuccess(failedOnlyBody()))
            documentsResponse = netSuccess(
                JsonParser.parseString(
                    """{"status": "success", "data": {"documents": [{"document_id": "d1", "document_name": "Renamed note"}]}}"""
                ).asJsonObject
            )
        }
        val templateNameCalls = mutableListOf<List<String>>()

        val name = fetcher(api, templateNameCalls).fetch(SESSION_ID).noteName()

        assertEquals("Renamed note", name)
        assertTrue(templateNameCalls.isEmpty())
    }

    @Test
    fun `fetch takes the audio quality from the session documents call`() = runTest {
        val api = FakeSessionsApi().apply {
            getResponses.addLast(netSuccess(failedOnlyBody()))
            documentsResponse = netSuccess(
                JsonParser.parseString("""{"status": "success", "data": {"audio_matrix": {"quality": 0.85}, "documents": []}}""")
                    .asJsonObject
            )
        }

        val state = fetcher(api, mutableListOf()).fetch(SESSION_ID)

        assertEquals(0.85, (state as SessionFetchState.Done).result.data!!.audioMatrix!!.quality!!, 0.0)
    }

    @Test
    fun `fetch falls back to template names when the documents call fails`() = runTest {
        val api = FakeSessionsApi().apply { getResponses.addLast(netSuccess(failedOnlyBody())) }
        val templateNameCalls = mutableListOf<List<String>>()

        val name = fetcher(api, templateNameCalls).fetch(SESSION_ID).noteName()

        assertEquals("SOAP Note", name)
        assertEquals(listOf(listOf("soap")), templateNameCalls)
    }

    @Test
    fun `fetch falls back to template names for notes the documents call does not name`() = runTest {
        val api = FakeSessionsApi().apply {
            getResponses.addLast(netSuccess(failedOnlyBody()))
            documentsResponse = netSuccess(
                JsonParser.parseString("""{"status": "success", "data": {"documents": []}}""").asJsonObject
            )
        }

        val name = fetcher(api, mutableListOf()).fetch(SESSION_ID).noteName()

        assertEquals("SOAP Note", name)
    }

    @Test
    fun `pollResult maps 410 to an expired failure`() = runTest {
        val api = FakeSessionsApi().apply { getResponses.addLast(netServerError("expired", 410)) }
        val dm = mockk<DataManager>(relaxed = true)

        val result = flowWithResults(api, dm).pollResult(SESSION_ID)

        assertTrue(result is TransactionPollResult.Failed)
        assertEquals("Session expired before processing", (result as TransactionPollResult.Failed).error)
        assertEquals(1, api.getCalls)
    }

    @Test
    fun `pollResult stops on a non-retryable error`() = runTest {
        val api = FakeSessionsApi().apply { getResponses.addLast(netServerError("not found", 404)) }
        val dm = mockk<DataManager>(relaxed = true)

        val result = flowWithResults(api, dm).pollResult(SESSION_ID)

        assertTrue(result is TransactionPollResult.Failed)
        assertEquals(1, api.getCalls)
        // Final: a pending upload isn't polled again (PendingUploads reads the stage)
        coVerify { dm.updateUploadStage(SESSION_ID, TransactionStage.FAILURE.name) }
    }

    // ---- SessionsDocumentWriter ----

    private fun uploadUrlOk(url: String = "https://s3.example/put") =
        netSuccess<DocumentEnvelopeResponse, SessionsErrorResponse>(
            DocumentEnvelopeResponse("success", DocumentEnvelopeResponse.DocumentData("doc-1", SESSION_ID, "success", url))
        )

    private fun publishedDocOk(webhook: String = """{"status": "success"}""") =
        netSuccess<DocumentEnvelopeResponse, SessionsErrorResponse>(
            DocumentEnvelopeResponse(
                "success",
                DocumentEnvelopeResponse.DocumentData(
                    "doc-1", SESSION_ID, "success", "https://s3.example/put",
                    publish = JsonParser.parseString("""{"emr_webhook": $webhook}""").asJsonObject
                )
            )
        )

    @Test
    fun `unpublishing for an edit keeps the last publish time, as web does`() = runTest {
        val api = FakeSessionsApi().apply {
            upsertResponse = publishedDocOk("""{"status": "success", "updated_at": 1762165140}""")
        }
        val writer = SessionsDocumentWriter(api, NoOpLogger()) { _, _ -> true }

        writer.save(SESSION_ID, listOf(SessionData(templateId = "t1", documentId = "doc-1", data = "SGVsbG8="))).getOrThrow()

        val webhook = api.upsertBodies[1]["publish"].asJsonObject["emr_webhook"].asJsonObject
        assertEquals("unpublished", webhook["status"].asString)
        assertEquals(1762165140L, webhook["published_at"].asLong)
    }

    @Test
    fun `last publish time comes from updated_at when published and published_at after an edit`() {
        val published = SessionsDocumentWriter.parsePublishStatus(
            JsonParser.parseString("""{"emr_webhook": {"status": "success", "updated_at": 1762165140}}""").asJsonObject
        )
        assertEquals(1762165140_000L, published.lastPublishedAtMs)

        val edited = SessionsDocumentWriter.parsePublishStatus(
            JsonParser.parseString("""{"emr_webhook": {"status": "unpublished", "updated_at": 1762169999, "published_at": 1762165140}}""").asJsonObject
        )
        assertEquals(PublishState.NOT_PUBLISHED, edited.state)
        assertEquals(1762169999_000L, edited.updatedAtMs)
        assertEquals(1762165140_000L, edited.lastPublishedAtMs)

        assertNull(SessionsDocumentWriter.parsePublishStatus(null).lastPublishedAtMs)
    }

    // ---- context (typed on the web's Context tab) ----

    private object JvmCodec : com.eka.scribesdk.data.remote.models.responses.Base64Codec {
        override fun encode(text: String): String =
            java.util.Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

        override fun decode(base64: String): ByteArray? =
            try {
                java.util.Base64.getMimeDecoder().decode(base64)
            } catch (e: IllegalArgumentException) {
                null
            }
    }

    private fun contextDocOk(url: String = "https://s3.example/context") =
        netSuccess<DocumentEnvelopeResponse, SessionsErrorResponse>(
            DocumentEnvelopeResponse(
                "success",
                DocumentEnvelopeResponse.DocumentData("ctx-1", SESSION_ID, "success", url, documentType = "context")
            )
        )

    private fun sessionWithContextBody() = GetSessionResponse(
        sessionId = SESSION_ID,
        status = "completed",
        createdAt = null,
        languageDetected = null,
        transcript = null,
        templates = JsonParser.parseString(
            """[{"soap": {"status": "success", "document_id": "d1", "document_type": "custom", "data": "Fever 3 days"}},
                {"__non_tmp_doc": {"status": "success", "document_id": "ctx-1", "document_type": "context"}}]"""
        ),
        message = null
    )

    @Test
    fun `fetch shows the context after the notes, read from its download link`() = runTest {
        val api = FakeSessionsApi().apply {
            getResponses.addLast(netSuccess(sessionWithContextBody()))
            getDocumentResponse = contextDocOk()
        }
        val downloads = mutableListOf<String>()
        val reader = SessionContextReader(api, NoOpLogger()) { url -> downloads += url; "Known diabetic, on metformin" }

        val state = SessionsResultFetcher(api, NoOpLogger(), contextReader = reader, codec = JvmCodec).fetch(SESSION_ID)

        val notes = (state as SessionFetchState.Done).result.data!!.templateResults!!.custom!!
        assertEquals(listOf("d1", "ctx-1"), notes.map { it!!.documentId })
        val context = notes[1]!!
        assertEquals("Context", context.name)
        assertEquals("__non_tmp_doc", context.templateId)
        assertEquals(listOf("ctx-1"), api.getDocumentCalls)
        assertEquals(listOf("https://s3.example/context"), downloads)
    }

    @Test
    fun `fetch shows the context read-only and empty when it cannot be downloaded`() = runTest {
        val api = FakeSessionsApi().apply {
            getResponses.addLast(netSuccess(sessionWithContextBody()))
            getDocumentResponse = contextDocOk()
        }
        val reader = SessionContextReader(api, NoOpLogger()) { null }

        val state = SessionsResultFetcher(api, NoOpLogger(), contextReader = reader, codec = JvmCodec).fetch(SESSION_ID)

        val results = (state as SessionFetchState.Done).result.data!!.templateResults!!
        assertEquals(listOf("d1"), results.custom!!.map { it!!.documentId })
        assertEquals(listOf("ctx-1"), results.integration!!.map { it!!.documentId })
    }

    @Test
    fun `fetch shows an empty editable Context when the session has none`() = runTest {
        val api = FakeSessionsApi().apply {
            getResponses.addLast(
                netSuccess(
                    sessionWithContextBody().copy(
                        templates = JsonParser.parseString(
                            """[{"soap": {"status": "success", "document_id": "d1", "data": "Fever"}}]"""
                        )
                    )
                )
            )
        }
        val reader = SessionContextReader(api, NoOpLogger()) { error("nothing to download") }

        val state = SessionsResultFetcher(api, NoOpLogger(), contextReader = reader, codec = JvmCodec).fetch(SESSION_ID)

        val notes = (state as SessionFetchState.Done).result.data!!.templateResults!!.custom!!
        assertEquals(listOf("d1", "${SESSION_ID}_context"), notes.map { it!!.documentId })
        assertEquals("Context", notes[1]!!.name)
        assertTrue(api.getDocumentCalls.isEmpty())
    }

    @Test
    fun `saving the empty Context creates the context document once, then saves the text`() = runTest {
        val api = FakeSessionsApi().apply {
            upsertResponse = netSuccess(
                DocumentEnvelopeResponse(
                    "success",
                    DocumentEnvelopeResponse.DocumentData("ctx-new", SESSION_ID, "success", "https://s3.example/put")
                )
            )
        }
        val puts = mutableListOf<String>()
        val writer = SessionsDocumentWriter(api, NoOpLogger()) { _, body -> puts += body; true }
        val placeholder = SessionData("__non_tmp_doc", "${SESSION_ID}_context", "S25vd24gZGlhYmV0aWM=")

        assertTrue(writer.save(SESSION_ID, listOf(placeholder)).isSuccess)
        assertTrue(writer.save(SESSION_ID, listOf(placeholder)).isSuccess)

        val creates = api.upsertBodies.filter { it.has("type") }
        assertEquals(1, creates.size)
        assertEquals("context", creates.single()["type"].asString)
        assertEquals("Context", creates.single()["document_name"].asString)
        assertNull(creates.single()["document_id"])
        assertTrue(api.upsertBodies.filterNot { it.has("type") }.all { it["document_id"].asString == "ctx-new" })
        assertEquals(listOf("S25vd24gZGlhYmV0aWM=", "S25vd24gZGlhYmV0aWM="), puts)
    }

    @Test
    fun `saveContextText creates the context document and saves the encoded text`() = runTest {
        val api = FakeSessionsApi().apply {
            upsertResponse = netSuccess(
                DocumentEnvelopeResponse(
                    "success",
                    DocumentEnvelopeResponse.DocumentData("ctx-new", SESSION_ID, "success", "https://s3.example/put")
                )
            )
        }
        val puts = mutableListOf<String>()
        val writer = SessionsDocumentWriter(api, NoOpLogger()) { _, body -> puts += body; true }

        assertTrue(writer.saveContextText(SESSION_ID, "Known diabetic", codec = JvmCodec).isSuccess)

        assertEquals("context", api.upsertBodies.single { it.has("type") }["type"].asString)
        assertEquals(listOf(JvmCodec.encode("Known diabetic")), puts)
        assertTrue(api.tiptapBodies.isEmpty())
    }

    @Test
    fun `saveContextText also stores the formatted copy the website's context editor opens`() = runTest {
        val api = FakeSessionsApi().apply {
            upsertResponse = netSuccess(
                DocumentEnvelopeResponse(
                    "success",
                    DocumentEnvelopeResponse.DocumentData("ctx-new", SESSION_ID, "success", "https://s3.example/put")
                )
            )
        }
        val writer = SessionsDocumentWriter(api, NoOpLogger()) { _, _ -> true }
        val doc = """{"type":"doc","content":[{"type":"paragraph","content":[{"type":"text","text":"Known diabetic"}]}]}"""

        assertTrue(writer.saveContextText(SESSION_ID, "Known diabetic", doc, JvmCodec).isSuccess)

        val body = api.tiptapBodies.single()
        assertEquals("ctx-new", body["document_id"].asString)
        assertEquals("doc", body["tiptap_json"].asJsonObject["type"].asString)
    }

    @Test
    fun `document writer unpublishes a note published to the EMR before saving`() = runTest {
        val api = FakeSessionsApi().apply { upsertResponse = publishedDocOk() }
        val puts = mutableListOf<String>()
        val writer = SessionsDocumentWriter(api, NoOpLogger()) { url, _ -> puts += url; true }

        val result = writer.save(SESSION_ID, listOf(SessionData(templateId = "t1", documentId = "doc-1", data = "SGVsbG8=")))

        assertTrue(result.isSuccess)
        assertEquals(2, api.upsertBodies.size)
        assertNull(api.upsertBodies[0]["publish"])
        val webhook = api.upsertBodies[1]["publish"].asJsonObject["emr_webhook"].asJsonObject
        assertEquals("unpublished", webhook["status"].asString)
        assertEquals("doc-1", api.upsertBodies[1]["document_id"].asString)
        assertEquals(listOf("https://s3.example/put"), puts)
    }

    @Test
    fun `document writer stores the formatted copy the website opens`() = runTest {
        val api = FakeSessionsApi().apply { upsertResponse = uploadUrlOk() }
        val writer = SessionsDocumentWriter(api, NoOpLogger()) { _, _ -> true }
        val doc = """{"type":"doc","content":[]}"""

        val result = writer.save(
            SESSION_ID,
            listOf(SessionData(templateId = "t1", documentId = "doc-1", data = "SGVsbG8=", tiptapJson = doc))
        )

        assertTrue(result.isSuccess)
        assertEquals(listOf("true"), api.tiptapQueries)
        val body = api.tiptapBodies.single()
        assertEquals(SESSION_ID, body["session_id"].asString)
        assertEquals("doc-1", body["document_id"].asString)
        assertEquals("doc", body["tiptap_json"].asJsonObject["type"].asString)
    }

    @Test
    fun `document writer leaves unpublished notes alone`() = runTest {
        val api = FakeSessionsApi().apply { upsertResponse = uploadUrlOk() }
        val writer = SessionsDocumentWriter(api, NoOpLogger()) { _, _ -> true }

        writer.save(SESSION_ID, listOf(SessionData(templateId = "t1", documentId = "doc-1", data = "SGVsbG8=")))

        assertEquals(1, api.upsertBodies.size)
    }

    @Test
    fun `document writer gets an upload url and PUTs the base64 content`() = runTest {
        val api = FakeSessionsApi().apply { upsertResponse = uploadUrlOk() }
        val puts = mutableListOf<Pair<String, String>>()
        val writer = SessionsDocumentWriter(api, NoOpLogger()) { url, body -> puts += url to body; true }

        val result = writer.save(SESSION_ID, listOf(SessionData(templateId = "t1", documentId = "doc-1", data = "SGVsbG8=")))

        assertTrue(result.isSuccess)
        val body = api.upsertBodies.single()
        assertEquals(SESSION_ID, body["session_id"].asString)
        assertEquals("doc-1", body["document_id"].asString)
        assertEquals(listOf("https://s3.example/put" to "SGVsbG8="), puts)
    }

    @Test
    fun `document writer refreshes the url once when the PUT fails`() = runTest {
        val api = FakeSessionsApi().apply { upsertResponse = uploadUrlOk() }
        var attempts = 0
        val writer = SessionsDocumentWriter(api, NoOpLogger()) { _, _ -> ++attempts == 2 }

        val result = writer.save(SESSION_ID, listOf(SessionData("t1", "doc-1", "SGVsbG8=")))

        assertTrue(result.isSuccess)
        assertEquals(2, api.upsertBodies.size)
    }

    @Test
    fun `document writer fails when the server refuses the update`() = runTest {
        val api = FakeSessionsApi().apply { upsertResponse = netServerError("Document not found", 404) }
        val writer = SessionsDocumentWriter(api, NoOpLogger()) { _, _ -> true }

        val result = writer.save(SESSION_ID, listOf(SessionData("t1", "doc-1", "SGVsbG8=")))

        assertTrue(result.isFailure)
        assertEquals("Document not found", result.exceptionOrNull()?.message)
    }

    @Test
    fun `ApiFlow marks only Sessions API sessions`() {
        assertEquals(ApiFlow.SESSIONS_V1, ApiFlow.forNewSession(true))
        assertNull(ApiFlow.forNewSession(false))
    }

    // ---- cancelSession ----

    @Test
    fun `cancelSession patches user_status and processing_status to cancelled`() = runTest {
        val api = FakeSessionsApi().apply { patchResponse = patchOk() }
        val dm = mockk<DataManager>(relaxed = true)

        flow(api, dm).cancelSession(SESSION_ID)

        val patch = api.patchBodies.single()
        assertEquals("cancelled", patch["user_status"].asString)
        assertEquals("cancelled", patch["processing_status"].asString)
        assertEquals(2, patch.size())
    }

    @Test
    fun `cancelSession ignores a failed patch`() = runTest {
        val api = FakeSessionsApi().apply { patchResponse = netServerError("gone", 404) }
        val dm = mockk<DataManager>(relaxed = true)

        flow(api, dm).cancelSession(SESSION_ID)

        val patch = api.patchBodies.single()
        assertEquals("cancelled", patch["user_status"].asString)
        assertEquals("cancelled", patch["processing_status"].asString)
    }

    // ---- updatePatientDetails ----

    private val newPatient = PatientDetail(age = 30, biologicalSex = "M", name = "Rahul", patientId = "oid-9", visitId = "v-9")

    @Test
    fun `updatePatientDetails patches patient_details once the session exists`() = runTest {
        val api = FakeSessionsApi().apply { patchResponse = patchOk() }
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getSession(SESSION_ID) } returns sessionsEntity(TransactionStage.STOP)

        val result = flow(api, dm).updatePatientDetails(SESSION_ID, newPatient)

        assertTrue(result is TransactionResult.Success)
        val patch = api.patchBodies.single()
        val patient = patch["patient_details"].asJsonObject
        assertEquals("oid-9", patient["oid"].asString)
        assertEquals("Rahul", patient["name"].asString)
        assertEquals("30", patient["age"].asString)
        assertEquals("M", patient["gender"].asString)
        assertEquals("v-9", patch["additional_data"].asJsonObject["visit_id"].asString)
    }

    @Test
    fun `updatePatientDetails before create is sent by createSession instead`() = runTest {
        val api = FakeSessionsApi().apply { createResponse = createdOk(); patchResponse = patchOk() }
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getSession(SESSION_ID) } returns sessionsEntity(TransactionStage.INIT)
        val flow = flow(api, dm)

        assertTrue(flow.updatePatientDetails(SESSION_ID, newPatient) is TransactionResult.Success)
        assertTrue(api.patchBodies.isEmpty())

        flow.createSession(SESSION_ID, config())

        assertEquals("oid-9", api.createBodies.single()["patient_details"].asJsonObject["oid"].asString)
        // The mode PATCH after create carries it too, for an update made while create was in flight
        assertEquals("oid-9", api.patchBodies.single()["patient_details"].asJsonObject["oid"].asString)
    }

    @Test
    fun `updatePatientDetails returns the server error`() = runTest {
        val api = FakeSessionsApi().apply { patchResponse = netServerError("bad", 400) }
        val dm = mockk<DataManager>(relaxed = true)
        coEvery { dm.getSession(SESSION_ID) } returns sessionsEntity(TransactionStage.COMMIT)

        assertTrue(flow(api, dm).updatePatientDetails(SESSION_ID, newPatient) is TransactionResult.Error)
    }

    @Test
    fun `updatePatientDetails with an empty patient clears it`() = runTest {
        val api = FakeSessionsApi().apply { patchResponse = patchOk() }
        val dm = mockk<DataManager>(relaxed = true)

        assertTrue(flow(api, dm).updatePatientDetails(SESSION_ID, PatientDetail()) is TransactionResult.Success)
        val body = api.patchBodies.single()
        assertEquals(0, body.getAsJsonObject("patient_details").size())
        assertFalse(body.has("additional_data"))
    }

    @Test
    fun `mode patch has no patient_details when none was set`() = runTest {
        val api = FakeSessionsApi().apply { createResponse = createdOk(); patchResponse = patchOk() }
        val dm = mockk<DataManager>(relaxed = true)

        flow(api, dm).createSession(SESSION_ID, config())

        assertNull(api.patchBodies.single()["patient_details"])
    }

    // ---- publish ----

    private fun docWithPublish(publishJson: String?) = netSuccess<DocumentEnvelopeResponse, SessionsErrorResponse>(
        DocumentEnvelopeResponse(
            "success",
            DocumentEnvelopeResponse.DocumentData(
                "doc-1", SESSION_ID, "success", null,
                publish = publishJson?.let { JsonParser.parseString(it).asJsonObject }
            )
        )
    )

    /** One S3 POST the writer made: url, signed fields, PDF bytes. */
    private data class PdfPost(val url: String, val fields: Map<String, String>, val pdf: ByteArray)

    private val sectionsJson = """[
        {"key": "rx", "display_name": "Medications", "kind": "MEDICATION_TABLE", "order": 0,
         "status": {"state": "ready", "error": null}, "edited_by_user": true,
         "payload": {"headers": [], "rows": [{"drug_name": "Dolo 650"}], "ai_suggestions": [{"drug_name": "X"}]}},
        {"key": "narrative", "display_name": "Additional notes", "kind": "NARRATIVE", "order": 1,
         "status": {"state": "ready", "error": null}, "edited_by_user": true, "payload": {"markdown": "Rest"}}
    ]"""
    private val pdf = "%PDF-1.4 test".toByteArray()

    private fun vaultForm(url: String = "https://s3/upload") = netSuccess<JsonObject, SessionsErrorResponse>(
        JsonParser.parseString(
            """{"status": "success", "data": {"upload": {"url": "$url", "fields": {"key": "doc.pdf", "policy": "p"}}}}"""
        ).asJsonObject
    )

    private fun publishApi(vararg forms: NetworkResponse<JsonObject, SessionsErrorResponse> = arrayOf(vaultForm())) =
        FakeSessionsApi().apply {
            publishResponse = netSuccess(
                JsonParser.parseString("""{"data": {"publish": {"emr_webhook": {"status": "success", "updated_at": 1762165140}}}}""").asJsonObject
            )
            vaultFormResponses.addAll(forms)
        }

    private fun writer(
        api: FakeSessionsApi,
        posts: MutableList<PdfPost> = mutableListOf(),
        events: MutableList<SessionEvent> = mutableListOf(),
        s3Status: (attempt: Int) -> Int = { 204 }
    ) = SessionsDocumentWriter(
        api,
        NoOpLogger(),
        onEvent = { events += it },
        postPdf = { url, fields, bytes -> posts += PdfPost(url, fields, bytes); s3Status(posts.size) }
    ) { _, _ -> true }

    @Test
    fun `publish sends requested and success events`() = runTest {
        val events = mutableListOf<SessionEvent>()

        writer(publishApi(), events = events).publish(SESSION_ID, "doc-1", sectionsJson, pdf).getOrThrow()

        assertEquals(listOf(SessionEventName.PUBLISH_REQUESTED, SessionEventName.PUBLISH_SUCCESS), events.map { it.eventName })
        assertTrue(events.all { it.sessionId == SESSION_ID && it.metadata["document_id"] == "doc-1" })
        assertEquals(EventType.SUCCESS, events.last().eventType)
        assertEquals("2", events.last().metadata["section_count"])
    }

    @Test
    fun `a rejected publish sends a failed event with the reason and status`() = runTest {
        val api = publishApi().apply { publishResponse = netServerError("boom", 500) }
        val events = mutableListOf<SessionEvent>()

        writer(api, events = events).publish(SESSION_ID, "doc-1", sectionsJson, pdf)

        val failed = events.single { it.eventName == SessionEventName.PUBLISH_FAILED }
        assertEquals("PUBLISH_REJECTED", failed.metadata["reason"])
        assertEquals("500", failed.metadata["status_code"])
    }

    @Test
    fun `a pdf upload failure sends a failed event`() = runTest {
        val events = mutableListOf<SessionEvent>()

        writer(publishApi(), events = events, s3Status = { 500 }).publish(SESSION_ID, "doc-1", sectionsJson, pdf)

        assertEquals("PDF_UPLOAD_REJECTED", events.single { it.eventName == SessionEventName.PUBLISH_FAILED }.metadata["reason"])
    }

    @Test
    fun `a blocked publish sends a blocked event and no request`() = runTest {
        val api = publishApi()
        val events = mutableListOf<SessionEvent>()

        writer(api, events = events).publish(SESSION_ID, "doc-1", "[]", pdf)

        assertEquals(listOf(SessionEventName.PUBLISH_REQUESTED, SessionEventName.PUBLISH_BLOCKED), events.map { it.eventName })
        assertEquals("NO_SECTIONS", events.last().metadata["reason"])
        assertTrue(api.publishCalls.isEmpty())
    }

    @Test
    fun `an expired vault form sends an event`() = runTest {
        val events = mutableListOf<SessionEvent>()

        writer(publishApi(vaultForm("https://s3/old"), vaultForm("https://s3/new")), events = events, s3Status = { if (it == 1) 403 else 204 })
            .publish(SESSION_ID, "doc-1", sectionsJson, pdf).getOrThrow()

        assertTrue(events.any { it.eventName == SessionEventName.PUBLISH_VAULT_FORM_EXPIRED })
    }

    private fun Result<*>.failureReason() = (exceptionOrNull() as? PublishException)?.reason

    @Test
    fun `publish sends the sections and uploads the pdf to the vault form`() = runTest {
        val api = publishApi()
        val posts = mutableListOf<PdfPost>()

        val status = writer(api, posts).publish(SESSION_ID, "doc-1", sectionsJson, pdf).getOrThrow()

        assertEquals(listOf(SESSION_ID to "doc-1"), api.publishCalls)
        val sent = api.publishBodies.single()["sections"].asJsonArray
        assertEquals(2, sent.size())
        assertEquals("MEDICATION_TABLE", sent[0].asJsonObject["kind"].asString)
        assertEquals("Dolo 650", sent[0].asJsonObject["payload"].asJsonObject["rows"].asJsonArray[0].asJsonObject["drug_name"].asString)
        val post = posts.single()
        assertEquals("https://s3/upload", post.url)
        assertEquals(listOf("key", "policy"), post.fields.keys.toList())
        assertTrue(post.pdf.contentEquals(pdf))
        assertEquals(PublishState.PUBLISHED, status.state)
        assertEquals(1762165140_000L, status.updatedAtMs)
    }

    @Test
    fun `publish sends the document type in the body and on the vault form, as web does`() = runTest {
        val api = publishApi()

        val status = writer(api).publish(SESSION_ID, "doc-1", sectionsJson, pdf, PublishDocumentType.DISCHARGE_SUMMARY).getOrThrow()

        assertEquals("discharge_summary", api.publishBodies.single()["publish_document_type"].asString)
        assertEquals(listOf<String?>("discharge_summary"), api.vaultFormTypes)
        assertEquals(PublishDocumentType.DISCHARGE_SUMMARY, status.documentType)
    }

    @Test
    fun `without a document type nothing is sent and the server decides`() = runTest {
        val api = publishApi()

        writer(api).publish(SESSION_ID, "doc-1", sectionsJson, pdf).getOrThrow()

        assertNull(api.publishBodies.single()["publish_document_type"])
        assertEquals(listOf<String?>(null), api.vaultFormTypes)
    }

    @Test
    fun `publishStatus reads the type the note was filed as`() = runTest {
        val api = FakeSessionsApi().apply {
            getDocumentResponse = netSuccess(
                DocumentEnvelopeResponse(
                    "success",
                    DocumentEnvelopeResponse.DocumentData(
                        "doc-1", SESSION_ID, "success", null,
                        publish = JsonParser.parseString("""{"emr_webhook": {"status": "success"}}""").asJsonObject,
                        publishDocumentType = "lab_report"
                    )
                )
            )
        }

        assertEquals(PublishDocumentType.LAB_REPORT, writer(api).publishStatus("doc-1").getOrThrow().documentType)
    }

    @Test
    fun `publish drops ai suggestions from the sections, as the web does`() = runTest {
        val api = publishApi()

        writer(api).publish(SESSION_ID, "doc-1", sectionsJson, pdf).getOrThrow()

        val payload = api.publishBodies.single()["sections"].asJsonArray[0].asJsonObject["payload"].asJsonObject
        assertNull(payload["ai_suggestions"])
        assertTrue(payload.has("rows"))
    }

    @Test
    fun `publish without sections is blocked before any call`() = runTest {
        val api = publishApi()
        val posts = mutableListOf<PdfPost>()

        listOf("[]", "", "not json", "{}").forEach { json ->
            val result = writer(api, posts).publish(SESSION_ID, "doc-1", json, pdf)
            assertEquals(json, PublishFailureReason.NO_SECTIONS, result.failureReason())
        }
        assertTrue(api.publishCalls.isEmpty())
        assertEquals(0, api.vaultFormCalls)
        assertTrue(posts.isEmpty())
    }

    @Test
    fun `publish with an empty pdf is blocked`() = runTest {
        val api = publishApi()

        val result = writer(api).publish(SESSION_ID, "doc-1", sectionsJson, ByteArray(0))

        assertEquals(PublishFailureReason.PDF_GENERATION_FAILED, result.failureReason())
        assertTrue(api.publishCalls.isEmpty())
    }

    @Test
    fun `publish rejected by the server is a publish failure`() = runTest {
        val api = publishApi().apply { publishResponse = netServerError("sections invalid", 400) }

        val result = writer(api).publish(SESSION_ID, "doc-1", sectionsJson, pdf)

        assertEquals(PublishFailureReason.PUBLISH_REJECTED, result.failureReason())
        assertTrue(api.getDocumentCalls.isEmpty())
    }

    @Test
    fun `publish that cannot reach the server is a network failure`() = runTest {
        val api = publishApi().apply { publishResponse = NetworkResponse.NetworkError(IOException("offline")) }

        assertEquals(
            PublishFailureReason.NETWORK_ERROR,
            writer(api).publish(SESSION_ID, "doc-1", sectionsJson, pdf).failureReason()
        )
    }

    @Test
    fun `publish fails when the vault form can't be fetched`() = runTest {
        val api = publishApi(netServerError("no vault doc", 404))
        val posts = mutableListOf<PdfPost>()

        val result = writer(api, posts).publish(SESSION_ID, "doc-1", sectionsJson, pdf)

        assertEquals(PublishFailureReason.PDF_UPLOAD_REJECTED, result.failureReason())
        assertTrue(posts.isEmpty())
    }

    @Test
    fun `publish fails when s3 rejects the pdf`() = runTest {
        val api = publishApi()

        val result = writer(api, s3Status = { 500 }).publish(SESSION_ID, "doc-1", sectionsJson, pdf)

        assertEquals(PublishFailureReason.PDF_UPLOAD_REJECTED, result.failureReason())
    }

    @Test
    fun `an expired vault form is fetched again once`() = runTest {
        val api = publishApi(vaultForm("https://s3/old"), vaultForm("https://s3/new"))
        val posts = mutableListOf<PdfPost>()

        val status = writer(api, posts, s3Status = { attempt -> if (attempt == 1) 403 else 204 })
            .publish(SESSION_ID, "doc-1", sectionsJson, pdf).getOrThrow()

        assertEquals(listOf("https://s3/old", "https://s3/new"), posts.map { it.url })
        assertEquals(2, api.vaultFormCalls)
        assertEquals(PublishState.PUBLISHED, status.state)
    }

    @Test
    fun `a second expired form is not retried again`() = runTest {
        val api = publishApi()
        val posts = mutableListOf<PdfPost>()

        val result = writer(api, posts, s3Status = { 403 }).publish(SESSION_ID, "doc-1", sectionsJson, pdf)

        assertEquals(2, posts.size)
        assertEquals(PublishFailureReason.PDF_UPLOAD_REJECTED, result.failureReason())
    }

    @Test
    fun `publish reads the state back when the response has none`() = runTest {
        val api = publishApi().apply {
            publishResponse = netSuccess(JsonObject())
            getDocumentResponse = docWithPublish("""{"emr_webhook": {"status": "success", "updated_at": 1762165140123}}""")
        }

        val status = writer(api).publish(SESSION_ID, "doc-1", sectionsJson, pdf).getOrThrow()

        assertEquals(listOf("doc-1"), api.getDocumentCalls)
        assertEquals(PublishState.PUBLISHED, status.state)
        assertEquals(1762165140123L, status.updatedAtMs)
    }

    @Test
    fun `a 202 with an empty body is accepted and in progress until the EMR confirms`() = runTest {
        val api = publishApi().apply {
            publishResponse = NetworkResponse.UnknownError(
                IllegalStateException("empty body"),
                Response.success<Any>(202, null as Any?)
            )
            getDocumentResponse = docWithPublish(null)
        }

        val status = writer(api).publish(SESSION_ID, "doc-1", sectionsJson, pdf).getOrThrow()

        assertEquals(PublishState.IN_PROGRESS, status.state)
    }

    @Test
    fun `vault form parsing keeps the field order and needs a url`() {
        val form = SessionsDocumentWriter.parseVaultUploadForm(
            JsonParser.parseString("""{"data": {"upload": {"url": "u", "fields": {"b": "1", "a": "2", "Content-Type": "application/pdf"}}}}""").asJsonObject
        )!!
        assertEquals(listOf("b", "a", "Content-Type"), form.fields.keys.toList())
        assertNull(SessionsDocumentWriter.parseVaultUploadForm(JsonParser.parseString("""{"data": {"upload": {"fields": {}}}}""").asJsonObject))
        assertNull(SessionsDocumentWriter.parseVaultUploadForm(JsonObject()))
    }

    @Test
    fun `publishStatus maps the emr webhook states`() = runTest {
        val api = FakeSessionsApi()
        val cases = mapOf(
            null to PublishState.NOT_PUBLISHED,
            """{"emr_webhook": {"status": "unpublished", "updated_at": 1}}""" to PublishState.NOT_PUBLISHED,
            """{"emr_webhook": {"status": "success"}}""" to PublishState.PUBLISHED,
            """{"emr_webhook": {"status": "in_progress"}}""" to PublishState.IN_PROGRESS,
            """{"emr_webhook": {"status": "failed"}}""" to PublishState.FAILED,
        )
        cases.forEach { (json, expected) ->
            api.getDocumentResponse = docWithPublish(json)
            assertEquals(json, expected, writer(api).publishStatus("doc-1").getOrThrow().state)
        }
    }
}
