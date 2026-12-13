package com.jpaver.trianglelist.cadview

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.io.File

internal fun readProfile(file: File?): List<Pair<String, String>> {
    if (file == null || !file.extension.equals("dxf", true)) return emptyList()
    val source = listOf(file.name, file.nameWithoutExtension)
        .map { File(file.parentFile, "$it.profile.json") }.firstOrNull { it.isFile } ?: return emptyList()
    return runCatching {
        val root = source.bufferedReader().use { JsonParser.parseReader(it) }
        buildList<Pair<String, String>> {
            fun visit(key: String, element: JsonElement) {
                when {
                    element.isJsonObject && element.asJsonObject.size() > 0 ->
                        element.asJsonObject.entrySet().forEach { (name, value) ->
                            visit(if (key.isEmpty()) name else "$key.$name", value)
                        }
                    element.isJsonArray && element.asJsonArray.size() > 0 ->
                        element.asJsonArray.forEachIndexed { i, value -> visit("$key[$i]", value) }
                    else -> add(key to if (element.isJsonPrimitive) element.asString else element.toString())
                }
            }
            visit("", root)
        }
    }.getOrDefault(emptyList())
}
