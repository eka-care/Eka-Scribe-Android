package com.eka.scribesdk.api.models

/**
 * The doctor's EkaScribe print header and footer (Settings → Print), as the web app uses them for
 * Print and for the PDF it publishes. Sizes are CSS lengths in cm, ready for a print page.
 *
 * An image section has a URL and a size. A "margin" section has a size only: leave that much
 * empty space. All null when the doctor has not set print settings, in which case the web
 * falls back to the doctor's prescription (PRINT) template header and footer.
 */
data class PrintHeaderFooter(
    val headerImageUrl: String? = null,
    val footerImageUrl: String? = null,
    val headerWidth: String? = null,
    val footerWidth: String? = null,
    val headerHeight: String? = null,
    val footerHeight: String? = null,
) {
    /** True when print settings exist; the web uses them only then. */
    val isSet: Boolean
        get() = headerImageUrl != null || footerImageUrl != null || headerHeight != null || footerHeight != null
}
