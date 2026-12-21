package io.github.hosani69.gameslibrary

/** One row of an imported list, before it becomes a draft. Blank or null means "not given". */
data class ListEntry(
    val title: String,
    val kind: Kind? = null,
    val platform: String = "",
    val condition: Condition? = null,
    val cost: Double? = null,
    val shipping: Double? = null,
    val currency: String = "",
    val date: String = "",
    val progress: Progress? = null,
)

/**
 * Reads a list of items: a plain list (one title per line) or a spreadsheet saved as CSV
 * (comma, semicolon or tab separated) with a header row such as "Title, Platform, Paid".
 * Plain Kotlin so it can be tested off the phone.
 */
object ListImport {
    private val headers = mapOf(
        "title" to listOf("title", "name", "item", "game"),
        "kind" to listOf("type", "kind", "category"),
        "platform" to listOf("platform", "system", "console", "format"),
        "condition" to listOf("condition", "status", "state"),
        "cost" to listOf("paid", "cost", "price", "procurement", "purchase"),
        "shipping" to listOf("shipping", "delivery", "postage"),
        "currency" to listOf("currency"),
        "date" to listOf("date", "logged", "bought", "purchased"),
        "progress" to listOf("progress", "completion", "completed"),
    )

    fun parse(text: String): List<ListEntry> {
        val lines = text.removePrefix("﻿").lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()
        val sep = listOf('\t', ';', ',').firstOrNull { c -> lines.take(5).count { splitRow(it, c).size > 1 } >= minOf(2, lines.size) }
        if (sep == null) return lines.mapNotNull { plain(it) }
        val rows = lines.map { splitRow(it, sep) }
        val columns = columnsOf(rows[0])
        if (columns["title"] == null) {
            // No header: the first column is the title, the others may say the platform.
            return rows.mapNotNull { r -> plain(r.first())?.let { e -> if (e.platform.isBlank()) e.copy(platform = platformIn(r.drop(1).joinToString(" "))) else e } }
        }
        return rows.drop(1).mapNotNull { r ->
            fun col(k: String) = columns[k]?.let { r.getOrNull(it) }?.trim().orEmpty()
            val title = col("title").ifBlank { return@mapNotNull null }
            val platformText = col("platform")
            ListEntry(
                title = title,
                kind = kindOf(col("kind")),
                platform = if (platformText.isBlank()) platformIn(title) else normalizePlatform(platformText),
                condition = conditionOf(col("condition")),
                cost = money(col("cost")),
                shipping = money(col("shipping")),
                currency = col("currency").uppercase().takeIf { it.length == 3 && it.all { c -> c.isLetter() } }.orEmpty(),
                date = dateOf(col("date")),
                progress = progressOf(col("progress")),
            )
        }
    }

    /** A plain line such as "Zelda: Breath of the Wild (Switch)" or "1. Halo 3 - Xbox 360". */
    private fun plain(line: String): ListEntry? {
        var t = line.replace(Regex("^\\s*(?:[-*•]|\\d+[.)])\\s+"), "").trim()
        var platform = ""
        // A platform in brackets or after a dash at the end of the line.
        Regex("\\s*(?:\\(([^)]+)\\)|\\[([^]]+)]|\\s[-–|/]\\s+([^-–|/]+))$").find(t)?.let { m ->
            val p = m.groupValues.drop(1).first { it.isNotBlank() }
            val found = platformIn(p)
            if (found.isNotBlank()) { platform = found; t = t.removeRange(m.range).trim() }
        }
        if (t.count { it.isLetterOrDigit() } < 2) return null
        return ListEntry(title = t, platform = platform)
    }

    private fun platformIn(s: String): String =
        if (s.isBlank()) "" else Extractor.platforms.firstOrNull { (re, _) -> re.containsMatchIn(s) }?.second?.let { normalizePlatform(it) }.orEmpty()

    private fun columnsOf(header: List<String>): Map<String, Int> {
        val out = mutableMapOf<String, Int>()
        header.forEachIndexed { i, h ->
            val name = h.trim().lowercase()
            headers.entries.firstOrNull { (k, words) -> k !in out && words.any { name == it || name.startsWith("$it ") || name.startsWith("$it(") } }
                ?.let { out[it.key] = i }
        }
        return out
    }

    /** Splits one row, honouring "quoted, values" as spreadsheets write them. */
    fun splitRow(line: String, sep: Char): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && quoted && line.getOrNull(i + 1) == '"' -> { cur.append('"'); i++ }
                c == '"' -> quoted = !quoted
                c == sep && !quoted -> { out += cur.toString().trim(); cur.clear() }
                else -> cur.append(c)
            }
            i++
        }
        out += cur.toString().trim()
        return out
    }

    private fun kindOf(s: String): Kind? {
        val v = s.lowercase().trim()
        if (v.isBlank()) return null
        return when {
            v.startsWith("game") || v == "video game" -> Kind.GAME
            v.startsWith("console") || v.startsWith("system") || v.startsWith("computer") || v.startsWith("handheld") -> Kind.CONSOLE
            v.startsWith("figure") || v.startsWith("statue") || v.startsWith("amiibo") -> Kind.FIGURE
            v.startsWith("ost") || v.startsWith("sound") || v.startsWith("music") || v.startsWith("vinyl") || v.startsWith("album") -> Kind.OST
            v.startsWith("book") || v.startsWith("artbook") || v.startsWith("magazine") || v.startsWith("manga") || v.startsWith("novel") || v.startsWith("comic") -> Kind.BOOK
            v.startsWith("access") || v.startsWith("controller") -> Kind.ACCESSORY
            else -> Kind.MISC
        }
    }

    private fun conditionOf(s: String): Condition? {
        val v = s.lowercase()
        return when {
            v.isBlank() -> null
            "damag" in v || "broken" in v || "faulty" in v -> Condition.DAMAGED
            "used" in v || "pre-owned" in v || "preowned" in v || "second" in v -> Condition.USED
            "new" in v || "sealed" in v -> Condition.NEW
            else -> null
        }
    }

    private fun progressOf(s: String): Progress? {
        val v = s.lowercase()
        return when {
            v.isBlank() -> null
            "finish" in v || "complet" in v || "done" in v || "beat" in v || v == "yes" || v == "100%" -> Progress.FINISHED
            "play" in v || "progress" in v -> Progress.PLAYING
            "not" in v || v == "no" || "backlog" in v -> Progress.NOT_STARTED
            else -> null
        }
    }

    /** "AED 120", "120.50", "1,299" or "12,5" as a number. */
    fun money(s: String): Double? {
        val digits = s.replace(Regex("[^0-9.,]"), "")
        if (digits.isBlank()) return null
        val normal = when {
            Regex("^\\d{1,3}(,\\d{3})+(\\.\\d+)?$").matches(digits) -> digits.replace(",", "")
            digits.count { it == ',' } == 1 && !digits.contains('.') -> digits.replace(',', '.')
            else -> digits.replace(",", "")
        }
        return normal.toDoubleOrNull()
    }

    /** A date as yyyy-MM-dd, from yyyy-MM-dd or dd/MM/yyyy (the usual order in the UAE). */
    private fun dateOf(s: String): String {
        Regex("(\\d{4})-(\\d{1,2})-(\\d{1,2})").find(s)?.let { m ->
            val (y, mo, d) = m.destructured
            return "%s-%02d-%02d".format(y, mo.toInt(), d.toInt())
        }
        Regex("(\\d{1,2})[/.](\\d{1,2})[/.](\\d{4})").find(s)?.let { m ->
            val (d, mo, y) = m.destructured
            if (mo.toInt() in 1..12 && d.toInt() in 1..31) return "%s-%02d-%02d".format(y, mo.toInt(), d.toInt())
        }
        return ""
    }
}
