package com.eka.scribesdk.api.models

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName

@Keep
data class SessionConfig(
    @SerializedName("languages")
    val languages: List<String> = listOf("en-IN"),
    @SerializedName("mode")
    val mode: String = "dictation",
    @SerializedName("modelType")
    val modelType: String = "pro",
    @SerializedName("outputTemplates")
    val outputTemplates: List<OutputTemplate>? = null,
    @SerializedName("patientDetails")
    val patientDetails: PatientDetail? = null,
    @SerializedName("section")
    val section: String? = null,
    @SerializedName("speciality")
    val speciality: String? = null,
    /**
     * Extra fields for the session's `additional_data`, e.g. the appointment it is recorded for as
     * web sends it: `a_id`, `doctor_id`, `doctor_name`, `clinic_id`. With an `a_id` the session is
     * created with `source: emr` and that id as its `source_id`, else with `source: scribe`.
     *
     * Values can be strings, booleans, and lists or maps of them (a number may come back as a
     * decimal when the session is resumed). Blank strings are left out, and the SDK's own fields
     * win. Sessions API only.
     */
    @SerializedName("additionalData")
    val additionalData: Map<String, Any>? = null
)

@Keep
data class OutputTemplate(
    @SerializedName("templateId")
    val templateId: String,
    @SerializedName("templateType")
    val templateType: String = "custom",
    @SerializedName("templateName")
    val templateName: String?
)

@Keep
data class PatientDetail(
    @SerializedName("age")
    val age: Int? = null,
    @SerializedName("biologicalSex")
    val biologicalSex: String? = null,
    @SerializedName("name")
    val name: String? = null,
    @SerializedName("patientId")
    val patientId: String? = null,
    @SerializedName("visitId")
    val visitId: String? = null,
    /** Only its digits are sent; a masked number (with letters) is left out. Sessions API only. */
    @SerializedName("mobile")
    val mobile: String? = null
)
