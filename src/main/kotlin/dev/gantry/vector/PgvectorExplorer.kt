package dev.gantry.vector

import dev.gantry.db.DatabaseTarget
import dev.gantry.db.Dialect
import dev.gantry.engine.Engine
import dev.gantry.engine.GantryException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Path
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet

const val PGVECTOR = "pgvector"
private const val MAX_PAGE = 1000
private const val MAX_SAMPLE = 2000
private const val MAX_SEARCH = 200
private const val DIST = "\$dist"

private val vectorTypes = setOf("vector", "halfvec")
private val textTypes = setOf("text", "varchar", "bpchar", "name")
private val dimsRule = Regex("""^(?:vector|halfvec)\((\d+)\)$""")

private class Column(
    val name: String,
    val type: String,
    val base: String,
) {
    val isVector get() = base in vectorTypes
    val dims get() =
        dimsRule
            .matchEntire(type)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
}

private class Table(
    val schema: String,
    val name: String,
) {
    val label get() = "$schema.$name"
    val sql get() = Dialect.Postgres.qualified(schema, name)
}

/**
 * The vector explorer for the pgvector service: tables that have a `vector` or `halfvec` column are its
 * "namespaces". Reads only, in read-only transactions; the distance operator follows the table's index (cosine when it
 * has none), and text search is Postgres full-text search.
 */
class PgvectorExplorer(
    private val engine: Engine,
) : VectorBackend {
    private fun target(app: String): Pair<DatabaseTarget, String> {
        val loaded = engine.loadApp(app)
        val state = loaded.service(PGVECTOR) ?: throw GantryException("app '$app' has no $PGVECTOR service")
        val options = engine.serviceOptions(loaded, PGVECTOR)
        val database = options.getValue("name")
        val target =
            DatabaseTarget(
                app = app,
                service = PGVECTOR,
                dialect = Dialect.Postgres,
                jdbcUrl = Dialect.Postgres.jdbcUrl(state.ports.getValue("main"), database),
                database = database,
                user = options.getValue("user"),
                password = options.getValue("password"),
                migrations = Path.of(""),
                migrateOnUp = false,
            )
        return target to (options["projection"] ?: "pca")
    }

    private fun <T> read(
        app: String,
        block: (Connection, String) -> T,
    ): T {
        val (target, projection) = target(app)
        return target.connect { connection ->
            // Nothing the explorer runs may change data, whatever a filter says.
            connection.isReadOnly = true
            connection.autoCommit = false
            block(connection, projection)
        }
    }

    override fun namespaces(app: String): NamespaceList =
        read(app) { connection, _ ->
            val tables =
                connection
                    .prepareStatement(
                        """
                        SELECT n.nspname, c.relname, c.reltuples::bigint, pg_total_relation_size(c.oid)
                        FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                        WHERE c.relkind IN ('r', 'p') AND n.nspname <> 'information_schema' AND n.nspname NOT LIKE 'pg\_%'
                          AND EXISTS (SELECT 1 FROM pg_attribute a JOIN pg_type t ON t.oid = a.atttypid
                                      WHERE a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
                                        AND t.typname IN ('vector', 'halfvec'))
                        ORDER BY 1, 2
                        """.trimIndent(),
                    ).use { statement ->
                        statement.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) {
                                    val table = Table(rs.getString(1), rs.getString(2))
                                    // reltuples is -1 until the table is first analysed; a count is cheap enough on a dev database.
                                    val estimate = rs.getLong(3).takeIf { it >= 0 } ?: count(connection, table)
                                    add(NamespaceSummary(table.label, estimate, rs.getLong(4)))
                                }
                            }
                        }
                    }
            NamespaceList("", tables)
        }

    override fun namespace(
        app: String,
        name: String,
    ): NamespaceInfo =
        read(app) { connection, projection ->
            val table = find(connection, name)
            val columns = columns(connection, table)
            val vector = columns.firstOrNull { it.isVector }
            NamespaceInfo(
                name = name,
                rows = count(connection, table),
                bytes = connection.scalarLong("SELECT pg_total_relation_size(?::regclass)", table.sql),
                attributes = columns.map { VectorAttribute(it.name, it.type, it.dims.takeIf { _ -> it.isVector }) },
                vector = vector?.name,
                dims = vector?.dims,
                textAttributes = columns.filter { it.base in textTypes }.map { it.name },
                projection = projection,
                deletable = false,
                textSearch = "full-text",
                filterSyntax = "sql",
            )
        }

    override fun rows(
        app: String,
        name: String,
        limit: Int,
        after: JsonElement?,
        filters: JsonElement?,
        withVectors: Boolean,
    ): RowsPage =
        read(app) { connection, _ ->
            val table = find(connection, name)
            val columns = columns(connection, table)
            val size = limit.coerceIn(1, if (withVectors) MAX_SAMPLE else MAX_PAGE)
            val key = primaryKey(connection, table)
            val where = mutableListOf<String>()
            val params = mutableListOf<String>()
            if (key != null && after != null && after !is JsonNull) {
                where += "${Dialect.Postgres.quote(key.name)} > ?::${key.type}"
                params += (after as? JsonPrimitive)?.content ?: throw GantryException("after must be a plain id")
            }
            filterSql(filters)?.let { where += "($it)" }
            // Without a single-column primary key there is nothing to continue from but a position.
            val offset = if (key == null) (after as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L else 0L
            val sql =
                "SELECT ${selectList(columns, withVectors)} FROM ${table.sql}" +
                    (if (where.isEmpty()) "" else " WHERE ${where.joinToString(" AND ")}") +
                    " ORDER BY ${key?.let { Dialect.Postgres.quote(it.name) } ?: "ctid"} LIMIT $size" +
                    (if (offset > 0) " OFFSET $offset" else "")
            val rows = run(connection, sql, params, columns)
            val next =
                when {
                    rows.size < size -> null
                    key != null -> rows.last()[key.name]
                    else -> JsonPrimitive(offset + size)
                }
            RowsPage(rows, next)
        }

    override fun sample(
        app: String,
        name: String,
        limit: Int,
    ): List<JsonObject> = rows(app, name, limit, null, null, true).rows

    override fun search(
        app: String,
        name: String,
        request: SearchRequest,
    ): List<JsonObject> =
        read(app) { connection, _ ->
            val table = find(connection, name)
            val columns = columns(connection, table)
            val vector = columns.firstOrNull { it.isVector }
            val size = request.limit.coerceIn(1, MAX_SEARCH)
            val condition = filterSql(request.filters)?.let { " AND ($it)" }.orEmpty()
            val list = selectList(columns, false)
            when {
                request.vector != null -> {
                    vector ?: throw GantryException("table '$name' has no vector column")
                    if (vector.dims != null && request.vector.size != vector.dims) {
                        throw GantryException("the query vector has ${request.vector.size} dimensions; '${vector.name}' has ${vector.dims}")
                    }
                    val distance = "${Dialect.Postgres.quote(vector.name)} ${operator(connection, table)} ?::${vector.base}"
                    val literal = request.vector.joinToString(",", "[", "]")
                    run(
                        connection,
                        "SELECT $list, ($distance) AS ${Dialect.Postgres.quote(
                            DIST,
                        )} FROM ${table.sql} WHERE true$condition ORDER BY $distance LIMIT $size",
                        listOf(literal, literal),
                        columns,
                    )
                }

                !request.text.isNullOrBlank() -> {
                    val attribute =
                        columns.firstOrNull { it.name == request.attribute && it.base in textTypes }
                            ?: columns.firstOrNull { it.base in textTypes }
                            ?: throw GantryException("table '$name' has no text column to search")
                    val document = "to_tsvector('simple', ${Dialect.Postgres.quote(attribute.name)})"
                    val rank = "ts_rank($document, plainto_tsquery('simple', ?))"
                    run(
                        connection,
                        "SELECT $list, $rank AS ${Dialect.Postgres.quote(DIST)} FROM ${table.sql} " +
                            "WHERE $document @@ plainto_tsquery('simple', ?)$condition ORDER BY ${Dialect.Postgres.quote(
                                DIST,
                            )} DESC LIMIT $size",
                        listOf(request.text, request.text),
                        columns,
                    )
                }

                else -> throw GantryException("search needs a vector or text")
            }
        }

    override fun delete(
        app: String,
        name: String,
    ): Unit = throw GantryException("drop the table in the SQL explorer; the vector explorer only reads")

    /** The table named `schema.name`, only if the catalog has it, so a crafted name never reaches a query. */
    private fun find(
        connection: Connection,
        name: String,
    ): Table =
        connection
            .prepareStatement(
                """
                SELECT n.nspname, c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE c.relkind IN ('r', 'p') AND n.nspname || '.' || c.relname = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, name)
                statement.executeQuery().use { rs -> if (rs.next()) Table(rs.getString(1), rs.getString(2)) else null }
            } ?: throw GantryException("no table '$name'")

    private fun columns(
        connection: Connection,
        table: Table,
    ): List<Column> =
        connection
            .prepareStatement(
                """
                SELECT a.attname, format_type(a.atttypid, a.atttypmod), t.typname
                FROM pg_attribute a JOIN pg_type t ON t.oid = a.atttypid
                WHERE a.attrelid = ?::regclass AND a.attnum > 0 AND NOT a.attisdropped ORDER BY a.attnum
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, table.sql)
                statement.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(Column(rs.getString(1), rs.getString(2), rs.getString(3))) }
                }
            }

    /** The single-column primary key, which rows are paged by; null when there is none or it spans several columns. */
    private fun primaryKey(
        connection: Connection,
        table: Table,
    ): Column? =
        connection
            .prepareStatement(
                """
                SELECT a.attname, format_type(a.atttypid, a.atttypmod), t.typname
                FROM pg_index i JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY(i.indkey)
                JOIN pg_type t ON t.oid = a.atttypid
                WHERE i.indrelid = ?::regclass AND i.indisprimary
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, table.sql)
                statement.executeQuery().use { rs ->
                    val keys = buildList { while (rs.next()) add(Column(rs.getString(1), rs.getString(2), rs.getString(3))) }
                    keys.singleOrNull()
                }
            }

    /** `<->`, `<#>` or `<=>` after the operator class of the table's vector index; cosine when it has none. */
    private fun operator(
        connection: Connection,
        table: Table,
    ): String {
        val opclass =
            connection
                .prepareStatement(
                    """
                    SELECT oc.opcname FROM pg_index i JOIN pg_opclass oc ON oc.oid = i.indclass[0]
                    WHERE i.indrelid = ?::regclass AND (oc.opcname LIKE 'vector\_%' OR oc.opcname LIKE 'halfvec\_%') LIMIT 1
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, table.sql)
                    statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else "" }
                }
        return when {
            opclass.endsWith("_l2_ops") -> "<->"
            opclass.endsWith("_ip_ops") -> "<#>"
            else -> "<=>"
        }
    }

    /** Every column, with vectors left out of the grid, or read as text for the plot. */
    private fun selectList(
        columns: List<Column>,
        withVectors: Boolean,
    ): String =
        columns
            .filter { withVectors || !it.isVector }
            .joinToString(", ") {
                if (it.isVector) {
                    "${Dialect.Postgres.quote(
                        it.name,
                    )}::text AS ${Dialect.Postgres.quote(it.name)}"
                } else {
                    Dialect.Postgres.quote(it.name)
                }
            }.ifEmpty { "1" }

    private fun filterSql(filters: JsonElement?): String? =
        when (filters) {
            null, is JsonNull -> null
            is JsonPrimitive -> filters.contentOrNull?.takeIf { it.isNotBlank() }
            else -> throw GantryException("write the filter as a SQL condition, such as category = 'shoes'")
        }

    private fun run(
        connection: Connection,
        sql: String,
        params: List<String>,
        columns: List<Column>,
    ): List<JsonObject> =
        connection.prepareStatement(sql).use { statement ->
            bind(statement, params)
            try {
                statement.executeQuery().use { rs -> readRows(rs, columns) }
            } catch (e: java.sql.SQLException) {
                throw GantryException(e.message?.lineSequence()?.first() ?: "query failed")
            }
        }

    private fun bind(
        statement: PreparedStatement,
        params: List<String>,
    ) = params.forEachIndexed { i, value -> statement.setString(i + 1, value) }

    private fun readRows(
        rs: ResultSet,
        columns: List<Column>,
    ): List<JsonObject> {
        val vectorNames = columns.filter { it.isVector }.map { it.name }.toSet()
        val meta = rs.metaData
        return buildList {
            while (rs.next()) {
                add(
                    JsonObject(
                        buildMap {
                            for (i in 1..meta.columnCount) {
                                val label = meta.getColumnLabel(i)
                                put(label, if (label in vectorNames) vectorOf(rs.getString(i)) else jsonOf(rs.getObject(i)))
                            }
                        },
                    ),
                )
            }
        }
    }

    private fun vectorOf(text: String?): JsonElement =
        text?.trim('[', ']')?.takeIf { it.isNotBlank() }?.split(',')?.let { parts ->
            JsonArray(parts.map { JsonPrimitive(it.trim().toDouble()) })
        }
            ?: JsonNull

    private fun jsonOf(value: Any?): JsonElement =
        when (value) {
            null -> JsonNull
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            else -> JsonPrimitive(value.toString())
        }

    private fun count(
        connection: Connection,
        table: Table,
    ): Long =
        connection.createStatement().use {
            it.executeQuery("SELECT count(*) FROM ${table.sql}").use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    private fun Connection.scalarLong(
        sql: String,
        param: String,
    ): Long =
        prepareStatement(sql).use { statement ->
            statement.setString(1, param)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }
}
