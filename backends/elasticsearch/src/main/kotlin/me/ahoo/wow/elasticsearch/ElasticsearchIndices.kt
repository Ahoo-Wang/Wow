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

package me.ahoo.wow.elasticsearch

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.HealthStatus
import co.elastic.clients.elasticsearch._types.Level
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest
import co.elastic.clients.elasticsearch.indices.GetMappingRequest
import co.elastic.clients.elasticsearch.indices.IndexSettings
import co.elastic.clients.elasticsearch.indices.PutMappingRequest
import kotlinx.coroutines.delay
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.node.ObjectNode
import java.io.StringReader
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The indices Wow keeps on Elasticsearch, each created with its definition (settings and mappings, a JSON document)
 * and recording its layout in the mapping's `_meta` (`wow_index`, `wow_format`), so a reader of another
 * layout refuses it instead of misreading it.
 *
 * Each is a pair: a concrete index `<name>--1` ([concreteOf]) behind the alias `<name>`, its write index. The stores
 * read and write by the name, and every write carries `require_alias`, so a write to a name that has no alias is
 * refused (`404`) instead of having Elasticsearch create an index of that name with a mapping it guesses, whatever
 * made it missing: never created under `none` or `validate`, or deleted under a running node. The `--1` is room for a
 * later version to reindex into another index behind the same alias; nothing in 10.0 moves it.
 *
 * **Adjacent-minor mapping and alias rules**:
 * - **Additive mappings only**: within the same `wow_format`, a newer minor may append new top-level properties
 *   (registered in [ADDED]) or append new `dynamic_templates` entries (preserving the relative order of existing
 *   templates), but must never change an existing field's type, analyzer or `ignore_above`.
 * - **Stable `_meta` and alias semantics**: within the same `wow_format`, never change `_meta.wow_index`, alter an
 *   existing alias's write-index semantics, rename built-in fields, or rely on an older minor's document replacement
 *   (`replacement()`) or `STAMP_SCRIPT` to preserve unrecognized top-level fields.
 */
/**
 * Optional index creation settings declared on an Elasticsearch store (`number-of-shards`, `number-of-replicas`,
 * `refresh-interval`): merged into `CreateIndexRequest` when creating a new concrete index, and never checked by
 * [ElasticsearchSettingsShape] so operators may still tune replicas or refresh interval on existing indices.
 */
internal data class ElasticsearchIndexSettings(
    val numberOfShards: Int? = null,
    val numberOfReplicas: Int? = null,
    val refreshInterval: String? = null,
) {
    /** Whether no store-level index creation settings are configured. */
    val isEmpty: Boolean
        get() = numberOfShards == null && numberOfReplicas == null && refreshInterval == null

    /** Merges any configured settings into [definition]'s `settings` object, leaving declared settings intact. */
    fun applyTo(definition: String): String {
        if (isEmpty) return definition
        val root = WowJson.mapper.readTree(definition) as ObjectNode
        val settings = (root.get("settings") as? ObjectNode) ?: root.putObject("settings")
        numberOfShards?.let { settings.put("index.number_of_shards", it) }
        numberOfReplicas?.let { settings.put("index.number_of_replicas", it) }
        refreshInterval?.let { settings.put("index.refresh_interval", it) }
        return WowJson.mapper.writeValueAsString(root)
    }

    companion object {
        val DEFAULT = ElasticsearchIndexSettings()
    }
}

internal class ElasticsearchIndices(
    private val client: ElasticsearchAsyncClient,
    private val indexSettings: ElasticsearchIndexSettings = ElasticsearchIndexSettings.DEFAULT,
) {
    /**
     * Makes sure of the alias [index], of [kind] in [format], as [ddl] says:
     * - under `auto`, a missing pair is created from [definition], the index and its alias in one request;
     * - under `auto` and `validate`, the index behind an existing alias must record the layout, the alias must
     *   point at that one index as its write index, the index must hold every setting [definition] declares
     *   ([checkSettings]), and it must map every parameter [definition]'s mappings declare as they do ([checkShape]);
     * - a property its layout gained within its format ([ADDED], #7370) that the index lacks, created by an earlier
     *   version, is added to its mapping under `auto`, and refuses the store under `validate`, naming the request that
     *   adds it;
     * - under `validate`, a missing alias refuses the store, naming the pair and how to create it;
     * - under `none`, DDL and shape checks are skipped, and a write to a missing alias is refused by Elasticsearch
     *   ([missingAlias]), while an existing index's `_meta` layout (`wow_index`, `wow_format`) is still checked
     *   ([checkExistingLayout]) so a store never reads or writes an unsupported format.
     *
     * A concrete index of the alias's name is refused under `auto` and `validate` ([concreteIndex]).
     *
     * Either way it returns once the index's primary shard serves requests ([awaitActive]): an index just created,
     * here or by another node a moment ago, recovers its primary before it takes a read or a write, and a first write
     * that races the recovery is answered `503`.
     *
     * A missing alias that [removed] says was removed under its owner's record is neither created nor refused: the
     * answer is then false, true otherwise (`none` included, which checks nothing).
     */
    suspend fun ensure(
        index: String,
        kind: String,
        format: Int,
        definition: String,
        ddl: Ddl,
        settings: ElasticsearchIndexSettings = indexSettings,
        removed: suspend () -> Boolean = { false },
    ): Boolean {
        if (!ddl.checks) {
            checkExistingLayout(index, kind, format)
            return true
        }
        var found = resolve(index)
        if (found == Found.Missing && removed()) return false
        if (found == Found.Missing && ddl.creates) {
            create(index, settings.applyTo(definition))
            found = resolve(index)
        }
        when (found) {
            Found.Missing -> error(missingAlias(index))
            is Found.Concrete -> error(concreteIndex(index))
            is Found.Unwritable -> error(
                "The Elasticsearch alias [$index] ${found.reason}: Wow writes only through an alias of one index, " +
                    "its write index.",
            )
            is Found.Alias -> {
                val mapping = checkNotNull(mapping(found.index)) { missingAlias(index) }
                checkLayout(index, mapping, kind, format)
                checkSettings(index, definition, found.settings)
                val added = addMissing(found.index, mapping, ADDED[kind].orEmpty(), ddl)
                val current = if (added) checkNotNull(mapping(found.index)) { missingAlias(index) } else mapping
                checkShape(index, definition, current)
            }
        }
        awaitActive(index)
        return true
    }

    /**
     * Checks `_meta` (`wow_index` and `wow_format`) of [index] when it already exists under [Ddl.NONE]; a missing
     * index is ignored so `ddl: none` leaves creation and missing-alias handling to the caller's operation.
     */
    private suspend fun checkExistingLayout(index: String, kind: String, format: Int) {
        val response = try {
            client.indices().getMapping(GetMappingRequest.of { it.index(index) }).awaitElasticsearch()
        } catch (failure: ElasticsearchException) {
            if (ElasticsearchFailures.isIndexNotFound(failure)) return
            throw failure
        }
        response.mappings().forEach { (concrete, record) ->
            checkLayout(concrete, record.mappings(), kind, format)
        }
    }

    /** Whether [alias] names anything, the pair Wow writes through or not. */
    suspend fun exists(alias: String): Boolean = resolve(alias) != Found.Missing

    /**
     * What the name [alias] is on the cluster, read in one request (`GET <alias>`, which answers the concrete indices a
     * name stands for, each with its aliases), so that another node creating the pair meanwhile cannot make an alias
     * read as an index of its own name.
     */
    private suspend fun resolve(alias: String): Found {
        val indices = try {
            client.indices().get { it.index(alias) }.awaitElasticsearch().indices()
        } catch (failure: ElasticsearchException) {
            if (ElasticsearchFailures.isIndexNotFound(failure)) return Found.Missing
            throw failure
        }
        if (alias in indices) return Found.Concrete
        val (index, state) = indices.entries.singleOrNull()
            ?: return Found.Unwritable("points at ${indices.size} indices, ${indices.keys.sorted()}")
        if (state.aliases()[alias]?.isWriteIndex() == false) {
            return Found.Unwritable("is not the write alias of [$index]")
        }
        return Found.Alias(index, state.settings())
    }

    /**
     * Waits until every primary shard of [index] is active, at most [ACTIVE_TIMEOUT]; a cluster that does not get
     * there in time is unavailable for now.
     *
     * `wait_for_status=yellow` alone is not enough: Elasticsearch reports the primary of a new index, unassigned or
     * initializing from an empty store, as yellow rather than red (`ClusterShardHealth.getInactivePrimaryHealth`), so
     * the health answers before the primary serves a request (a real-time `GET` then fails with
     * `illegal_index_shard_state_exception`, `RECOVERING`). Each round waits server-side for no initializing shard,
     * then the index's active primaries are compared with its shards, until they are all active.
     */
    suspend fun awaitActive(index: String) {
        val start = TimeSource.Monotonic.markNow()
        var pause = ACTIVE_FIRST_PAUSE
        while (true) {
            val remaining = ACTIVE_TIMEOUT - start.elapsedNow()
            val health = if (remaining.isPositive()) {
                client.cluster().health {
                    it.index(index).level(Level.Indices).waitForStatus(HealthStatus.Yellow)
                        .waitForNoInitializingShards(true)
                        .timeout { time -> time.time("${remaining.inWholeMilliseconds.coerceAtLeast(1)}ms") }
                }.awaitElasticsearch()
            } else {
                null
            }
            // Keyed by the index behind the alias.
            val stats = health?.indices()?.values?.singleOrNull()
            if (stats != null && stats.numberOfShards() > 0 && stats.activePrimaryShards() == stats.numberOfShards()) {
                return
            }
            if (health == null || start.elapsedNow() + pause > ACTIVE_TIMEOUT) {
                throw StorageUnavailableException(
                    "The Elasticsearch index [$index] has no active primary shard yet; retry later."
                )
            }
            delay(pause)
            pause = minOf(pause * 2, ACTIVE_MAX_PAUSE)
        }
    }

    /**
     * Adds to [index]'s mapping each of [added], properties of its layout added within its format, that [mapping]
     * lacks: under `auto` in one request (adding a property is allowed on an index that holds documents), under
     * `validate` refused, naming the request. Answers whether it added any.
     */
    private suspend fun addMissing(
        index: String,
        mapping: TypeMapping,
        added: Map<String, String>,
        ddl: Ddl,
    ): Boolean {
        val missing = added.filterKeys { it !in mapping.properties() }
        if (missing.isEmpty()) return false
        val properties = missing.entries.joinToString(", ", "{ \"properties\": { ", " } }") { (name, property) ->
            "\"$name\": $property"
        }
        check(ddl.creates) {
            "The Elasticsearch index [$index] lacks ${missing.keys.sorted()}, which this version maps within its " +
                "format: start it once with ddl auto, from an account that may change mappings, or add them by hand: " +
                "PUT /$index/_mapping $properties"
        }
        client.indices().putMapping(PutMappingRequest.of { it.index(index).withJson(StringReader(properties)) })
            .awaitElasticsearch()
        return true
    }

    /** The mapping of [index], or null when it does not exist. */
    suspend fun mapping(index: String): TypeMapping? = try {
        client.indices().getMapping(GetMappingRequest.of { it.index(index) }).awaitElasticsearch()
            .mappings().values.firstOrNull()?.mappings()
    } catch (failure: ElasticsearchException) {
        if (ElasticsearchFailures.isIndexNotFound(failure)) null else throw failure
    }

    /** Creates [alias]'s index from [definition], with [alias] as its write alias, in one request. */
    private suspend fun create(alias: String, definition: String) {
        try {
            client.indices().create(
                CreateIndexRequest.of {
                    it.withJson(StringReader(definition)).index(concreteOf(alias))
                        .aliases(alias) { pair -> pair.isWriteIndex(true) }
                },
            ).awaitElasticsearch()
        } catch (failure: ElasticsearchException) {
            // Another node, or another call of this one, created it meanwhile: [ensure] resolves what is there.
            if (!failure.isAlreadyExists()) throw failure
        }
    }

    private fun ElasticsearchException.isAlreadyExists(): Boolean =
        error().type() == RESOURCE_ALREADY_EXISTS || error().type() == INVALID_ALIAS_NAME

    /** What a name is: missing, a concrete index of its own, an alias Wow cannot write through, or its pair. */
    private sealed interface Found {
        data object Missing : Found

        data object Concrete : Found

        class Unwritable(val reason: String) : Found

        class Alias(val index: String, val settings: IndexSettings?) : Found
    }

    companion object {
        /**
         * The properties each layout, by its kind, gained within its format, each with its mapping: an index an
         * earlier version created lacks them ([addMissing]).
         */
        private val ADDED: Map<String, Map<String, String>> = mapOf(
            ElasticsearchEventIndex.KIND to ElasticsearchEventIndex.ADDED,
            ElasticsearchSnapshotIndex.KIND to ElasticsearchSnapshotIndex.ADDED,
        )

        const val META_INDEX = "wow_index"
        const val META_FORMAT = "wow_format"

        /**
         * The mapping `_meta` key listing payload fields whose rewrite of earlier documents has not ended yet (#8958):
         * written alongside [META_INDEX] and [META_FORMAT] when a payload field is mapped, and removed once its
         * rewrite ends. [checkLayout] and [ElasticsearchMappingShape] ignore it.
         */
        const val META_REWRITE = "wow_rewrite"
        private const val RESOURCE_ALREADY_EXISTS = "resource_already_exists_exception"

        /** Elasticsearch's answer to an alias whose name an index already has. */
        private const val INVALID_ALIAS_NAME = "invalid_alias_name_exception"

        /** The suffix of the concrete index behind an alias: its first, which no version moves yet. */
        const val CONCRETE_SUFFIX = "--1"

        /** The concrete index behind the alias [alias]. */
        fun concreteOf(alias: String): String = alias + CONCRETE_SUFFIX

        /** Why a write to [alias] is refused when it does not exist, and how to create it. */
        fun missingAlias(alias: String): String =
            "The Elasticsearch alias [$alias] does not exist, and Wow writes only through it. Create it with " +
                "ddl auto once, from an account that may create indices, or by hand: the index " +
                "[${concreteOf(alias)}] with the definition ddl auto gives it and the alias as its write index " +
                "(`\"aliases\": {\"$alias\": {\"is_write_index\": true}}`)."

        /** Why [alias] is refused when it is a concrete index of its own instead of a write alias. */
        fun concreteIndex(alias: String): String =
            "The Elasticsearch index [$alias] is a concrete index, not the alias Wow writes through. It holds " +
                "nothing the log does not. Delete it and rebuild it from the log (an events index by its sink's " +
                "subscription from the beginning, a snapshot index by a snapshot rebuild): ddl auto then creates " +
                "[${concreteOf(alias)}] behind the alias [$alias]."

        /** How long [awaitActive] waits for the primary shards. */
        val ACTIVE_TIMEOUT: Duration = 30.seconds
        private val ACTIVE_FIRST_PAUSE: Duration = 50.milliseconds
        private val ACTIVE_MAX_PAUSE: Duration = 1.seconds

        /**
         * Refuses [settings] of [index] unless they hold every setting [definition] declares as it does
         * ([ElasticsearchSettingsShape]), naming each difference and the remedy.
         */
        fun checkSettings(index: String, definition: String, settings: IndexSettings?) {
            val differences = ElasticsearchSettingsShape.differences(definition, settings)
            check(differences.isEmpty()) {
                "The Elasticsearch index behind [$index] has settings other than this version of Wow declares and " +
                    "relies on: ${differences.joinToString("; ")}. It holds nothing the log does not: delete " +
                    "[${concreteOf(index)}] and rebuild it from the log (an events index by its sink's subscription " +
                    "from the beginning, a snapshot index by a snapshot rebuild), which ddl auto then creates as " +
                    "declared."
            }
        }

        /**
         * Refuses [mapping] of [index] unless it maps every parameter the mappings of [definition] declare as they do
         * ([ElasticsearchMappingShape]), naming each difference and the remedy.
         */
        fun checkShape(index: String, definition: String, mapping: TypeMapping) {
            val declared = CreateIndexRequest.of { it.index(concreteOf(index)).withJson(StringReader(definition)) }
                .mappings() ?: return
            val differences = ElasticsearchMappingShape.differences(declared, mapping)
            check(differences.isEmpty()) {
                "The Elasticsearch index behind [$index] maps otherwise than this version of Wow declares and relies " +
                    "on: ${differences.joinToString("; ")}. It holds nothing the log does not: delete " +
                    "[${concreteOf(index)}] and rebuild it from the log (an events index by its sink's subscription " +
                    "from the beginning, a snapshot index by a snapshot rebuild), which ddl auto then creates as " +
                    "declared."
            }
        }

        /** Refuses [mapping] of [index] unless it records the layout of [kind] in [format]. */
        fun checkLayout(index: String, mapping: TypeMapping, kind: String, format: Int) {
            val meta = mapping.meta()
            val recordedKind = meta[META_INDEX]?.to(String::class.java)
            val recordedFormat = meta[META_FORMAT]?.to(Number::class.java)?.toInt()
            check(recordedKind == kind && recordedFormat == format) {
                "The Elasticsearch index [$index] records the layout $recordedKind/$recordedFormat; this version " +
                    "reads $kind/$format. It holds nothing the log does not: delete [${concreteOf(index)}] and " +
                    "rebuild it from the log (an events index by its sink's subscription from the beginning, a " +
                    "snapshot index by a snapshot rebuild), which ddl auto then creates in this version's layout."
            }
        }
    }
}
