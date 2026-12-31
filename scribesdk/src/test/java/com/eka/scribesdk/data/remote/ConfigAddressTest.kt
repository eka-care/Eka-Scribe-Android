package com.eka.scribesdk.data.remote

import com.eka.scribesdk.data.remote.services.ScribeApiService
import org.junit.Assert.assertEquals
import org.junit.Test
import retrofit2.http.GET
import retrofit2.http.PUT

class ConfigAddressTest {

    /** Without the last slash the server answers 404 */
    @Test
    fun `the config address keeps its last slash`() {
        val addresses = ScribeApiService::class.java.methods
            .mapNotNull { it.getAnnotation(GET::class.java)?.value ?: it.getAnnotation(PUT::class.java)?.value }
            .filter { "/config" in it && "token-usage" !in it }

        assertEquals(List(4) { "voice/api/v2/config/" }, addresses)
    }
}
