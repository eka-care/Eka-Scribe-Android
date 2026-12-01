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
)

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
