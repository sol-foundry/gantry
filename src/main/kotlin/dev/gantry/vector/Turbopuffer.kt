package dev.gantry.vector

import dev.gantry.engine.GantryException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

private const val MAX_ATTEMPTS = 4
private const val BACKOFF_MS = 400L
private const val NAMESPACE_PAGE = 1000
private const val MAX_NAMESPACES = 10_000

/** Namespace names are `[A-Za-z0-9-_.]{1,128}`; checking them keeps a crafted name out of the URL path. */
private val namespaceRule = Regex("^[A-Za-z0-9._-]{1,128}$")

fun checkNamespace(name: String) {
    if (!namespaceRule.matches(
            name,
        )
    ) {
        throw GantryException("'$name' is not a turbopuffer namespace name (letters, digits, '.', '_' and '-')")
    }
}

/**
 * The key and URL go to one place, so the endpoint must be https; plain http is for a server on this machine
 * (a test double or a local proxy), where nothing crosses a network.
 */
fun checkEndpoint(endpoint: String): String {
    val uri = runCatching { URI(endpoint.trimEnd('/')) }.getOrNull()
    val local = uri?.host in setOf("localhost", "127.0.0.1", "[::1]")
    if (uri == null || uri.host.isNullOrEmpty() || uri.userInfo != null || (uri.scheme != "https" && !(uri.scheme == "http" && local))) {
        throw GantryException("turbopuffer endpoint '$endpoint' must be an https URL such as https://gcp-us-east4.turbopuffer.com")
    }
    return endpoint.trimEnd('/')
}

/**
 * turbopuffer's HTTP API (v2 query and write, v1 namespace listing and metadata), without the SDK. 429 and 5xx answers are
 * retried with a growing pause; any other error becomes a [GantryException] carrying turbopuffer's own message.
 */
class TurbopufferClient(
    endpoint: String,
    private val apiKey: String,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
    private val pauseMs: Long = BACKOFF_MS,
) {
    private val base = checkEndpoint(endpoint)

    /** Names of the namespaces that start with [prefix], oldest page first. */
    fun namespaces(prefix: String): List<String> {
        val names = mutableListOf<String>()
        var cursor: String? = null
        do {
            val query =
                buildList {
                    add("prefix=${encode(prefix)}")
                    add("page_size=$NAMESPACE_PAGE")
                    cursor?.let { add("cursor=${encode(it)}") }
                }.joinToString("&")
            val page = call("GET", "/v1/namespaces?$query", null)
            page["namespaces"]?.let { it as? JsonArray }?.forEach {
                names +=
                    it.jsonObject
                        .getValue("id")
                        .jsonPrimitive.content
            }
            cursor = page["next_cursor"]?.jsonPrimitive?.contentOrNull
        } while (cursor != null && names.size < MAX_NAMESPACES)
        return names
    }

    /** Row count, size and schema of a namespace. */
    fun metadata(namespace: String): JsonObject {
        checkNamespace(namespace)
        return call("GET", "/v1/namespaces/$namespace/metadata", null)
    }

    fun query(
        namespace: String,
        body: JsonObject,
    ): JsonObject {
        checkNamespace(namespace)
        return call("POST", "/v2/namespaces/$namespace/query", body)
    }

    fun write(
        namespace: String,
        body: JsonObject,
    ): JsonObject {
        checkNamespace(namespace)
        return call("POST", "/v2/namespaces/$namespace", body)
    }

    fun deleteNamespace(namespace: String) {
        checkNamespace(namespace)
        call("DELETE", "/v2/namespaces/$namespace", null)
    }

    private fun call(
        method: String,
        path: String,
        body: JsonObject?,
    ): JsonObject {
        var failure = "no answer"
        repeat(MAX_ATTEMPTS) { attempt ->
            val request =
                HttpRequest
                    .newBuilder(URI("$base$path"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer $apiKey")
                    .header("Content-Type", "application/json")
                    .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it.toString()) } ?: HttpRequest.BodyPublishers.noBody())
                    .build()
            val response =
                try {
                    http.send(request, HttpResponse.BodyHandlers.ofString())
                } catch (e: IOException) {
                    throw GantryException("cannot reach turbopuffer at $base (${e.message})")
                }
            val status = response.statusCode()
            if (status in 200..299) {
                return response.body().takeIf { it.isNotBlank() }?.let { Json.parseToJsonElement(it).jsonObject } ?: JsonObject(emptyMap())
            }
            failure = describe(status, response.body())
            // Anything but a rate limit or a server hiccup will answer the same way again.
            if (status != 429 && status < 500) throw GantryException(failure)
            if (attempt < MAX_ATTEMPTS - 1) Thread.sleep(pauseMs * (attempt + 1))
        }
        throw GantryException(failure)
    }

    private fun describe(
        status: Int,
        body: String,
    ): String {
        val message =
            runCatching {
                Json
                    .parseToJsonElement(body)
                    .jsonObject["error"]
                    ?.jsonPrimitive
                    ?.contentOrNull
            }.getOrNull()
        return when (status) {
            401, 403 -> "turbopuffer refused the API key ($status${message?.let { ": $it" }.orEmpty()}); check api_key and its permissions"
            404 -> "turbopuffer: ${message ?: "not found"}"
            429 -> "turbopuffer is rate limiting requests (429); try again shortly"
            else -> "turbopuffer answered $status${message?.let { ": $it" }.orEmpty()}"
        }
    }

    private fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8)
}

/** `["a", "Eq", 1]`-style JSON built in code, so call sites read like the docs. */
internal fun jsonArray(vararg items: Any?): JsonArray = JsonArray(items.map(::jsonValue))

internal fun jsonValue(value: Any?): JsonElement =
    when (value) {
        null -> kotlinx.serialization.json.JsonNull
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is List<*> -> JsonArray(value.map(::jsonValue))
        else -> throw IllegalArgumentException("unsupported JSON value ${value::class}")
    }

internal fun obj(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject(block)
