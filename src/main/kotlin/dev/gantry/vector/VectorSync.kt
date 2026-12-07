package dev.gantry.vector

import dev.gantry.engine.Engine
import dev.gantry.engine.GantryException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

private const val MAX_NAMESPACES = 50
private const val SOURCE_SECRET = "turbopuffer-source"
private val regionRule = Regex("^[a-z0-9-]{1,40}$")

@Serializable
data class VectorSyncRequest(
    /** The source project's region, such as `aws-us-east-1`. */
    val sourceRegion: String,
    /** The source's base URL, for a dedicated or BYOC cluster; defaults to the public one of [sourceRegion]. Must be https. */
    val sourceEndpoint: String? = null,
    /** The source project's API key; left out to use the one saved by an earlier sync. */
    val sourceApiKey: String? = null,
    /** Copy the source namespaces that start with this; it is cut off the front of each name, so `prod-docs` becomes `docs`. */
    val sourcePrefix: String = "",
    /** Copy exactly these source namespaces instead of listing by prefix. */
    val namespaces: List<String> = emptyList(),
    /** Delete a namespace of the app that is in the way. Without it a sync stops before copying anything. */
    val replace: Boolean = false,
)

@Serializable
data class VectorSyncJob(
    val id: String,
    val app: String,
    /** `running`, `done` or `failed`. */
    val state: String,
    val log: List<String>,
    val message: String? = null,
    val startedAt: String,
    val copied: Int = 0,
)

/**
 * Fills the app's turbopuffer namespaces from another turbopuffer project (usually stage). turbopuffer copies on its own
 * side, so documents never pass through this machine and the schema and distance metric come along.
 */
class VectorSync(
    private val engine: Engine,
    private val client: (endpoint: String, apiKey: String) -> TurbopufferClient = { endpoint, key -> TurbopufferClient(endpoint, key) },
    private val pollMs: Long = 2000,
    private val source: (endpoint: String, apiKey: String) -> TurbopufferClient = { endpoint, key -> TurbopufferClient(endpoint, key) },
) {
    private val jobs = ConcurrentHashMap<String, VectorSyncJob>()
    private val running = ConcurrentHashMap.newKeySet<String>()

    fun job(
        app: String,
        id: String,
    ): VectorSyncJob? = jobs[id]?.takeIf { it.app == app }

    /** Checks the request, then copies in the background; poll [job]. */
    fun start(
        app: String,
        request: VectorSyncRequest,
    ): VectorSyncJob {
        val target = VectorTarget.resolve(engine, app, client)
        if (!regionRule.matches(
                request.sourceRegion,
            )
        ) {
            throw GantryException("'${request.sourceRegion}' is not a turbopuffer region such as aws-us-east-1")
        }
        val key = request.sourceApiKey?.takeIf { it.isNotBlank() } ?: engine.secrets.password(app, SOURCE_SECRET)
        if (key.isNullOrBlank()) throw GantryException("give the source project's API key")
        if (request.namespaces.isEmpty() && request.sourcePrefix.isBlank()) {
            throw GantryException("say which namespaces to copy: a prefix or a list (copying a whole project is not offered)")
        }
        request.sourceEndpoint?.let(::checkEndpoint)
        request.namespaces.forEach(::checkNamespace)
        if (!running.add(app)) throw GantryException("a sync of '$app' is already running")
        val job = VectorSyncJob(UUID.randomUUID().toString(), app, "running", emptyList(), null, Instant.now().toString())
        jobs[job.id] = job
        thread(name = "vector-sync-$app", isDaemon = true) {
            try {
                run(job.id, app, target, request, key)
            } catch (e: GantryException) {
                update(job.id) { it.copy(state = "failed", message = e.message) }
            } catch (e: Exception) {
                update(job.id) { it.copy(state = "failed", message = "unexpected error: ${e.message}") }
            } finally {
                running.remove(app)
            }
        }
        return job
    }

    private fun run(
        id: String,
        app: String,
        target: VectorTarget,
        request: VectorSyncRequest,
        key: String,
    ) {
        val from = source(request.sourceEndpoint ?: "https://${request.sourceRegion}.turbopuffer.com", key)
        val names = request.namespaces.ifEmpty { from.namespaces(request.sourcePrefix).sorted() }
        if (names.isEmpty()) throw GantryException("no namespace in ${request.sourceRegion} starts with '${request.sourcePrefix}'")
        if (names.size >
            MAX_NAMESPACES
        ) {
            throw GantryException("${names.size} namespaces match; narrow the prefix to at most $MAX_NAMESPACES")
        }
        // The key worked: keep it for the next sync, as the SQL sync keeps a source password.
        engine.secrets.setPassword(app, SOURCE_SECRET, key)

        val plan = names.map { it to destination(target, it, request.sourcePrefix) }
        log(id, "copying ${plan.size} namespace${if (plan.size == 1) "" else "s"} from ${request.sourceRegion}")
        // Everything is checked before anything is deleted or copied, so a refusal leaves the app as it was.
        val inTheWay = plan.filter { (_, to) -> (target.client.metadataOrNull(to)?.rowCount() ?: 0L) > 0L }
        if (inTheWay.isNotEmpty() && !request.replace) {
            throw GantryException("already has data: ${inTheWay.joinToString { it.second }}; turn on replace to delete and refill them")
        }
        plan.forEach { (name, to) ->
            if (target.client.metadataOrNull(to) != null) {
                log(id, "deleting $to")
                target.client.deleteNamespace(to)
            }
            log(id, "$name -> $to")
            target.client.copyFrom(to, CopySource(name, request.sourceRegion, key), pollMs = pollMs)
            update(id) { it.copy(copied = it.copied + 1) }
        }
        update(id) { it.copy(state = "done", log = it.log + "done") }
    }

    private fun destination(
        target: VectorTarget,
        name: String,
        sourcePrefix: String,
    ): String {
        val local = target.prefix + name.removePrefix(sourcePrefix)
        // The prefix is the app's own, so nothing outside it can be written or deleted.
        checkNamespace(local)
        return local
    }

    private fun log(
        id: String,
        line: String,
    ) = update(id) { it.copy(log = it.log + line) }

    private fun update(
        id: String,
        change: (VectorSyncJob) -> VectorSyncJob,
    ) {
        jobs.computeIfPresent(id) { _, job -> change(job) }
    }

    private fun kotlinx.serialization.json.JsonObject.rowCount(): Long = this["approx_row_count"]?.jsonPrimitive?.longOrNull ?: 0L
}
