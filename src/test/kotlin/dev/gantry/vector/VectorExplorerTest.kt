package dev.gantry.vector

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.gantry.engine.Engine
import dev.gantry.engine.GantryException
import dev.gantry.engine.NO_DOCKER
import dev.gantry.engine.TEST_RUNTIME_LIB
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VectorExplorerTest {
    private class Call(
        val method: String,
        val path: String,
        val auth: String?,
        val body: JsonObject?,
    )

    private val calls = CopyOnWriteArrayList<Call>()
    private val rateLimits = AtomicInteger(0)
    private var answers: (Call) -> String = { "{}" }
    private val server: HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange -> handle(exchange) }
            start()
        }

    @AfterTest
    fun stop() = server.stop(0)

    private fun handle(exchange: HttpExchange) {
        val text = exchange.requestBody.readBytes().decodeToString()
        val call =
            Call(
                exchange.requestMethod,
                exchange.requestURI.toString(),
                exchange.requestHeaders.getFirst("Authorization"),
                text.takeIf { it.isNotBlank() }?.let { Json.parseToJsonElement(it).jsonObject },
            )
        calls += call
        val limited = rateLimits.get() > 0 && rateLimits.getAndDecrement() > 0
        val (status, body) = if (limited) 429 to """{"status":"error","error":"slow down"}""" else 200 to answers(call)
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private val engine = Engine(home = Files.createTempDirectory("gantry-vector"), dockerCommand = NO_DOCKER, runtimeLib = TEST_RUNTIME_LIB)

    private fun explorer(key: String = "tpuf_key"): VectorExplorer {
        engine.create("shop", services = listOf("turbopuffer"))
        engine.add(
            "shop",
            "turbopuffer",
            mapOf("api_key" to key, "endpoint" to "http://127.0.0.1:${server.address.port}").filterValues { it.isNotEmpty() },
        )
        return VectorExplorer(engine) { endpoint, apiKey -> TurbopufferClient(endpoint, apiKey, pauseMs = 1) }
    }

    @Test
    fun `lists only the app's namespaces and sends the key as a bearer token`() {
        answers = { call ->
            if (call.path.startsWith("/v1/namespaces?")) {
                """{"namespaces":[{"id":"shop-docs"},{"id":"shop-faq"}]}"""
            } else {
                """{"approx_row_count":42,"approx_logical_bytes":1024,"schema":{}}"""
            }
        }
        val list = explorer().namespaces("shop")

        assertEquals("shop-", list.prefix)
        assertEquals(listOf("shop-docs", "shop-faq"), list.namespaces.map { it.name })
        assertEquals(42L, list.namespaces.first().rows)
        assertTrue(calls.first().path.contains("prefix=shop-"))
        assertTrue(calls.all { it.auth == "Bearer tpuf_key" })
    }

    @Test
    fun `a namespace outside the prefix is refused without calling turbopuffer`() {
        val explorer = explorer()
        assertFailsWith<GantryException> { explorer.namespace("shop", "other-app-docs") }
        assertFailsWith<GantryException> { explorer.namespace("shop", "shop-docs/../x") }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `reads the vector attribute, its dimensions and the text attributes from the schema`() {
        answers = {
            """{"approx_row_count":3,"schema":{"id":{"type":"uint"},"vector":{"type":"[3]f32"},"body":{"type":"string","full_text_search":true},"tag":"string"}}"""
        }
        val info = explorer().namespace("shop", "shop-docs")

        assertEquals("vector", info.vector)
        assertEquals(3, info.dims)
        assertEquals(listOf("body"), info.textAttributes)
        assertEquals("pca", info.projection)
        assertEquals("string", info.attributes.first { it.name == "tag" }.type)
    }

    @Test
    fun `rows page by advancing a filter on id, as turbopuffer's export does`() {
        answers = { """{"rows":[{"id":1,"vector":[1,2,3,4,5,6,7,8,9],"name":"a"},{"id":2,"vector":[1,2,3,4,5,6,7,8,9],"name":"b"}]}""" }
        val explorer = explorer()
        val page = explorer.rows("shop", "shop-docs", 2, null)

        assertEquals(JsonPrimitive(2), page.next)
        assertNull(page.rows.first()["vector"], "long vectors are left out of the grid")
        assertEquals(
            "a",
            page.rows
                .first()
                .getValue("name")
                .jsonPrimitive.content,
        )

        explorer.rows("shop", "shop-docs", 2, page.next)
        val body = calls.last().body!!
        assertEquals("[\"id\",\"asc\"]", body.getValue("rank_by").toString())
        assertEquals("[\"id\",\"Gt\",2]", body.getValue("filters").toString())
    }

    @Test
    fun `a short page is the last one`() {
        answers = { """{"rows":[{"id":1}]}""" }
        assertNull(explorer().rows("shop", "shop-docs", 5, null).next)
    }

    @Test
    fun `vector search checks the dimensions and ranks by ANN`() {
        answers = { call ->
            if (call.path.endsWith("/metadata")) {
                """{"schema":{"vector":"[3]f32"}}"""
            } else {
                """{"rows":[{"id":7,"${'$'}dist":0.12}]}"""
            }
        }
        val explorer = explorer()
        assertFailsWith<GantryException> { explorer.search("shop", "shop-docs", SearchRequest(vector = listOf(1.0, 2.0))) }

        val rows = explorer.search("shop", "shop-docs", SearchRequest(vector = listOf(1.0, 2.0, 3.0), limit = 5))
        assertEquals(
            0.12,
            rows
                .single()
                .getValue("\$dist")
                .jsonPrimitive.content
                .toDouble(),
        )
        val body = calls.last { it.method == "POST" }.body!!
        assertEquals(
            "vector",
            body
                .getValue("rank_by")
                .jsonArray[0]
                .jsonPrimitive.content,
        )
        assertEquals(
            "ANN",
            body
                .getValue("rank_by")
                .jsonArray[1]
                .jsonPrimitive.content,
        )
        assertEquals(
            5,
            body
                .getValue("limit")
                .jsonPrimitive.content
                .toInt(),
        )
    }

    @Test
    fun `text search uses BM25 on the full-text attribute`() {
        answers = { call ->
            if (call.path.endsWith("/metadata")) """{"schema":{"body":{"type":"string","full_text_search":true}}}""" else """{"rows":[]}"""
        }
        explorer().search("shop", "shop-docs", SearchRequest(text = "puffer fish"))

        val rank =
            calls
                .last { it.method == "POST" }
                .body!!
                .getValue("rank_by")
                .jsonArray
        assertEquals(listOf("body", "BM25", "puffer fish"), rank.map { it.jsonPrimitive.content })
    }

    @Test
    fun `a rate limit is retried and a rejected key is explained`() {
        answers = { """{"namespaces":[]}""" }
        rateLimits.set(2)
        assertTrue(explorer().namespaces("shop").namespaces.isEmpty())
        assertEquals(3, calls.size)

        answers = { "{}" }
        server.removeContext("/")
        server.createContext("/") { exchange ->
            val bytes = """{"status":"error","error":"bad key"}""".toByteArray()
            exchange.sendResponseHeaders(401, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val e =
            assertFailsWith<GantryException> { VectorExplorer(engine) { u, k -> TurbopufferClient(u, k, pauseMs = 1) }.namespaces("shop") }
        assertTrue("refused the API key" in e.message!!, e.message)
    }

    @Test
    fun `without an api key nothing is called`() {
        val e = assertFailsWith<GantryException> { explorer(key = "").namespaces("shop") }
        assertTrue("api_key" in e.message!!)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `the endpoint must be https unless it is on this machine`() {
        listOf("http://turbopuffer.example.com", "ftp://x.example", "https://user:pw@x.example", "not a url").forEach {
            assertFailsWith<GantryException>("rejects $it") { checkEndpoint(it) }
        }
        assertEquals("https://gcp-us-east4.turbopuffer.com", checkEndpoint("https://gcp-us-east4.turbopuffer.com/"))
        assertEquals("http://127.0.0.1:9", checkEndpoint("http://127.0.0.1:9"))
    }
}
