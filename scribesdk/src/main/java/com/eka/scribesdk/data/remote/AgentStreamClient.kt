package com.eka.scribesdk.data.remote

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * Opens the note agent's event stream on its own client. The app's client logs whole bodies in
 * debug builds, and a body-logging interceptor reads the full response before handing it on, so
 * the stream would only arrive after the run had finished. This client adds only the auth and app
 * headers the shared one would, and nothing that reads the body.
 */
internal class AgentStreamClient(
    private val baseUrl: String,
    private val headers: () -> Map<String, String>,
    private val accessToken: () -> String?,
) {
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            // Time between events, not for the whole run: a slow tool call can pause the stream
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    /** POST `voice/v1/scribe/agent/runs/{templateId}`; the caller reads and closes the response. */
    fun open(templateId: String, documentId: String?, bodyJson: String): Response {
        val url = buildString {
            append(baseUrl.trimEnd('/')).append("/voice/v1/scribe/agent/runs/").append(templateId)
            if (!documentId.isNullOrBlank()) append("?document_id=").append(documentId)
        }
        val request = Request.Builder()
            .url(url)
            .post(bodyJson.toRequestBody("application/json".toMediaType()))
            .apply {
                headers().forEach { (k, v) -> header(k, v) }
                accessToken()?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") }
                header("Accept", "text/event-stream")
                header("x-protocol", "ag-ui")
            }
            .build()
        return client.newCall(request).execute()
    }
}
