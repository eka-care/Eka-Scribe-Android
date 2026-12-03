package com.eka.scribesdk.data.remote

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * RFC 6902 JSON Patch on a Gson tree, for AG-UI `STATE_DELTA` events (ops add, replace, remove,
 * move, copy; test is ignored). An op that doesn't fit the document is skipped rather than failing
 * the run, as web's reducer does.
 */
internal object JsonPatch {

    fun apply(root: JsonObject, ops: JsonArray): JsonObject {
        ops.forEach { element ->
            val op = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            val kind = op.get("op")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
            val path = op.get("path")?.takeIf { it.isJsonPrimitive }?.asString ?: return@forEach
            runCatching {
                when (kind) {
                    "add" -> add(root, path, op.get("value")?.deepCopy())
                    "replace" -> { remove(root, path); add(root, path, op.get("value")?.deepCopy()) }
                    "remove" -> remove(root, path)
                    "move" -> op.get("from")?.asString?.let { from ->
                        val value = get(root, from); remove(root, from); add(root, path, value)
                    }
                    "copy" -> op.get("from")?.asString?.let { from -> add(root, path, get(root, from)?.deepCopy()) }
                }
            }
        }
        return root
    }

    private fun tokens(path: String): List<String> =
        if (path.isEmpty()) emptyList()
        else path.removePrefix("/").split("/").map { it.replace("~1", "/").replace("~0", "~") }

    private fun parentOf(root: JsonElement, path: String): Pair<JsonElement, String>? {
        val parts = tokens(path)
        if (parts.isEmpty()) return null
        var node: JsonElement = root
        for (part in parts.dropLast(1)) {
            node = when {
                node.isJsonObject -> node.asJsonObject.get(part) ?: return null
                node.isJsonArray -> node.asJsonArray.get(part.toInt())
                else -> return null
            }
        }
        return node to parts.last()
    }

    private fun get(root: JsonElement, path: String): JsonElement? {
        val (parent, key) = parentOf(root, path) ?: return root
        return when {
            parent.isJsonObject -> parent.asJsonObject.get(key)
            parent.isJsonArray -> parent.asJsonArray.get(key.toInt())
            else -> null
        }
    }

    private fun add(root: JsonObject, path: String, value: JsonElement?) {
        val (parent, key) = parentOf(root, path) ?: return
        val v = value ?: com.google.gson.JsonNull.INSTANCE
        when {
            parent.isJsonObject -> parent.asJsonObject.add(key, v)
            parent.isJsonArray -> {
                val array = parent.asJsonArray
                if (key == "-" || key.toInt() >= array.size()) array.add(v)
                else {
                    // JsonArray has no insert: rebuild with the value at its index
                    val items = array.toMutableList()
                    items.add(key.toInt(), v)
                    while (array.size() > 0) array.remove(0)
                    items.forEach { array.add(it) }
                }
            }
        }
    }

    private fun remove(root: JsonObject, path: String) {
        val (parent, key) = parentOf(root, path) ?: return
        when {
            parent.isJsonObject -> parent.asJsonObject.remove(key)
            parent.isJsonArray -> key.toIntOrNull()?.let { if (it < parent.asJsonArray.size()) parent.asJsonArray.remove(it) }
        }
    }
}
