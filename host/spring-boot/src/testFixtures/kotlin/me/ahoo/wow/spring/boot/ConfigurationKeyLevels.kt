/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.spring.boot

/**
 * Compatibility level of a `wow.*` configuration key within 10.x (Article 10 of the constitution, #10497).
 *
 * A key without a mark in configuration metadata is [PROMISED]. [ConfigurationMetadata] marks every [TUNING] and
 * [EXPERIMENTAL] key so an unsorted key ships marked rather than promised by accident.
 */
enum class KeyLevel {
    /** Fixed name, meaning, and default value across 10.x; only listed keys with a [PromisedReason] hold this level. */
    PROMISED,

    /** Internal tuning knob: a 10.x minor may rename, remove, or change its default with a release-note entry. */
    TUNING,

    /** Tied to a feature or module shipping as experimental or incubating in 10.0: may change or go within 10.x. */
    EXPERIMENTAL,
}

/** Why a configuration key is [KeyLevel.PROMISED] for the whole of 10.x. */
enum class PromisedReason {
    /** Names a place, an identity, a credential, or a stored value. */
    PLACE_IDENTITY_OR_STORED,

    /** A switch or a policy an operator decides. */
    SWITCH_OR_POLICY,

    /** A bound a caller, a handler, or a stopping pod meets. */
    OPERATIONAL_BOUND,
}

/** A [KeyLevel.PROMISED] key's classification and human-readable rationale. */
class PromisedKey(val reason: PromisedReason, val note: String)

/**
 * The authoritative sort of Wow's `wow.*` configuration keys into [KeyLevel.PROMISED], [KeyLevel.EXPERIMENTAL], and
 * [KeyLevel.TUNING] (every key in neither map).
 *
 * Lives in unpublished test fixtures so no published API changes.
 */
class ConfigurationKeyLevels(
    val promised: Map<String, PromisedKey>,
    val experimental: Map<String, String>,
) {
    /** The level of [key]: [KeyLevel.PROMISED] if listed, [KeyLevel.EXPERIMENTAL] if marked experimental, else [KeyLevel.TUNING]. */
    fun levelOf(key: String): KeyLevel = when {
        key in promised -> KeyLevel.PROMISED
        key in experimental -> KeyLevel.EXPERIMENTAL
        else -> KeyLevel.TUNING
    }

    /**
     * Returns [description] with the canonical mark appended for [KeyLevel.TUNING] and [KeyLevel.EXPERIMENTAL] keys;
     * leaves [KeyLevel.PROMISED] keys unmarked and leaves blank/null descriptions unchanged so undocumented checks
     * still catch missing KDoc.
     */
    fun markDescription(key: String, description: String?): String? = when (levelOf(key)) {
        KeyLevel.PROMISED -> description
        KeyLevel.TUNING -> appendMark(description, TUNING_MARK)
        KeyLevel.EXPERIMENTAL -> appendMark(description, EXPERIMENTAL_MARK)
    }

    private fun appendMark(description: String?, mark: String): String? {
        val base = description?.trim().orEmpty()
        if (base.isEmpty()) return description
        if (base.endsWith(mark)) return base
        val separator = if (base.endsWith(".")) " " else ". "
        return "$base$separator$mark"
    }

    companion object {
        /** Canonical mark written by [ConfigurationMetadata] on every tuning key. */
        const val TUNING_MARK: String = "Tuning: may change or be removed in a 10.x minor release."

        /** Canonical mark written by [ConfigurationMetadata] on every experimental key. */
        const val EXPERIMENTAL_MARK: String = "Experimental: may change or be removed in a 10.x minor release."

        /** Reads the [KeyLevel] encoded in a committed metadata property's [description]. */
        fun levelOfDescription(description: String?): KeyLevel {
            val text = description?.trim().orEmpty()
            return when {
                text.endsWith(TUNING_MARK) -> KeyLevel.TUNING
                text.endsWith(EXPERIMENTAL_MARK) -> KeyLevel.EXPERIMENTAL
                else -> KeyLevel.PROMISED
            }
        }

        private fun group(reason: PromisedReason, entries: List<Pair<String, String>>): Map<String, PromisedKey> =
            entries.associate { (key, note) -> key to PromisedKey(reason, note) }

        private val BUDGET_BOUND_LEAVES: List<Pair<String, String>> = listOf(
            "count-limit" to "upper bound on counted rows reported to callers",
            "default-list-size" to "default page size returned to callers",
            "max-filter-nodes" to "maximum filter AST nodes accepted from callers",
            "max-filter-values" to "maximum values in a filter predicate accepted from callers",
            "max-list-size" to "maximum list size accepted from callers",
            "max-page-size" to "maximum page size accepted from callers",
            "max-page-window" to "maximum offset+limit window accepted from callers",
            "max-residual-groups" to "maximum residual groups accepted from callers",
            "timeout" to "query timeout budget met by callers",
        )

        private val BUDGET_POLICY_LEAVES: List<Pair<String, String>> = listOf(
            "allow-exact-count" to "policy controlling whether queries may request an exact total count",
            "allow-expensive-operators" to "policy controlling whether queries may use expensive operators",
            "unindexed-sort-expensive" to "policy counting an unindexed sort as an expensive operator",
        )

        private val HOST_PLACE_IDENTITY_OR_STORED: Map<String, PromisedKey> = group(
            PromisedReason.PLACE_IDENTITY_OR_STORED,
            listOf(
                "wow.service" to "service identity persisted in checkpoints and parked rows",
                "wow.dev-profiles" to "development profile names",
                "wow.backend" to "default durable backend type",
                "wow.stores" to "named store instances map",
                "wow.aggregates" to "per-aggregate placement and policy map",
                "wow.subscriptions" to "per-subscription overrides map",
                "wow.schedules" to "per-schedule overrides map",
                "wow.transport" to "topic transport provider type",
                "wow.peers" to "named peer context targets map",
                "wow.callers" to "internal caller permits map",
                "wow.log.store" to "default event log store name",
                "wow.log.partitions" to "event log partition count fixed at first start",
                "wow.snapshot.store" to "default snapshot store name",
                "wow.tenant.default" to "default tenant identity",
                "wow.node.id" to "node identity in cluster leases and heartbeats",
                "wow.node.address" to "advertised node address",
                "wow.internal.host" to "internal port bind address",
                "wow.internal.port" to "internal port number",
                "wow.contexts.include" to "bounded contexts included by this node",
                "wow.contexts.exclude" to "bounded contexts excluded by this node",
                "wow.kafka.bootstrap-servers" to "Kafka cluster endpoints",
                "wow.kafka.properties" to "Kafka client connection and auth properties",
                "wow.kafka.topics.prefix" to "topic name prefix",
                "wow.kafka.topics.configs" to "broker topic configs applied at creation",
                "wow.kafka.topics.replication-factor" to "topic replication factor persisted at creation",
                "wow.kafka.topics.min-insync-replicas" to "topic min.insync.replicas persisted at creation",
                "wow.mongo.database" to "MongoDB database name",
                "wow.mongo.sharding" to "MongoDB sharding mode persisted on collections",
                "wow.mongo.query-read-preference" to "MongoDB query read preference target",
                "wow.elasticsearch.index-prefix" to "Elasticsearch index name prefix",
                "wow.clickhouse.endpoint" to "ClickHouse HTTP endpoint",
                "wow.clickhouse.database" to "ClickHouse database name",
                "wow.clickhouse.username" to "ClickHouse credential username",
                "wow.clickhouse.password" to "ClickHouse credential password",
                "wow.clickhouse.sink.deduplication-window" to
                    "ClickHouse table deduplication window persisted at creation",
                "wow.clickhouse.sink.generation" to "ClickHouse sink generation stored in metadata",
                "wow.peer.discovery" to "peer service discovery provider",
                "wow.peer.services" to "static peer service address map",
                "wow.peer.dns.name-template" to "DNS SRV peer name template",
                "wow.peer.dns.namespace" to "default DNS namespace for peers",
                "wow.peer.dns.namespaces" to "per-service DNS namespace map",
                "wow.ops.publish.context" to "ops bounded context name",
                "wow.ops.webhook.url" to "ops webhook destination URL",
                "wow.ops.webhook.headers" to "ops webhook headers and credentials",
                "wow.http.openapi.springdoc.group" to "SpringDoc OpenAPI group name",
                "wow.http.openapi.springdoc.application-group" to "SpringDoc application group name",
            ),
        )

        private val HOST_SWITCH_OR_POLICY: Map<String, PromisedKey> = group(
            PromisedReason.SWITCH_OR_POLICY,
            BUDGET_POLICY_LEAVES.map { (leaf, note) -> "wow.query.budgets.http.$leaf" to "HTTP $note" } +
                BUDGET_POLICY_LEAVES.map { (leaf, note) -> "wow.query.budgets.in-process.$leaf" to "in-process $note" } +
                listOf(
                    "wow.ddl" to "schema DDL management policy",
                    "wow.routing" to "command routing policy",
                    "wow.kafka.ddl" to "Kafka topic DDL policy",
                    "wow.clickhouse.ddl" to "ClickHouse schema DDL policy",
                    "wow.kafka.offset-gap" to "Kafka offset gap handling policy",
                    "wow.kafka.topics.allow-single-replica" to "durability policy allowing single-replica topics",
                    "wow.kafka.command-intake.enabled" to "feature switch for Kafka command intake",
                    "wow.node.standby" to "standby startup mode policy",
                    "wow.clickhouse.sink.enabled" to "feature switch for ClickHouse sink",
                    "wow.clickhouse.sink.include-client-facts" to "audit policy for client facts in ClickHouse history",
                    "wow.elasticsearch.refresh" to "Elasticsearch write visibility policy",
                    "wow.http.client-facts.enabled" to "policy for recording HTTP client facts",
                    "wow.http.request-facts" to "policy listing HTTP request headers recorded as facts",
                    "wow.http.errors" to "HTTP status mapping policy for domain error codes",
                    "wow.http.global-errors.enabled" to "feature switch for global HTTP problem handling",
                    "wow.http.manifest.enabled" to "feature switch for manifest HTTP endpoint",
                    "wow.http.openapi.enabled" to "feature switch for OpenAPI generation",
                    "wow.http.openapi.springdoc.enabled" to "feature switch for SpringDoc integration",
                    "wow.http.ops.enabled" to "feature switch for operator HTTP routes",
                    "wow.peer.mode" to "peer call authentication mode policy",
                    "wow.peer.forwarded-headers" to "policy listing headers forwarded to peers",
                    "wow.query.enabled" to "feature switch for the query plane",
                    "wow.query.memory.enabled" to "feature switch for in-memory query backend",
                    "wow.query.allow-cross-tenant" to "cross-tenant query access policy",
                    "wow.query.events.unpinned" to "policy for unpinned event queries",
                    "wow.query.sensitivity.display-comparable" to "sensitivity policy for comparisons",
                    "wow.query.sensitivity.display-aggregation-filterable" to "sensitivity policy for aggregation filters",
                    "wow.query.sensitivity.display-shared" to "sensitivity policy for shared display fields",
                    "wow.query.count-cache.enabled" to "feature switch for snapshot count cache",
                    "wow.query.count-cache.events.enabled" to "feature switch for events count cache",
                    "wow.query.count-cache.paged-totals" to "policy covering paged totals in count cache",
                    "wow.ops.publish.enabled" to "feature switch for ops ledger publishing",
                    "wow.ops.webhook.events" to "policy selecting ops webhook events",
                    "wow.ops.webhook.format" to "ops webhook payload format",
                    "wow.observability.enabled" to "feature switch for metrics and tracing",
                    "wow.health.enabled" to "feature switch for Wow health indicators",
                    "wow.health.topics.required" to "readiness policy requiring Kafka topics",
                    "wow.wait.unknown-contexts" to "policy when a wait targets an unknown context",
                ),
        )

        private val HOST_OPERATIONAL_BOUND: Map<String, PromisedKey> = group(
            PromisedReason.OPERATIONAL_BOUND,
            BUDGET_BOUND_LEAVES.map { (leaf, note) -> "wow.query.budgets.http.$leaf" to "HTTP $note" } +
                BUDGET_BOUND_LEAVES.map { (leaf, note) -> "wow.query.budgets.in-process.$leaf" to "in-process $note" } +
                listOf(
                    "wow.query.stream.max-hold" to
                        "SSE stream hold bound ending streams with hold-expired met by callers",
                    "wow.query.unbounded-timeout" to "timeout ceiling for unbounded queries",
                    "wow.query.count-cache.ttl" to "staleness bound on cached counts seen by callers",
                    "wow.query.state.max-replay" to "replay bound on state reads",
                    "wow.query.state.min-version-wait" to "wait bound for minimum-version state reads",
                    "wow.wait.default-timeout" to "default command wait timeout met by callers",
                    "wow.wait.max-timeout" to "maximum command wait timeout met by callers and pod shutdown",
                    "wow.wait.max-hops" to "maximum wait hop depth",
                    "wow.http.read-timeout" to "HTTP read request timeout met by callers",
                    "wow.executor.decide-timeout" to "command decision timeout met by handlers",
                    "wow.peer.timeout" to "peer HTTP call timeout met by callers and sagas",
                    "wow.subscription.backpressure.max-attempts" to
                        "backpressure attempts before parking an aggregate",
                    "wow.subscription.retry.timeout" to "handler attempt timeout",
                    "wow.subscription.retry.max-attempts" to "handler attempts before parking",
                    "wow.subscription.retry.max-in-place-duration" to
                        "in-place retry time bound before an aggregate parks",
                    "wow.subscription.parked.max-retries" to "automatic retry count for parked entries",
                    "wow.subscription.parked.initial-backoff" to "initial delay before retrying a parked entry",
                    "wow.timers.max-attempts" to "timer delivery attempts before parking",
                    "wow.timers.expires-after" to "timer expiry bound before dropping overdue schedules",
                    "wow.mongo.operation-timeout" to "MongoDB operation timeout",
                    "wow.postgres.operation-timeout" to "PostgreSQL operation timeout",
                    "wow.elasticsearch.operation-timeout" to "Elasticsearch operation timeout",
                    "wow.clickhouse.operation-timeout" to "ClickHouse operation timeout",
                    "wow.cluster.drain-timeout" to "pod shutdown drain timeout",
                    "wow.subscription.stop-timeout" to "pod shutdown subscription stop timeout",
                ),
        )

        private val MAP_PROMISED: Map<String, PromisedKey> = mapOf(
            "wow.callers.<service>.commands" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "internal command allowlist per caller"),
            "wow.callers.<service>.reads" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "internal read allowlist per caller"),
            "wow.peers.<context>.contract" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "peer contract source"),
            "wow.peers.<context>.mode" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "overrides promised wow.peer.mode"),
            "wow.peers.<context>.public-url" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "peer public base URL"),
            "wow.peers.<context>.timeout" to
                PromisedKey(PromisedReason.OPERATIONAL_BOUND, "overrides promised wow.peer.timeout"),
            "wow.peers.<context>.url" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "peer internal base URL"),
            "wow.aggregates.[<context>.<aggregate>].allow-other-tenants" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "tenant-safety switch permitting non-fixed tenants"),
            "wow.aggregates.[<context>.<aggregate>].decide-timeout" to
                PromisedKey(PromisedReason.OPERATIONAL_BOUND, "overrides promised wow.executor.decide-timeout"),
            "wow.aggregates.[<context>.<aggregate>].id-generator" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "aggregate id generator name"),
            "wow.aggregates.[<context>.<aggregate>].log.store" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "overrides promised wow.log.store"),
            "wow.aggregates.[<context>.<aggregate>].query.events.store" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "events query store name"),
            "wow.aggregates.[<context>.<aggregate>].query.events.unpinned" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "overrides promised wow.query.events.unpinned"),
            "wow.aggregates.[<context>.<aggregate>].query.snapshot.generation" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "stored copy snapshot generation"),
            "wow.aggregates.[<context>.<aggregate>].query.snapshot.store" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "copy snapshot store name"),
            "wow.aggregates.[<context>.<aggregate>].routing" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "overrides promised wow.routing"),
            "wow.aggregates.[<context>.<aggregate>].sinks" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "per-aggregate sink settings map"),
            "wow.aggregates.[<context>.<aggregate>].snapshot.generation" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "stored snapshot generation"),
            "wow.aggregates.[<context>.<aggregate>].snapshot.store" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "overrides promised wow.snapshot.store"),
            "wow.aggregates.[<context>.<aggregate>].tenant" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "fixed tenant identity of aggregate type"),
            "wow.stores.<name>.ddl" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "overrides promised wow.ddl"),
            "wow.stores.<name>.query.events.unpinned" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "overrides promised wow.query.events.unpinned"),
            "wow.stores.<name>.type" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "store backend type"),
            "wow.stores.<name>.client" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "client bean name for store"),
            "wow.stores.<name>.query-client" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "query client bean name for store"),
            "wow.stores.<name>.index-prefix" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "overrides promised wow.elasticsearch.index-prefix"),
            "wow.stores.<name>.refresh" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "overrides promised wow.elasticsearch.refresh"),
            "wow.stores.<name>.operation-timeout" to
                PromisedKey(PromisedReason.OPERATIONAL_BOUND, "overrides promised store operation-timeout"),
            "wow.stores.<name>.sink.generation" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "stored event search sink generation"),
            "wow.stores.<name>.database" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "overrides promised wow.mongo.database"),
            "wow.stores.<name>.sharding" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "overrides promised wow.mongo.sharding"),
            "wow.stores.<name>.pool-gauge" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "MongoPoolGauge bean name for store"),
            "wow.stores.<name>.query-read-preference" to
                PromisedKey(
                    PromisedReason.PLACE_IDENTITY_OR_STORED,
                    "overrides promised wow.mongo.query-read-preference",
                ),
            "wow.stores.<name>.data-source" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "PostgreSQL DataSource bean name"),
            "wow.stores.<name>.query-data-source" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "PostgreSQL query DataSource bean name"),
            "wow.subscriptions.[<context>.<name>].parked.initial-backoff" to
                PromisedKey(
                    PromisedReason.OPERATIONAL_BOUND,
                    "overrides promised wow.subscription.parked.initial-backoff",
                ),
            "wow.subscriptions.[<context>.<name>].parked.max-retries" to
                PromisedKey(
                    PromisedReason.OPERATIONAL_BOUND,
                    "overrides promised wow.subscription.parked.max-retries",
                ),
            "wow.subscriptions.[<context>.<name>].retry.max-attempts" to
                PromisedKey(
                    PromisedReason.OPERATIONAL_BOUND,
                    "overrides promised wow.subscription.retry.max-attempts",
                ),
            "wow.subscriptions.[<context>.<name>].retry.max-in-place-duration" to
                PromisedKey(
                    PromisedReason.OPERATIONAL_BOUND,
                    "overrides promised wow.subscription.retry.max-in-place-duration",
                ),
            "wow.subscriptions.[<context>.<name>].retry.timeout" to
                PromisedKey(PromisedReason.OPERATIONAL_BOUND, "overrides promised wow.subscription.retry.timeout"),
            "wow.subscriptions.[<context>.<name>].start" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "initial subscription start position policy"),
            "wow.schedules.<name>.cron" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "schedule cron expression"),
            "wow.schedules.<name>.enabled" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "feature switch enabling a schedule"),
            "wow.schedules.<name>.misfire" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "schedule misfire policy"),
            "wow.schedules.<name>.parked.initial-backoff" to
                PromisedKey(
                    PromisedReason.OPERATIONAL_BOUND,
                    "overrides promised wow.subscription.parked.initial-backoff",
                ),
            "wow.schedules.<name>.parked.max-retries" to
                PromisedKey(
                    PromisedReason.OPERATIONAL_BOUND,
                    "overrides promised wow.subscription.parked.max-retries",
                ),
            "wow.schedules.<name>.retry.max-attempts" to
                PromisedKey(
                    PromisedReason.OPERATIONAL_BOUND,
                    "overrides promised wow.subscription.retry.max-attempts",
                ),
            "wow.schedules.<name>.retry.max-in-place-duration" to
                PromisedKey(
                    PromisedReason.OPERATIONAL_BOUND,
                    "overrides promised wow.subscription.retry.max-in-place-duration",
                ),
            "wow.schedules.<name>.retry.timeout" to
                PromisedKey(PromisedReason.OPERATIONAL_BOUND, "overrides promised wow.subscription.retry.timeout"),
            "wow.schedules.<name>.time-zone" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "schedule cron time zone policy"),
            "wow.http.errors.[<code>].status" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "HTTP status mapping for a domain error code"),
        )

        private val MODULE_PROMISED: Map<String, PromisedKey> = mapOf(
            "wow.cocache.publish" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "aggregate types published to CoCache"),
            "wow.cocache.ttl" to
                PromisedKey(PromisedReason.OPERATIONAL_BOUND, "cache entry and tombstone TTL bound"),
            "wow.cosid.aggregate-generator" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "CosId aggregate generator name"),
            "wow.console.view-store.base-path" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "browser path prefix for view-store relay"),
            "wow.console.view-store.enabled" to
                PromisedKey(PromisedReason.SWITCH_OR_POLICY, "feature switch for server-backed view store"),
            "wow.console.view-store.timeout" to
                PromisedKey(PromisedReason.OPERATIONAL_BOUND, "view-store relay upstream timeout"),
            "wow.console.view-store.upstream-url" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "view-store upstream base URL"),
            "wow.view-store.system-views" to
                PromisedKey(PromisedReason.PLACE_IDENTITY_OR_STORED, "read-only system views served by view store"),
        )

        private val DEFAULT_EXPERIMENTAL: Map<String, String> = mapOf(
            "wow.cosec.authorizer.enabled" to "wow-cosec ships as experimental in 10.0 (#10488)",
            "wow.cosec.cross-scope.roles" to "wow-cosec ships as experimental in 10.0 (#10488)",
            "wow.cosec.mode" to "wow-cosec ships as experimental in 10.0 (#10488)",
            "wow.cosec.problems" to "wow-cosec ships as experimental in 10.0 (#10488)",
            "wow.cosec.tenant-level.roles" to "wow-cosec ships as experimental in 10.0 (#10488)",
            "wow.http.route-hint.enabled" to "gateway plugin consuming Wow-Route-Hint is not published in 10.0",
            "wow.query.dataset.config-directory" to "dataset files ship as experimental in 10.0 (#10340)",
            "wow.clickhouse.dataset.enabled" to "dataset backends serve dataset files, experimental in 10.0 (#10340)",
            "wow.clickhouse.dataset.max-offset-window" to
                "dataset backends serve dataset files, experimental in 10.0 (#10340)",
            "wow.clickhouse.dataset.settings" to "dataset backends serve dataset files, experimental in 10.0 (#10340)",
            "wow.postgres.dataset.data-source" to "dataset backends serve dataset files, experimental in 10.0 (#10340)",
            "wow.postgres.dataset.enabled" to "dataset backends serve dataset files, experimental in 10.0 (#10340)",
            "wow.postgres.dataset.max-offset-window" to
                "dataset backends serve dataset files, experimental in 10.0 (#10340)",
            "wow.postgres.dataset.schema" to "dataset backends serve dataset files, experimental in 10.0 (#10340)",
            "wow.peers.<context>.datasets" to
                "routes to a peer the datasets it hosts, whose files (#10340) are experimental in 10.0",
            "wow.bff.datasets.connect-timeout" to "analytics insights service ships as incubating in 10.0 (#10486)",
            "wow.bff.datasets.prefix" to "analytics insights service ships as incubating in 10.0 (#10486)",
            "wow.bff.datasets.timeout" to "analytics insights service ships as incubating in 10.0 (#10486)",
            "wow.bff.datasets.upstreams" to "analytics insights service ships as incubating in 10.0 (#10486)",
            "wow.query.dataset.precedence" to
                "arbitrates experimental dataset files (#10340) and incubating analytics catalog in 10.0",
            "wow.query.dataset.catalog.app" to "analytics catalog client ships as incubating in 10.0",
            "wow.query.dataset.catalog.channel" to "analytics catalog client ships as incubating in 10.0",
            "wow.query.dataset.catalog.contexts" to "analytics catalog client ships as incubating in 10.0",
            "wow.query.dataset.catalog.enabled" to "analytics catalog client ships as incubating in 10.0",
            "wow.query.dataset.catalog.endpoint" to "analytics catalog client ships as incubating in 10.0",
            "wow.query.dataset.catalog.headers" to "analytics catalog client ships as incubating in 10.0",
            "wow.query.dataset.catalog.lkg-path" to "analytics catalog client ships as incubating in 10.0",
            "wow.query.dataset.catalog.poll-interval" to "analytics catalog client ships as incubating in 10.0",
            "wow.query.dataset.catalog.reconcile-interval" to "analytics catalog client ships as incubating in 10.0",
            "wow.query.dataset.catalog.request-timeout" to "analytics catalog client ships as incubating in 10.0",
            "wow.query.dataset.catalog.tags" to "analytics catalog client ships as incubating in 10.0",
            "wow.analytics.catalog.connection" to "analytics catalog service ships as incubating in 10.0",
            "wow.analytics.catalog.databases" to "analytics catalog service ships as incubating in 10.0",
            "wow.analytics.catalog.datasets.database" to "analytics catalog service ships as incubating in 10.0",
            "wow.analytics.catalog.datasets.reconcile-interval" to
                "analytics catalog service ships as incubating in 10.0",
            "wow.analytics.catalog.datasets.refresh-interval" to
                "analytics catalog service ships as incubating in 10.0",
            "wow.analytics.catalog.datasets.retention" to "analytics catalog service ships as incubating in 10.0",
            "wow.analytics.catalog.datasets.serving.enabled" to
                "analytics catalog service ships as incubating in 10.0",
            "wow.analytics.catalog.refresh-interval" to "analytics catalog service ships as incubating in 10.0",
            "wow.analytics.catalog.require-publication-approval" to
                "analytics catalog service ships as incubating in 10.0",
            "wow.analytics.catalog.require-source-approval" to
                "analytics catalog service ships as incubating in 10.0",
            "wow.analytics.catalog.trusted-writers" to "analytics catalog service ships as incubating in 10.0",
            "wow.analytics.catalog.watch.enabled" to "analytics catalog service ships as incubating in 10.0",
        )

        /** The repository-wide sort of Wow's configuration keys for 10.0.0. */
        val DEFAULT: ConfigurationKeyLevels = ConfigurationKeyLevels(
            promised = HOST_PLACE_IDENTITY_OR_STORED + HOST_SWITCH_OR_POLICY + HOST_OPERATIONAL_BOUND +
                MAP_PROMISED + MODULE_PROMISED,
            experimental = DEFAULT_EXPERIMENTAL,
        )
    }
}
