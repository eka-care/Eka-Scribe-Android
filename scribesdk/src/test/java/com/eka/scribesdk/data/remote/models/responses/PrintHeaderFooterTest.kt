package com.eka.scribesdk.data.remote.models.responses

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class PrintHeaderFooterTest {

    private fun parse(json: String) = Gson().fromJson(json, GetConfigResponse::class.java).data!!.toPrintHeaderFooter()

    @Test
    fun `image header and margin footer, like web's fetchPrintHeaderFooter`() {
        val hf = parse(
            """{"data": {
                "header": {"type": "image", "url": "https://cdn/h.png", "width": 21, "height": 3.5, "unit": "cm"},
                "footer": {"type": "margin", "width": 210, "height": 25, "unit": "mm"}
            }}"""
        )
        assertEquals("https://cdn/h.png", hf.headerImageUrl)
        assertEquals("21cm", hf.headerWidth)
        assertEquals("3.5cm", hf.headerHeight)
        assertNull(hf.footerImageUrl)
        assertEquals("21cm", hf.footerWidth)
        assertEquals("2.5cm", hf.footerHeight)
        assertTrue(hf.isSet)
    }

    @Test
    fun `no print settings is empty`() {
        val hf = parse("""{"data": {"settings": null}}""")
        assertNull(hf.headerImageUrl)
        assertFalse(hf.isSet)
    }
}
