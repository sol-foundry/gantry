package dev.gantry.vector

import dev.gantry.engine.Engine
import dev.gantry.engine.GantryException
import dev.gantry.engine.NO_DOCKER
import dev.gantry.engine.TEST_RUNTIME_LIB
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs against a real Postgres with pgvector, which the normal suite does not have: set GANTRY_PGVECTOR_TEST_PORT to a
 * server whose `shop` database (role `shop`) holds the `docs` table from the demo seed (300 rows, `embedding vector(64)`
 * with an hnsw cosine index, a `faq` table with `vector(16)` and no index).
 */
class PgvectorExplorerTest {
    private val port = System.getenv("GANTRY_PGVECTOR_TEST_PORT")?.toIntOrNull()

    private fun explorer(): PgvectorExplorer {
        val home = Files.createTempDirectory("gantry-pgvector")
        Files.writeString(home.resolve("ports.json"), """{"shop/postgres/main": $port}""")
        val engine = Engine(home = home, dockerCommand = NO_DOCKER, runtimeLib = TEST_RUNTIME_LIB)
        engine.create("shop", services = listOf("postgres"))
        engine.add("shop", "postgres", mapOf("pgvector" to "true", "projection" to "umap"))
        return PgvectorExplorer(engine)
    }

    private fun vectorOf(
        row: kotlinx.serialization.json.JsonObject,
        column: String = "embedding",
    ) = row.getValue(column).jsonArray.map {
        it.jsonPrimitive.content.toDouble()
    }

    @Test
    fun `tables with a vector column are the namespaces`() {
        if (port == null) return
        val list = explorer().namespaces("shop")
        assertEquals(listOf("public.docs", "public.faq"), list.namespaces.map { it.name })
        assertEquals(300L, list.namespaces.first().rows)
    }

    @Test
    fun `a table's schema names the vector column, its dimensions and the text columns`() {
        if (port == null) return
        val info = explorer().namespace("shop", "public.docs")
        assertEquals("embedding", info.vector)
        assertEquals(64, info.dims)
        assertEquals(listOf("title", "category", "body"), info.textAttributes)
        assertEquals("umap", info.projection)
        assertEquals(300L, info.rows)
        assertEquals(false, info.deletable)
        assertEquals("sql", info.filterSyntax)
    }

    @Test
    fun `rows page by primary key and leave the vectors out`() {
        if (port == null) return
        val explorer = explorer()
        val first = explorer.rows("shop", "public.docs", 100, null)
        assertEquals(100, first.rows.size)
        assertNull(first.rows.first()["embedding"])
        assertEquals(JsonPrimitive(100), first.next)

        val last = explorer.rows("shop", "public.docs", 100, JsonPrimitive(200))
        assertEquals(100, last.rows.size)
        assertEquals(
            300,
            last.rows
                .last()
                .getValue("id")
                .jsonPrimitive.content
                .toInt(),
        )
        // A full page cannot know it is the last, so one more is asked for and comes back empty.
        val after = explorer.rows("shop", "public.docs", 100, last.next)
        assertEquals(0, after.rows.size)
        assertNull(after.next)
    }

    @Test
    fun `a sample carries the vectors as numbers`() {
        if (port == null) return
        val rows = explorer().sample("shop", "public.docs", 50)
        assertEquals(50, rows.size)
        assertEquals(
            64,
            rows
                .first()
                .getValue("embedding")
                .jsonArray.size,
        )
        assertTrue(
            rows
                .first()
                .getValue("embedding")
                .jsonArray
                .all { (it as JsonPrimitive).doubleOrNull != null },
        )
    }

    @Test
    fun `nearest neighbours of a document's own vector start with that document, closest first`() {
        if (port == null) return
        val explorer = explorer()
        val seed = explorer.rows("shop", "public.docs", 1, null, null, withVectors = true).rows.single()
        val hits = explorer.search("shop", "public.docs", SearchRequest(vector = vectorOf(seed), limit = 5))

        assertEquals(5, hits.size)
        assertEquals(seed.getValue("id"), hits.first().getValue("id"))
        val distances =
            hits.map {
                it
                    .getValue("\$dist")
                    .jsonPrimitive.content
                    .toDouble()
            }
        assertTrue(distances.first() < 1e-6, "cosine distance to itself is 0: $distances")
        assertEquals(distances.sorted(), distances)
        // Documents of the same topic come first: the data is clustered by category.
        assertTrue(hits.take(3).all { it.getValue("category") == seed.getValue("category") })
    }

    @Test
    fun `the wrong number of dimensions is refused and a table without an index uses cosine`() {
        if (port == null) return
        val explorer = explorer()
        assertFailsWith<GantryException> { explorer.search("shop", "public.docs", SearchRequest(vector = listOf(1.0, 2.0))) }
        val hits = explorer.search("shop", "public.faq", SearchRequest(vector = List(16) { 0.1 }, limit = 3))
        assertEquals(3, hits.size)
    }

    @Test
    fun `text search is full-text search and a filter narrows the result`() {
        if (port == null) return
        val explorer = explorer()
        val refunds = explorer.search("shop", "public.docs", SearchRequest(text = "refund", attribute = "body", limit = 10))
        assertTrue(refunds.isNotEmpty())
        assertTrue(refunds.all { "refund" in it.getValue("body").jsonPrimitive.content })

        val filtered = explorer.rows("shop", "public.docs", 500, null, JsonPrimitive("category = 'billing'"))
        assertEquals(60, filtered.rows.size)
        assertTrue(filtered.rows.all { it.getValue("category").jsonPrimitive.content == "billing" })
    }

    @Test
    fun `nothing the explorer runs can change data`() {
        if (port == null) return
        val explorer = explorer()
        assertFailsWith<GantryException> { explorer.rows("shop", "public.docs", 5, null, JsonPrimitive("1=1; DROP TABLE docs")) }
        assertFailsWith<GantryException> {
            explorer.rows("shop", "public.docs", 5, null, JsonPrimitive("(SELECT count(*) FROM (DELETE FROM docs RETURNING 1) d) > 0"))
        }
        assertFailsWith<GantryException> { explorer.rows("shop", "public.docs; DROP TABLE docs", 5, null) }
        assertFailsWith<GantryException> { explorer.delete("shop", "public.docs") }
        assertEquals(300L, explorer.namespace("shop", "public.docs").rows)
    }
}
