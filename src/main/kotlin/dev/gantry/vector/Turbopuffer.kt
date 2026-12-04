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
            val page = call("GET", "/v1/namespaces?$query", null)!!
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
        return call("GET", "/v1/namespaces/$namespace/metadata", null)!!
    }

    /** Like [metadata], but null when the namespace does not exist. */
    fun metadataOrNull(namespace: String): JsonObject? {
        checkNamespace(namespace)
        return call("GET", "/v1/namespaces/$namespace/metadata", null, notFoundIsNull = true)
    }

    /**
     * Copies [source] into [destination] on turbopuffer's side, schema and distance metric included. The destination must
     * be empty. The copy can take a long time, so it runs asynchronously and is polled until it finishes or [timeout] passes.
     */
    fun copyFrom(
        destination: String,
        source: CopySource,
        timeout: Duration = Duration.ofMinutes(30),
        pollMs: Long = 2000,
    ) {
        checkNamespace(destination)
        checkNamespace(source.namespace)
        val body =
            obj {
                put(
                    "copy_from_namespace",
                    obj {
                        put("source_namespace", JsonPrimitive(source.namespace))
                        put("source_api_key", JsonPrimitive(source.apiKey))
                        put("source_region", JsonPrimitive(source.region))
                    },
                )
            }
        val started = send("POST", "/v2/namespaces/$destination", body, mapOf("Prefer" to "respond-async"), false)
        if (started.statusCode() != 202) return
        val location =
            started.headers().firstValue("Location").orElseThrow {
                GantryException("turbopuffer accepted the copy but gave no place to follow it")
            }
        val deadline = System.nanoTime() + timeout.toNanos()
        while (true) {
            val poll = parse(send("GET", location, null, emptyMap(), false).body())
            if (poll["status"]?.jsonPrimitive?.contentOrNull != "running") {
                if (poll["status"]?.jsonPrimitive?.contentOrNull ==
                    "error"
                ) {
                    throw GantryException("turbopuffer: ${poll["error"]?.jsonPrimitive?.contentOrNull ?: "the copy failed"}")
                }
                return
            }
            if (System.nanoTime() >
                deadline
            ) {
                throw GantryException(
                    "the copy into '$destination' is still running after ${timeout.toMinutes()} minutes; it carries on at turbopuffer",
                )
            }
            Thread.sleep(pollMs)
        }
    }

    fun query(
        namespace: String,
        body: JsonObject,
    ): JsonObject {
        checkNamespace(namespace)
        return call("POST", "/v2/namespaces/$namespace/query", body)!!
    }

    fun write(
        namespace: String,
        body: JsonObject,
    ): JsonObject {
        checkNamespace(namespace)
        return call("POST", "/v2/namespaces/$namespace", body)!!
    }

    fun deleteNamespace(namespace: String) {
        checkNamespace(namespace)
        call("DELETE", "/v2/namespaces/$namespace", null)
    }

    private fun call(
        method: String,
        path: String,
        body: JsonObject?,
        notFoundIsNull: Boolean = false,
    ): JsonObject? {
        val response = send(method, path, body, emptyMap(), notFoundIsNull)
        return if (response.statusCode() == 404 && notFoundIsNull) null else parse(response.body())
    }

    private fun parse(text: String): JsonObject =
        text.takeIf { it.isNotBlank() }?.let { Json.parseToJsonElement(it).jsonObject } ?: JsonObject(emptyMap())

    /** One request, retried on 429 and 5xx; any other failure is thrown with turbopuffer's own message. [path] may be a full URL (a `Location`). */
    private fun send(
        method: String,
        path: String,
        body: JsonObject?,
        headers: Map<String, String>,
        notFoundIsNull: Boolean,
    ): HttpResponse<String> {
        var failure = "no answer"
        repeat(MAX_ATTEMPTS) { attempt ->
            val uri = if (path.startsWith("http")) URI(path) else URI("$base$path")
            // A Location pointing anywhere but the endpoint would send the key somewhere else.
            if (uri.scheme != URI(base).scheme ||
                uri.authority != URI(base).authority
            ) {
                throw GantryException("turbopuffer pointed to $uri, which is not $base")
            }
            val builder =
                HttpRequest
                    .newBuilder(uri)
                    .timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer $apiKey")
                    .header("Content-Type", "application/json")
            headers.forEach { (name, value) -> builder.header(name, value) }
            val request =
                builder
                    .method(
                        method,
                        body?.let { HttpRequest.BodyPublishers.ofString(it.toString()) } ?: HttpRequest.BodyPublishers.noBody(),
                    ).build()
            val response =
                try {
                    http.send(request, HttpResponse.BodyHandlers.ofString())
                } catch (e: IOException) {
                    throw GantryException("cannot reach turbopuffer at $base (${e.message})")
                }
            val status = response.statusCode()
            if (status in 200..299 || (status == 404 && notFoundIsNull)) return response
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

/** Where [TurbopufferClient.copyFrom] reads from: a namespace in another project and region, reached with its own key. */
class CopySource(
    val namespace: String,
    val region: String,
    val apiKey: String,
)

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
