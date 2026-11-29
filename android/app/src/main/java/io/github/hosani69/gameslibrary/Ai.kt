package io.github.hosani69.gameslibrary

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

class AiException(message: String) : Exception(message)

/**
 * Identifies the items in a picture with Google Gemini, using the user's own free API key
 * (Google AI Studio). Only used when a key is saved in Settings; otherwise everything stays on the phone.
 */
object Ai {
    private val models = listOf("gemini-flash-latest", "gemini-2.5-flash", "gemini-2.0-flash")

    private const val PROMPT = """You are cataloguing a personal collection of video games, game consoles, accessories, soundtracks (CDs, vinyl) and books.
List every separate collectible item you can see in this photo (it may hold one item or many).
For each item give:
- title: the exact official product title as sold (e.g. "The Legend of Zelda: Tears of the Kingdom", "PlayStation 5 Slim", "DualSense Wireless Controller"). Read the box, spine, cover or label. Do not include the platform in a game's title.
- type: one of Game, Console, Soundtrack, Book, Accessory, Misc
- platform: the platform the item is for (e.g. "Nintendo Switch", "PlayStation 4", "Xbox Series X|S", "PC"), or "" for books, soundtracks and things with none
- year: the release year if you are confident, otherwise ""
- box_2d: the item's bounding box as [ymin, xmin, ymax, xmax], each from 0 to 1000
Leave out things that are not collectibles (furniture, hands, shelves). If you can't tell what an item is, give your best guess at the title."""

    private val schema = JSONObject("""
        {"type":"ARRAY","items":{"type":"OBJECT","properties":{
          "title":{"type":"STRING"},
          "type":{"type":"STRING","enum":["Game","Console","Soundtrack","Book","Accessory","Misc"]},
          "platform":{"type":"STRING"},
          "year":{"type":"STRING"},
          "box_2d":{"type":"ARRAY","items":{"type":"INTEGER"}}
        },"required":["title","type"]}}
    """.trimIndent())

    /** Sends the picture to Gemini and returns what it found. Throws [AiException] with a message for the user. */
    suspend fun identify(photo: Bitmap, key: String): List<Spotted> = withContext(Dispatchers.IO) {
        val jpeg = ByteArrayOutputStream().also { Recognizer.fit(photo, 1536).compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
                .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/jpeg").put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))))
                .put(JSONObject().put("text", PROMPT)))))
            .put("generationConfig", JSONObject()
                .put("responseMimeType", "application/json")
                .put("responseSchema", schema)
                .put("temperature", 0.2))
            .toString()
        var last: AiException? = null
        for (model in models) {
            val (code, text) = post("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent", key, body)
            when {
                code == 200 -> return@withContext AiAnswer.parse(text)
                code == 404 -> { last = AiException("The AI model isn't available"); continue } // try an older model
                code == 400 && text.contains("API_KEY_INVALID") -> throw AiException("The AI key isn't valid. Check it in Settings.")
                code == 400 || code == 403 -> throw AiException("The AI key was refused. Check it in Settings.")
                code == 429 -> throw AiException("The free AI limit is used up for now. Try again later.")
                else -> { last = AiException("The AI service didn't answer ($code)"); continue }
            }
        }
        throw last ?: AiException("The AI service didn't answer")
    }

    private fun post(url: String, key: String, body: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 60000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("x-goog-api-key", key)
        try {
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            return code to (stream?.bufferedReader()?.readText().orEmpty())
        } catch (e: java.io.IOException) {
            throw AiException("No internet connection for the AI")
        } finally {
            c.disconnect()
        }
    }
}
