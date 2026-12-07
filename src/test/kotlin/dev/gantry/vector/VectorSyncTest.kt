package dev.gantry.vector

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.gantry.engine.Engine
import dev.gantry.engine.GantryException
import dev.gantry.engine.NO_DOCKER
import dev.gantry.engine.TEST_RUNTIME_LIB
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
import kotlin.test.assertTrue

class VectorSyncTest {
    private class Seen(
        val method: String,
        val path: String,
        val prefer: String?,
        val body: JsonObject?,
    )

    /** A stand-in turbopuffer: [rows] by namespace answers metadata, a copy is accepted and then finishes after one poll. */
    private inner class Fake(
        val rows: MutableMap<String, Long>,
    ) {
        val seen = CopyOnWriteArrayList<Seen>()
        private val polls = AtomicInteger()
        val server: HttpServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { handle(it) }
                start()
            }
        val endpoint get() = "http://127.0.0.1:${server.address.port}"

        private fun handle(exchange: HttpExchange) {
            val text = exchange.requestBody.readBytes().decodeToString()
            val path = exchange.requestURI.toString()
            seen +=
                Seen(
                    exchange.requestMethod,
                    path,
                    exchange.requestHeaders.getFirst("Prefer"),
                    text
                        .takeIf {
                            it.isNotBlank()
                        }?.let { Json.parseToJsonElement(it).jsonObject },
                )
            var status = 200
            var body = "{}"
            when {
                path.startsWith("/v1/namespaces?") ->
                    body =
                        """{"namespaces":[{"id":"prod-docs"},{"id":"prod-faq"},{"id":"other-x"}]}""".let {
                            if ("prefix=prod-" in
                                path
                            ) {
                                """{"namespaces":[{"id":"prod-docs"},{"id":"prod-faq"}]}"""
                            } else {
                                it
                            }
                        }
                path.endsWith("/metadata") -> {
                    val name = path.removePrefix("/v1/namespaces/").removeSuffix("/metadata")
                    if (name in rows) body = """{"approx_row_count":${rows.getValue(name)},"schema":{}}""" else status = 404
                }
                exchange.requestMethod == "DELETE" -> rows.remove(path.removePrefix("/v2/namespaces/"))
                path.startsWith("/operations/") ->
                    body =
                        if (polls.getAndIncrement() % 2 == 0) """{"status":"running"}""" else """{"status":"done"}"""
                exchange.requestMethod == "POST" -> {
                    status = 202
                    exchange.responseHeaders.add("Location", "/operations/${path.substringAfterLast('/')}")
                    rows[path.removePrefix("/v2/namespaces/")] = 5
                }
            }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    private val servers = mutableListOf<Fake>()

    private fun fake(vararg rows: Pair<String, Long>) = Fake(mutableMapOf(*rows)).also { servers += it }

    @AfterTest
    fun stop() = servers.forEach { it.server.stop(0) }

    private val engine = Engine(home = Files.createTempDirectory("gantry-vsync"), dockerCommand = NO_DOCKER, runtimeLib = TEST_RUNTIME_LIB)

    private fun sync(
        local: Fake,
        remote: Fake,
    ): VectorSync {
        engine.create("shop", services = listOf("turbopuffer"))
        engine.add("shop", "turbopuffer", mapOf("api_key" to "local_key", "endpoint" to local.endpoint))
        return VectorSync(
            engine,
            client = { endpoint, key -> TurbopufferClient(endpoint, key, pauseMs = 1) },
            pollMs = 5,
            source = { endpoint, key ->
                assertEquals("https://aws-us-east-1.turbopuffer.com", endpoint)
                TurbopufferClient(remote.endpoint, key, pauseMs = 1)
            },
        )
    }

    private fun finish(
        sync: VectorSync,
        id: String,
    ): VectorSyncJob {
        repeat(400) {
            sync.job("shop", id)!!.takeIf { it.state != "running" }?.let { return it }
            Thread.sleep(10)
        }
        error("sync did not finish")
    }

    private val request = VectorSyncRequest(sourceRegion = "aws-us-east-1", sourceApiKey = "remote_key", sourcePrefix = "prod-")

    @Test
    fun `copies the prefixed namespaces under the app's own prefix, on turbopuffer's side`() {
        val local = fake()
        val sync = sync(local, fake())
        val job = finish(sync, sync.start("shop", request).id)

        assertEquals("done", job.state, job.message)
        assertEquals(2, job.copied)
        val copies = local.seen.filter { it.method == "POST" }
        assertEquals(listOf("/v2/namespaces/shop-docs", "/v2/namespaces/shop-faq"), copies.map { it.path })
        assertTrue(copies.all { it.prefer == "respond-async" })
        val source =
            copies
                .first()
                .body!!
                .getValue("copy_from_namespace")
                .jsonObject
        assertEquals("prod-docs", source.getValue("source_namespace").jsonPrimitive.content)
        assertEquals("aws-us-east-1", source.getValue("source_region").jsonPrimitive.content)
        assertEquals("remote_key", source.getValue("source_api_key").jsonPrimitive.content)
        assertTrue(job.log.none { "remote_key" in it }, "the source key never reaches the log")
    }

    @Test
    fun `data in the way stops the sync before anything is deleted or copied`() {
        val local = fake("shop-docs" to 9)
        val sync = sync(local, fake())
        val job = finish(sync, sync.start("shop", request).id)

        assertEquals("failed", job.state)
        assertTrue("shop-docs" in job.message!! && "replace" in job.message!!, job.message)
        assertTrue(local.seen.none { it.method == "POST" || it.method == "DELETE" })
    }

    @Test
    fun `replace deletes the namespace in the way and refills it`() {
        val local = fake("shop-docs" to 9)
        val sync = sync(local, fake())
        val job = finish(sync, sync.start("shop", request.copy(replace = true)).id)

        assertEquals("done", job.state, job.message)
        val deleteAt = local.seen.indexOfFirst { it.method == "DELETE" }
        val copyAt = local.seen.indexOfFirst { it.method == "POST" && it.path.endsWith("shop-docs") }
        assertTrue(deleteAt in 0 until copyAt, "deleted, then copied")
        assertEquals("/v2/namespaces/shop-docs", local.seen[deleteAt].path)
    }

    @Test
    fun `the source key is kept for the next sync`() {
        val local = fake()
        val sync = sync(local, fake())
        finish(sync, sync.start("shop", request).id)

        val next = finish(sync, sync.start("shop", request.copy(sourceApiKey = null, replace = true)).id)
        assertEquals("done", next.state, next.message)
    }

    @Test
    fun `a sync needs a prefix or a list, a real region and a key`() {
        val sync = sync(fake(), fake())
        assertFailsWith<GantryException> { sync.start("shop", request.copy(sourcePrefix = "")) }
        assertFailsWith<GantryException> { sync.start("shop", request.copy(sourceRegion = "evil.example.com/x")) }
        assertFailsWith<GantryException> { sync.start("shop", request.copy(sourceApiKey = null)) }
        assertFailsWith<GantryException> { sync.start("shop", request.copy(namespaces = listOf("a/b"))) }
    }
}
