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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.dataset.QueryDatasetProvider
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spi.sink.SinkProvider
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.transport.TopicTransportOptions
import me.ahoo.wow.spi.transport.TransportProvider
import me.ahoo.wow.spring.boot.http.DnsPeerDiscovery
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.ServiceLoader
import kotlin.io.path.readText

/**
 * The naming rules of the keys, on the host's metadata, every module's, the keys of the maps' entries and the options
 * every shipped provider declares:
 *
 * - each word of a key is in kebab case, and a map's key is a plural;
 * - a feature switch ends with `.enabled` and a policy switch is a verb phrase, `require-*`, `allow-*` or `trust-*`;
 * - a retry's settings are named alike everywhere, `max-attempts`, `initial-backoff`, `max-backoff`, `multiplier`,
 *   `jitter`;
 * - a value a key takes is a word of its own, never `on`, `off`, `yes` or `no`, and a switch the node may decide takes
 *   `auto`, `true` and `false`;
 * - a setting of one entry (a store, an aggregate type, a subscription, a schedule, a peer) has the name of the wider
 *   key it is set over, and a provider's option the name of the global key of its type (`wow.ddl`).
 *
 * A key that is otherwise is on an allowlist with its reason, and an allowlisted key that no longer exists, or has a
 * wider key now, fails, so no entry outlives its reason.
 */
class KeyNamingTest {
    private val stores = shipped(ServiceLoader.load(StoreProvider::class.java))
    private val transports = shipped(ServiceLoader.load(TransportProvider::class.java))
    private val sinks = shipped(ServiceLoader.load(SinkProvider::class.java))
    private val datasets = shipped(ServiceLoader.load(QueryDatasetProvider::class.java))

    /** The host's own discovery has no service file: it is there without one. */
    private val discoveries = shipped(ServiceLoader.load(PeerDiscovery::class.java)) + DnsPeerDiscovery()

    /** The options of every shipped provider, at each key they are set under. */
    private val options: List<OptionKey> =
        stores.flatMap { store ->
            val ofType = store.options.filter { it.scope == ProviderOption.Scope.TYPE }
            keysOf("wow.${store.type}", ofType) +
                keysOf("wow.stores.<name>", ofType) +
                keysOf("wow.stores.<name>", store.options - ofType.toSet(), own = true)
        } +
            transports.flatMap { keysOf("wow.${it.type}", TopicTransportOptions.of(it)) } +
            sinks.flatMap { sink ->
                // The host gives a Sink its per-instance options (ClickHouse's `aggregates`): no key sets one.
                val ofType = sink.options.filter { it.scope == ProviderOption.Scope.TYPE }
                val ofAggregate = "wow.aggregates.[<context>.<aggregate>].sinks.${sink.type}"
                keysOf("wow.${sink.type}", ofType) + keysOf(ofAggregate, sink.aggregateOptions, own = true)
            } +
            datasets.flatMap { keysOf("wow.${it.type}", it.options) } +
            discoveries.flatMap { keysOf("wow.peer.${it.type}", it.options) }

    /** The metadata of the host, of every module that ships its own keys, and of the keys of the maps' entries. */
    private val documents = (METADATA + listOf(MAPS)).map { WowJson.mapper.readTree(it.readText()) }

    /** The type of each key, by its name: as the metadata has it, else as its provider declares it. */
    private val properties: Map<String, String> = options.associate { it.name to it.type } +
        documents.flatMap { it["properties"] }.associate { it["name"].asString() to it["type"].asString() }

    private val storeTypes = stores.map { it.type }.toSet()

    @Test
    fun `the options of every shipped provider should be among the keys`() {
        val types = stores.map { it.type } + transports.map { it.type } + sinks.map { it.type } +
            datasets.map { it.type } + discoveries.map { it.type }
        types.assert().contains("postgres", "mongo", "elasticsearch", "kafka", "clickhouse", "dns")
        properties.keys.assert().contains(
            "wow.stores.<name>.data-source",
            "wow.aggregates.[<context>.<aggregate>].sinks.clickhouse.history.enabled",
            "wow.peer.dns.name-template",
        )
        properties.keys.assert().doesNotContain("wow.clickhouse.aggregates")
    }

    @Test
    fun `a key should be kebab-case words, its placeholders aside`() {
        nonKebab(properties.keys).assert()
            .describedAs("Write each word of a key in kebab case: max-wait, not maxWait or max_wait.")
            .isEmpty()
    }

    @Test
    fun `a map's key should be a plural`() {
        singularMaps(properties).assert()
            .describedAs("Name a map for its entries, in the plural: headers, not header.")
            .isEmpty()
    }

    @Test
    fun `a setting of one entry should have the name of the wider key it is set over, unless allowed`() {
        val own = LEVEL_ONLY.keys + options.filter { it.own }.map { it.name }
        withoutWiderKey(properties.keys, own, storeTypes).assert()
            .describedAs("Name the setting as the wider key it is set over, or allow it with why there is none.")
            .isEmpty()
    }

    @Test
    fun `a provider's option of a global key's type should have the global key's name`() {
        renamedGlobals(options, properties).assert()
            .describedAs("Name the option as the global key it is set over: ddl over wow.ddl.")
            .isEmpty()
    }

    @Test
    fun `a boolean key should be a feature switch or a policy, unless allowed`() {
        unnamedSwitches(properties).filterNot { it in BOOLEANS }.assert()
            .describedAs("End a feature switch with .enabled, a policy with require-/allow-/trust-, or allow it.")
            .isEmpty()
    }

    @Test
    fun `an enabled key should be a boolean, unless allowed`() {
        properties.filter { (key, type) -> key.endsWith(".enabled") && type != "java.lang.Boolean" }.keys
            .filterNot { it in SWITCHES }.assert()
            .describedAs("A .enabled key is a Boolean feature switch; allow one that the node may also decide.")
            .isEmpty()
    }

    @Test
    fun `no value should be on, off, yes or no, and a switch should be auto, true or false`() {
        val defaults = documents.flatMap { it["properties"] }.mapNotNull { property ->
            property["defaultValue"]?.takeIf { it.isString }?.let { property["name"].asString() to it.asString() }
        }
        val hinted = documents.flatMap { it["hints"]?.toList().orEmpty() }.flatMap { hint ->
            hint["values"].toList().map { value -> hint["name"].asString() to value["value"].asString() }
        }
        val declared = options.flatMap { option -> option.values.map { option.name to it } }
        val constants = properties.mapNotNull { (key, type) ->
            enumOf(
                type
            )?.let { key to it }
        }.flatMap { (key, type) ->
            type.enumConstants.map { key to (it as Enum<*>).name.lowercase().replace('_', '-') }
        }
        (defaults + hinted + declared + constants).filter { (_, value) -> value.lowercase() in YES_NO }.assert()
            .describedAs("Name a value for what it does, such as disabled or none, never on, off, yes or no.")
            .isEmpty()
        SWITCHES.keys.forEach { key ->
            val type = checkNotNull(enumOf(properties.getValue(key))) { "$key is no enumeration." }
            type.enumConstants.map { (it as Enum<*>).name.lowercase() }.assert().describedAs(key)
                .containsExactly("auto", "true", "false")
        }
    }

    @Test
    fun `a retry's keys should be named alike, unless allowed`() {
        unnamedRetries(properties.keys).filterNot { it in RETRIES }.assert()
            .describedAs("Name a retry's settings ${RETRY_LEAVES.joinToString()}, or allow the key.")
            .isEmpty()
    }

    @Test
    fun `every allowed key should still exist`() {
        (BOOLEANS.keys + RETRIES.keys + SWITCHES.keys + LEVEL_ONLY.keys).filterNot { it in properties }.assert()
            .describedAs("Remove the entries of keys that are gone.")
            .isEmpty()
        staleLevelOnly(LEVEL_ONLY.keys, properties.keys, storeTypes).assert()
            .describedAs("Remove the entries of keys that have a wider key now.")
            .isEmpty()
    }

    @Test
    fun `the kebab-case rule should catch camelCase and snake_case, and read a placeholder as one word`() {
        nonKebab(
            setOf(
                "wow.x.maxWait",
                "wow.x_y.z",
                "wow.x.max--wait",
                "wow.aggregates.[<context>.<aggregate>].idGenerator",
                "wow.x.max-wait",
                "wow.stores.<name>.type",
                "wow.aggregates.[<context>.<aggregate>].id-generator",
            ),
        ).assert().containsExactly(
            "wow.x.maxWait",
            "wow.x_y.z",
            "wow.x.max--wait",
            "wow.aggregates.[<context>.<aggregate>].idGenerator",
        )
    }

    @Test
    fun `the plural rule should catch a map named in the singular`() {
        singularMaps(
            mapOf(
                "wow.x.header" to STRING_MAP,
                "wow.x.access" to STRING_MAP,
                "wow.x.headers" to STRING_MAP,
                "wow.x.name" to "java.lang.String",
            ),
        ).assert().containsExactly("wow.x.header", "wow.x.access")
    }

    @Test
    fun `the level rule should catch a setting named otherwise than the wider key`() {
        val stallAfter = "wow.subscriptions.[<context>.<name>].stall-after"
        val maxConcurrency = "wow.stores.<name>.query.max-concurrency"
        val wider = setOf("wow.subscription.stalled-after", "wow.query.max-concurrent")
        withoutWiderKey(wider + stallAfter + maxConcurrency, emptySet(), setOf("postgres")).assert()
            .containsExactly(stallAfter, maxConcurrency)
        withoutWiderKey(wider + stallAfter + maxConcurrency, setOf(stallAfter), setOf("postgres")).assert()
            .containsExactly(maxConcurrency)
        // Each of these has its wider key: a store's at its type or the node, an aggregate type's at the executor or
        // the node, a subscription's, a job's and a peer's at the one place there is.
        withoutWiderKey(
            setOf(
                "wow.postgres.append-timeout",
                "wow.stores.<name>.append-timeout",
                "wow.query.max-wait",
                "wow.stores.<name>.query.max-wait",
                "wow.executor.decide-timeout",
                "wow.aggregates.[<context>.<aggregate>].decide-timeout",
                "wow.aggregates.[<context>.<aggregate>].query.max-wait",
                "wow.subscription.retry.timeout",
                "wow.schedules.<name>.retry.timeout",
                "wow.peer.timeout",
                "wow.peers.<context>.timeout",
            ),
            emptySet(),
            setOf("postgres"),
        ).assert().isEmpty()
    }

    @Test
    fun `the global rule should catch an option that renames the global key of its type`() {
        val ddl = Ddl::class.java.name
        renamedGlobals(
            listOf(
                OptionKey("wow.acme.schema-mode", ddl),
                OptionKey("wow.acme.ddl", ddl),
                OptionKey("wow.acme.region", "java.lang.String"),
            ),
            mapOf("wow.ddl" to ddl, "wow.backend" to "java.lang.String", "wow.acme.schema-mode" to ddl),
        ).assert().containsExactly("wow.acme.schema-mode")
    }

    @Test
    fun `the switch and retry rules should catch a key of a map's entry`() {
        unnamedSwitches(
            mapOf(
                "wow.schedules.<name>.eager" to "java.lang.Boolean",
                "wow.schedules.<name>.enabled" to "java.lang.Boolean",
                "wow.aggregates.[<context>.<aggregate>].allow-other-tenants" to "java.lang.Boolean",
                "wow.schedules.<name>.cron" to "java.lang.String",
            ),
        ).assert().containsExactly("wow.schedules.<name>.eager")
        unnamedRetries(
            setOf(
                "wow.subscriptions.[<context>.<name>].retry.retry-count",
                "wow.subscriptions.[<context>.<name>].retry.max-attempts",
                "wow.subscriptions.[<context>.<name>].retry.timeout",
            ),
        ).assert().containsExactly("wow.subscriptions.[<context>.<name>].retry.retry-count")
    }

    @Test
    fun `an allowed key that is gone or has gained a wider key should be stale`() {
        val gone = "wow.schedules.<name>.calendar"
        val gained = "wow.subscriptions.[<context>.<name>].start"
        val alone = "wow.schedules.<name>.cron"
        staleLevelOnly(
            setOf(gone, gained, alone),
            setOf(gained, "wow.subscription.start", alone),
            setOf("postgres"),
        ).assert().containsExactly(gone, gained)
    }

    /**
     * An option a provider declares at one of the keys it is set under, [name]: its [type], the [values] it takes when
     * it lists them, and whether it is an entry's [own], set in one entry's settings and never for every one.
     */
    private data class OptionKey(
        val name: String,
        val type: String,
        val values: List<String> = emptyList(),
        val own: Boolean = false,
    )

    private companion object {
        /** The host's metadata, then each module's: ops, catalog, insights, view store, console relay, CosId and CoCache. */
        val METADATA: List<Path> = listOf(
            ConfigurationMetadata.FILE,
            Path.of("../../platform/ops/ops-server").resolve(ConfigurationMetadata.FILE),
            Path.of("../../platform/analytics/catalog/client").resolve(ConfigurationMetadata.FILE),
            Path.of("../../platform/analytics/catalog/server").resolve(ConfigurationMetadata.FILE),
            Path.of("../../platform/analytics/insights/server").resolve(ConfigurationMetadata.FILE),
            Path.of("../../platform/view-store/view-store-server").resolve(ConfigurationMetadata.FILE),
            Path.of("../../platform/console-relay").resolve(ConfigurationMetadata.FILE),
            Path.of("../../extensions/cosid").resolve(ConfigurationMetadata.FILE),
            Path.of("../../extensions/cocache").resolve(ConfigurationMetadata.FILE),
        )

        /** The keys of the maps' entries (`wow.stores.<name>.type`), which [ConfigurationMetadataTest] keeps. */
        val MAPS: Path = Path.of("src/test/resources/configuration-maps.json")

        /** Where the host's own classes are, and with them the providers only its tests have. */
        const val HOST_PACKAGE = "me.ahoo.wow.spring.boot."
        const val STRING_MAP = "java.util.Map<java.lang.String,java.lang.String>"

        /** A dot between two words of a key, not one inside a `[<context>.<name>]`. */
        val WORD_END = Regex("""\.(?![^\[]*])""")
        val PLACEHOLDER = Regex("""<[^<>]+>|\[[^\[\]]+]""")
        val KEBAB = Regex("[a-z][a-z0-9]*(?:-[a-z0-9]+)*")

        /**
         * Where the settings of each map's entry are, and where the wider keys they are set over may be, which an entry
         * without the setting takes: `<type>` is each store type.
         */
        val WIDER_LEVELS: Map<String, List<String>> = mapOf(
            "wow.stores.<name>." to listOf("wow.<type>.", "wow."),
            "wow.aggregates.[<context>.<aggregate>]." to listOf("wow.", "wow.executor.", "wow.stores.<name>."),
            "wow.subscriptions.[<context>.<name>]." to listOf("wow.subscription."),
            "wow.schedules.<name>." to listOf("wow.subscription."),
            "wow.peers.<context>." to listOf("wow.peer."),
        )
        val YES_NO = setOf("on", "off", "yes", "no")
        val POLICY_VERBS = listOf("require-", "allow-", "trust-")
        val RETRY_WORDS = listOf("backoff", "attempts", "retries", "retry")
        val RETRY_LEAVES = setOf(
            "max-attempts",
            "initial-backoff",
            "max-backoff",
            "multiplier",
            "jitter",
            "max-retry-after",
        )

        /** The boolean keys that are neither a feature switch nor a policy, each with why. */
        val BOOLEANS: Map<String, String> = mapOf(
            "wow.clickhouse.sink.include-client-facts" to
                "what the Sink includes in history headers, an opt-in audit choice rather than a feature switch",
            "wow.health.topics.required" to "how strict a health check is: a missing topic makes the node not ready",
            "wow.node.standby" to "the state the node starts in, not a feature",
            "wow.query.budgets.http.unindexed-sort-expensive" to "what the budget counts as an expensive operator",
            "wow.query.budgets.in-process.unindexed-sort-expensive" to "what the budget counts as an expensive operator",
            "wow.query.count-cache.paged-totals" to "what the count cache covers, not a switch of its own",
            "wow.query.sensitivity.display-comparable" to "a policy on sensitive fields, named by what it permits",
            "wow.query.sensitivity.display-aggregation-filterable" to
                "a policy on sensitive fields, named by what it permits",
            "wow.query.sensitivity.display-shared" to "a policy on sensitive fields, named by what it permits",
        )

        /**
         * The `.enabled` keys that are not Boolean, each with why: a switch the node may also decide for itself takes
         * `auto` beside `true` and `false`, and keeps the switch's name, so the key reads as the feature it turns on.
         */
        val SWITCHES: Map<String, String> = mapOf(
            "wow.ops.publish.enabled" to
                "auto, the default, publishes the ledger once the ops service is deployed; true or false decide it",
        )

        /** The retry keys named otherwise, each with why. */
        val RETRIES: Map<String, String> = mapOf(
            "wow.subscription.parked.max-retries" to
                "counts the retries after an entry parked, which max-attempts would not say",
            "wow.subscriptions.[<context>.<name>].parked.max-retries" to
                "one subscription's wow.subscription.parked.max-retries, so it has its name",
            "wow.schedules.<name>.parked.max-retries" to
                "one job's wow.subscription.parked.max-retries, so it has its name",
            "wow.subscription.read-retry.error-after-attempts" to
                "the attempts after which a failed read is logged as an error: a read is retried until the node stops, " +
                "so max-attempts would say it gives up",
        )

        /** The settings of a map's entry that are set over no wider key, each with why. */
        val LEVEL_ONLY: Map<String, String> = mapOf(
            "wow.stores.<name>.type" to "which provider opens the store, the one setting every store says itself",
            "wow.aggregates.[<context>.<aggregate>].allow-other-tenants" to
                "goes with the type's own tenant, and is refused without it",
            "wow.aggregates.[<context>.<aggregate>].id-generator" to
                "names one of the generators; the types that name none take the host's default one, which is a bean",
            "wow.aggregates.[<context>.<aggregate>].query.events.store" to
                "moves one type's events queries; they read its log store when not set",
            "wow.aggregates.[<context>.<aggregate>].query.snapshot.generation" to
                "counts the refills of one type's copy, raised for that copy alone",
            "wow.aggregates.[<context>.<aggregate>].query.snapshot.store" to
                "gives one type a copy to query; its queries read its snapshot store when not set",
            "wow.aggregates.[<context>.<aggregate>].sinks" to
                "holds the type's settings by Sink type; what a Sink does for every type is under wow.<type>",
            "wow.aggregates.[<context>.<aggregate>].snapshot.generation" to
                "counts the refills of one type's snapshot table, raised for that table alone",
            "wow.aggregates.[<context>.<aggregate>].tenant" to "fixes one type to one tenant, whoever the caller is",
            "wow.subscriptions.[<context>.<name>].start" to
                "where one subscription begins in a partition it has no checkpoint in",
            "wow.schedules.<name>.cron" to "one job's, over its annotation's",
            "wow.schedules.<name>.enabled" to "turns one job off",
            "wow.schedules.<name>.misfire" to "one job's, over its annotation's",
            "wow.schedules.<name>.time-zone" to "one job's, over its annotation's",
            "wow.peers.<context>.contract" to "where one peer's contract comes from",
            "wow.peers.<context>.datasets" to "the datasets one peer hosts",
            "wow.peers.<context>.public-url" to "the address of one peer",
            "wow.peers.<context>.url" to "the address of one peer; wow.peer.discovery finds it when not set",
        )

        /** [providers] without those of the host's own packages: the ones only its tests register. */
        fun <T : Any> shipped(providers: Iterable<T>): List<T> =
            providers.filterNot { it.javaClass.name.startsWith(HOST_PACKAGE) }

        fun keysOf(prefix: String, options: List<ProviderOption<*>>, own: Boolean = false): List<OptionKey> =
            options.map { option ->
                OptionKey(
                    "$prefix.${option.key}",
                    if (option.isMap) STRING_MAP else option.type.name,
                    option.values,
                    own,
                )
            }

        /** The enumeration a key's metadata type names, null for any other type. */
        fun enumOf(type: String): Class<*>? =
            runCatching { Class.forName(type) }.getOrNull()?.takeIf { it.isEnum }

        /** The keys with a word that is neither in kebab case nor a placeholder. */
        fun nonKebab(names: Set<String>): List<String> = names.filterNot { name ->
            name.split(WORD_END).all { PLACEHOLDER.matches(it) || KEBAB.matches(it) }
        }

        /** The keys of maps that are not a plural; a word that ends with `ss` (`access`) is none. */
        fun singularMaps(keys: Map<String, String>): List<String> =
            keys.filterValues { "java.util.Map" in it }.keys.filterNot { it.endsWith("s") && !it.endsWith("ss") }

        /** The boolean keys that read as neither a feature switch nor a policy. */
        fun unnamedSwitches(keys: Map<String, String>): List<String> =
            keys.filterValues { it == "java.lang.Boolean" }.keys.filterNot { key ->
                val leaf = key.substringAfterLast('.')
                key.endsWith(".enabled") || POLICY_VERBS.any { leaf.startsWith(it) }
            }

        /** The keys about a retry that are not named as every retry's are. */
        fun unnamedRetries(names: Set<String>): List<String> = names.filter { name ->
            val leaf = name.substringAfterLast('.')
            RETRY_WORDS.any { it in leaf } && leaf !in RETRY_LEAVES
        }

        /** The wider keys [name], a setting of a map's entry, may be set over; null when it is none. */
        fun widerKeysOf(name: String, storeTypes: Set<String>): List<String>? =
            WIDER_LEVELS.entries.firstOrNull { (entry, _) -> name.startsWith(entry) }?.let { (entry, levels) ->
                val setting = name.removePrefix(entry)
                levels.flatMap { level ->
                    if ("<type>" in level) storeTypes.map { level.replace("<type>", it) } else listOf(level)
                }.map { it + setting }
            }

        /** The settings of a map's entry among [names] that are set over none of the others, those in [own] aside. */
        fun withoutWiderKey(names: Set<String>, own: Set<String>, storeTypes: Set<String>): List<String> =
            names.filter { name -> name !in own && widerKeysOf(name, storeTypes)?.none { it in names } == true }

        /** The keys [allowed] to have no wider key that are not among [names], or have one there. */
        fun staleLevelOnly(allowed: Set<String>, names: Set<String>, storeTypes: Set<String>): List<String> =
            allowed.filter { name -> name !in names || widerKeysOf(name, storeTypes).orEmpty().any { it in names } }

        /**
         * The [options] whose type is the enumeration of a global key among [keys], `wow.<name>`, and whose own name is
         * another than its.
         */
        fun renamedGlobals(options: List<OptionKey>, keys: Map<String, String>): List<String> {
            val globals = keys.filter { (key, type) -> key.count { it == '.' } == 1 && enumOf(type) != null }
                .entries.groupBy({ it.value }, { it.key.substringAfter('.') })
            return options.filter { option ->
                globals[option.type]?.let { option.name.substringAfterLast('.') !in it } == true
            }.map { it.name }
        }
    }
}
