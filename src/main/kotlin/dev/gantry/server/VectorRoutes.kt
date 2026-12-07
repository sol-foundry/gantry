package dev.gantry.server

import dev.gantry.engine.GantryException
import dev.gantry.vector.PGVECTOR
import dev.gantry.vector.SearchRequest
import dev.gantry.vector.TURBOPUFFER
import dev.gantry.vector.VectorBackend
import dev.gantry.vector.VectorSync
import dev.gantry.vector.VectorSyncRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.util.getOrFail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

private const val PAGE_DEFAULT = 100
private const val SAMPLE_DEFAULT = 500
private const val SEARCH_DEFAULT = 20

@Serializable
private data class RowsResponse(
    val rows: List<JsonObject>,
    val next: JsonElement? = null,
)

@Serializable
private data class SampleResponse(
    val rows: List<JsonObject>,
)

@Serializable
private data class SearchResponse(
    val rows: List<JsonObject>,
)

/** Explorer routes for the app's vector services (turbopuffer): namespaces, schema, rows, search and a sample to plot. */
internal fun Route.vectorRoutes(
    backends: Map<String, VectorBackend>,
    sync: VectorSync,
) {
    route("/apps/{app}/vector") {
        get("/namespaces") { call.respond(blocking { explorer(backends).namespaces(app()) }) }
        get("/namespace") { call.respond(blocking { explorer(backends).namespace(app(), call.request.queryParameters.getOrFail("name")) }) }
        get("/rows") {
            val q = call.request.queryParameters
            val page =
                blocking {
                    explorer(backends).rows(
                        app(),
                        q.getOrFail("name"),
                        q["limit"]?.toIntOrNull() ?: PAGE_DEFAULT,
                        q["after"]?.let(::json),
                        q["filters"]?.let(::json),
                    )
                }
            call.respond(RowsResponse(page.rows, page.next))
        }
        get("/sample") {
            val q = call.request.queryParameters
            call.respond(
                SampleResponse(
                    blocking { explorer(backends).sample(app(), q.getOrFail("name"), q["limit"]?.toIntOrNull() ?: SAMPLE_DEFAULT) },
                ),
            )
        }
        post("/search") {
            val name = call.request.queryParameters.getOrFail("name")
            val request = call.receive<SearchRequest>().let { if (it.limit <= 0) it.copy(limit = SEARCH_DEFAULT) else it }
            call.respond(SearchResponse(blocking { explorer(backends).search(app(), name, request) }))
        }
        post("/sync") {
            val request = call.receive<VectorSyncRequest>()
            call.respond(blocking { sync.start(app(), request) })
        }
        get("/sync/{id}") {
            val job = sync.job(app(), call.parameters.getOrFail("id"))
            if (job == null) call.respond(HttpStatusCode.NotFound, ErrorBody("no such sync")) else call.respond(job)
        }
        post("/namespace/delete") {
            blocking { explorer(backends).delete(app(), call.request.queryParameters.getOrFail("name")) }
            call.respond(Ok())
        }
    }
}

/** The store the request is about: `?service=turbopuffer` (the default) or `?service=pgvector` for pgvector. */
private fun RoutingContext.explorer(backends: Map<String, VectorBackend>): VectorBackend {
    val chosen = call.request.queryParameters["service"] ?: TURBOPUFFER
    return backends[chosen] ?: throw GantryException("'$chosen' has no vector explorer (choose $TURBOPUFFER or $PGVECTOR)")
}

/** A query-string value that is JSON (an id, a filter); a bare word is taken as a string id. */
private fun json(text: String): JsonElement =
    try {
        Json.parseToJsonElement(text)
    } catch (e: SerializationException) {
        throw GantryException("not valid JSON: $text")
    }

private suspend fun <T> blocking(work: () -> T): T = withContext(Dispatchers.IO) { work() }

private fun RoutingContext.app(): String = call.parameters.getOrFail("app")
