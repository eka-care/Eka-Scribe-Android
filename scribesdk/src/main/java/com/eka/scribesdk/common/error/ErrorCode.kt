package com.eka.scribesdk.common.error

enum class ErrorCode {
    MIC_PERMISSION_DENIED,
    SESSION_ALREADY_ACTIVE,
    INVALID_CONFIG,
    ENCODER_FAILED,
    UPLOAD_FAILED,
    MODEL_LOAD_FAILED,
    NETWORK_UNAVAILABLE,
    DB_ERROR,
    INVALID_STATE_TRANSITION,
    INIT_TRANSACTION_FAILED,
    STOP_TRANSACTION_FAILED,
    COMMIT_TRANSACTION_FAILED,
    POLL_TIMEOUT,
    TRANSCRIPTION_FAILED,
    RETRY_EXHAUSTED,

    /** The session ended before any audio was recorded, so there is nothing to transcribe. */
    NO_AUDIO_CAPTURED,

    /**
     * Ended without internet: the recording is kept on the phone and uploads when the network is
     * back. Recoverable: see EkaScribe.getPendingUploadSessions() and retryPendingSession().
     */
    PENDING_UPLOAD,

    /** A pending recording was not uploaded within 48 hours; its audio was deleted. */
    PENDING_UPLOAD_EXPIRED,
    UNKNOWN
}
