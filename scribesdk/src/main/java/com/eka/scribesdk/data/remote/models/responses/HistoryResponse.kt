package com.eka.scribesdk.data.remote.models.responses

import androidx.annotation.Keep
import com.eka.scribesdk.api.models.ScribeHistoryItem
import com.eka.scribesdk.api.models.ScribePatientInfo
import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName

@Keep
internal data class HistoryResponse(
    @SerializedName("data")
    var data: List<HistoryItem>?
)

@Keep
internal data class HistoryItem(
    @SerializedName("b_id")
    var bId: String?,
    @SerializedName("created_at")
    var createdAt: String?,
    @SerializedName("flavour")
    var flavour: String?,
    @SerializedName("mode")
    var mode: String?,
    @SerializedName("oid")
    var oid: String?,
    @SerializedName("processing_status")
    var processingStatus: String?,
    @SerializedName("txn_id")
    var txnId: String?,
    @SerializedName("user_status")
    var userStatus: String?,
    @SerializedName("uuid")
    var uuid: String?,
    @SerializedName("version")
    var version: String?,
    @SerializedName("patient_details")
    var patientDetails: PatientDetailsInfo?,
    /** Free-form, each client puts its own keys in it. Read key by key, so an odd value can't fail the whole list. */
    @SerializedName("additional_data")
    var additionalData: JsonElement? = null,
)

@Keep
internal data class PatientDetailsInfo(
    /** Number or string; web sends "23", or "" when there is no age. Parsed leniently in the mapper. */
    @SerializedName("age")
    var age: String?,
    @SerializedName(value = "biologicalSex", alternate = ["gender"])
    var biologicalSex: String?,
    @SerializedName(value = "username", alternate = ["name"])
    var name: String? = null,
    @SerializedName("oid")
    var patientId: String? = null,
    @SerializedName("visit_id")
    var visitId: String? = null,
)

/** A non-blank value of [HistoryItem.additionalData]; null when missing or not a plain value. */
private fun HistoryItem.additional(key: String): String? =
    additionalData?.takeIf { it.isJsonObject }?.asJsonObject?.get(key)
        ?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() }

internal fun HistoryItem.toScribeHistoryItem(): ScribeHistoryItem {
    return ScribeHistoryItem(
        bId = bId,
        createdAt = createdAt,
        flavour = flavour,
        mode = mode,
        oid = oid,
        processingStatus = processingStatus,
        txnId = txnId,
        userStatus = userStatus,
        uuid = uuid,
        version = version,
        patientDetails = patientDetails?.let {
            ScribePatientInfo(
                age = it.age?.trim()?.toDoubleOrNull()?.toInt(),
                biologicalSex = it.biologicalSex,
                name = it.name,
                patientId = it.patientId,
                visitId = it.visitId,
            )
        },
        audioDurationSec = additional("audio_duration")?.toDoubleOrNull()?.toLong()?.takeIf { it > 0 },
        doctorId = additional("doctor_id"),
        clinicId = additional("clinic_id"),
        appointmentId = additional("a_id"),
    )
}
