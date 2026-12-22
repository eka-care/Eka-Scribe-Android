package com.eka.scribesdk.api.models

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName

@Keep
data class ScribeHistoryItem(
    @SerializedName("bId")
    val bId: String?,
    @SerializedName("createdAt")
    val createdAt: String?,
    @SerializedName("flavour")
    val flavour: String?,
    @SerializedName("mode")
    val mode: String?,
    @SerializedName("oid")
    val oid: String?,
    @SerializedName("processingStatus")
    val processingStatus: String?,
    @SerializedName("txnId")
    val txnId: String?,
    @SerializedName("userStatus")
    val userStatus: String?,
    @SerializedName("uuid")
    val uuid: String?,
    @SerializedName("version")
    val version: String?,
    @SerializedName("patientDetails")
    val patientDetails: ScribePatientInfo?,
    /** Length of the recording in seconds; null when the server doesn't have it. */
    @SerializedName("audioDurationSec")
    val audioDurationSec: Long? = null,
    /** Doctor the session was recorded for; null when none was set. */
    @SerializedName("doctorId")
    val doctorId: String? = null,
    /** Clinic the session was recorded in; null when none was set. */
    @SerializedName("clinicId")
    val clinicId: String? = null,
    /** Appointment the session was recorded for; null when there was none. */
    @SerializedName("appointmentId")
    val appointmentId: String? = null,
)

@Keep
data class ScribePatientInfo(
    @SerializedName("age")
    val age: Int?,
    @SerializedName("biologicalSex")
    val biologicalSex: String?,
    @SerializedName("name")
    val name: String?,
    @SerializedName("patientId")
    val patientId: String?,
    @SerializedName("visitId")
    val visitId: String?,
)
