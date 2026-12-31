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
 *   (`replacement()`) to preserve unrecognized top-level fields, or on its access stamps to change them.
 */
internal class ElasticsearchIndices(
    private val client: ElasticsearchAsyncClient,
    /** The properties each layout gained within its format: [ADDED], unless a test stands for a later version. */
    private val added: Map<String, Map<String, String>> = ADDED,
) {
    /**
     * Makes sure of the alias [index], of [kind] in [format], as [ddl] says:
     * - under `auto`, a missing pair is created from [definition], the index and its alias in one request;
     * - under `auto` and `validate`, the index behind an existing alias must record the layout, the alias must
     *   point at that one index as its write index, the index must hold the setting its [kind] relies on
     *   ([checkSettings]), and it must map every parameter [definition]'s mappings declare as they do ([checkShape]);
     * - a property its layout gained within its format ([ADDED], #7370) that the index lacks, created by an earlier
     *   version, is added to its mapping under `auto`, and refuses the store under `validate`, naming the request that
     *   adds it;
     * - under `validate`, a missing alias refuses the store, naming the pair and how to create it;
     * - under `none`, DDL and shape checks are skipped, and a write to a missing alias is refused by Elasticsearch
     *   ([missingAlias]), while an existing index's `_meta` layout (`wow_index`, `wow_format`) is still checked
     *   ([checkExistingLayout]) so a store never reads or writes an unsupported format.
     *
     * A concrete index of the alias's name is refused under `auto` and `validate` ([concreteIndex]), and so is the
     * pair's own index left without its alias ([detachedIndex], #11672), which `auto` can create no pair beside. Every
     * refusal is an [ElasticsearchIndexRefusedException].
     *
     * Either way it returns once the index's primary shard serves requests ([awaitActive]): an index just created,
     * here or by another node a moment ago, recovers its primary before it takes a read or a write, and a first write
     * that races the recovery is answered `503`.
     *
     * A missing alias that [removed] says was removed under its owner's record is neither created nor refused: the
     * answer is then [Ensured.REMOVED]; `none` does not ask. Under `none` an alias that does not exist yet answers
     * [Ensured.MISSING], and a caller that remembers what it made sure of does not remember it: a later version of Wow
     * may make its index in another layout.
     */
    suspend fun ensure(
        index: String,
        kind: String,
        format: Int,
        definition: String,
        ddl: Ddl,
        removed: suspend () -> Boolean = { false },
    ): Ensured {
        if (!ddl.checks) {
            return if (checkExistingLayout(index, kind, format)) Ensured.PRESENT else Ensured.MISSING
        }
        var found = resolve(index)
        if (found == Found.Missing && removed()) return Ensured.REMOVED
        if (found == Found.Missing && ddl.creates) {
            create(index, definition)
            found = resolve(index)
        }
        val alias = writable(index, found)
        val mapping = mapping(alias.index) ?: throw ElasticsearchIndexRefusedException(missingAlias(index))
        checkLayout(index, mapping, kind, format, alias.index)
        checkSettings(index, kind, alias.settings, alias.index)
        val lacking = lacking(alias.index, kind, mapping, ddl)
        val current = if (lacking.isEmpty()) {
            mapping
        } else {
            add(alias.index, lacking)
            mapping(alias.index) ?: throw ElasticsearchIndexRefusedException(missingAlias(index))
        }
        checkShape(index, definition, current, alias.index)
        awaitActive(index)
        return Ensured.PRESENT
    }

    /**
     * What [ensure] would find of the alias [index] now, refused where [ensure] would refuse it and for the same
     * reasons, but read only: it creates no index, maps nothing and waits for no shard. So under `auto` a missing pair
     * is [Ensured.MISSING], and a property its layout gained that the index lacks is taken as added: [ensure] makes
     * both; it could not make a pair whose index stands without its alias ([detachedIndex]), which is refused. An index
     * deleted between the two reads is a missing one.
     */
    suspend fun inspect(
        index: String,
        kind: String,
        format: Int,
        definition: String,
        ddl: Ddl,
        removed: suspend () -> Boolean,
    ): Ensured {
        if (!ddl.checks) {
            return if (checkExistingLayout(index, kind, format)) Ensured.PRESENT else Ensured.MISSING
        }
        val alias = resolve(index).takeIf { it != Found.Missing }?.let { writable(index, it) }
        val mapping = alias?.let { mapping(it.index) }
        if (mapping == null) {
            return when {
                removed() -> Ensured.REMOVED
                detached(index) -> throw ElasticsearchIndexRefusedException(detachedIndex(index))
                ddl.creates -> Ensured.MISSING
                else -> throw ElasticsearchIndexRefusedException(missingAlias(index))
            }
        }
        checkLayout(index, mapping, kind, format, alias.index)
        checkSettings(index, kind, alias.settings, alias.index)
        checkShape(index, definition, mapping.with(lacking(alias.index, kind, mapping, ddl)), alias.index)
        return Ensured.PRESENT
    }

    /** The one index behind the alias [index], which is [found]; any other name is refused: Wow writes through none. */
    private suspend fun writable(index: String, found: Found): Found.Alias = when (found) {
        is Found.Alias -> found
        Found.Missing -> throw ElasticsearchIndexRefusedException(
            if (detached(index)) detachedIndex(index) else missingAlias(index),
        )
        Found.Concrete -> throw ElasticsearchIndexRefusedException(concreteIndex(index))
        is Found.Unwritable -> throw ElasticsearchIndexRefusedException(
            "The Elasticsearch alias [$index] ${found.reason}: Wow writes only through an alias of one index, its " +
                "write index.",
        )
    }

    /**
     * Whether the index of the pair [alias], which [resolve] found missing, stands without it. It is read with its
     * aliases in one request: a pair another node created meanwhile shows its alias, and is not detached.
     */
    private suspend fun detached(alias: String): Boolean = try {
        val concrete = concreteOf(alias)
        val state = client.indices().get { it.index(concrete) }.awaitElasticsearch().indices()[concrete]
        state != null && alias !in state.aliases()
    } catch (failure: ElasticsearchException) {
        if (ElasticsearchFailures.isIndexNotFound(failure)) false else throw failure
    }

    /**
     * Checks `_meta` (`wow_index` and `wow_format`) of [index] when it already exists, making nothing: under
     * [Ddl.NONE] ([ensure]), and before a query reads the registry of the snapshot tables, whatever the store's ddl. A
     * missing index is passed over, so its creation and a missing alias are left to the caller's operation. Answers
     * whether it exists.
     */
    suspend fun checkExistingLayout(index: String, kind: String, format: Int): Boolean {
        val response = try {
            client.indices().getMapping(GetMappingRequest.of { it.index(index) }).awaitElasticsearch()
        } catch (failure: ElasticsearchException) {
            if (ElasticsearchFailures.isIndexNotFound(failure)) return false
            throw failure
        }
        response.mappings().forEach { (concrete, record) ->
            checkLayout(index, record.mappings(), kind, format, concrete)
        }
        return true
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
     * `illegal_index_shard_state_exception`, `RECOVERING`). Each round asks the cluster for `yellow` (without
     * `wait_for_no_initializing_shards`, which also waits for recovering replicas while the primaries already serve),
     * then compares the index's active primaries with its shards and retries after a pause until they are all active.
     */
    suspend fun awaitActive(index: String) {
        val start = TimeSource.Monotonic.markNow()
        var pause = ACTIVE_FIRST_PAUSE
        while (true) {
            val remaining = ACTIVE_TIMEOUT - start.elapsedNow()
            val health = if (remaining.isPositive()) {
                client.cluster().health {
                    it.index(index).level(Level.Indices).waitForStatus(HealthStatus.Yellow)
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
     * The properties the layout [kind] gained within its format ([added]) that [mapping], [index]'s, lacks, each with
     * its mapping: refused unless [ddl] adds them, naming the request that does.
     */
    private fun lacking(index: String, kind: String, mapping: TypeMapping, ddl: Ddl): Map<String, String> {
        val lacking = added[kind].orEmpty().filterKeys { it !in mapping.properties() }
        refuseUnless(lacking.isEmpty() || ddl.creates) {
            "The Elasticsearch index [$index] lacks ${lacking.keys.sorted()}, which this version maps within its " +
                "format: start it once with ddl auto, from an account that may change mappings, or add them by hand: " +
                "PUT /$index/_mapping ${propertiesOf(lacking)}"
        }
        return lacking
    }

    /** Adds [properties] to [index]'s mapping in one request, allowed on an index that holds documents. */
    private suspend fun add(index: String, properties: Map<String, String>) {
        val mapping = StringReader(propertiesOf(properties))
        client.indices().putMapping(PutMappingRequest.of { it.index(index).withJson(mapping) }).awaitElasticsearch()
    }

    private fun propertiesOf(properties: Map<String, String>): String =
        properties.entries.joinToString(", ", "{ \"properties\": { ", " } }") { (name, property) ->
            "\"$name\": $property"
        }

    /** This mapping once [properties] are added to it. */
    private fun TypeMapping.with(properties: Map<String, String>): TypeMapping = if (properties.isEmpty()) {
        this
    } else {
        rebuild().apply {
            properties.forEach { (name, property) -> properties(name) { it.withJson(StringReader(property)) } }
        }.build()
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

    /** What [ensure] found of an alias. */
    enum class Ensured {
        /** It is there, in the layout asked for. */
        PRESENT,

        /** It does not exist, which `none` leaves to the caller's operation. */
        MISSING,

        /** It was removed under its owner's record. */
        REMOVED,
    }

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
         * earlier version created lacks them ([lacking]).
         */
        private val ADDED: Map<String, Map<String, String>> = mapOf(
            ElasticsearchEventIndex.KIND to ElasticsearchEventIndex.ADDED,
            ElasticsearchSnapshotIndex.KIND to ElasticsearchSnapshotIndex.ADDED,
        )

        /** The layouts, by their kind, whose definition declares `index.mapping.ignore_malformed` ([checkSettings]). */
        private val IGNORING_MALFORMED = setOf(ElasticsearchEventIndex.KIND, ElasticsearchSnapshotIndex.KIND)

        const val META_INDEX = "wow_index"
        const val META_FORMAT = "wow_format"

        /**
         * The mapping `_meta` key recording the payload fields whose rewrite of earlier documents has not ended yet
         * (#8958), and the one run of it the nodes share (#10755,
         * [me.ahoo.wow.elasticsearch.query.RewriteMeta]): written alongside [META_INDEX] and [META_FORMAT] when a
         * payload field is mapped, and removed once its rewrite ends. [checkLayout] and [ElasticsearchMappingShape]
         * ignore it.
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
                "nothing the log does not. Delete it and $REBUILD: ddl auto then creates [${concreteOf(alias)}] " +
                "behind the alias [$alias]."

        /** Why [alias] is refused when the index of its pair stands without it, and what to do with that index. */
        fun detachedIndex(alias: String): String =
            "The Elasticsearch index [${concreteOf(alias)}] exists without its write alias [$alias], and Wow writes " +
                "only through the alias: a write created the index again after it was deleted, or the alias was " +
                "removed. It holds nothing the log does not. Inspect [${concreteOf(alias)}], delete it and " +
                "$REBUILD, then restart with ddl: auto, which creates it again behind the alias [$alias]."

        /** How an index that was deleted is filled again: not by the generation its checkpoints or record are of. */
        const val REBUILD =
            "rebuild it from the log by raising its generation (the store's sink.generation for an events index, " +
                "snapshot.generation for a snapshot index, query.snapshot.generation for a query copy)"

        private inline fun refuseUnless(holds: Boolean, reason: () -> String) {
            if (!holds) throw ElasticsearchIndexRefusedException(reason())
        }

        /** How long [awaitActive] waits for the primary shards. */
        val ACTIVE_TIMEOUT: Duration = 30.seconds
        private val ACTIVE_FIRST_PAUSE: Duration = 50.milliseconds
        private val ACTIVE_MAX_PAUSE: Duration = 1.seconds

        /**
         * Refuses [settings] of [index], of [kind], unless they hold the one setting a layout declares and relies on:
         * `index.mapping.ignore_malformed` of the events and the snapshots ([IGNORING_MALFORMED]), naming what they
         * hold and the remedy, [concrete] the index to delete. What Elasticsearch fills in or an operator tunes
         * beside it is not compared.
         */
        fun checkSettings(
            index: String,
            kind: String,
            settings: IndexSettings?,
            concrete: String = concreteOf(index),
        ) {
            if (kind !in IGNORING_MALFORMED) return
            val held = settings?.index()?.mapping()?.ignoreMalformed() ?: settings?.mapping()?.ignoreMalformed()
            refuseUnless(held == true) {
                val found = if (held == null) "not set" else "\"$held\""
                "The Elasticsearch index behind [$index] has settings other than this version of Wow declares and " +
                    "relies on: index.mapping.ignore_malformed is $found, where this version declares \"true\". It " +
                    "holds nothing the log does not: delete [$concrete] and $REBUILD; ddl auto then creates it as " +
                    "declared."
            }
        }

        /**
         * Refuses [mapping] of [index] unless it maps every parameter the mappings of [definition] declare as they do
         * ([ElasticsearchMappingShape]), naming each difference and the remedy, [concrete] the index to delete.
         */
        fun checkShape(
            index: String,
            definition: String,
            mapping: TypeMapping,
            concrete: String = concreteOf(index),
        ) {
            val declared = CreateIndexRequest.of { it.index(concrete).withJson(StringReader(definition)) }
                .mappings() ?: return
            val differences = ElasticsearchMappingShape.differences(declared, mapping)
            refuseUnless(differences.isEmpty()) {
                "The Elasticsearch index behind [$index] maps otherwise than this version of Wow declares and relies " +
                    "on: ${differences.joinToString("; ")}. It holds nothing the log does not: delete " +
                    "[$concrete] and $REBUILD; ddl auto then creates it as declared."
            }
        }

        /**
         * Refuses [mapping] of [index] unless it records the layout of [kind] in [format], naming [concrete], the index
         * to delete: the one behind the alias, where the caller read which it is.
         */
        fun checkLayout(
            index: String,
            mapping: TypeMapping,
            kind: String,
            format: Int,
            concrete: String = concreteOf(index),
        ) {
            val meta = mapping.meta()
            val recordedKind = meta[META_INDEX]?.to(String::class.java)
            val recordedFormat = meta[META_FORMAT]?.to(Number::class.java)?.toInt()
            refuseUnless(recordedKind == kind && recordedFormat == format) {
                "The Elasticsearch index [$index] records the layout $recordedKind/$recordedFormat; this version " +
                    "reads $kind/$format. It holds nothing the log does not: delete [$concrete] and $REBUILD; ddl " +
                    "auto then creates it in this version's layout."
            }
        }
    }
}
