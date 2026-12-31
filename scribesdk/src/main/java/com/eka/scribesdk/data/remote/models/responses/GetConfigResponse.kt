package com.eka.scribesdk.data.remote.models.responses

import androidx.annotation.Keep
import com.eka.scribesdk.api.models.ConfigOutputTemplate
import com.eka.scribesdk.api.models.ConsultationMode
import com.eka.scribesdk.api.models.ConsultationModeConfig
import com.eka.scribesdk.api.models.ModelConfigs
import com.eka.scribesdk.api.models.ModelType
import com.eka.scribesdk.api.models.OutputTemplatesConfig
import com.eka.scribesdk.api.models.SelectedUserPreferences
import com.eka.scribesdk.api.models.SupportedLanguage
import com.eka.scribesdk.api.models.SupportedLanguagesConfig
import com.eka.scribesdk.api.models.UserConfigs
import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName

@Keep
internal data class GetConfigResponse(
    @SerializedName("data")
    var data: Data?
) {
    @Keep
    data class Data(
        @SerializedName("consultation_modes")
        var consultationModes: List<ConsultationModeItem?>?,
        @SerializedName("max_selection")
        var maxSelection: MaxSelection?,
        @SerializedName("my_templates")
        var myTemplates: List<MyTemplate?>?,
        @SerializedName("selected_preferences")
        var selectedPreferences: SelectedPreferences?,
        @SerializedName("settings")
        var settings: Settings?,
        @SerializedName("supported_languages")
        var supportedLanguages: List<SupportedLanguageItem?>?,
        @SerializedName("supported_output_formats")
        var supportedOutputFormats: List<SupportedOutputFormat?>?,
        /** Print settings: an image (`url`) or a blank margin, with `width`/`height` in `unit` (cm|mm). */
        @SerializedName("header")
        var header: PrintSection? = null,
        @SerializedName("footer")
        var footer: PrintSection? = null,
        /** The doctor's Ask AI trial: `{started_at, ends_at}`, null when never started. */
        @SerializedName("ask_ai_trial")
        var askAiTrial: JsonElement? = null
    ) {
        @Keep
        data class PrintSection(
            @SerializedName("type")
            var type: String?,
            @SerializedName("url")
            var url: String?,
            @SerializedName("width")
            var width: Double?,
            @SerializedName("height")
            var height: Double?,
            @SerializedName("unit")
            var unit: String?
        )

        @Keep
        data class ConsultationModeItem(
            @SerializedName("desc")
            var desc: String?,
            @SerializedName("id")
            var id: String?,
            @SerializedName("name")
            var name: String?
        )

        @Keep
        data class MaxSelection(
            @SerializedName("consultation_modes")
            var consultationModes: Int?,
            @SerializedName("supported_languages")
            var supportedLanguages: Int?,
            @SerializedName("supported_output_formats")
            var supportedOutputFormats: Int?
        )

        @Keep
        data class MyTemplate(
            @SerializedName("id")
            var id: String?,
            @SerializedName("name")
            var name: String?
        )

        @Keep
        data class SelectedPreferences(
            @SerializedName("auto_download")
            var autoDownload: Boolean?,
            @SerializedName("consultation_mode")
            var consultationModeId: String?,
            @SerializedName("languages")
            var languages: List<SupportedLanguageItem?>?,
            @SerializedName("model_type")
            var modelType: String?,
            @SerializedName("output_formats")
            var outputFormats: List<MyTemplate?>?
        )

        @Keep
        data class Settings(
            @SerializedName("model_training_consent")
            var modelTrainingConsent: ModelTrainingConsent?
        ) {
            @Keep
            data class ModelTrainingConsent(
                @SerializedName("editable")
                var editable: Boolean?,
                @SerializedName("value")
                var value: Boolean?
            )
        }

        @Keep
        data class SupportedLanguageItem(
            @SerializedName("id")
            var id: String?,
            @SerializedName("name")
            var name: String?
        )

        @Keep
        data class SupportedOutputFormat(
            @SerializedName("id")
            var id: String?,
            @SerializedName("name")
            var name: String?
        )
    }
}

private val MODEL_TYPES = listOf(
    ModelType(
        id = "lite",
        name = "Lite",
        desc = "Lightweight, faster results with balanced accuracy."
    ),
    ModelType(
        id = "pro",
        name = "Pro",
        desc = "Our best model built for accuracy, may take a little longer."
    ),
)

internal fun GetConfigResponse.Data.ConsultationModeItem.toConsultationMode(): ConsultationMode? {
    return id?.let { ConsultationMode(id = it, name = name ?: "", desc = desc ?: "") }
}

internal fun GetConfigResponse.Data.MyTemplate.toOutputFormat(): ConfigOutputTemplate? {
    return id?.let { ConfigOutputTemplate(id = it, name = name ?: "") }
}

internal fun GetConfigResponse.Data.SupportedLanguageItem.toSupportedLanguage(): SupportedLanguage? {
    return id?.let { SupportedLanguage(id = it, name = name ?: "") }
}

/** Same as web's fetchPrintHeaderFooter: image URL for `type: image`, sizes in cm for both kinds. */
internal fun GetConfigResponse.Data.toPrintHeaderFooter(): com.eka.scribesdk.api.models.PrintHeaderFooter =
    com.eka.scribesdk.api.models.PrintHeaderFooter(
        headerImageUrl = header?.imageUrl(),
        footerImageUrl = footer?.imageUrl(),
        headerWidth = header?.width?.let { cssCm(it, header?.unit) },
        footerWidth = footer?.width?.let { cssCm(it, footer?.unit) },
        headerHeight = header?.height?.let { cssCm(it, header?.unit) },
        footerHeight = footer?.height?.let { cssCm(it, footer?.unit) },
    )

private fun GetConfigResponse.Data.PrintSection.imageUrl(): String? =
    url?.takeIf { type.equals("image", ignoreCase = true) && it.isNotBlank() }

/** Web always writes cm: mm values are divided by 10. */
private fun cssCm(value: Double, unit: String?): String {
    val cm = if (unit.equals("mm", ignoreCase = true)) value / 10 else value
    val text = if (cm % 1.0 == 0.0) cm.toLong().toString() else cm.toString()
    return "${text}cm"
}

internal fun GetConfigResponse.Data.toUserConfigs(): UserConfigs {
    val languages = mutableListOf<SupportedLanguage>()
    val modes = mutableListOf<ConsultationMode>()
    val outputFormats = mutableListOf<ConfigOutputTemplate>()

    this.consultationModes?.mapNotNull { it?.toConsultationMode() }
        ?.let { modes.addAll(it) }
    this.myTemplates?.mapNotNull { it?.toOutputFormat() }
        ?.let { outputFormats.addAll(it) }
    this.supportedLanguages?.mapNotNull { it?.toSupportedLanguage() }
        ?.let { languages.addAll(it) }

    return UserConfigs(
        consultationModes = ConsultationModeConfig(
            modes = modes,
            maxSelection = this.maxSelection?.consultationModes ?: 1
        ),
        supportedLanguages = SupportedLanguagesConfig(
            languages = languages,
            maxSelection = this.maxSelection?.supportedLanguages ?: 1
        ),
        outputTemplates = OutputTemplatesConfig(
            templates = outputFormats,
            maxSelection = this.maxSelection?.supportedOutputFormats ?: 1
        ),
        selectedUserPreferences = SelectedUserPreferences(
            consultationMode = modes.firstOrNull { it.id == this.selectedPreferences?.consultationModeId },
            languages = this.selectedPreferences?.languages?.mapNotNull { it?.toSupportedLanguage() }
                ?: emptyList(),
            outputTemplates = this.selectedPreferences?.outputFormats?.mapNotNull { it?.toOutputFormat() }
                ?: emptyList(),
            modelType = MODEL_TYPES.firstOrNull { it.id == this.selectedPreferences?.modelType }
                ?: MODEL_TYPES.first()
        ),
        modelConfigs = ModelConfigs(
            modelTypes = MODEL_TYPES,
            maxSelection = 1
        ),
        modelTrainingConsent = this.settings?.modelTrainingConsent?.value,
    )
}
