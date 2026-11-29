package io.github.hosani69.gameslibrary

import org.json.JSONArray
import org.json.JSONObject

/** One item the AI found in a picture. [box] is (top, left, bottom, right), each 0 to 1000 of the picture. */
data class Spotted(
    val title: String,
    val kind: Kind?,
    val platform: String,
    val year: String,
    val box: List<Int>?,
)

/** Reads Gemini's answer into items. Plain Kotlin and JSON so it can be tested off the phone. */
object AiAnswer {
    fun parse(response: String): List<Spotted> {
        val text = JSONObject(response).optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")
            ?.let { parts -> (0 until parts.length()).joinToString("") { parts.getJSONObject(it).optString("text") } }
            ?: return emptyList()
        return parseItems(text)
    }

    fun parseItems(json: String): List<Spotted> {
        val clean = json.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val arr = runCatching { JSONArray(clean) }.getOrElse { runCatching { JSONObject(clean).optJSONArray("items") }.getOrNull() } ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.mapNotNull { o ->
            val title = o.optString("title").trim().ifBlank { return@mapNotNull null }
            val box = o.optJSONArray("box_2d")?.let { b -> (0 until b.length()).map { b.optInt(it) } }
                ?.takeIf { it.size == 4 && it[2] > it[0] && it[3] > it[1] }
                ?.map { it.coerceIn(0, 1000) }
            Spotted(
                title = title,
                kind = Kind.entries.firstOrNull { it.label.equals(o.optString("type"), true) },
                platform = o.optString("platform").trim(),
                year = Regex("\\b(19|20)\\d{2}\\b").find(o.optString("year"))?.value.orEmpty(),
                box = box,
            )
        }.distinctBy { it.title.lowercase() to it.box }
    }

}
