package com.eka.scribesdk.api.models

/**
 * What a session is linked to, from Get Session Details (`GET voice/api/v1/sessions/{id}`):
 * its patient and the context added with [com.eka.scribesdk.api.EkaScribe.addSessionContext].
 */
data class SessionDetails(
    val sessionId: String,
    /** Null when the session has no patient. */
    val patient: SessionPatient?,
    val linkedSessions: List<LinkedSession>,
    val attachments: List<SessionAttachment>,
    /** When the session was created (epoch millis), e.g. for the printed patient line. Null if unknown. */
    val createdAtMs: Long? = null,
    /** The session's documents (notes, transcript, context) with their generation status. */
    val documents: List<SessionDocumentInfo> = emptyList(),
    /** Appointment, doctor and clinic the session was recorded for; null when none was set. */
    val appointmentId: String? = null,
    val doctorId: String? = null,
    val clinicId: String? = null,
)

/**
 * One document of a session as Get Session Details lists it. [status] is the server's word for it:
 * "in-progress" while it's being generated, "success", "failure".
 */
data class SessionDocumentInfo(
    val documentId: String,
    val templateId: String?,
    val name: String?,
    /** "notes", "custom", "transcript", "context". */
    val documentType: String?,
    val status: String?,
) {
    /** Still being generated and nothing written yet: what web starts the AG-UI agent for. */
    val isGenerating: Boolean
        get() = status.equals("in-progress", ignoreCase = true) || status.equals("in_progress", ignoreCase = true)
}

data class SessionPatient(
    val oid: String?,
    val name: String?,
    /** Age as the server has it (e.g. "3"); null when not set. */
    val age: String? = null,
    /** "M", "F" or "O" as the server has it; null when not set. */
    val gender: String? = null,
)

data class LinkedSession(
    val sessionId: String,
    /** When the linked session happened (epoch seconds), if the server sent it. */
    val dateEpochSeconds: Long?,
)
