package com.eka.scribesdk.api.models

/**
 * A doctor to refer to, from `GET voice/api/v1/doctors/suggest` (the referral search web and the
 * iOS SDK use). [doctorId] is what a referral row keeps as `doctor_id`.
 */
data class DoctorSuggestion(
    val doctorId: String,
    val name: String,
    val specialization: String? = null,
    val city: String? = null,
)
