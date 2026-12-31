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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.AGGREGATE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.CONTEXT
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.DELETED_REF
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.DOCUMENTS_FILE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.EMPTY_TAGS_REF
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.ExpectedElasticsearchSample
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.FIXED_TIME
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.INDICES_FILE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.LONG_NAME_AGGREGATE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.LONG_NAME_REF
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.LONG_NAME_SCHEMA_DECLARATION
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.LONG_NAME_TYPE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.LONG_REF
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.MINIMAL_REF
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.OPERATOR
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.ORDER_MANIFEST
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.ORDER_REF
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.ORDER_TYPE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.OWNER_SCOPE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.REMOVED_TYPE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.REWRITE_CLAIM
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.SNAPSHOT_SCHEMA_DECLARATION
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.expectedOf
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesIo.dumpDocuments
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesIo.dumpIndices
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesIo.getDocumentWithVersion
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesIo.restoreCluster
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesIo.withIsolatedPrefix
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSink
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSinks
import me.ahoo.wow.elasticsearch.query.ElasticsearchEventQueries
import me.ahoo.wow.elasticsearch.query.ElasticsearchIndexMappingResolver
import me.ahoo.wow.elasticsearch.query.ElasticsearchPayload
import me.ahoo.wow.elasticsearch.query.ElasticsearchRewriteRecords
import me.ahoo.wow.elasticsearch.query.ElasticsearchSnapshotQueries
import me.ahoo.wow.elasticsearch.query.ElasticsearchStateMappings
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.tck.FrozenSamplesSupport
import me.ahoo.wow.tck.FrozenSamplesSupport.UPDATE_PROP
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Persisted sample regression tests for Elasticsearch (#10425):
 * 1. **Writer:** writes records across every Elasticsearch persisted index kind (snapshots, snapshot table registry,
 *    and event streams), runs `Ddl.AUTO` query schema mapping so persisted `state.*` / `events.body.*` mappings
 *    (keyword, prose text, date, integer, decimal, boolean, nested array, flattened map) and deterministic
 *    `_meta.wow_rewrite` are captured into `frozen/<x.Y.0>/`, compares canonicalized raw indices and documents while
 *    pre-release, and stops comparing at `x.Y.0`.
 * 2. **Reader:** for every `frozen/<x.Y.0>/` directory of the current major, restores concrete indices, write aliases,
 *    mappings (`_meta` `wow_index`/`wow_format`/`wow_rewrite`), settings, and raw documents into an isolated index
 *    prefix, verifies `removed = true` under `Ddl.NONE` before `Ddl.AUTO` runs, proves frozen `access_version`/
 *    `access_as_of_epoch` resist stale rewrites and stamps, runs `Ddl.AUTO` upgrade & zero-drift mapping management,
 *    reads every port (including `loadAll`, `pending` tags, `newest`, cut-and-hashed >63-char index names), executes
 *    access-restricted (`access_present` + `access_null`) and payload-filtered queries, and verifies post-read writes.
 */
class ElasticsearchFrozenSamplesTest {
    @Test
    fun `current minor's frozen directory exists and matches raw Elasticsearch indices and documents while pre-release`(): Unit =
        runBlocking {
            val release = FrozenSamplesSupport.currentProjectRelease()
            val update = System.getProperty(UPDATE_PROP) == "true"
            val captured = captureCurrentCluster(release.minorDirectory)
            FrozenSamplesSupport.verifyOrUpdateReleaseDirectory(
                GOLDEN_DIR,
                release,
                mapOf(INDICES_FILE to captured.indicesJson, DOCUMENTS_FILE to captured.documentsJson),
                update,
                "Elasticsearch",
            )
        }

    @Test
    fun `every frozen release directory loads into an isolated prefix, upgrades under auto, reads every port and queries documents`(): Unit =
        runBlocking {
            val current = FrozenSamplesSupport.currentProjectRelease()
            val directories = FrozenSamplesSupport.versionedDirectories(GOLDEN_DIR, current.major)
            directories.assert().describedAs("Versioned frozen sample directories under $GOLDEN_DIR").isNotEmpty()
            directories.forEach { directory ->
                verifyFrozenDirectory(directory)
            }
        }

    private data class CapturedSample(val indicesJson: String, val documentsJson: String)

    private suspend fun captureCurrentCluster(release: String): CapturedSample =
        withIsolatedPrefix("frozen_write") { prefix ->
            val expected = expectedOf(release)
            val store = openStore(prefix, Ddl.AUTO)
            writeAllIndices(prefix, store, expected)
            val indicesJson = WowJson.mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(dumpIndices(ElasticsearchFixture.restClient, prefix)) + "\n"
            val documentsJson = WowJson.mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(dumpDocuments(ElasticsearchFixture.restClient, prefix)) + "\n"
            CapturedSample(indicesJson, documentsJson)
        }

    private suspend fun writeAllIndices(
        prefix: String,
        store: ElasticsearchStore,
        expected: ExpectedElasticsearchSample,
    ) {
        val names = ElasticsearchNames(prefix)
        val snapshots = ElasticsearchFixture.snapshots(AggregateType(CONTEXT, AGGREGATE), store)
        snapshots.prepare(AggregateType(CONTEXT, LONG_NAME_AGGREGATE))
        val sink = ElasticsearchEventSinks.of(store).sinkOf(CONTEXT, AGGREGATE)
        sink.prepare()

        // Persist full state.* and events.body.* mappings under Ddl.AUTO and settle their rewrites cleanly.
        val resolver = ElasticsearchIndexMappingResolver(ElasticsearchFixture.client)
        val snapNone = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, names, Ddl.NONE)
        val eventNone = ElasticsearchEventQueries(ElasticsearchFixture.client, names, Ddl.NONE)
        mapAndSettle(
            names.snapshots(CONTEXT, AGGREGATE),
            QueryIndexPlan.of(snapshotSchema(snapNone, ORDER_TYPE, SNAPSHOT_SCHEMA_DECLARATION), emptyList()).logical,
            ElasticsearchPayload.Root(SnapshotFields.STATE),
            ElasticsearchPayload.Access(SnapshotFields.ACCESS),
        )
        mapAndSettle(
            names.snapshots(CONTEXT, LONG_NAME_AGGREGATE),
            QueryIndexPlan.of(snapshotSchema(snapNone, LONG_NAME_TYPE, LONG_NAME_SCHEMA_DECLARATION), emptyList())
                .logical,
            ElasticsearchPayload.Root(SnapshotFields.STATE),
            ElasticsearchPayload.Access(SnapshotFields.ACCESS),
        )
        mapAndSettle(
            names.events(CONTEXT, AGGREGATE),
            QueryIndexPlan.of(eventSchema(eventNone), emptyList()).logical,
            ElasticsearchPayload.EventBodies,
            ElasticsearchPayload.Access(EventStreamFields.ACCESS),
        )

        snapshots.save(expected.activeSnapshot).written.assert().isTrue()
        snapshots.markStale(ORDER_REF).assert().isTrue()
        snapshots.save(expected.deletedSnapshot).written.assert().isTrue()
        snapshots.save(expected.minimalSnapshot).written.assert().isTrue()
        snapshots.save(expected.emptyTagsSnapshot).written.assert().isTrue()
        snapshots.save(expected.longIdSnapshot).written.assert().isTrue()
        snapshots.rebuilds.replace(ORDER_TYPE, null, expected.snapshotTable).assert().isTrue()
        snapshots.rebuilds.replace(REMOVED_TYPE, null, expected.removedSnapshotTable).assert().isTrue()

        // Exercise >63-char cut-and-hash index name alongside a deterministic _meta.wow_rewrite entry.
        snapshots.save(expected.longNameSnapshot).written.assert().isTrue()
        snapshots.rebuilds.replace(LONG_NAME_TYPE, null, expected.longNameSnapshotTable).assert().isTrue()
        val longNameIndex = names.snapshots(CONTEXT, LONG_NAME_AGGREGATE)
        val rewriteRecords = ElasticsearchRewriteRecords(
            ElasticsearchFixture.client,
            resolver,
            rewritten = listOf("state."),
        )
        rewriteRecords.owe(longNameIndex, listOf("state.item"))
        rewriteRecords.change(longNameIndex) { it.claimed(REWRITE_CLAIM) }

        sink.write(expected.orderEventStreams)
        sink.write(listOf(expected.emptyTagsEventStream, expected.minimalEventStream, expected.longIdEventStream))
    }

    private suspend fun verifyFrozenDirectory(directory: Path) {
        val release = directory.name
        val expected = expectedOf(release)
        val indices = WowJson.mapper.readTree(directory.resolve(INDICES_FILE).readText())
        val documents = WowJson.mapper.readTree(directory.resolve(DOCUMENTS_FILE).readText())

        withIsolatedPrefix("frozen_read") { prefix ->
            restoreCluster(ElasticsearchFixture.restClient, prefix, indices, documents)
            val names = ElasticsearchNames(prefix)

            // Verify removed=true under Ddl.NONE before Ddl.AUTO runs so removed-index checks cannot mask drift.
            val readOnlySnapshots = openStore(prefix, Ddl.NONE).snapshots(CONTEXT) as ElasticsearchSnapshotStore
            readOnlySnapshots.rebuilds.table(REMOVED_TYPE).assert()
                .describedAs("$release removed snapshot table under Ddl.NONE")
                .isEqualTo(expected.removedSnapshotTable)

            // Verify frozen _meta.wow_rewrite on the cut-and-hashed long-name index before any AUTO rewrite runs.
            val longNameMapping = ElasticsearchIndexMappingResolver(ElasticsearchFixture.client)
                .refresh(names.snapshots(CONTEXT, LONG_NAME_AGGREGATE))
            longNameMapping.rewriteMeta.assert()
                .describedAs("$release frozen _meta.wow_rewrite")
                .isEqualTo(expected.expectedRewriteMeta)

            val store = openStore(prefix, Ddl.AUTO)
            val snapshots = ElasticsearchFixture.snapshots(AggregateType(CONTEXT, AGGREGATE), store)
            snapshots.prepare(AggregateType(CONTEXT, LONG_NAME_AGGREGATE))
            val sink = ElasticsearchEventSinks.of(store).sinkOf(CONTEXT, AGGREGATE)
            sink.prepare()

            verifyEventAccessStampsPreserved(release, names, sink, expected)
            verifySnapshots(release, snapshots, expected)
            verifySnapshotQueries(release, names, expected)
            verifyEventQueries(release, names, expected)
            verifyPostReadWrites(release, names, snapshots, sink, expected)
        }
    }

    private suspend fun verifyEventAccessStampsPreserved(
        release: String,
        names: ElasticsearchNames,
        sink: ElasticsearchEventSink,
        expected: ExpectedElasticsearchSample,
    ) {
        val eventsIndex = names.events(CONTEXT, AGGREGATE)
        val docId = ElasticsearchNames.streamId(ORDER_REF, 1)
        val (versionBefore, _) = getDocumentWithVersion(ElasticsearchFixture.restClient, eventsIndex, docId)

        // Re-writing frozen v1 alone with older v1 access must preserve frozen access_version=2 & access_as_of_epoch=1.
        sink.write(listOf(expected.orderEventStreams.first()))
        val (versionAfter, sourceAfter) = getDocumentWithVersion(ElasticsearchFixture.restClient, eventsIndex, docId)
        versionAfter.assert().describedAs("$release frozen ord-1@1 _version unchanged").isEqualTo(versionBefore)
        sourceAfter.path("access_version").asInt().assert().isEqualTo(2)
        sourceAfter.path("access_as_of_epoch").asInt().assert().isEqualTo(1)
        sourceAfter.path("access").path("tags").iterator().asSequence().map { it.asString() }.toList()
            .assert().containsExactly("vip")

        // Stamping with same (asOf=2, epoch=1) or same asOf=2 with lower epoch=0 (even with different access) must skip.
        val currentAccess = checkNotNull(expected.orderEventStreams.last().access)
        val staleAccess = currentAccess + ("region" to "stale")
        sink.stamp(AccessStamp(ORDER_REF, currentAccess, asOf = 2, epoch = 1, from = 1, until = 2)).assert()
            .describedAs("$release same-version stamp is a no-op").isEqualTo(0)
        sink.stamp(AccessStamp(ORDER_REF, staleAccess, asOf = 2, epoch = 0, from = 1, until = 2)).assert()
            .describedAs("$release lower-epoch stamp is a no-op").isEqualTo(0)
    }

    private suspend fun verifySnapshots(
        release: String,
        snapshots: ElasticsearchSnapshotStore,
        expected: ExpectedElasticsearchSample,
    ) {
        val expectedActive = expected.activeSnapshot.copyWith(staleVersion = expected.activeSnapshot.version)
        checkNotNull(snapshots.load(ORDER_REF)).assert()
            .describedAs("$release active snapshot").isEqualTo(expectedActive)
        checkNotNull(snapshots.load(DELETED_REF)).assert()
            .describedAs("$release deleted snapshot").isEqualTo(expected.deletedSnapshot)
        checkNotNull(snapshots.load(MINIMAL_REF)).assert()
            .describedAs("$release minimal snapshot").isEqualTo(expected.minimalSnapshot)
        checkNotNull(snapshots.load(EMPTY_TAGS_REF)).assert()
            .describedAs("$release empty-tags snapshot").isEqualTo(expected.emptyTagsSnapshot)
        checkNotNull(snapshots.load(LONG_REF)).assert()
            .describedAs("$release long-id snapshot").isEqualTo(expected.longIdSnapshot)
        checkNotNull(snapshots.load(LONG_NAME_REF)).assert()
            .describedAs("$release long-name snapshot").isEqualTo(expected.longNameSnapshot)

        val expectedBatch = mapOf(
            ORDER_REF to expectedActive,
            DELETED_REF to expected.deletedSnapshot,
            MINIMAL_REF to expected.minimalSnapshot,
            EMPTY_TAGS_REF to expected.emptyTagsSnapshot,
            LONG_REF to expected.longIdSnapshot,
        )
        snapshots.loadAll(expectedBatch.keys).assert()
            .describedAs("$release loadAll values").isEqualTo(expectedBatch)

        snapshots.rebuilds.table(ORDER_TYPE).assert()
            .describedAs("$release snapshot table").isEqualTo(expected.snapshotTable)
        snapshots.rebuilds.table(REMOVED_TYPE).assert()
            .describedAs("$release removed snapshot table").isEqualTo(expected.removedSnapshotTable)
        snapshots.rebuilds.table(LONG_NAME_TYPE).assert()
            .describedAs("$release long-name snapshot table").isEqualTo(expected.longNameSnapshotTable)

        snapshots.rebuilds.newest(ORDER_TYPE).assert()
            .describedAs("$release newest snapshot")
            .isEqualTo(SnapshotNewest.Found.of(expected.longIdSnapshot))

        val pending = snapshots.rebuilds.pending(ORDER_TYPE, epoch = expected.snapshotTable.epoch, limit = 10)
        pending.associate { it.ref to it.tag }.assert().describedAs("$release pending tags").isEqualTo(
            mapOf(
                ORDER_REF to SnapshotTag.of(
                    version = 2,
                    epoch = 3,
                    schemaFingerprint = "fp-order-v1",
                    staleVersion = 2,
                ),
                MINIMAL_REF to SnapshotTag.of(
                    version = 1,
                    epoch = 0,
                    schemaFingerprint = "fp-order-v1",
                    staleVersion = null,
                ),
            ),
        )
    }

    private suspend fun verifySnapshotQueries(
        release: String,
        names: ElasticsearchNames,
        expected: ExpectedElasticsearchSample,
    ) {
        val snapQueries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, names, indexDdl = Ddl.AUTO)
        val snapBinding = snapQueries.binding(ORDER_TYPE)
        val noneSnapQueries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, names, Ddl.NONE)
        val snapPlan = QueryIndexPlan.of(
            snapshotSchema(noneSnapQueries, ORDER_TYPE, SNAPSHOT_SCHEMA_DECLARATION),
            emptyList(),
        )
        // Frozen state.* mappings must already match with zero created/missing/invalid fields.
        val report = snapQueries.indexes.manage(ORDER_TYPE, snapPlan)
        report.created.assert().describedAs("$release snapshot mapping created").isEmpty()
        report.missing.assert().describedAs("$release snapshot mapping missing").isEmpty()
        report.invalid.assert().describedAs("$release snapshot mapping invalid").isEmpty()
        val snapSchema = snapshotSchema(snapQueries, ORDER_TYPE, SNAPSHOT_SCHEMA_DECLARATION)

        val activeFilter = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                EqualFilter(QueryField("access.region"), WowJson.mapper.valueToTree("eu")),
                ContainsAllFilter(QueryField("access.tags"), listOf(WowJson.mapper.valueToTree("vip"))),
                EqualFilter(QueryField("access.rank"), WowJson.mapper.valueToTree(4_200_000_000L)),
                EqualFilter(QueryField("access.vip"), WowJson.mapper.valueToTree(true)),
                ExistsFilter(QueryField("access.nullableAttr")),
                IsNullFilter(QueryField("access.nullableAttr")),
                EqualFilter(QueryField("state.item"), WowJson.mapper.valueToTree("Widget")),
                EqualFilter(QueryField("state.day"), WowJson.mapper.valueToTree("2025-10-20")),
                EqualFilter(QueryField("state.labels.tier"), WowJson.mapper.valueToTree("gold")),
                ElementMatchFilter(
                    QueryField("state.lines"),
                    EqualFilter(QueryField("sku"), WowJson.mapper.valueToTree("SKU-1")),
                ),
            ),
        )
        val activeSnap = snapBinding.backend.list(
            QueryAdmission.Trusted.list(ListQuery(activeFilter), snapSchema),
        ).toList().single()
        WowJson.mapper.readTree(WowJson.mapper.writeValueAsString(activeSnap)).assert()
            .describedAs("$release full snapshot query record")
            .isEqualTo(WowJson.mapper.readTree(expected.expectedActiveSnapshotQuery))

        verifySnapshotAccessPresence(release, snapBinding.backend, snapSchema)

        val minimalSnap = snapBinding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    AndFilter(
                        listOf(
                            TenantIdFilter("t1"),
                            EqualFilter(QueryField("aggregateId"), WowJson.mapper.valueToTree(MINIMAL_REF.id)),
                        ),
                    ),
                ),
                snapSchema,
            ),
        ).toList().single()
        WowJson.mapper.readTree(WowJson.mapper.writeValueAsString(minimalSnap)).assert()
            .describedAs("$release minimal snapshot query record")
            .isEqualTo(WowJson.mapper.readTree(expected.expectedMinimalSnapshotQuery))
    }

    private suspend fun verifySnapshotAccessPresence(
        release: String,
        backend: me.ahoo.wow.query.backend.QueryBackend,
        schema: QueryModelSchema,
    ) {
        // Exercise access_present independently of access_null: IsNotNull, Exists, NotEqual, and IsEmpty.
        val isNotNull = AndFilter(listOf(TenantIdFilter("t1"), IsNotNullFilter(QueryField("access.region"))))
        listIds(backend, schema, isNotNull).assert()
            .describedAs("$release snapshot IsNotNull(access.region)")
            .containsExactlyInAnyOrder(ORDER_REF.id, EMPTY_TAGS_REF.id)
        val exists = AndFilter(listOf(TenantIdFilter("t1"), ExistsFilter(QueryField("access.region"))))
        listIds(backend, schema, exists).assert()
            .describedAs("$release snapshot Exists(access.region)")
            .containsExactlyInAnyOrder(ORDER_REF.id, EMPTY_TAGS_REF.id)
        val notEqual = AndFilter(
            listOf(TenantIdFilter("t1"), NotEqualFilter(QueryField("access.region"), WowJson.mapper.valueToTree("eu"))),
        )
        listIds(backend, schema, notEqual).assert()
            .describedAs("$release snapshot NotEqual(access.region, eu)")
            .containsExactlyInAnyOrder(DELETED_REF.id, EMPTY_TAGS_REF.id, MINIMAL_REF.id)
        val presentNotEqual = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                IsNotNullFilter(QueryField("access.region")),
                NotEqualFilter(QueryField("access.region"), WowJson.mapper.valueToTree("eu")),
            ),
        )
        listIds(backend, schema, presentNotEqual).assert()
            .describedAs("$release snapshot IsNotNull + NotEqual(access.region, eu)")
            .containsExactly(EMPTY_TAGS_REF.id)
        val isEmpty = AndFilter(listOf(TenantIdFilter("t1"), IsEmptyFilter(QueryField("access.tags"))))
        listIds(backend, schema, isEmpty).assert()
            .describedAs("$release snapshot IsEmpty(access.tags)")
            .containsExactly(EMPTY_TAGS_REF.id)
    }

    private suspend fun verifyEventQueries(
        release: String,
        names: ElasticsearchNames,
        expected: ExpectedElasticsearchSample,
    ) {
        val eventQueries = ElasticsearchEventQueries(ElasticsearchFixture.client, names, indexDdl = Ddl.AUTO)
        val eventBinding = eventQueries.binding(ORDER_TYPE)
        val eventPlan = QueryIndexPlan.of(
            eventSchema(ElasticsearchEventQueries(ElasticsearchFixture.client, names, Ddl.NONE)),
            emptyList(),
        )
        val eventMappings = ElasticsearchStateMappings(
            ElasticsearchFixture.client,
            ElasticsearchIndexMappingResolver(ElasticsearchFixture.client),
            ElasticsearchPayload.EventBodies,
            ElasticsearchPayload.Access(EventStreamFields.ACCESS),
        )
        val report = eventMappings.manage(names.events(CONTEXT, AGGREGATE), eventPlan.logical, create = false)
        report.created.assert().describedAs("$release events mapping created").isEmpty()
        report.missing.assert().describedAs("$release events mapping missing").isEmpty()
        report.invalid.assert().describedAs("$release events mapping invalid").isEmpty()
        val eventSchema = eventSchema(eventQueries)

        val eventFilter = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                EqualFilter(QueryField("access.owner"), WowJson.mapper.valueToTree("u-owner")),
                EqualFilter(QueryField("access.region"), WowJson.mapper.valueToTree("eu")),
                ContainsAllFilter(QueryField("access.tags"), listOf(WowJson.mapper.valueToTree("vip"))),
                StartsWithFilter(QueryField("access.region"), "e"),
                EqualFilter(QueryField("access.rank"), WowJson.mapper.valueToTree(4_200_000_000L)),
                EqualFilter(QueryField("access.vip"), WowJson.mapper.valueToTree(true)),
                ExistsFilter(QueryField("access.nullableAttr")),
                IsNullFilter(QueryField("access.nullableAttr")),
            ),
        )
        val orderEvents = eventBinding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(eventFilter, sort = listOf(Sort(QueryField("version"), Sort.Direction.ASC))),
                eventSchema,
            ),
        ).toList()
        orderEvents.map { WowJson.mapper.readTree(WowJson.mapper.writeValueAsString(it)) }.assert()
            .describedAs("$release full event query records")
            .isEqualTo(expected.expectedOrderEventsQuery.map { WowJson.mapper.readTree(it) })

        verifyEventBodyAndPresenceQueries(release, eventBinding.backend, eventSchema, expected)
    }

    private suspend fun verifyEventBodyAndPresenceQueries(
        release: String,
        backend: me.ahoo.wow.query.backend.QueryBackend,
        eventSchema: QueryModelSchema,
        expected: ExpectedElasticsearchSample,
    ) {
        // Filter on frozen events.body.* mapped fields (keyword, date, flattened map).
        val bodyFilter = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                ElementMatchFilter(
                    QueryField("events"),
                    AndFilter(
                        listOf(
                            EqualFilter(QueryField("body.item"), WowJson.mapper.valueToTree("Widget")),
                            EqualFilter(QueryField("body.day"), WowJson.mapper.valueToTree("2025-10-20")),
                            EqualFilter(QueryField("body.labels.tier"), WowJson.mapper.valueToTree("gold")),
                        ),
                    ),
                ),
            ),
        )
        backend.list(QueryAdmission.Trusted.list(ListQuery(bodyFilter), eventSchema)).toList()
            .map { it.path("version").asInt() }.assert().containsExactly(1)

        // Exercise access_present on events independently of access_null, plus access presence vs unstamped ord-min.
        val isNotNull = AndFilter(listOf(TenantIdFilter("t1"), IsNotNullFilter(QueryField("access.region"))))
        listIds(backend, eventSchema, isNotNull).assert()
            .describedAs("$release events IsNotNull(access.region)")
            .containsExactlyInAnyOrder(ORDER_REF.id, ORDER_REF.id, EMPTY_TAGS_REF.id)
        val exists = AndFilter(listOf(TenantIdFilter("t1"), ExistsFilter(QueryField("access.region"))))
        listIds(backend, eventSchema, exists).assert()
            .describedAs("$release events Exists(access.region)")
            .containsExactlyInAnyOrder(ORDER_REF.id, ORDER_REF.id, EMPTY_TAGS_REF.id)
        val notEqual = AndFilter(
            listOf(TenantIdFilter("t1"), NotEqualFilter(QueryField("access.region"), WowJson.mapper.valueToTree("eu"))),
        )
        listIds(backend, eventSchema, notEqual).assert()
            .describedAs("$release events NotEqual(access.region, eu)")
            .containsExactlyInAnyOrder(EMPTY_TAGS_REF.id, MINIMAL_REF.id)
        val isEmpty = AndFilter(listOf(TenantIdFilter("t1"), IsEmptyFilter(QueryField("access.tags"))))
        listIds(backend, eventSchema, isEmpty).assert()
            .describedAs("$release events IsEmpty(access.tags)")
            .containsExactly(EMPTY_TAGS_REF.id)
        val hasAccess = AndFilter(listOf(TenantIdFilter("t1"), IsNotNullFilter(QueryField("access"))))
        listIds(backend, eventSchema, hasAccess).assert()
            .describedAs("$release events IsNotNull(access) excludes unstamped ord-min")
            .containsExactlyInAnyOrder(ORDER_REF.id, ORDER_REF.id, EMPTY_TAGS_REF.id)

        val minimalEvent = singleByRef(backend, eventSchema, MINIMAL_REF)
        WowJson.mapper.readTree(WowJson.mapper.writeValueAsString(minimalEvent)).assert()
            .describedAs("$release minimal event query record")
            .isEqualTo(WowJson.mapper.readTree(expected.expectedMinimalEventQuery))

        val longIdEvent = singleByRef(backend, eventSchema, LONG_REF)
        WowJson.mapper.readTree(WowJson.mapper.writeValueAsString(longIdEvent)).assert()
            .describedAs("$release long-id event query record")
            .isEqualTo(WowJson.mapper.readTree(expected.expectedLongIdEventQuery))
    }

    private suspend fun singleByRef(
        backend: me.ahoo.wow.query.backend.QueryBackend,
        schema: QueryModelSchema,
        ref: me.ahoo.wow.api.aggregate.AggregateRef,
    ) = backend.list(
        QueryAdmission.Trusted.list(
            ListQuery(
                AndFilter(
                    listOf(
                        TenantIdFilter(ref.tenantId),
                        EqualFilter(QueryField("aggregateId"), WowJson.mapper.valueToTree(ref.id)),
                    ),
                ),
            ),
            schema,
        ),
    ).toList().single()

    private suspend fun verifyPostReadWrites(
        release: String,
        names: ElasticsearchNames,
        snapshots: ElasticsearchSnapshotStore,
        sink: ElasticsearchEventSink,
        expected: ExpectedElasticsearchSample,
    ) {
        val v3Snap = expected.activeSnapshot.copyWith(
            version = 3,
            state = """{"item":"Widget","total":19.50,"paid":19.50,"note":"shipped"}""",
            lastEventTime = FIXED_TIME + 5_000L,
        )
        snapshots.save(v3Snap).written.assert().describedAs("$release post-read snapshot save").isTrue()
        checkNotNull(snapshots.load(ORDER_REF)).assert()
            .describedAs("$release post-read snapshot v3").isEqualTo(v3Snap)

        val v3Event = StateEventRecord.of(
            ref = ORDER_REF,
            version = 3,
            commandId = "cmd-3",
            requestId = "req-3",
            commandType = "$CONTEXT.$AGGREGATE.Ship",
            commitTime = FIXED_TIME + 5_000L,
            events = listOf(StateEventPayload.ofText("shop.order.Paid", 1, """{"amount":0.00,"note":"shipped"}""")),
            scope = OWNER_SCOPE,
            operator = OPERATOR,
            access = expected.orderEventStreams.last().access,
            accessVersion = 3,
            accessEpoch = 1,
            appendId = "append-3",
        )
        // Re-writing frozen v1 and bounded LONG_REF alongside new v3 verifies 409 idempotency on both id formats.
        sink.write(listOf(expected.orderEventStreams.first(), expected.longIdEventStream, v3Event))
        ElasticsearchFixture.client.indices().refresh { it.index(names.events(CONTEXT, AGGREGATE)) }.await()

        val eventQueries = ElasticsearchEventQueries(ElasticsearchFixture.client, names, indexDdl = Ddl.AUTO)
        val eventBinding = eventQueries.binding(ORDER_TYPE)
        val eventSchema = eventSchema(eventQueries)
        val versions = eventBinding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    AndFilter(
                        listOf(
                            TenantIdFilter("t1"),
                            EqualFilter(QueryField("aggregateId"), WowJson.mapper.valueToTree(ORDER_REF.id)),
                        ),
                    ),
                    sort = listOf(Sort(QueryField("version"), Sort.Direction.ASC)),
                ),
                eventSchema,
            ),
        ).toList().map { it.path("version").asInt() }
        versions.assert().describedAs("$release post-read event versions").containsExactly(1, 2, 3)

        val longIdDocs = eventBinding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    AndFilter(
                        listOf(
                            TenantIdFilter(LONG_REF.tenantId),
                            EqualFilter(QueryField("aggregateId"), WowJson.mapper.valueToTree(LONG_REF.id)),
                        ),
                    ),
                ),
                eventSchema,
            ),
        ).toList()
        longIdDocs.size.assert().describedAs("$release bounded long-id stream not duplicated").isEqualTo(1)
    }

    private suspend fun listIds(
        backend: me.ahoo.wow.query.backend.QueryBackend,
        schema: QueryModelSchema,
        filter: me.ahoo.wow.api.query.FilterExpression,
    ): List<String> = backend.list(QueryAdmission.Trusted.list(ListQuery(filter), schema)).toList()
        .map { it.path("aggregateId").asString() }

    private suspend fun snapshotSchema(
        queries: ElasticsearchSnapshotQueries,
        type: me.ahoo.wow.api.aggregate.AggregateType,
        declaration: QuerySchemaDeclaration,
    ): QueryModelSchema {
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        return DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))),
            queries.binding(type).storage,
        ).schema()
    }

    private suspend fun eventSchema(queries: ElasticsearchEventQueries): QueryModelSchema =
        QueryModelCompiler.of(events = EventsQuerySchemas(ORDER_MANIFEST))
            .compile(QuerySchemaContext(QueryModelRef.Events(ORDER_TYPE)), queries.binding(ORDER_TYPE).storage)
            .schema()

    private suspend fun mapAndSettle(
        index: String,
        logical: me.ahoo.wow.query.schema.LogicalQuerySchema,
        vararg payloads: ElasticsearchPayload,
    ) {
        val time = TestTimeSource()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val mappings = ElasticsearchStateMappings(
                ElasticsearchFixture.client,
                ElasticsearchIndexMappingResolver(ElasticsearchFixture.client),
                *payloads,
                timeSource = time,
                rewritePause = {},
                rewriteScope = scope,
            )
            mappings.manage(index, logical, create = true)
            repeat(MAX_SETTLE_LOOKS) {
                if (!mappings.owes(index)) return
                time += 10.seconds
                mappings.follow(index)?.join()
                delay(SETTLE_PAUSE)
            }
            mappings.owes(index).assert().describedAs("rewrite settled for $index").isFalse()
        } finally {
            scope.cancel()
        }
    }

    private fun openStore(prefix: String, ddl: Ddl): ElasticsearchStore =
        ElasticsearchStoreProvider().open(
            ElasticsearchFixture.config(
                ddl = ddl,
                options = mapOf(
                    ElasticsearchStoreProvider.REFRESH.key to "immediate",
                    ElasticsearchStoreProvider.INDEX_PREFIX.key to prefix,
                ),
            ),
        ) as ElasticsearchStore

    private companion object {
        val GOLDEN_DIR: Path = Path.of("src/integrationTest/resources/frozen")
        const val MAX_SETTLE_LOOKS = 50
        val SETTLE_PAUSE = 100.milliseconds
    }
}
