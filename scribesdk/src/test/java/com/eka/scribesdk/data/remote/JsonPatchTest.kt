package com.eka.scribesdk.data.remote

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Test

class JsonPatchTest {
    private fun obj(s: String) = JsonParser.parseString(s).asJsonObject
    private fun arr(s: String) = JsonParser.parseString(s).asJsonArray

    @Test
    fun addsReplacesAndRemoves() {
        val state = obj("""{"sections":[{"key":"a","payload":{"items":["x"]}}]}""")
        JsonPatch.apply(state, arr("""[
            {"op":"add","path":"/sections/-","value":{"key":"b"}},
            {"op":"add","path":"/sections/0/payload/items/-","value":"y"},
            {"op":"replace","path":"/sections/0/payload/items/0","value":"z"},
            {"op":"add","path":"/document_id","value":"d1"},
            {"op":"remove","path":"/sections/1"}
        ]"""))
        assertEquals(obj("""{"sections":[{"key":"a","payload":{"items":["z","y"]}}],"document_id":"d1"}"""), state)
    }

    @Test
    fun insertsInsideAnArrayAndSkipsBadOps() {
        val state = obj("""{"rows":[1,3]}""")
        JsonPatch.apply(state, arr("""[
            {"op":"add","path":"/rows/1","value":2},
            {"op":"remove","path":"/missing/0"}
        ]"""))
        assertEquals(obj("""{"rows":[1,2,3]}"""), state)
    }
}
