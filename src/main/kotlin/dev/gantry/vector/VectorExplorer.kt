package dev.gantry.vector

import dev.gantry.engine.Engine
import dev.gantry.engine.GantryException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

const val TURBOPUFFER = "turbopuffer"
private const val MAX_PAGE = 1000
private const val MAX_SAMPLE = 2000
private const val MAX_SEARCH = 200
private const val MAX_LISTED = 200

@Serializable
data class VectorAttribute(
    val name: String,
    val type: String,
    /** Dimensions, for a vector attribute. */
    val dims: Int? = null,
)

@Serializable
data class NamespaceSummary(
    val name: String,
    val rows: Long? = null,
    val bytes: Long? = null,
)

@Serializable
data class NamespaceList(
    val prefix: String,
    val namespaces: List<NamespaceSummary>,
    /** More namespaces matched than are listed. */
    val truncated: Boolean = false,
)

@Serializable
data class NamespaceInfo(
    val name: String,
    val rows: Long? = null,
    val bytes: Long? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val attributes: List<VectorAttribute>,
    /** The vector attribute the explorer plots and searches, when the namespace has one. */
    val vector: String? = null,
    val dims: Int? = null,
    /** Attributes that were indexed for full-text search, so BM25 works on them. */
    val textAttributes: List<String> = emptyList(),
    /** `pca` or `umap`: how the dashboard flattens the vectors, from the service's `projection` option. */
    val projection: String = "pca",
    /** Whether the dashboard may offer to delete it (a pgvector table is dropped with the SQL explorer instead). */
    val deletable: Boolean = true,
    /** What the search box accepts: `BM25` for turbopuffer, `full-text` for Postgres. */
    val textSearch: String = "BM25",
    /** What filters are written in: turbopuffer's JSON filters, or a SQL condition for Postgres. */
    val filterSyntax: String = "json",
)

@Serializable
data class RowsPage(
    val rows: List<JsonObject>,
    /** The id to pass as `after` for the next page; null on the last one. */
    val next: JsonElement? = null,
)

@Serializable
data class SearchRequest(
    /** Nearest-neighbour search around this vector. */
    val vector: List<Double>? = null,
    /** BM25 full-text search over [attribute]. */
    val text: String? = null,
    val attribute: String? = null,
    val limit: Int = 20,
    /** turbopuffer's filter syntax, such as `["category", "Eq", "shoes"]`. */
    val filters: JsonElement? = null,
)

private val vectorType = Regex("""^\[(\d+)]f(?:32|16)$|^\[(\d+)]i8$""")

/** How gantry reaches one app's turbopuffer service: a client, the app's namespace prefix and its projection option. */
class VectorTarget(
    val client: TurbopufferClient,
    val prefix: String,
    val projection: String,
) {
    companion object {
        fun resolve(
            engine: Engine,
            app: String,
            client: (endpoint: String, apiKey: String) -> TurbopufferClient,
        ): VectorTarget {
            val loaded = engine.loadApp(app)
            loaded.service(TURBOPUFFER) ?: throw GantryException("app '$app' has no $TURBOPUFFER service")
            val options = engine.serviceOptions(loaded, TURBOPUFFER)
            val key = options["api_key"].orEmpty()
            if (key.isBlank()) {
                throw GantryException(
                    "set api_key on the $TURBOPUFFER service first (service settings, or `gantry add $app $TURBOPUFFER --set api_key=...`)",
                )
            }
            return VectorTarget(
                client(options.getValue("endpoint"), key),
                options["namespace_prefix"].orEmpty(),
                options["projection"] ?: "pca",
            )
        }
    }
}

/** What the vector explorer page needs from a vector store: turbopuffer namespaces, or pgvector tables. */
interface VectorBackend {
    fun namespaces(app: String): NamespaceList

    fun namespace(
        app: String,
        name: String,
    ): NamespaceInfo

    fun rows(
        app: String,
        name: String,
        limit: Int,
        after: JsonElement?,
        filters: JsonElement? = null,
        withVectors: Boolean = false,
    ): RowsPage

    fun sample(
        app: String,
        name: String,
        limit: Int,
    ): List<JsonObject>

    fun search(
        app: String,
        name: String,
        request: SearchRequest,
    ): List<JsonObject>

    fun delete(
        app: String,
        name: String,
    )
}

/** Looks into the app's turbopuffer namespaces, always inside its `namespace_prefix`. */
class VectorExplorer(
    private val engine: Engine,
    private val client: (endpoint: String, apiKey: String) -> TurbopufferClient = { endpoint, key -> TurbopufferClient(endpoint, key) },
) : VectorBackend {
    private fun target(app: String): VectorTarget = VectorTarget.resolve(engine, app, client)

    /** A namespace outside the prefix belongs to something else in the same project: refuse it by name. */
    private fun owned(
        target: VectorTarget,
        name: String,
    ): String {
        checkNamespace(name)
        if (!name.startsWith(target.prefix)) throw GantryException("namespace '$name' is outside this app's prefix '${target.prefix}'")
        return name
    }

    override fun namespaces(app: String): NamespaceList {
        val target = target(app)
        val all = target.client.namespaces(target.prefix).sorted()
        val listed =
            all.take(MAX_LISTED).map { name ->
                // One namespace failing to answer must not hide the rest.
                val meta = runCatching { target.client.metadata(name) }.getOrNull()
                NamespaceSummary(name, meta?.long("approx_row_count"), meta?.long("approx_logical_bytes"))
            }
        return NamespaceList(target.prefix, listed, all.size > MAX_LISTED)
    }

    override fun namespace(
        app: String,
        name: String,
    ): NamespaceInfo {
        val target = target(app)
        val meta = target.client.metadata(owned(target, name))
        val schema = meta["schema"] as? JsonObject ?: JsonObject(emptyMap())
        val attributes =
            schema.map { (attribute, definition) ->
                val type =
                    (definition as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull ?: (definition as? JsonPrimitive)?.contentOrNull
                        ?: "unknown"
                VectorAttribute(attribute, type, vectorDims(type))
            }
        val vector = attributes.firstOrNull { it.dims != null }
        val text =
            schema
                .filter { (_, definition) ->
                    (definition as? JsonObject)?.get("full_text_search")?.let {
                        it !is JsonNull &&
                            it != JsonPrimitive(false)
                    } ==
                        true
                }.keys
                .toList()
        return NamespaceInfo(
            name = name,
            rows = meta.long("approx_row_count"),
            bytes = meta.long("approx_logical_bytes"),
            createdAt = meta["created_at"]?.jsonPrimitive?.contentOrNull,
            updatedAt = meta["updated_at"]?.jsonPrimitive?.contentOrNull,
            attributes = attributes,
            vector = vector?.name,
            dims = vector?.dims,
            textAttributes = text,
            projection = target.projection,
        )
    }

    /** Rows in id order, the way turbopuffer's export is paged: ask for ids after the last one seen. */
    override fun rows(
        app: String,
        name: String,
        limit: Int,
        after: JsonElement?,
        filters: JsonElement?,
        withVectors: Boolean,
    ): RowsPage {
        val target = target(app)
        val size = limit.coerceIn(1, if (withVectors) MAX_SAMPLE else MAX_PAGE)
        val body =
            obj {
                put("rank_by", jsonArray("id", "asc"))
                put("limit", JsonPrimitive(size))
                put("include_attributes", JsonPrimitive(true))
                idFilter(after, filters)?.let { put("filters", it) }
            }
        val rows = target.client.query(owned(target, name), body).rows()
        val rowsOut = if (withVectors) rows else rows.map(::withoutVectors)
        return RowsPage(rowsOut, if (rows.size == size) rows.last()["id"] else null)
    }

    /** The first rows by id with their vectors, for the dashboard to flatten to 2D. */
    override fun sample(
        app: String,
        name: String,
        limit: Int,
    ): List<JsonObject> = rows(app, name, limit, null, withVectors = true).rows

    override fun search(
        app: String,
        name: String,
        request: SearchRequest,
    ): List<JsonObject> {
        val target = target(app)
        val info = namespace(app, name)
        val rank =
            when {
                request.vector != null -> {
                    val attribute = info.vector ?: throw GantryException("namespace '$name' has no vector attribute")
                    if (info.dims != null && request.vector.size != info.dims) {
                        throw GantryException("the query vector has ${request.vector.size} dimensions; '$attribute' has ${info.dims}")
                    }
                    jsonArray(attribute, "ANN", JsonArray(request.vector.map(::JsonPrimitive)))
                }

                !request.text.isNullOrBlank() -> {
                    val attribute =
                        request.attribute ?: info.textAttributes.firstOrNull()
                            ?: throw GantryException("namespace '$name' has no attribute indexed for full-text search")
                    jsonArray(attribute, "BM25", request.text)
                }

                else -> throw GantryException("search needs a vector or text")
            }
        val body =
            obj {
                put("rank_by", rank)
                put("limit", JsonPrimitive(request.limit.coerceIn(1, MAX_SEARCH)))
                put("include_attributes", JsonPrimitive(true))
                request.filters?.takeIf { it !is JsonNull }?.let { put("filters", it) }
            }
        return target.client
            .query(owned(target, name), body)
            .rows()
            .map(::withoutVectors)
    }

    override fun delete(
        app: String,
        name: String,
    ) {
        val target = target(app)
        target.client.deleteNamespace(owned(target, name))
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.idFilter(
        after: JsonElement?,
        filters: JsonElement?,
    ): JsonElement? =
        when {
            after != null && filters != null -> jsonArray("And", jsonArray(jsonArray("id", "Gt", after), filters))
            after != null -> jsonArray("id", "Gt", after)
            else -> filters
        }

    private fun JsonObject.rows(): List<JsonObject> = (this["rows"] as? JsonArray)?.map { it.jsonObject }.orEmpty()

    private fun JsonObject.long(key: String): Long? = this[key]?.jsonPrimitive?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }

    /** Vectors are long and unreadable in a grid: the row view drops them, the sample and search keep what they ask for. */
    private fun withoutVectors(row: JsonObject): JsonObject =
        JsonObject(row.filterValues { !(it is JsonArray && it.size > 8 && it.all { v -> v is JsonPrimitive && v.doubleOrNull != null }) })
}

private fun vectorDims(type: String): Int? =
    vectorType.matchEntire(type)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] }.toIntOrNull() }
