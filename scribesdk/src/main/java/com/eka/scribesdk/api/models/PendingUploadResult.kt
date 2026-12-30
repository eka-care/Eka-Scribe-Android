package com.eka.scribesdk.api.models

import androidx.annotation.Keep

/** What happened when a recording waiting for the network was sent again. */
@Keep
sealed class PendingUploadResult {
    /** Uploaded and processed: the note is ready. */
    @Keep
    data object Ready : PendingUploadResult()

    /** Still not sent (no network, or the server is still processing). Try again later. */
    @Keep
    data class Waiting(val message: String) : PendingUploadResult()

    /**
     * Gave up: the server refused it (e.g. no plan or free sessions left), processing failed, or
     * it was not sent within 48 hours ([expired]; its audio was deleted from the phone).
     */
    @Keep
    data class Failed(val message: String, val expired: Boolean = false) : PendingUploadResult()
}
