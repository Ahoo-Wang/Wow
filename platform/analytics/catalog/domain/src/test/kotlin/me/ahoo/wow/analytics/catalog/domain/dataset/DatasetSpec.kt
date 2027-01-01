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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.ApproveDatasetPublication
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRefused
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevised
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevisionCleared
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRolledBack
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitiveValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetViewsDropped
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.DropDatasetViews
import me.ahoo.wow.analytics.catalog.api.dataset.PromoteDatasetChannel
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RefuseDatasetPublication
import me.ahoo.wow.analytics.catalog.api.dataset.RetireDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.api.source.SourceApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.MEMBERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.source.SourceRejections
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

/** A warehouse in memory: the views created, by name, and those dropped; it refuses to create while [failing]. */
class MemoryDatasetWarehouse : DatasetWarehouse {
    companion object {
        /** The columns every view it creates has. */
        val COLUMNS = listOf(SourceColumn("tenant_id", "String"), SourceColumn("order_id", "String"))
    }

    val created = linkedMapOf<String, DatasetArtifact>()
    val dropped = mutableListOf<String>()
    var failing: String? = null

    /** What every call throws while the warehouse does not answer. */
    var outage: Exception? = null

    /** What [create] throws for one view, by its name. */
    val raising = mutableMapOf<String, Exception>()

    /** The columns [create] returns for newly created views. */
    var createdColumns: List<SourceColumn> = COLUMNS

    /** The columns a compiled query gives; [COLUMNS] unless a test changes them, null when it refuses for [refusal]. */
    var described: List<SourceColumn>? = COLUMNS

    /** Why [describe] refuses a query. */
    var refusal: String = "Code: 47. Unknown identifier."

    /** Why no query node could read a publication of an artifact: every one can be read unless a test says otherwise. */
    var unreadable: (DatasetArtifact) -> List<String> = { emptyList() }

    override fun unreadable(artifact: DatasetArtifact): List<String> = unreadable.invoke(artifact)

    override suspend fun create(artifact: DatasetArtifact): List<SourceColumn> {
        outage?.let { throw it }
        failing?.let { throw DatasetWarehouseException(it) }
        val view = "${artifact.database}.${artifact.view}"
        raising[view]?.let { throw it }
        created[view] = artifact
        return createdColumns
    }

    override suspend fun describe(select: String): Described {
        outage?.let { throw it }
        val columns = if (select.startsWith("SELECT * FROM ")) {
            // A published view gives its columns while it is there.
            COLUMNS.takeIf { select.removePrefix("SELECT * FROM ").replace("`", "") in created }
        } else {
            described
        }
        return columns?.let { Described.Columns(it) } ?: Described.Refused(refusal)
    }

    override suspend fun drop(database: String, views: List<String>) {
        outage?.let { throw it }
        views.forEach {
            created.remove("$database.$it")
            dropped += "$database.$it"
        }
    }
}

class DatasetSpec {
    private val known = KnownAggregates { context, aggregate -> context == "shop" && aggregate == "member" }
    private val catalog = SOURCES.toMutableMap<String, SourceState?>()
    private val sources = DatasetSources { catalog[it] }
    private val warehouse = MemoryDatasetWarehouse()
    private var policy = DatasetPolicy(database = "bi", retention = 7.days)

    private fun spec(id: String = ID, block: AggregateSpec<DatasetState>.() -> Unit) = aggregateSpec(
        datasetModel(
            datasetSources = sources,
            knownAggregates = known,
            datasetWarehouse = warehouse,
            datasetPolicy = policy
        ),
        id = id,
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    @Test
    fun `a dataset should be drafted and revised, its definition checked against the catalog each time`() = spec {
        whenCommand(DraftDataset("shop", "orders", DEFINITION, title = "Orders")) {
            expectEvents(
                DatasetDrafted("shop", "orders", DEFINITION, listOf(ORDERS_ID, MEMBERS_ID, REGIONS_ID), "Orders")
            )
            expectState {
                exists.assert().isTrue()
                context.assert().isEqualTo("shop")
                name.assert().isEqualTo("orders")
                title.assert().isEqualTo("Orders")
                definition.assert().isEqualTo(DEFINITION)
                status.assert().isEqualTo(DatasetStatus.DRAFT)
            }
        }
        whenCommand(ReviseDataset(DEFINITION, title = "Orders")) { expectUnchanged() }
        val fewer = DEFINITION.copy(
            sources = DEFINITION.sources.take(1),
            joins = emptyList(),
            columns = DEFINITION.columns.take(2),
            identity = null,
            eventTime = null
        )
        whenCommand(ReviseDataset(fewer)) {
            expectEvents(DatasetRevised(fewer, listOf(ORDERS_ID)))
            expectState {
                sources.assert().containsExactly(ORDERS_ID)
                title.assert().isNull()
            }
        }
        givenCommands(ReviseDataset(fewer, title = "Orders"))
        whenCommand(ReviseDataset(fewer.copy(columns = listOf(DatasetColumn("x", from = "o.nothing"))))) {
            expectRejected(
                DatasetRejections.DEFINITION_INVALID
            ) { message.assert().contains("nothing is not a column") }
        }
    }

    @Test
    fun `a draft should be refused for another id, a malformed name, an aggregate's name or a definition that fails`() {
        spec("shop.other") {
            whenCommand(DraftDataset("shop", "orders", DEFINITION)) { expectRejected(SourceRejections.INVALID) }
        }
        spec("shop.or ders") {
            whenCommand(DraftDataset("shop", "or ders", DEFINITION)) {
                expectRejected(SourceRejections.INVALID) { message.assert().contains("is not a dataset name") }
            }
            whenCommand(DraftDataset("1shop", "orders", DEFINITION)) {
                expectRejected(SourceRejections.INVALID) { message.assert().startsWith("1shop is not a dataset name") }
            }
        }
        spec("shop.member") {
            whenCommand(DraftDataset("shop", "member", DEFINITION)) { expectRejected(DatasetRejections.NAME_TAKEN) }
        }
        spec {
            whenCommand(DraftDataset("shop", "orders", DEFINITION.copy(subject = "x"))) {
                expectRejected(DatasetRejections.DEFINITION_INVALID)
            }
        }
    }

    private fun AggregateSpec<DatasetState>.drafted() {
        whenCommand(
            DraftDataset("shop", "orders", DEFINITION, title = "Orders")
        ) { expectEventTypes(DatasetDrafted::class) }
    }

    @Test
    fun `each publication should create its version's view, which queries then read`() = spec {
        drafted()
        whenCommand(RetireDataset) { expectRejected(DatasetRejections.NOT_PUBLISHED) }
        whenCommand(RollbackDataset(1)) { expectRejected(SourceRejections.INVALID) }
        whenCommand(PublishDataset) {
            expectEventTypes(DatasetPublished::class)
            expectState {
                status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                current.assert().isEqualTo(1)
                "bi.${serving()!!.view}".assert().isEqualTo(DatasetFixtures.ordersView(1))
                serving()!!.database.assert().isEqualTo("bi")
                serving()!!.title.assert().isEqualTo("Orders")
                serving()!!.columns.assert().isEqualTo(MemoryDatasetWarehouse.COLUMNS)
                published()!!.definition.assert().isEqualTo(DEFINITION)
            }
        }
        warehouse.created.keys.assert().containsExactly(DatasetFixtures.ordersView(1))
        // Nothing to publish: the definition compiles to what is published.
        whenCommand(PublishDataset) { expectUnchanged() }
        val fewer = DEFINITION.copy(columns = DEFINITION.columns.dropLast(1), eventTime = null)
        givenCommands(ReviseDataset(fewer, title = "Orders"))
        // Revised but not published: queries still read version 1.
        whenCommand(
            ReviseDataset(fewer, title = "Orders")
        ) { expectState { serving()!!.version.assert().isEqualTo(1) } }
        whenCommand(PublishDataset) {
            expectEventTypes(DatasetPublished::class)
            expectState {
                current.assert().isEqualTo(2)
                versions.map { it.artifact.version }.assert().containsExactly(1, 2)
            }
        }
        warehouse.created.keys.assert()
            .containsExactly(DatasetFixtures.ordersView(1), DatasetFixtures.ordersView(2, fewer))
        // Back to version 1, its view created again if it went.
        warehouse.created.remove(DatasetFixtures.ordersView(1))
        whenCommand(RollbackDataset(1)) {
            expectEvents(DatasetRolledBack(1, from = 2))
            expectState { serving()!!.version.assert().isEqualTo(1) }
        }
        warehouse.created.keys.assert().contains(DatasetFixtures.ordersView(1))
        whenCommand(RollbackDataset(1)) { expectUnchanged() }
        whenCommand(RollbackDataset(3)) {
            expectRejected(SourceRejections.INVALID) { message.assert().contains("never published") }
        }
    }

    @Test
    fun `a publication should be refused when the definition no longer compiles or the warehouse fails`() = spec {
        drafted()
        warehouse.failing = "Code: 497. Not enough privileges."
        whenCommand(PublishDataset) {
            expectRejected(DatasetRejections.VIEW_FAILED) { message.assert().contains("Not enough privileges") }
            expectState { current.assert().isEqualTo(0) }
        }
        warehouse.failing = null
        givenCommands(PublishDataset)
        catalog[REGIONS_ID] = null
        whenCommand(ReviseDataset(DEFINITION, title = "Other")) { expectRejected(DatasetRejections.DEFINITION_INVALID) }
        whenCommand(PublishDataset) {
            expectRejected(DatasetRejections.DEFINITION_INVALID) { message.assert().contains("no source $REGIONS_ID") }
        }
        warehouse.failing = "gone"
        givenCommands(RetireDataset)
        // A version whose definition no longer compiles is not served again (DatasetRollbackSpec).
        whenCommand(RollbackDataset(1)) { expectRejected(DatasetRejections.DEFINITION_INVALID) }
        catalog[REGIONS_ID] = SOURCES[REGIONS_ID]
        whenCommand(RollbackDataset(1)) { expectRejected(DatasetRejections.VIEW_FAILED) }
    }

    @Test
    fun `a retired dataset should keep its views for the retention, then drop them`() = spec {
        drafted()
        givenCommands(PublishDataset)
        whenCommand(DropDatasetViews) { expectUnchanged() }
        whenCommand(RetireDataset) {
            expectEvents(DatasetRetired(1))
            expectScheduled(DROP_VIEWS, DropDatasetViews, ScheduleRule.after(7.days))
            expectState {
                status.assert().isEqualTo(DatasetStatus.RETIRED)
                serving().assert().isNull()
            }
        }
        whenCommand(RetireDataset) { expectUnchanged() }
        // Published again before the retention ends: the views stay.
        whenCommand(RollbackDataset(1)) {
            expectEvents(DatasetRolledBack(1, from = 1))
            expectScheduleCancelled(DROP_VIEWS)
        }
        whenCommand(DropDatasetViews) { expectUnchanged() }
        givenCommands(RetireDataset)
        whenCommand(DropDatasetViews) {
            expectEvents(DatasetViewsDropped(listOf(DatasetFixtures.ordersView(1))))
            expectState { dropped.assert().isTrue() }
        }
        warehouse.dropped.assert().containsExactly(DatasetFixtures.ordersView(1))
        whenCommand(DropDatasetViews) { expectUnchanged() }
        // A dropped dataset published again gets its next version.
        whenCommand(PublishDataset) {
            expectScheduleCancelled(DROP_VIEWS)
            expectState {
                current.assert().isEqualTo(2)
                dropped.assert().isFalse()
            }
        }
    }

    /** The shop's members with the customer's phone confidential now. */
    private fun tighterMembers(): SourceState = DatasetFixtures.MEMBERS.let { members ->
        SourceState().apply {
            onSourcing(
                me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted(
                    connection = members.connection,
                    engine = members.engine,
                    database = members.database,
                    table = members.table,
                    tableUuid = members.tableUuid,
                    tableEngine = members.tableEngine,
                    columns = members.columns,
                    enrichment = members.enrichment!!,
                    tenantColumn = "tenant_id",
                    ownerColumn = "owner_id",
                    spaceColumn = "space_id",
                    sensitivity = listOf(
                        SourceFixtures.PHONE.copy(level = SensitivityLevel.CONFIDENTIAL),
                        SourceFixtures.CARD,
                        me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity(
                            "state",
                            SensitivityLevel.CONFIDENTIAL
                        ),
                    ),
                    declaredPaths = members.declaredPaths,
                    describedColumns = members.columns,
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }
    }

    @Test
    fun `a source's change should publish what keeps the contract, and mark what does not, serving what still holds`() =
        spec {
            drafted()
            whenCommand(RecompileDataset) { expectUnchanged() }
            givenCommands(PublishDataset)
            whenCommand(RecompileDataset) { expectUnchanged() }
            // The member's phone more protected now, the view's columns the same: published, masked so.
            catalog[MEMBERS_ID] = tighterMembers()
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState {
                    current.assert().isEqualTo(2)
                    serving()!!.fields.first { it.name == "member_phone" }.sensitivity!!.level.assert()
                        .isEqualTo(SensitivityLevel.CONFIDENTIAL)
                }
            }
            // A source gone, the published view still whole: it needs revision and goes on serving.
            catalog[REGIONS_ID] = null
            val gone = listOf("The catalog has no source $REGIONS_ID.")
            whenCommand(RecompileDataset) {
                expectEvents(DatasetNeedsRevision(gone, serving = true))
                expectState {
                    status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                    serving()!!.version.assert().isEqualTo(2)
                }
            }
            whenCommand(RecompileDataset) { expectUnchanged() }
            // The view no longer holds: refused.
            warehouse.created.remove(DatasetFixtures.ordersView(2))
            whenCommand(RecompileDataset) {
                expectEvents(DatasetNeedsRevision(gone, serving = false))
                expectState { serving().assert().isNull() }
            }
            // Back: the published version serves again.
            warehouse.created[DatasetFixtures.ordersView(2)] =
                checkNotNull(warehouse.created[DatasetFixtures.ordersView(1)])
            catalog[REGIONS_ID] = SOURCES[REGIONS_ID]
            whenCommand(RecompileDataset) {
                expectEvents(DatasetRevisionCleared(2))
                expectState { status.assert().isEqualTo(DatasetStatus.PUBLISHED) }
            }
        }

    @Test
    fun `a version published with a scope's column in clear should give way to one that protects it as its source does`() {
        catalog[ORDERS_ID] = ownedOrders(SensitivityLevel.CONFIDENTIAL)
        val orders = DEFINITION.copy(
            sources = DEFINITION.sources.take(1),
            joins = emptyList(),
            columns = DEFINITION.columns.take(2),
            identity = null,
            eventTime = null,
        )
        val compiled = DatasetCompiler.compile(orders, SOURCES, "shop", "orders", 1, "bi")
        // What an earlier release published of the same sources: the owner no field of its own.
        val clear = (compiled as DatasetCompilation.Compiled).artifact.copy(columns = MemoryDatasetWarehouse.COLUMNS)
        warehouse.created["bi.${clear.view}"] = clear
        val before = arrayOf(
            DatasetDrafted("shop", "orders", orders, listOf(ORDERS_ID)),
            DatasetPublished(clear, orders),
        )
        fun DatasetState.protected() =
            serving()!!.fields.first { it.name == "owner_id" }.sensitivity!!.level == SensitivityLevel.CONFIDENTIAL
        spec {
            given(*before)
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState { protected().assert().isTrue() }
            }
            // The earlier version is not served again as it is, by a channel or as the current one.
            whenCommand(PromoteDatasetChannel("canary", 1)) {
                expectRejected(DatasetRejections.DEFINITION_INVALID)
            }
            whenCommand(RollbackDataset(1)) {
                expectEventTypes(DatasetPublished::class)
                expectState { protected().assert().isTrue() }
            }
        }
        spec("shop.others") {
            given(*before)
            whenCommand(PublishDataset) { expectEventTypes(DatasetPublished::class) }
        }
        // Not served either while it cannot be published again.
        warehouse.described = null
        spec("shop.kept") {
            given(*before)
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState { serving().assert().isNull() }
            }
        }
    }

    private fun ownedOrders(owner: SensitivityLevel): SourceState = DatasetFixtures.analyst(
        "orders",
        DatasetFixtures.ORDERS.columns,
        tenant = "tenant",
        owner = "owner",
        sensitivity = DatasetFixtures.ORDERS.sensitivity.map { if (it.path == "owner") it.copy(level = owner) else it },
    )

    @Test
    fun `a recompilation should keep the published title instead of publishing an unpublished draft title`() = spec {
        givenCommands(
            DraftDataset("shop", "orders", DEFINITION, title = "Published Title"),
            PublishDataset,
            ReviseDataset(DEFINITION, title = "Unpublished WIP Title"),
        )
        // No source change: the unpublished draft title must not trigger a recompile publication.
        whenCommand(RecompileDataset) {
            expectUnchanged()
            expectState {
                title.assert().isEqualTo("Unpublished WIP Title")
                serving()!!.title.assert().isEqualTo("Published Title")
            }
        }
        // Source tightening triggers a recompiled publication, which must still carry the published title.
        catalog[MEMBERS_ID] = tighterMembers()
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetPublished::class)
            expectState {
                current.assert().isEqualTo(2)
                serving()!!.title.assert().isEqualTo("Published Title")
                title.assert().isEqualTo("Unpublished WIP Title")
            }
        }
        // Recovering from NEEDS_REVISION must clear the revision instead of failing title equality against the draft.
        catalog[REGIONS_ID] = null
        givenCommands(RecompileDataset)
        catalog[REGIONS_ID] = SOURCES[REGIONS_ID]
        whenCommand(RecompileDataset) {
            expectEvents(DatasetRevisionCleared(2))
            expectState {
                status.assert().isEqualTo(DatasetStatus.PUBLISHED)
                serving()!!.title.assert().isEqualTo("Published Title")
            }
        }
    }

    @Test
    fun `a revision should say what is wrong with the revised definition, not with the one it replaced`() = spec {
        drafted()
        givenCommands(PublishDataset)
        catalog[REGIONS_ID] = null
        givenCommands(RecompileDataset)
        // Revised to read the orders alone: nothing is wrong with it any more, and a publication serves it.
        val fewer = DEFINITION.copy(
            sources = DEFINITION.sources.take(1),
            joins = emptyList(),
            columns = DEFINITION.columns.take(2),
            identity = null,
            eventTime = null
        )
        whenCommand(ReviseDataset(fewer)) {
            expectEvents(DatasetRevised(fewer, listOf(ORDERS_ID)), DatasetNeedsRevision(emptyList(), serving = true))
            expectState {
                status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                problems.assert().isEmpty()
            }
        }
        whenCommand(PublishDataset) {
            expectEventTypes(DatasetPublished::class)
            expectState { status.assert().isEqualTo(DatasetStatus.PUBLISHED) }
        }
    }

    @Test
    fun `a revision that still does not compile should say what is wrong with it, and nothing new when that is the same`() {
        policy = policy.copy(approveSources = true)
        val columns = listOf(SourceColumn("tenant", "String"), SourceColumn("member_id", "String"))
        fun orders(vararg more: SourceColumn, approved: Boolean) =
            DatasetFixtures.analyst("orders", columns + more, tenant = "tenant").apply {
                if (approved) onSourcing(SourceApproved)
            }
        catalog[ORDERS_ID] = orders(SourceColumn("phone", "String"), approved = true)
        val phones = DEFINITION.copy(
            sources = DEFINITION.sources.take(1),
            joins = emptyList(),
            columns = DEFINITION.columns.take(2),
            filters = emptyList(),
            identity = null,
            eventTime = null
        )
        spec {
            givenCommands(DraftDataset("shop", "orders", phones), PublishDataset)
            // The phone column is gone: the published version needs revision.
            catalog[ORDERS_ID] = orders(approved = true)
            givenCommands(RecompileDataset)
            // Revised to read what is there, from a source no longer approved: it binds, and does not compile.
            catalog[ORDERS_ID] = orders(approved = false)
            val members = phones.copy(columns = phones.columns.take(1))
            whenCommand(ReviseDataset(members)) {
                expectEventTypes(DatasetRevised::class, DatasetNeedsRevision::class)
                expectState {
                    status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                    problems.single().assert().contains("awaits an approver")
                }
            }
            // Only the title revised: what is wrong is what it was, and is not said again.
            whenCommand(ReviseDataset(members, title = "Members")) {
                expectEventTypes(DatasetRevised::class)
                expectState { problems.single().assert().contains("awaits an approver") }
            }
        }
    }

    @Test
    fun `a recompilation into other columns, or one the warehouse cannot describe or create, should need revision`() =
        spec {
            drafted()
            givenCommands(PublishDataset)
            catalog[MEMBERS_ID] = tighterMembers()
            // A column retyped: not published under the dashboards that read it.
            warehouse.described = MemoryDatasetWarehouse.COLUMNS.map { it.copy(type = "Nullable(String)") }
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    problems.first().assert().contains("Its columns would change")
                    // The member's phone is more protected now than the published version shows it, which ends the serving.
                    problems.last().assert().isEqualTo("The field member_phone is more protected now.")
                    stillServing.assert().isFalse()
                    current.assert().isEqualTo(1)
                }
            }
            warehouse.described = null
            whenCommand(RecompileDataset) {
                expectState { problems.first().assert().contains("cannot describe") }
            }
            warehouse.described = MemoryDatasetWarehouse.COLUMNS
            warehouse.failing = "no privileges"
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState { problems.first().assert().contains("no privileges") }
            }
            warehouse.failing = null
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState { status.assert().isEqualTo(DatasetStatus.PUBLISHED) }
            }
            givenCommands(RetireDataset)
            whenCommand(RecompileDataset) { expectUnchanged() }
        }

    @Test
    fun `a recompilation that now takes an approver should need revision instead of publishing`() = spec {
        drafted()
        givenCommands(PublishDataset)
        // The region's name turns sensitive: a computed column of it would take an approver.
        whenCommand(
            ReviseDataset(
                DEFINITION.copy(columns = DEFINITION.columns + DatasetColumn("label", expression = "upper(r.name)")),
                title = "Orders",
            ),
        ) { expectEventTypes(DatasetRevised::class) }
        givenCommands(PublishDataset)
        catalog[REGIONS_ID] = DatasetFixtures.analyst(
            "regions",
            DatasetFixtures.REGIONS.columns,
            sensitivity = listOf(
                me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity("code"),
                me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity("name", SensitivityLevel.DISPLAY),
            ),
            tenantless = true,
        )
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetNeedsRevision::class)
            expectState {
                problems.first().assert().contains("takes an approver")
                serving().assert().isNull()
            }
        }
    }

    @Test
    fun `a published dataset whose source an access policy now governs should need revision`() = spec {
        drafted()
        givenCommands(PublishDataset)
        // The members' service now says their access policy decides their rows: the catalog cannot read them.
        catalog[MEMBERS_ID] = DatasetFixtures.members(access = "policy")
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetNeedsRevision::class)
            expectState {
                problems.single().assert().contains("the access policy of shop.member decides its rows")
                // No longer served, though its view still gives its columns: its queries are answered 409.
                serving().assert().isNull()
            }
        }
    }

    @Test
    fun `a published dataset whose analyst's source an untrusted row says a policy governs should stop serving`() = spec {
        drafted()
        givenCommands(PublishDataset)
        val refusal = "The wow_catalog row of intruder says the access policy of shop.region decides the rows."
        catalog[REGIONS_ID] = DatasetFixtures.analyst(
            "regions",
            DatasetFixtures.REGIONS.columns,
            sensitivity = DatasetFixtures.REGIONS.sensitivity,
            tenantless = true,
        ).apply { onSourcing(WowEnrichmentRefused(listOf(refusal))) }
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetNeedsRevision::class)
            expectState {
                problems.single().assert().contains(refusal)
                serving().assert().isNull()
            }
        }
        catalog[REGIONS_ID] = DatasetFixtures.REGIONS
        whenCommand(RecompileDataset) { expectEvents(DatasetRevisionCleared(1)) }
    }

    @Test
    fun `a published dataset should stop serving while a row not adopted says a policy governs its Wow source`() = spec {
        drafted()
        givenCommands(PublishDataset)
        val claim = "The wow_catalog row of moved says the access policy of shop.member decides the rows."
        catalog[MEMBERS_ID] = DatasetFixtures.members().apply {
            onSourcing(WowEnrichmentRefused(emptyList(), governedBy = listOf(claim)))
        }
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetNeedsRevision::class)
            expectState {
                problems.single().assert().contains(claim)
                serving().assert().isNull()
            }
        }
        // Why a row was not adopted stops nothing by itself.
        catalog[MEMBERS_ID] = DatasetFixtures.members().apply {
            onSourcing(WowEnrichmentRefused(listOf("the writer moved is not trusted for shop")))
        }
        whenCommand(RecompileDataset) { expectEvents(DatasetRevisionCleared(1)) }
    }

    @Test
    fun `publishing should take an approver when the switch says so, or when it computes from sensitive values`() {
        policy = policy.copy(approvePublications = true)
        spec {
            drafted()
            whenCommand(ApproveDatasetPublication, expectedVersion = 1) {
                expectRejected(DatasetRejections.NOT_REQUESTED)
            }
            whenCommand(RefuseDatasetPublication("no"), expectedVersion = 1) {
                expectRejected(DatasetRejections.NOT_REQUESTED)
            }
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublicationRequested::class)
                expectState {
                    requested.assert().isEqualTo(DEFINITION)
                    requestTitle.assert().isEqualTo("Orders")
                    requestReasons.single().assert().isEqualTo(DatasetApproval.EveryPublication)
                    current.assert().isEqualTo(0)
                }
            }
            warehouse.created.assert().isEmpty()
            whenCommand(PublishDataset) { expectUnchanged() }
            whenCommand(RefuseDatasetPublication(" "), expectedVersion = 2) {
                expectRejected(SourceRejections.INVALID)
            }
            whenCommand(RefuseDatasetPublication("The amounts are wrong."), expectedVersion = 2) {
                expectEvents(DatasetPublicationRefused("The amounts are wrong."))
                expectState { requested.assert().isNull() }
            }
            whenCommand(PublishDataset) { expectEventTypes(DatasetPublicationRequested::class) }
            catalog[REGIONS_ID] = null
            whenCommand(ApproveDatasetPublication, expectedVersion = 4) {
                expectRejected(DatasetRejections.DEFINITION_INVALID)
            }
            catalog[REGIONS_ID] = SOURCES[REGIONS_ID]
            whenCommand(ApproveDatasetPublication, expectedVersion = 4) {
                expectEventTypes(DatasetPublished::class)
                expectState {
                    current.assert().isEqualTo(1)
                    requested.assert().isNull()
                }
            }
            // A revision drops the request it was made of.
            whenCommand(PublishDataset) { expectUnchanged() }
            whenCommand(ReviseDataset(DEFINITION.copy(filters = emptyList()), title = "Orders")) {
                expectEventTypes(DatasetRevised::class)
            }
            whenCommand(PublishDataset) { expectEventTypes(DatasetPublicationRequested::class) }
            whenCommand(ReviseDataset(DEFINITION, title = "Orders")) { expectState { requested.assert().isNull() } }
        }
    }

    @Test
    fun `publishing should take an approver when it computes from sensitive values`() {
        val masked = DEFINITION.copy(columns = DEFINITION.columns + DatasetColumn("p", expression = "lower(o.phone)"))
        val reason = DatasetApproval.SensitiveRead(
            DatasetReadUse.COLUMN,
            "p",
            values = listOf(DatasetSensitiveValue("o.phone", SensitivityLevel.DISPLAY)),
        )
        spec("shop.masked") {
            whenCommand(DraftDataset("shop", "masked", masked)) { expectEventTypes(DatasetDrafted::class) }
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublicationRequested::class)
                expectState { requestReasons.single().assert().isEqualTo(reason) }
            }
            warehouse.failing = "down"
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) {
                expectRejected(DatasetRejections.VIEW_FAILED)
            }
        }
    }

    @Test
    fun `with the sources switch on, a dataset should read approved sources only`() {
        policy = policy.copy(approveSources = true)
        spec {
            givenCommands(DraftDataset("shop", "orders", DEFINITION))
            whenCommand(PublishDataset) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) { message.assert().contains("awaits an approver") }
            }
        }
    }

    private companion object {
        const val DROP_VIEWS = "analytics-catalog.dataset.DropDatasetViews"
        val ID = AnalyticsCatalogContext.datasetIdOf("shop", "orders")
    }
}

class DatasetPolicyTest {
    @Test
    fun `a policy should name a database and keep views a while`() {
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { DatasetPolicy(database = " ") }
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { DatasetPolicy(retention = 0.days) }
        kotlinx.coroutines.runBlocking {
            // No warehouse refused a view: neither is a DatasetWarehouseException.
            org.junit.jupiter.api.assertThrows<NoDatasetWarehouseException> {
                DatasetWarehouse.NONE.create(
                    DatasetCompiler.compile(DEFINITION, SOURCES, "shop", "orders", 1).let {
                        (it as DatasetCompilation.Compiled).artifact
                    }
                )
            }
            org.junit.jupiter.api.assertThrows<NoDatasetWarehouseException> {
                DatasetWarehouse.NONE.describe("SELECT 1")
            }.message.assert().isEqualTo("The catalog has no warehouse to describe a query in.")
            org.junit.jupiter.api.assertThrows<NoDatasetWarehouseException> {
                DatasetWarehouse.NONE.drop("bi", listOf("v"))
            }
        }
    }
}

class DatasetMaskLineageSpec {
    private val ordId = DatasetFixtures.id("shop__ord__state")
    private val invId = DatasetFixtures.id("shop__invoice__state")
    private val costId = DatasetFixtures.id("shop__cost__state")
    private val catalog = linkedMapOf<String, SourceState?>(
        ordId to wow("shop__ord__state", "ord", governed = false),
        invId to wow("shop__invoice__state", "invoice", governed = true),
        costId to DatasetFixtures.analyst(
            "shop__cost__state",
            listOf("tenant_id", "aggregate_id", "ref_id", "code").map {
                SourceColumn(it, "String")
            },
            "tenant_id"
        ),
    )

    private fun wow(table: String, agg: String, governed: Boolean): SourceState {
        val cols = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("ref_id", "String"),
            SourceColumn("code", "String"),
        ) + if (governed) {
            listOf(SourceColumn("access", "String"), SourceColumn("access_region", "Nullable(String)"))
        } else {
            emptyList()
        }
        return SourceState().apply {
            onSourcing(
                me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted(
                    connection = me.ahoo.wow.analytics.catalog.domain.FakeCatalog.CONNECTION,
                    engine = "clickhouse",
                    database = me.ahoo.wow.analytics.catalog.domain.FakeCatalog.DATABASE,
                    table = table,
                    tableUuid = "uuid-$table",
                    tableEngine = "ReplacingMergeTree",
                    columns = cols,
                    enrichment = me.ahoo.wow.analytics.catalog.api.source.WowEnrichment(
                        service = "shop-service",
                        context = "shop",
                        aggregate = agg,
                        role = "state",
                        ownership = "TENANT",
                        fingerprint = "fp-$table",
                        writer = "wow_sink",
                        writtenAt = "t",
                        access = if (governed) "policy" else "default",
                        accessAttributes = if (governed) {
                            listOf(me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute("region", "string"))
                        } else {
                            emptyList()
                        },
                        accessPolicyMode = if (governed) "declarative" else "",
                        accessPolicyDigest = if (governed) "d1" else "",
                        accessPolicyRule = if (governed) """{"kind":"allow"}""" else "",
                    ),
                    tenantColumn = "tenant_id",
                    describedColumns = cols,
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }
    }

    private val chainedDef = DatasetDefinition(
        sources = listOf(DatasetSource("o", ordId), DatasetSource("i", invId), DatasetSource("c", costId)),
        subject = "o",
        joins = listOf(
            me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin(
                alias = "i",
                kind = me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind.LEFT,
                on = listOf(
                    me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey("o.tenant_id", "i.tenant_id"),
                    me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey("o.aggregate_id", "i.ref_id"),
                ),
            ),
            me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin(
                alias = "c",
                kind = me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind.LEFT,
                on = listOf(
                    me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey("o.tenant_id", "c.tenant_id"),
                    me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey("i.aggregate_id", "c.ref_id"),
                ),
            ),
        ),
        columns = listOf(
            DatasetColumn("order_id", from = "o.aggregate_id"),
            DatasetColumn("inv_code", from = "i.code"),
            DatasetColumn("cost_code", from = "c.code"),
        ),
        identity = "order_id",
    )

    private fun spec(id: String, block: AggregateSpec<DatasetState>.() -> Unit) = aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { catalog[it] },
            knownAggregates = KnownAggregates { _, _ -> false },
            datasetWarehouse = MemoryDatasetWarehouse(),
            datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
        ),
        id = id,
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    @Test
    fun `pre-rule chained version recompiles to v2, pre-rule filter stops serving, and unchained stays unchanged`() {
        val currentChained = (
            DatasetCompiler.compile(chainedDef, catalog, "shop", "chained", 1, "bi")
                as DatasetCompilation.Compiled
            ).artifact
        val legacyChained = currentChained.copy(
            accessSources = currentChained.accessSources.map { it.copy(dependentColumns = listOf("inv_code")) },
            columns = MemoryDatasetWarehouse.COLUMNS,
        )
        spec("shop.chained") {
            given(
                DatasetDrafted("shop", "chained", chainedDef, listOf(ordId, invId, costId)),
                DatasetPublished(legacyChained, chainedDef),
            )
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState {
                    current.assert().isEqualTo(2)
                    serving()!!.accessSources.single().dependentColumns
                        .assert().containsExactly("inv_code", "cost_code")
                }
            }
        }
        val filteredDef = chainedDef.copy(filters = listOf("i.code = 'x'"))
        spec("shop.filtered_masked") {
            given(
                DatasetDrafted("shop", "filtered_masked", filteredDef, listOf(ordId, invId, costId)),
                DatasetPublished(legacyChained.copy(name = "filtered_masked"), filteredDef),
            )
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                    stillServing.assert().isFalse()
                    serving().assert().isNull()
                }
            }
        }
        val unchainedDef = chainedDef.copy(
            sources = listOf(DatasetSource("o", ordId), DatasetSource("i", invId)),
            joins = chainedDef.joins.take(1),
            columns = chainedDef.columns.take(2),
        )
        spec("shop.unchained") {
            givenCommands(DraftDataset("shop", "unchained", unchainedDef), PublishDataset)
            whenCommand(RecompileDataset) { expectUnchanged() }
        }
    }
}

class DatasetTenantlessSpec {
    @Test
    fun `a published tenantless dataset keeps its tenantless scope across an unchanged revision`() {
        val regions = DatasetDefinition(
            sources = listOf(DatasetSource("r", REGIONS_ID)),
            subject = "r",
            columns = listOf(DatasetColumn("name", from = "r.name")),
        )
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { SOURCES[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = "shop.regions",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(DraftDataset("shop", "regions", regions), PublishDataset)
            whenCommand(ReviseDataset(regions)) {
                expectUnchanged()
                expectState {
                    serving()!!.scope.assert().isEqualTo(DatasetScope(tenantless = true))
                }
            }
        }
    }
}
