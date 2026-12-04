package dev.gantry.engine

internal fun pgvectorOn(context: Context) = context["opt.pgvector"] == "true"

/**
 * The Postgres image: the stock alpine one, or pgvector's own build (Debian-based, same major version) when the
 * `pgvector` option is on.
 */
internal fun postgresImage(context: Context): List<String> =
    listOf(
        if (pgvectorOn(context)) {
            "    image: \"pgvector/pgvector:pg{{opt.version}}\""
        } else {
            "    image: \"postgres:{{opt.version}}-alpine\""
        },
    )

/**
 * The one-shot job that enables the `vector` extension on every `up`, so it also reaches a database whose data volume
 * already existed (initdb scripts only run on first init). Rendered only with the option on; `up` skips a `post_up`
 * service that is not in the compose file. It talks to the database directly, never through the query-log proxy.
 */
internal fun pgvectorInit(context: Context): List<String> {
    if (!pgvectorOn(context)) return emptyList()
    val db = databaseServiceName(context.getValue("service"), queryLogOn(context))
    return listOf(
        "",
        "  # One-shot behind a profile: `up --wait` treats any exited container as a failure, even exit 0.",
        "  pgvector-init:",
        postgresImage(context).single(),
        "    container_name: \"{{app}}-pgvector-init\"",
        "    profiles: [\"init\"]",
        "    environment:",
        "      PGPASSWORD: \"{{opt.password}}\"",
        "    depends_on:",
        "      $db:",
        "        condition: service_healthy",
        "    entrypoint:",
        "      - sh",
        "      - -c",
        "      - |",
        "        psql -h $db -U \"{{opt.user}}\" -d \"{{opt.name}}\" -v ON_ERROR_STOP=1 \\",
        "          -c 'CREATE EXTENSION IF NOT EXISTS vector' && echo '[pgvector-init] vector extension ready'",
        "    restart: \"no\"",
    )
}
