package io.github.hosani69.gameslibrary

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.BadRequestException
import com.anthropic.errors.PaymentRequiredException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.messages.Base64ImageSource
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.ImageBlockParam
import com.anthropic.models.messages.JsonOutputFormat
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.StopReason
import com.anthropic.models.messages.TextBlockParam
import com.anthropic.models.messages.WebSearchTool20260209
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.util.Base64

class AiException(message: String) : Exception(message)

/**
 * Claude (Anthropic API) with the user's own API key, kept only on the phone.
 * It names the item in a picture, and finds its details and a price estimate on the web.
 * Paid per use on the user's Anthropic account; only used when a key is saved in Settings.
 */
object Claude {
    private const val MODEL = "claude-opus-5-5"

    private var client: AnthropicClient? = null
    private var clientKey = ""

    private fun client(key: String): AnthropicClient {
        if (client == null || clientKey != key) {
            client = AnthropicOkHttpClient.builder().apiKey(key).timeout(Duration.ofMinutes(3)).maxRetries(2).build()
            clientKey = key
        }
        return client!!
    }

    private val IDENTIFY = """You are cataloguing a personal collection of video games, game consoles, accessories, soundtracks (CDs, vinyl) and books.
The photo shows one item; if several things are visible, pick the main one (the biggest, most central collectible) and ignore the rest.
Read the box, spine, cover, cartridge or label carefully, including small print, to identify the exact product.
Give:
- title: the official product title as sold, including edition or subtitle (e.g. "The Legend of Zelda: Tears of the Kingdom", "PlayStation 5 Slim Digital Edition", "DualSense Wireless Controller"). Don't put the platform in a game's title.
- type: Game, Console, Soundtrack, Book, Accessory or Misc
- platform: what the item is for (e.g. "Nintendo Switch", "PlayStation 4", "Xbox Series X|S", "PC"), or "" for books, soundtracks and things with none
- year: the release year if you are confident, otherwise ""
- box: the main item's bounding box in pixels of this image, which is %d pixels wide and %d pixels high
If you can't be sure, give your best guess at the title."""

    private val identifySchema = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "title" to mapOf("type" to "string"),
            "type" to mapOf("type" to "string", "enum" to listOf("Game", "Console", "Soundtrack", "Book", "Accessory", "Misc")),
            "platform" to mapOf("type" to "string"),
            "year" to mapOf("type" to "string"),
            "box" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "left" to mapOf("type" to "integer"), "top" to mapOf("type" to "integer"),
                    "right" to mapOf("type" to "integer"), "bottom" to mapOf("type" to "integer"),
                ),
                "required" to listOf("left", "top", "right", "bottom"),
                "additionalProperties" to false,
            ),
        ),
        "required" to listOf("title", "type", "platform", "year", "box"),
        "additionalProperties" to false,
    )

    /** Names the main item in a JPEG picture of [width] x [height] pixels. */
    suspend fun identify(jpeg: ByteArray, width: Int, height: Int, key: String): Spotted = call {
        val image = ImageBlockParam.builder()
            .source(Base64ImageSource.builder()
                .data(Base64.getEncoder().encodeToString(jpeg))
                .mediaType(Base64ImageSource.MediaType.IMAGE_JPEG)
                .build())
            .build()
        val schema = JsonOutputFormat.Schema.builder()
            .putAllAdditionalProperties(identifySchema.mapValues { JsonValue.from(it.value) })
            .build()
        val params = base()
            .maxTokens(16000L)
            .outputConfig(OutputConfig.builder()
                .effort(OutputConfig.Effort.MEDIUM)
                .format(JsonOutputFormat.builder().schema(schema).build())
                .build())
            .addUserMessageOfContentBlockParams(listOf(
                ContentBlockParam.ofImage(image),
                ContentBlockParam.ofText(TextBlockParam.builder().text(IDENTIFY.format(width, height)).build()),
            ))
            .build()
        val text = textOf(client(key).messages().create(params))
        ClaudeAnswer.spotted(text, width, height) ?: throw AiException("Claude couldn't tell what the item is")
    }

    /** Finds an item's details and what it sells for now, searching the web. */
    suspend fun details(item: Item, currency: String, key: String): AiDetails = call {
        val what = buildList {
            add("Title: ${item.title}")
            add("Type: ${item.kind.label}")
            if (item.platform.isNotBlank() && item.platform != MISC_PLATFORM) add("Platform: ${item.platform}")
            if (item.released.isNotBlank()) add("Released: ${item.released}")
            add("Condition: ${item.condition.label}")
        }.joinToString("\n")
        val prompt = """A collector in the United Arab Emirates owns this item:
$what

Search the web to confirm what it is and find:
- its details: official title, a short description (e.g. "2017 action-adventure game by Nintendo"), developer / author / composer / maker, publisher, release date (YYYY-MM-DD or year), genre, critic score with its source (e.g. "97/100" from Metacritic) and age rating (PEGI, or ESRB if there is no PEGI)
- what it sells for now in this condition (complete in box for games), from recent sold listings or price guides such as PriceCharting or eBay sold items. Convert to $currency.

When you are done, reply with only this JSON object (use "" or null when you can't find something):
{"title": "", "description": "", "creator": "", "publisher": "", "released": "", "genre": "", "critic_score": "", "critic_source": "", "age_rating": "", "market_value": null, "price_note": ""}
market_value is a single number in $currency. price_note says in a few words where the price comes from and what it covers, e.g. "PriceCharting, complete in box, Nov 2026"."""
        val params = base()
            .maxTokens(16000L)
            .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.MEDIUM).build())
            .addTool(WebSearchTool20260209.builder().maxUses(3L).build())
            .addUserMessage(prompt)
            .build()
        val text = textOf(client(key).messages().create(params))
        ClaudeAnswer.details(text) ?: throw AiException("Claude didn't find details")
    }

    /** Asks for the server-side fallback, so a request Claude declines is retried on another model. */
    private fun base() = MessageCreateParams.builder()
        .model(MODEL)
        .putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
        .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))

    private fun textOf(m: Message): String {
        if (m.stopReason().orElse(null) == StopReason.REFUSAL) throw AiException("Claude declined this one")
        return m.content().mapNotNull { b -> b.text().orElse(null)?.text() }.joinToString("\n")
    }

    /** Runs a request off the main thread and turns errors into messages for the user. */
    private suspend fun <T> call(block: () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: AiException) {
            throw e
        } catch (e: UnauthorizedException) {
            throw AiException("The Claude API key isn't valid. Check it in Settings.")
        } catch (e: PermissionDeniedException) {
            throw AiException("The Claude API key was refused. Check it in Settings.")
        } catch (e: PaymentRequiredException) {
            throw AiException("Your Anthropic account needs credit. Add some at platform.claude.com.")
        } catch (e: RateLimitException) {
            throw AiException("Claude is busy or your limit is reached. Try again in a minute.")
        } catch (e: BadRequestException) {
            val m = e.message.orEmpty()
            throw AiException(if (m.contains("credit", true)) "Your Anthropic account needs credit. Add some at platform.claude.com." else "Claude couldn't handle that request")
        } catch (e: AnthropicServiceException) {
            throw AiException("Claude didn't answer (${e.statusCode()}). Try again later.")
        } catch (e: AnthropicIoException) {
            throw AiException("No internet connection for Claude")
        }
    }
}
