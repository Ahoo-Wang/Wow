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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.AGGREGATE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.CONTEXT
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.DELETED_REF
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.DOCUMENTS_FILE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.ExpectedElasticsearchSample
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.FIXED_TIME
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.INDICES_FILE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.LONG_REF
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.MINIMAL_REF
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.OPERATOR
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.ORDER_MANIFEST
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.ORDER_REF
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.ORDER_TYPE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.OWNER_SCOPE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.REMOVED_TYPE
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.SNAPSHOT_SCHEMA_DECLARATION
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesFixture.expectedOf
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesIo.dumpDocuments
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesIo.dumpIndices
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesIo.restoreCluster
import me.ahoo.wow.elasticsearch.ElasticsearchFrozenSamplesIo.withIsolatedPrefix
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSink
import me.ahoo.wow.elasticsearch.events.ElasticsearchEventSinks
import me.ahoo.wow.elasticsearch.query.ElasticsearchEventQueries
import me.ahoo.wow.elasticsearch.query.ElasticsearchSnapshotQueries
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotTables
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.tck.FrozenSamplesSupport
import me.ahoo.wow.tck.FrozenSamplesSupport.UPDATE_PROP
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Persisted sample regression tests for Elasticsearch (#10425):
 * 1. **Writer:** writes records across every Elasticsearch persisted index kind (snapshots, snapshot table registry,
 *    and event streams — including active/deleted/minimal/bounded-id snapshots, active/removed table records, stamped
 *    access attributes with `access_present`/`access_null`, all 3 `ScheduleRule` kinds + `Misfire.CATCH_UP`, and
 *    `Long > 2^53` payloads), checks `frozen/<x.Y.0>/` exists, compares canonicalized raw index definitions and
 *    documents while pre-release, and stops comparing at `x.Y.0`.
 * 2. **Reader:** for every `frozen/<x.Y.0>/` directory of the current major, restores concrete indices, write aliases,
 *    mappings (`_meta` `wow_index`/`wow_format`), settings, and raw documents into an isolated index prefix, verifies
 *    `removed = true` under `Ddl.NONE` before `Ddl.AUTO` runs, upgrades indices under `Ddl.AUTO`, reads every port and
 *    executes full access-restricted snapshot and event queries, and verifies post-read writes against the restored
 *    indices.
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
            writeAllIndices(store, expected)
            val indicesJson = WowJson.mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(dumpIndices(ElasticsearchFixture.restClient, prefix)) + "\n"
            val documentsJson = WowJson.mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(dumpDocuments(ElasticsearchFixture.restClient, prefix)) + "\n"
            CapturedSample(indicesJson, documentsJson)
        }

    private suspend fun writeAllIndices(store: ElasticsearchStore, expected: ExpectedElasticsearchSample) {
        val snapshots = store.snapshots(CONTEXT) as ElasticsearchSnapshotStore
        snapshots.createIndex(AGGREGATE)
        snapshots.save(expected.activeSnapshot).written.assert().isTrue()
        snapshots.markStale(ORDER_REF).assert().isTrue()
        snapshots.save(expected.deletedSnapshot).written.assert().isTrue()
        snapshots.save(expected.minimalSnapshot).written.assert().isTrue()
        snapshots.save(expected.longIdSnapshot).written.assert().isTrue()
        snapshots.rebuilds.replace(ORDER_TYPE, null, expected.snapshotTable).assert().isTrue()
        snapshots.rebuilds.replace(REMOVED_TYPE, null, expected.removedSnapshotTable).assert().isTrue()

        val sink = ElasticsearchEventSinks.of(store).sinkOf(CONTEXT, AGGREGATE)
        sink.prepare()
        sink.write(expected.orderEventStreams)
        sink.write(listOf(expected.minimalEventStream, expected.longIdEventStream))
    }

    private suspend fun verifyFrozenDirectory(directory: Path) {
        val release = directory.name
        val expected = expectedOf(release)
        val indices = WowJson.mapper.readTree(directory.resolve(INDICES_FILE).readText())
        val documents = WowJson.mapper.readTree(directory.resolve(DOCUMENTS_FILE).readText())

        withIsolatedPrefix("frozen_read") { prefix ->
            restoreCluster(ElasticsearchFixture.restClient, prefix, indices, documents)
            val names = ElasticsearchNames(prefix)

            // Verify removed=true under Ddl.NONE before Ddl.AUTO runs so removed-index self-repair cannot hide drift.
            val readOnlySnapshots = openStore(prefix, Ddl.NONE).snapshots(CONTEXT) as ElasticsearchSnapshotStore
            readOnlySnapshots.rebuilds.table(REMOVED_TYPE).assert()
                .describedAs("$release removed snapshot table under Ddl.NONE")
                .isEqualTo(expected.removedSnapshotTable)
            ElasticsearchSnapshotTables.removedUnder(ElasticsearchFixture.client, names, CONTEXT, REMOVED_TYPE.name)
                .assert().describedAs("$release removedUnder").isTrue()

            val store = openStore(prefix, Ddl.AUTO)
            val snapshots = store.snapshots(CONTEXT) as ElasticsearchSnapshotStore
            snapshots.createIndex(AGGREGATE)
            val sink = ElasticsearchEventSinks.of(store).sinkOf(CONTEXT, AGGREGATE)
            sink.prepare()

            verifySnapshots(release, snapshots, expected)
            verifySnapshotQueries(release, names, expected)
            verifyEventQueries(release, names, expected)
            verifyPostReadWrites(release, names, snapshots, sink, expected)
        }
    }

    private suspend fun verifySnapshots(
        release: String,
        snapshots: ElasticsearchSnapshotStore,
        expected: ExpectedElasticsearchSample,
    ) {
        val expectedActive = expected.activeSnapshot.copyWith(staleVersion = expected.activeSnapshot.version)
        assertSnapshotEquals("$release active snapshot", checkNotNull(snapshots.load(ORDER_REF)), expectedActive)
        assertSnapshotEquals(
            "$release deleted snapshot",
            checkNotNull(snapshots.load(DELETED_REF)),
            expected.deletedSnapshot,
        )
        assertSnapshotEquals(
            "$release minimal snapshot",
            checkNotNull(snapshots.load(MINIMAL_REF)),
            expected.minimalSnapshot,
        )
        assertSnapshotEquals(
            "$release long-id snapshot",
            checkNotNull(snapshots.load(LONG_REF)),
            expected.longIdSnapshot,
        )

        val batch = snapshots.loadAll(listOf(ORDER_REF, DELETED_REF, MINIMAL_REF, LONG_REF))
        batch.keys.assert().containsExactlyInAnyOrder(ORDER_REF, DELETED_REF, MINIMAL_REF, LONG_REF)

        snapshots.rebuilds.table(ORDER_TYPE).assert()
            .describedAs("$release snapshot table").isEqualTo(expected.snapshotTable)
        snapshots.rebuilds.table(REMOVED_TYPE).assert()
            .describedAs("$release removed snapshot table").isEqualTo(expected.removedSnapshotTable)

        val pending = snapshots.rebuilds.pending(ORDER_TYPE, epoch = expected.snapshotTable.epoch, limit = 10)
        pending.map { it.ref }.assert().containsExactlyInAnyOrder(ORDER_REF, MINIMAL_REF)
        pending.first { it.ref == ORDER_REF }.tag.staleVersion.assert().isEqualTo(expected.activeSnapshot.version)
    }

    private suspend fun verifySnapshotQueries(
        release: String,
        names: ElasticsearchNames,
        expected: ExpectedElasticsearchSample,
    ) {
        val snapQueries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, names, indexDdl = Ddl.AUTO)
        val snapBinding = snapQueries.binding(ORDER_TYPE)
        val snapContext = QuerySchemaContext(ORDER_TYPE, QueryModel.SNAPSHOT)
        val snapSchema = DefaultQueryModelSchemaProvider(
            snapContext,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(snapContext, SNAPSHOT_SCHEMA_DECLARATION)))),
            snapBinding.storage,
        ).schema()
        val snapFilter = AndFilter(
            listOf(
                TenantIdFilter("t1"),
                EqualFilter(QueryField("access.region"), WowJson.mapper.valueToTree("eu")),
                ContainsAllFilter(QueryField("access.tags"), listOf(WowJson.mapper.valueToTree("vip"))),
                EqualFilter(QueryField("access.rank"), WowJson.mapper.valueToTree(4_200_000_000L)),
                EqualFilter(QueryField("access.vip"), WowJson.mapper.valueToTree(true)),
                ExistsFilter(QueryField("access.nullableAttr")),
                IsNullFilter(QueryField("access.nullableAttr")),
            ),
        )
        val activeSnap = snapBinding.backend.list(
            QueryAdmission.Trusted.list(ListQuery(snapFilter), snapSchema),
        ).toList().single()
        WowJson.mapper.readTree(WowJson.mapper.writeValueAsString(activeSnap)).assert()
            .describedAs("$release full snapshot query record")
            .isEqualTo(WowJson.mapper.readTree(expected.expectedActiveSnapshotQuery))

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

    private suspend fun verifyEventQueries(
        release: String,
        names: ElasticsearchNames,
        expected: ExpectedElasticsearchSample,
    ) {
        val eventQueries = ElasticsearchEventQueries(ElasticsearchFixture.client, names, indexDdl = Ddl.AUTO)
        val eventBinding = eventQueries.binding(ORDER_TYPE)
        val eventSchema = QueryModelCompiler.of(events = EventsQuerySchemas(ORDER_MANIFEST))
            .compile(QuerySchemaContext(ORDER_TYPE, QueryModel.EVENTS), eventBinding.storage)
            .schema()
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

        val minimalEvent = eventBinding.backend.list(
            QueryAdmission.Trusted.list(
                ListQuery(
                    AndFilter(
                        listOf(
                            TenantIdFilter("t1"),
                            EqualFilter(QueryField("aggregateId"), WowJson.mapper.valueToTree(MINIMAL_REF.id)),
                        ),
                    ),
                ),
                eventSchema,
            ),
        ).toList().single()
        WowJson.mapper.readTree(WowJson.mapper.writeValueAsString(minimalEvent)).assert()
            .describedAs("$release minimal event query record")
            .isEqualTo(WowJson.mapper.readTree(expected.expectedMinimalEventQuery))
    }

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
        assertSnapshotEquals("$release post-read snapshot v3", checkNotNull(snapshots.load(ORDER_REF)), v3Snap)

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
        )
        // Re-writing frozen v1 alongside new v3 verifies 409 idempotency over frozen documents.
        sink.write(listOf(expected.orderEventStreams.first(), v3Event))
        ElasticsearchFixture.client.indices().refresh { it.index(names.events(CONTEXT, AGGREGATE)) }.await()

        val eventQueries = ElasticsearchEventQueries(ElasticsearchFixture.client, names, indexDdl = Ddl.AUTO)
        val eventBinding = eventQueries.binding(ORDER_TYPE)
        val eventSchema = QueryModelCompiler.of(events = EventsQuerySchemas(ORDER_MANIFEST))
            .compile(QuerySchemaContext(ORDER_TYPE, QueryModel.EVENTS), eventBinding.storage)
            .schema()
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

    private fun assertSnapshotEquals(label: String, actual: SnapshotRecord, expected: SnapshotRecord) {
        WowJson.mapper.readTree(actual.state).assert()
            .describedAs("$label state")
            .isEqualTo(WowJson.mapper.readTree(expected.state))
        actual.copyWith(state = expected.state).assert().describedAs(label).isEqualTo(expected)
    }

    private companion object {
        val GOLDEN_DIR: Path = Path.of("src/integrationTest/resources/frozen")
    }
}
