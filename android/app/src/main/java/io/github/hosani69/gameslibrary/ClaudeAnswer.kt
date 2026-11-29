package io.github.hosani69.gameslibrary

import org.json.JSONObject

/** What Claude saw in a picture: the one main item. [box] is (left, top, right, bottom) in the picture's pixels. */
data class Spotted(
    val title: String,
    val kind: Kind?,
    val platform: String,
    val year: String,
    val box: List<Int>?,
)

/** Details and a price estimate Claude found for an item. Blank or null means "not found". */
data class AiDetails(
    val title: String = "",
    val info: String = "",
    val creator: String = "",
    val publisher: String = "",
    val released: String = "",
    val genre: String = "",
    val criticScore: String = "",
    val criticSource: String = "",
    val ageRating: String = "",
    val market: Double? = null,
    val marketNote: String = "",
)

/** Reads Claude's JSON answers. Plain Kotlin and JSON so it can be tested off the phone. */
object ClaudeAnswer {
    fun spotted(text: String, width: Int, height: Int): Spotted? {
        val o = jsonIn(text) ?: return null
        val title = o.optString("title").trim().ifBlank { return null }
        val box = o.optJSONObject("box")?.let { b ->
            listOf("left", "top", "right", "bottom").map { b.optInt(it, -1) }
        }?.let { (l, t, r, b) ->
            listOf(l.coerceIn(0, width), t.coerceIn(0, height), r.coerceIn(0, width), b.coerceIn(0, height))
        }?.takeIf { (l, t, r, b) ->
            // Ignore a box that is missing, inside-out or too small to be the item.
            r > l && b > t && (r - l).toLong() * (b - t) >= width.toLong() * height / 50
        }
        return Spotted(
            title = title,
            kind = Kind.entries.firstOrNull { it.label.equals(o.optString("type"), true) },
            platform = o.optString("platform").trim(),
            year = Regex("\\b(19|20)\\d{2}\\b").find(o.optString("year"))?.value.orEmpty(),
            box = box,
        )
    }

    fun details(text: String): AiDetails? {
        val o = jsonIn(text) ?: return null
        fun s(k: String) = o.optString(k).trim().takeUnless { it.equals("null", true) || it.equals("unknown", true) || it == "-" }.orEmpty()
        val market = o.optDouble("market_value").takeIf { !it.isNaN() && it > 0 }
        return AiDetails(
            title = s("title"), info = s("description"), creator = s("creator"), publisher = s("publisher"),
            released = s("released"), genre = s("genre"), criticScore = s("critic_score"), criticSource = s("critic_source"),
            ageRating = s("age_rating"), market = market, marketNote = if (market != null) s("price_note") else "",
        )
    }

    /** The last {...} object in the text (Claude may write a sentence or a ```json fence around it). */
    fun jsonIn(text: String): JSONObject? {
        runCatching { return JSONObject(text.trim()) }
        val end = text.lastIndexOf('}')
        if (end < 0) return null
        var depth = 0
        for (i in end downTo 0) {
            when (text[i]) {
                '}' -> depth++
                '{' -> if (--depth == 0) return runCatching { JSONObject(text.substring(i, end + 1)) }.getOrNull()
            }
        }
        return null
    }
}
