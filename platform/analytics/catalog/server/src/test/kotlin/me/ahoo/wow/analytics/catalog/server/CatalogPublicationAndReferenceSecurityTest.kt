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

@file:OptIn(ExperimentalWowApi::class, InternalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.server

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionConfigured
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDistributionTargets
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.client.PublicationCodec
import me.ahoo.wow.analytics.catalog.client.PublicationStorage
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetRejections
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouse
import me.ahoo.wow.analytics.catalog.testing.MemoryWarehouseConfiguration
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.route.RouteRefusal
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.ColumnAction
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.test.answeringCommandClient
import me.ahoo.wow.test.routeCall
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.json.JsonMapper
import java.util.stream.Stream

/**
 * Red-Before-Fix verification for server-side catalog defects:
 * - S3b1-01: `redact: true` preserved through row parser -> source -> compiler -> publication sensitivity.
 * - S3b1-02: invalid column semantics rejected at publish time rather than withheld with 409 on subscribers.
 * - G6-H1: reference action routes enforce dataset visibility, ReadAuthorizer, and DatasetPolicyResolver; they are asked
 *   of the publication the node serves and no other dataset of its name, and of the caller where its call acts, which in
 *   another tenant opens only what that tenant's owner restricts, as the dataset's queries do.
 */
class CatalogPublicationAndReferenceSecurityTest {
    private val mapper = JsonMapper.builder().build()

    @Test
    fun `redact true on protected non-text columns is preserved to PublicationSensitivity`() {
        val row = ClickHouseWarehouseCatalog.catalogRowOf(mapper.readTree(REDACTED_ACCOUNT_ROW_JSON))
        val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", "db", "shop__account__state")
        val source = adoptedAccountSource(row)
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("a", sourceId)),
            subject = "a",
            columns = listOf(
                DatasetColumn("vip", from = "a.vip"),
                DatasetColumn("pin", from = "a.pin"),
            ),
        )
        val compiled = DatasetCompiler.compile(
            context = "shop",
            name = "accounts",
            version = 1,
            database = "bi",
            definition = definition,
            sources = mapOf(sourceId to source),
        ) as DatasetCompilation.Compiled
        val publication = PublishedDatasetDescriptors.fromArtifact(
            compiled.artifact.copy(
                columns = listOf(
                    SourceColumn("tenant_id", "String"),
                    SourceColumn("vip", "String"),
                    SourceColumn("pin", "String"),
                ),
            ),
        )
        publication.schema.fields.getValue("vip").sensitive!!.redact.assert().isTrue()
        publication.schema.fields.getValue("pin").sensitive!!.redact.assert().isTrue()
    }

    private fun adoptedAccountSource(row: CatalogRow): SourceState = SourceState().apply {
        onSourcing(
            WowEnrichmentAdopted(
                connection = "warehouse",
                engine = "clickhouse",
                database = "db",
                table = "shop__account__state",
                tableUuid = "00000000-0000-0000-0000-000000000002",
                tableEngine = "ReplacingMergeTree",
                columns = row.columns,
                describedColumns = row.columns,
                tenantColumn = "tenant_id",
                sensitivity = row.sensitive,
                references = emptyList(),
                tableReadMode = TableReadMode.FINAL,
                enrichment = WowEnrichment(
                    service = "shop",
                    context = "shop",
                    aggregate = "account",
                    role = "state_flat",
                    ownership = "TENANT",
                    fingerprint = "fp-redact-1",
                    writer = "wow_sink",
                    writtenAt = "2026-12-01 10:00:00.000",
                    access = "default",
                ),
            ),
        )
    }

    @Test
    fun `publishing a dataset with incompatible column semantic is rejected at publish time`() {
        startCatalog(
            "wow.analytics.catalog.watch.enabled" to "false",
            sources = listOf(MemoryWarehouseConfiguration::class.java),
        ).use { node ->
            val warehouse = node.context.getBean(MemoryWarehouse::class.java)
            val table = WarehouseTable(
                MemoryWarehouse.DATABASE,
                "bad_semantic_orders",
                "uuid-bad-sem",
                "MergeTree",
                listOf(SourceColumn("tenant", "String"), SourceColumn("label", "String")),
                TableReadMode.DIRECT,
            )
            warehouse.put(table)
            val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, table.name)
            node.command(
                sourceId,
                "draft-source",
                """{"database":"${MemoryWarehouse.DATABASE}","table":"${table.name}"}"""
            )
                .assertOk()
            node.command(sourceId, "revise-source", """{"tenantColumn":"tenant"}""").assertOk()
            node.command(
                sourceId,
                "review-source-sensitivity",
                """{"fields":[{"path":"tenant"},{"path":"label"}]}""",
            ).assertOk()
            node.command(
                sourceId,
                "mark-source-reviewed",
                "{}",
                Who.APPROVER,
                ifMatch = node.sourceVersionTag(sourceId)
            )
                .assertOk()

            val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", "bad_money")
            val definition = """{
                "sources":[{"alias":"o","sourceId":"$sourceId"}],
                "subject":"o",
                "columns":[{
                    "name":"label",
                    "from":"o.label",
                    "semantic":{"type":"${DatasetColumnSemantic.MONEY}","currency":"USD","scale":2}
                }]
            }"""
            node.datasetCommand(
                datasetId,
                "draft-dataset",
                """{"context":"shop","name":"bad_money","definition":$definition}""",
                Who.EDITOR,
            ).assertOk()
            node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR)
                .assertProblem(400, DatasetRejections.DEFINITION_INVALID)
        }
    }

    @Configuration(proxyBeanMethods = false)
    class ReferencePolicyTestConfig {
        @Bean
        fun denyDatasetReadAuthorizer(): ReadAuthorizer = ReadAuthorizer { caller, read ->
            if (read.ref is QueryModelRef.Dataset && caller.subject == "blocked-reader") {
                Authorization.Denied.of("blocked-reader may not read datasets")
            } else {
                Authorization.Allowed
            }
        }

        @Bean
        fun denyDatasetPolicyResolver(): DatasetPolicyResolver = DatasetPolicyResolver { caller, _, _ ->
            if (caller.subject == "blocked-policy") {
                DatasetPolicyDecision.deny()
            } else {
                DatasetPolicyDecision.ALLOW
            }
        }
    }

    @Test
    fun `reference action routes refuse callers denied by ReadAuthorizer or DatasetPolicyResolver with 404`() {
        startCatalog(
            "wow.analytics.catalog.trusted-writers.wow_sink" to "crm",
            "wow.analytics.catalog.refresh-interval" to "200ms",
            "wow.analytics.catalog.datasets.refresh-interval" to "100ms",
            sources = listOf(MemoryWarehouseConfiguration::class.java, ReferencePolicyTestConfig::class.java),
        ).use { node ->
            val datasetId = publishInvoicesDataset(node)
            val served = node.context.getBean(QueryDatasets::class.java)
            eventually("the invoices served by the node") { served[DatasetName.of("shop", "invoices")] != null }

            val blockedReader = Who.of("blocked-reader", "analytics.catalog.viewer")
            val blockedPolicy = Who.of("blocked-policy", "analytics.catalog.viewer")
            node.get("/analytics-catalog/datasets/$datasetId/reference-actions", blockedReader)
                .assertProblem(404, ReferenceActionErrors.DATASET_NOT_SERVED)
            node.get("/analytics-catalog/datasets/$datasetId/reference-actions", blockedPolicy)
                .assertProblem(404, ReferenceActionErrors.DATASET_NOT_SERVED)
        }
    }

    /** Version [version] of the invoices, each of [references] the id of a member of crm. */
    private fun invoices(version: Int, vararg references: String, tenantless: Boolean = false): DatasetArtifact {
        val scope = if (tenantless) {
            DatasetScope(tenantless = true)
        } else {
            DatasetScope(tenant = "tenant", owner = "owner")
        }
        return DatasetArtifact(
            context = "shop",
            name = "invoices",
            version = version,
            database = "wow_datasets",
            view = "ds_shop_invoices_v$version",
            ddl = "",
            scope = scope,
            fields = references.map { DatasetField(it, reference = DatasetReference("crm", "member")) },
            sources = emptyList(),
            columns = (listOfNotNull(scope.tenant, scope.owner) + references).map { SourceColumn(it, "String") },
            sourceColumns = emptyList(),
        )
    }

    /** The invoices as the catalog holds them now, [versions] published one after another. */
    private fun published(vararg versions: DatasetArtifact): DatasetState {
        val definition = DatasetDefinition(emptyList(), "i", emptyList())
        return DatasetState().apply {
            onSourcing(DatasetDrafted("shop", "invoices", definition, emptyList()))
            versions.forEach { onSourcing(DatasetPublished(it, definition)) }
        }
    }

    /** The dataset a node that has followed the catalog up to [artifact] serves. */
    private fun followed(artifact: DatasetArtifact): QueryDataset =
        PublishedDatasetDescriptors.toQueryDataset(PublishedDatasetDescriptors.fromArtifact(artifact))

    /** The callers the owning service was asked for its Manifest as. */
    private val askedAs = mutableListOf<Caller>()
    private val commands = answeringCommandClient { it.committed() }

    /** The reference actions of a node that serves [served] while the catalog holds [state], behind its real guards. */
    private fun relayOf(
        served: QueryDataset,
        state: DatasetState,
        authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
        policies: DatasetPolicyResolver = DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.ALLOW },
    ) = DatasetReferenceActions(
        datasets = { state },
        reads = CatalogDatasetReads(QueryDatasets(listOf(served)), DatasetVisibility.DEFAULT, authorizer, policies),
        manifests = { _, caller -> CRM.also { askedAs += caller } },
        described = { setOf("crm") },
    )

    /** A member of staff of t1, who reaches the whole tenant and no other. */
    private val staff = Caller.of(tenantId = "t1", subject = "mary", tenantLevel = true)

    private fun callOf(caller: Caller, target: TargetScope? = null): RouteCall =
        routeCall(caller = caller, target = target, commands = commands)

    private fun DatasetReferenceActions.fieldsFor(call: RouteCall): List<String> =
        runBlocking { referenceActions(call, INVOICES) }.fields.map { it.field }

    private suspend fun DatasetReferenceActions.suspendMember(call: RouteCall, field: String): CommandResult =
        sendReferenceAction(call, INVOICES, field, "m-1", "Suspend", WowJson.mapper.createObjectNode())

    /** The code each of the two routes refuses [call] with, the listing's first. */
    private fun DatasetReferenceActions.refusalsOf(call: RouteCall): List<String> = listOf(
        assertThrownBy<RouteRefusal> { runBlocking { referenceActions(call, INVOICES) } }.actual().code,
        assertThrownBy<RouteRefusal> { runBlocking { suspendMember(call, "customerId") } }.actual().code,
    )

    @Test
    fun `a dataset file that takes the place of the catalog's dataset opens its rows' actions on neither route`() {
        val artifact = invoices(1, "customerId")
        fun file(protectedBy: QueryDatasetLineage) = QueryDataset.of(DatasetName.of("shop", "invoices")) {
            tenant("tenant")
            field("tenant") {}
            field("customerId") {}
            storage(WowJson.mapper.createObjectNode().put("table", "crm.invoices"))
            lineage(protectedBy)
        }
        // Control: the publication itself is served, to the same caller.
        relayOf(followed(artifact), published(artifact)).fieldsFor(callOf(staff)).assert().containsExactly("customerId")
        // The last says of itself what only a publication does, and its table is the view of no version.
        listOf(QueryDatasetLineage.SOURCE, QueryDatasetLineage.NONE, QueryDatasetLineage.DECLARED).forEach { lineage ->
            relayOf(file(lineage), published(artifact)).refusalsOf(callOf(staff))
                .assert().describedAs(lineage.name).isEqualTo(NOT_SERVED)
        }
        commands.calls.assert().isEmpty()
    }

    @Test
    fun `a dataset the catalog hosts no more has no reference actions, though the node still serves it`() {
        val artifact = invoices(1, "customerId")
        val withdrawn = published(artifact).apply {
            onSourcing(
                DatasetDistributionConfigured(
                    DatasetDistribution(targets = DatasetDistributionTargets(catalogHosted = false)),
                ),
            )
        }
        relayOf(followed(artifact), withdrawn).refusalsOf(callOf(staff)).assert().isEqualTo(NOT_SERVED)
        commands.calls.assert().isEmpty()
    }

    @Test
    fun `a node that still serves the version before offers the fields of that version alone`() {
        val first = invoices(1, "customerId")
        val second = invoices(2, "customerId", "orderId")
        val state = published(first, second)
        state.serving().assert().isEqualTo(second)
        val reads = CatalogDatasetReads(
            QueryDatasets(listOf(followed(first))),
            DatasetVisibility.DEFAULT,
            ReadAuthorizer.ALLOW_ALL,
            DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.ALLOW },
        )
        runBlocking { reads.of(INVOICES, staff) }.assert()
            .isEqualTo(DatasetRead.Readable(table = "${first.database}.${first.view}"))

        val behind = relayOf(followed(first), state)
        behind.fieldsFor(callOf(staff)).assert().containsExactly("customerId")
        assertThrownBy<RouteRefusal> { runBlocking { behind.suspendMember(callOf(staff), "orderId") } }.actual()
            .code.assert().isEqualTo(ReferenceActionErrors.NOT_A_REFERENCE)
        commands.calls.assert().isEmpty()
        // What the first version offers is sent, and once the node follows, so is what the second adds.
        runBlocking { behind.suspendMember(callOf(staff), "customerId") }
        val level = relayOf(followed(second), state)
        level.fieldsFor(callOf(staff)).assert().containsExactly("customerId", "orderId")
        runBlocking { level.suspendMember(callOf(staff), "orderId") }
        commands.calls.assert().hasSize(2)
    }

    @Test
    fun `a call that acts elsewhere is authorized where it acts, not where its caller is at home`() {
        val artifact = invoices(1, "customerId")
        val root = Caller.of(tenantId = "t1", subject = "root", crossScope = true)
        val bob = Scope(ownerId = "bob")
        val acting = mutableListOf<Caller>()
        fun atHome(reader: Caller): Boolean {
            acting += reader
            return reader.tenantId == "t1" && reader.scope.ownerId == null
        }
        listOf(
            relayOf(
                followed(artifact),
                published(artifact),
                authorizer = { reader, _ ->
                    if (atHome(reader)) Authorization.Allowed else Authorization.Denied.of("Not there.")
                },
            ),
            relayOf(
                followed(artifact),
                published(artifact),
                policies = { reader, _, _ ->
                    if (atHome(reader)) DatasetPolicyDecision.ALLOW else DatasetPolicyDecision.deny()
                },
            ),
        ).forEach { relay ->
            relay.fieldsFor(callOf(root)).assert().containsExactly("customerId")
            listOf(TargetScope.of(tenantId = "t2"), TargetScope.of(scope = bob)).forEach { target ->
                relay.refusalsOf(callOf(root, target)).assert().describedAs(target.toString()).isEqualTo(NOT_SERVED)
            }
        }
        acting.distinct().assert()
            .containsExactly(root, root.copyWith(tenantId = "t2"), root.copyWith(scope = bob))
        commands.calls.assert().isEmpty()
    }

    @Test
    fun `a platform caller that acts in the default tenant reaches its shared dataset, and sends as itself`() {
        val artifact = invoices(1, "customerId", tenantless = true)
        val platform = Caller.of(tenantId = Caller.PLATFORM_TENANT, subject = "ops", crossScope = true)
        val relay = relayOf(followed(artifact), published(artifact))
        // In its own tenant it reads none of a dataset that is the default tenant's.
        relay.refusalsOf(callOf(platform)).assert().isEqualTo(NOT_SERVED)

        val call = callOf(platform, TargetScope.of(tenantId = Caller.DEFAULT_TENANT))
        relay.fieldsFor(call).assert().containsExactly("customerId")
        runBlocking { relay.suspendMember(call, "customerId") }
        val sent = commands.calls.single()
        sent.caller.assert().isEqualTo(platform)
        sent.request.targetScope?.tenantId.assert().isEqualTo(Caller.DEFAULT_TENANT)
        askedAs.distinct().assert().containsExactly(platform)
    }

    @Test
    fun `a caller that may not act across scopes reads nothing in another tenant, unless as the owner it names`() {
        val artifact = invoices(1, "customerId")
        val relay = relayOf(followed(artifact), published(artifact))
        relay.refusalsOf(callInT2(staff, Scope.NONE)).assert().isEqualTo(NOT_SERVED)
        askedAs.assert().isEmpty()

        // Controls: the owner it names, or the right to act across scopes, is what it lacked.
        relay.fieldsFor(callInT2(staff, SHARED)).assert().containsExactly("customerId")
        val root = Caller.of(tenantId = "t1", subject = "root", crossScope = true)
        relay.fieldsFor(callInT2(root, Scope.NONE)).assert().containsExactly("customerId")
    }

    /** A call as a route admits it under a target of t2 the service reserves, which any caller may name. */
    private fun callInT2(by: Caller, where: Scope): RouteCall = mockk {
        every { caller } returns by
        every { tenantId } returns "t2"
        every { scope } returns where
    }

    /** The first version of the invoices as a node serves it, its rows governed by [rule], null for one not exported. */
    private fun governed(rule: AccessRule?, ownership: Ownership = Ownership.OWNER): QueryDataset =
        QueryDataset.of(DatasetName.of("shop", "invoices")) {
            tenant("tenant")
            field("tenant") {}
            field("customerId") {}
            storage(WowJson.mapper.createObjectNode().put("table", "wow_datasets.ds_shop_invoices_v1"))
            lineage(QueryDatasetLineage.DECLARED)
            accessSource(
                QueryDatasetAccessSource.of(
                    alias = "i",
                    aggregate = AggregateType("shop", "invoice"),
                    accessColumnPrefix = "__access_i_",
                    rawAccessColumn = "__access_i__raw",
                    accessRule = rule,
                    ownership = ownership,
                ),
            )
        }

    /**
     * The catalog decides it on Wow's public API, and `/wow/dataset` by the framework's own rule (`OwnerRestrictions`),
     * which is asked here too: the two must say the same.
     */
    @Test
    fun `a reserved target opens another tenant's rows' actions only where its queries open those rows`() {
        val mary = Caller.of(tenantId = "t1", subject = "mary", roles = listOf("auditor"))
        val owned = AccessRule.OwnerAndSpace
        val audited = AccessRule.HasRole("auditor")
        listOf(
            // Decided by the service that has the policy: this node knows of no rule.
            governed(rule = null) to false,
            governed(owned, Ownership.TENANT) to false,
            governed(audited) to false,
            governed(AccessRule.AnyOf(listOf(owned, audited))) to false,
            governed(owned) to true,
            governed(AccessRule.AllOf(listOf(audited, owned))) to true,
        ).forEach { (served, opens) ->
            val shown = served.scope.accessSources.single().toString()
            AccessPolicies.NONE.ownerRestrictions { served }.restricts(
                QueryModelRef.Dataset(served.name),
                Ownership.OWNER,
                mary.copyWith(tenantId = "t2", scope = SHARED),
                "(shared)",
            ).assert().describedAs(shown).isEqualTo(opens)
            val relay = relayOf(served, published(invoices(1, "customerId")))
            if (opens) {
                relay.fieldsFor(callInT2(mary, SHARED)).assert().describedAs(shown).containsExactly("customerId")
            } else {
                relay.refusalsOf(callInT2(mary, SHARED)).assert().describedAs(shown).isEqualTo(NOT_SERVED)
            }
        }
        commands.calls.assert().isEmpty()
    }

    private fun <T : Any> none(): ObjectProvider<T> = mockk<ObjectProvider<T>>().also {
        every { it.ifAvailable } returns null
        every { it.orderedStream() } answers { Stream.empty() }
    }

    /** One that told them only where the call acts would open the dataset, and go on to read its state. */
    @Test
    fun `the node's own reference actions tell its guards whose call it is`() {
        val actions = AnalyticsCatalogConfiguration().datasetReferenceActions(
            queries = none(),
            client = none(),
            observers = none(),
            served = QueryDatasets(listOf(governed(rule = null))),
            visibility = none(),
            readers = none(),
            policies = none(),
        )
        actions.refusalsOf(callInT2(staff, SHARED)).assert().isEqualTo(NOT_SERVED)
    }

    /** As a node that starts holds a dataset whose first publication it cannot read, of which it knows no view. */
    private val placeholder =
        PublicationCodec.unavailable(DatasetName.of("shop", "invoices"), PublicationStorage(), "needs revision")

    /** Both routes answer [call] that the dataset is there and cannot be read now. */
    private fun DatasetReferenceActions.assertUnavailable(call: RouteCall, shown: String) =
        listOf<suspend () -> Unit>(
            { referenceActions(call, INVOICES) },
            { suspendMember(call, "customerId") },
        ).forEach { asked ->
            val problem = assertThrownBy<WowProblemException> { runBlocking { asked() } }.actual()
            problem.code.assert().describedAs(shown).isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
            problem.status.assert().describedAs(shown).isEqualTo(409)
        }

    @Test
    fun `a dataset no publication of which was read yet is unavailable on both routes, as its queries are`() {
        relayOf(placeholder, published(invoices(1, "customerId"))).assertUnavailable(callOf(staff), "no policy")
        commands.calls.assert().isEmpty()
    }

    /** The policy names the publication's own columns, none of which the placeholder declares. */
    @Test
    fun `a dataset no publication of which was read yet is unavailable to a caller its policy restricts, and unknown to one it refuses`() {
        fun relay(decision: DatasetPolicyDecision) =
            relayOf(placeholder, published(invoices(1, "customerId")), policies = { _, _, _ -> decision })

        val regional = AccessPredicate.Comparison(
            AccessAttribute.single<Any, String>("region", String::class.java),
            AccessOperator.EQUAL,
            listOf("north"),
        )
        listOf(
            DatasetPolicyDecision.of(columnActions = mapOf("customerId" to ColumnAction.MASK)),
            DatasetPolicyDecision.of(columnActions = mapOf("customerId" to ColumnAction.DENY)),
            DatasetPolicyDecision.of(rowFilter = regional),
        ).forEach { relay(it).assertUnavailable(callOf(staff), it.toString()) }
        relay(DatasetPolicyDecision.deny()).refusalsOf(callOf(staff)).assert().isEqualTo(NOT_SERVED)
        commands.calls.assert().isEmpty()
    }

    private fun publishInvoicesDataset(node: CatalogNode): String {
        val warehouse = node.context.getBean(MemoryWarehouse::class.java)
        adoptMemberSource(node, warehouse)
        val invoicesTable = WarehouseTable(
            MemoryWarehouse.DATABASE,
            "invoices",
            "uuid-invoices",
            "MergeTree",
            listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("member_id", "String"),
                SourceColumn("total", "Decimal(18, 2)"),
            ),
            TableReadMode.DIRECT,
        )
        warehouse.put(invoicesTable)
        val sourceId = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, invoicesTable.name)
        node.command(sourceId, "draft-source", """{"database":"${MemoryWarehouse.DATABASE}","table":"invoices"}""")
            .assertOk()
        node.command(
            sourceId,
            "revise-source",
            """{"tenantColumn":"tenant","references":[{"path":"member_id","context":"crm","aggregate":"member"}]}""",
        ).assertOk()
        node.command(sourceId, "review-source-sensitivity", """{"fields":[{"path":"tenant"},{"path":"member_id"}]}""")
            .assertOk()
        node.command(
            sourceId,
            "mark-source-reviewed",
            "{}",
            Who.APPROVER,
            ifMatch = node.sourceVersionTag(sourceId),
        ).assertOk()
        val datasetId = AnalyticsCatalogContext.datasetIdOf("shop", "invoices")
        val definition = """{"sources":[{"alias":"i","sourceId":"$sourceId"}],"subject":"i",""" +
            """"columns":[{"name":"member","from":"i.member_id"},{"name":"total","from":"i.total"}]}"""
        node.datasetCommand(
            datasetId,
            "draft-dataset",
            """{"context":"shop","name":"invoices","definition":$definition}""",
            Who.EDITOR,
        ).assertOk()
        node.datasetCommand(datasetId, "publish-dataset", "{}", Who.EDITOR).assertOk()
        return datasetId
    }

    private fun adoptMemberSource(node: CatalogNode, warehouse: MemoryWarehouse) {
        val memberTable = WarehouseTable(
            MemoryWarehouse.DATABASE,
            "crm__member__state",
            "uuid-member-state",
            "ReplacingMergeTree",
            listOf(SourceColumn("tenant_id", "String"), SourceColumn("state", "String")),
            TableReadMode.FINAL,
        )
        warehouse.put(memberTable)
        warehouse.rows += CatalogRow(
            database = memberTable.database,
            table = memberTable.name,
            tableUuid = memberTable.uuid,
            role = "state",
            service = "crm-service",
            context = "crm",
            aggregate = "member",
            ownership = "OWNER",
            tenantColumn = "tenant_id",
            ownerColumn = "",
            spaceColumn = "",
            sensitive = emptyList(),
            references = emptyList(),
            eventRevisions = emptyMap(),
            fingerprint = "f-1",
            columnsHash = CatalogTrust.columnsHash(memberTable.columns),
            columns = memberTable.columns,
            writtenAt = "2026-10-19 10:00:00.000",
            writer = "wow_sink",
            access = "default",
        )
        val membersId = AnalyticsCatalogContext.sourceIdOf("warehouse", MemoryWarehouse.DATABASE, memberTable.name)
        eventually("members adopted") {
            node.get("/analytics-catalog/source/$membersId/state", Who.VIEWER).status == 200
        }
    }

    private companion object {
        const val INVOICES = "shop.invoices"

        /** The place of another tenant a service reserves, by the owner it names. */
        val SHARED = Scope(ownerId = "(shared)")

        /** Both routes refuse, in the words for a dataset no one serves. */
        val NOT_SERVED = List(2) { ReferenceActionErrors.DATASET_NOT_SERVED }

        /** The owning service's Manifest: a member with one command a row offers. */
        val CRM: Manifest = manifest(
            contexts = listOf(
                context(
                    name = "crm",
                    aggregates = listOf(
                        aggregate(
                            name = "member",
                            state = "#/\$defs/crm.State",
                            commands = listOf(command(name = "Suspend", schema = "#/\$defs/crm.Suspend")),
                        ),
                    ),
                ),
            ),
            defs = mapOf("crm.Suspend" to mapOf("type" to "object")),
        )

        const val REDACTED_ACCOUNT_ROW_JSON = """{
            "format":1,"database":"db","table":"shop__account__state",
            "table_uuid":"00000000-0000-0000-0000-000000000002",
            "role":"state_flat","service":"shop","context":"shop","aggregate":"account","ownership":"TENANT",
            "tenant_column":"tenant_id","owner_column":"","space_column":"",
            "sensitive":[
                {"path":"vip","level":"confidential","mask":"{\"redact\":true}","event":"","revision":0},
                {"path":"pin","level":"display","mask":"{\"redact\":true}","event":"","revision":0}
            ],
            "references":[],"event_revisions":{},"fingerprint":"fp-redact-1",
            "columns_hash":"h1",
            "columns":[
                {"name":"tenant_id","type":"String"},
                {"name":"vip","type":"Bool"},
                {"name":"pin","type":"Int64"}
            ],
            "written_at":"2026-12-01 10:00:00.000","writer":"wow_sink","access":"default",
            "declared_paths":[],"access_attributes":[],"access_policy_mode":"","access_policy_digest":"",
            "access_policy_rule":"","path_types":""
        }"""
    }
}
