package com.eka.scribesdk.api.models

/**
 * Whether a note has been sent to the EMR, read from the document's `publish.emr_webhook`.
 *
 * Editing a published note marks it [PublishState.NOT_PUBLISHED] again (as on web), so the
 * doctor republishes the edited version.
 */
data class PublishStatus(
    val state: PublishState,
    /** When the publish state last changed (epoch millis); the "Last done" time. Null if unknown. */
    val updatedAtMs: Long?,
    /** `emr_webhook.status` exactly as the server sent it, for values this SDK does not map. */
    val rawStatus: String?,
    /**
     * When the note was last published (epoch millis), kept after an edit unpublishes it, so the
     * app can show "Last published" like web. Null if it was never published.
     */
    val lastPublishedAtMs: Long? = null,
    /**
     * What the note was filed as when it was published. Like web, the first publish fixes it, so
     * an app shows it instead of a choice once set. Null before the first publish.
     */
    val documentType: PublishDocumentType? = null
)

enum class PublishState {
    /** Never published, or unpublished by an edit. */
    NOT_PUBLISHED,

    /** Publish was accepted; the EMR has not confirmed yet. */
    IN_PROGRESS,

    /** The EMR has the current version. */
    PUBLISHED,

    /** The EMR rejected or failed to take the note. */
    FAILED
}

/** Which step of [com.eka.scribesdk.api.EkaScribe.publishNote] failed. Same cases as the web app's publish errors. */
enum class PublishFailureReason {
    /** No sections were given, so there is nothing to publish. */
    NO_SECTIONS,

    /** The PDF copy was empty, so it could not be uploaded. */
    PDF_GENERATION_FAILED,

    /** The server rejected the note (publish returned an error status). */
    PUBLISH_REJECTED,

    /** The note was saved, but the PDF copy could not be uploaded to the vault. */
    PDF_UPLOAD_REJECTED,

    /** The server could not be reached. */
    NETWORK_ERROR
}

/** The failure [com.eka.scribesdk.api.EkaScribe.publishNote] returns, with the step that failed. */
class PublishException(
    val reason: PublishFailureReason,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * What a published note is filed as in the patient's records. Same list, ids and default as the
 * web app (`publish-document-types.ts`). [id] is sent as `publish_document_type`.
 */
enum class PublishDocumentType(val id: String, val displayName: String) {
    PRESCRIPTION("prescription", "Prescription"),
    LAB_REPORT("lab_report", "Lab report"),
    DISCHARGE_SUMMARY("discharge_summary", "Discharge summary"),
    VACCINE_CERTIFICATE("vaccine_certificate", "Vaccine certificate"),
    INSURANCE("insurance", "Insurance"),
    INVOICE("invoice", "Invoice"),
    SCAN("scan", "Scan"),
    OTHER("other", "Other");

    companion object {
        /** Web's default for a note never published before. */
        val DEFAULT = PRESCRIPTION

        fun fromId(id: String?): PublishDocumentType? = entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}
