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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitiveValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceTableMissing
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DRAFT_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.MEMBERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test

class DatasetBinderTest {
    private fun bound(definition: DatasetDefinition, sources: Map<String, SourceState?> = SOURCES): BoundDataset =
        (DatasetBinder.bind(definition, sources) as DatasetBinder.Result.Bound).dataset

    private fun problems(definition: DatasetDefinition, sources: Map<String, SourceState?> = SOURCES): List<String> =
        (DatasetBinder.bind(definition, sources) as DatasetBinder.Result.Invalid).problems

    private fun column(name: String, from: String? = null, expression: String? = null, sensitivity: DatasetSensitivity? = null) =
        DEFINITION.copy(columns = DEFINITION.columns + DatasetColumn(name, from, expression, sensitivity = sensitivity))

    @Test
    fun `a definition should bind its sources and joins, each column protected as its lineage says`() {
        val dataset = bound(DEFINITION)
        dataset.subject.id.assert().isEqualTo(ORDERS_ID)
        dataset.sources.map { it.id }.assert().containsExactly(ORDERS_ID, MEMBERS_ID, REGIONS_ID)
        dataset.joins.map { it.kind }.assert().containsExactly(DatasetJoinKind.LEFT, DatasetJoinKind.INNER)
        dataset.tenantless.assert().isFalse()
        dataset.identity.assert().isEqualTo("order_id")
        dataset.eventTime.assert().isEqualTo("month")
        dataset.filters.assert().hasSize(1)
        dataset.approvals.assert().isEmpty()
        val columns = dataset.columns.associateBy { it.name }
        // A value keeps its source's mask; a value inside a JSON column, the mask of that value.
        columns.getValue("phone").sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY, 3, 0))
        columns.getValue("phone").title.assert().isEqualTo("Phone")
        columns.getValue("member_phone").sensitivity.assert()
            .isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4))
        columns.getValue("region").sensitivity.assert().isNull()
        columns.getValue("month").computed.assert().isTrue()
        columns.getValue("month").sensitivity.assert().isNull()
    }

    @Test
    fun `a value holding sensitive ones should take their highest level, fully masked`() {
        val columns = bound(
            DEFINITION.copy(
                columns = listOf(
                    DatasetColumn("customer", from = "m.state.customer"),
                    DatasetColumn("state", from = "m.state"),
                    DatasetColumn("card", from = "m.state.card.number"),
                ),
                identity = null,
                eventTime = null,
            ),
        ).columns.associateBy { it.name }
        columns.getValue("customer").sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY))
        columns.getValue("state").sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
        columns.getValue("card").sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
    }

    @Test
    fun `a computed column of sensitive values, or a lower protection than the lineage's, should take an approver`() {
        val computed = bound(column("masked", expression = "concat(substring(o.phone, 1, 3), '****')"))
        computed.columns.last().sensitivity.assert()
            .isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY, redact = true))
        computed.approvals.single().assert().isEqualTo(
            DatasetApproval.SensitiveRead(
                use = DatasetReadUse.COLUMN,
                name = "masked",
                values = listOf(DatasetSensitiveValue("o.phone", SensitivityLevel.DISPLAY)),
            ),
        )
        val lowered = bound(column("open_phone", from = "o.phone", sensitivity = DatasetSensitivity()))
        lowered.columns.last().sensitivity.assert().isNull()
        lowered.approvals.single().assert().isEqualTo(
            DatasetApproval.ProtectionLowered(
                column = "open_phone",
                given = DatasetSensitivity(),
                lineage = DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 3),
            ),
        )
        val tighter = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, keepPrefix = 2)
        val tightened = bound(column("hidden_phone", from = "o.phone", sensitivity = tighter))
        tightened.columns.last().sensitivity.assert().isEqualTo(tighter)
        tightened.approvals.assert().isEmpty()
        val widenedOnRaisePrefix = bound(
            column(
                "wide_phone_prefix",
                from = "o.phone",
                sensitivity = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, keepPrefix = 100),
            ),
        )
        widenedOnRaisePrefix.approvals.single().assert().isEqualTo(
            DatasetApproval.ProtectionLowered(
                column = "wide_phone_prefix",
                given = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, keepPrefix = 100),
                lineage = DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 3),
            ),
        )
        val widenedOnRaiseSuffix = bound(
            column(
                "wide_phone_suffix",
                from = "o.phone",
                sensitivity = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, keepSuffix = 2),
            ),
        )
        widenedOnRaiseSuffix.approvals.single().assert().isEqualTo(
            DatasetApproval.ProtectionLowered(
                column = "wide_phone_suffix",
                given = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, keepSuffix = 2),
                lineage = DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 3),
            ),
        )
        val confidential =
            bound(column("amount_level", from = "o.amount", sensitivity = DatasetSensitivity(SensitivityLevel.DISPLAY)))
        // A number's mask would be as long as its text: it is redacted, which takes no approver.
        confidential.columns.last().sensitivity.assert()
            .isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY, redact = true))
        confidential.approvals.assert().isEmpty()
    }

    @Test
    fun `a value its source redacts should stay redacted, whatever reads it, unless an approver lowers it`() {
        fun orders(vararg marks: FieldSensitivity) = SOURCES + (
            ORDERS_ID to DatasetFixtures.analyst(
                "orders",
                DatasetFixtures.ORDERS.columns,
                tenant = "tenant",
                sensitivity = marks.toList(),
            )
            )
        val redacted = FieldSensitivity("phone", SensitivityLevel.DISPLAY, redact = true)
        val sources = orders(redacted)
        val lineage = DatasetSensitivity(SensitivityLevel.DISPLAY, redact = true)
        fun read(given: DatasetSensitivity?) = bound(
            DEFINITION.copy(
                columns = listOf(DatasetColumn("phone_again", from = "o.phone", sensitivity = given)),
                identity = null,
                eventTime = null,
            ),
            sources,
        )

        read(given = null).columns.single().sensitivity.assert().isEqualTo(lineage)
        // As protected or more, and keeping nothing: it says no less than its source, so it is redacted too.
        listOf(SensitivityLevel.DISPLAY, SensitivityLevel.CONFIDENTIAL).forEach { level ->
            val kept = read(DatasetSensitivity(level))
            kept.columns.single().sensitivity.assert().isEqualTo(DatasetSensitivity(level, redact = true))
            kept.approvals.assert().isEmpty()
        }
        // Characters of it are another matter, at any level.
        listOf(SensitivityLevel.DISPLAY, SensitivityLevel.CONFIDENTIAL).forEach { level ->
            val given = DatasetSensitivity(level, keepSuffix = 4)
            read(given).approvals.assert()
                .containsExactly(DatasetApproval.ProtectionLowered("phone_again", given = given, lineage = lineage))
        }

        // Computed from it and a more sensitive value that is only masked: redacted, at the higher level.
        val computed = bound(
            column("both", expression = "concat(o.phone, toString(o.amount))"),
            orders(redacted, FieldSensitivity("amount", SensitivityLevel.CONFIDENTIAL, keepPrefix = 1)),
        )
        val both = DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, redact = true)
        computed.columns.last().sensitivity.assert().isEqualTo(both)
        val refs = listOf(DatasetExpression.Ref("o", "phone"), DatasetExpression.Ref("o", "amount"))
        listOf(true, false).forEach { computed.scope.sensitivityOf(refs, keepMask = it).assert().isEqualTo(both) }
    }

    @Test
    fun `a redacted column should keep no character, and name its level`() {
        problems(column("x", from = "o.phone", sensitivity = DatasetSensitivity(redact = true))).assert()
            .containsExactly("The column x is redacted: name the level it is sensitive at.")
        val both = DatasetSensitivity(SensitivityLevel.DISPLAY, keepPrefix = 3, redact = true)
        problems(column("x", from = "o.phone", sensitivity = both)).assert()
            .containsExactly("The column x is redacted: it keeps no characters.")
        problems(column("x", from = "o.phone", sensitivity = both.copy(keepPrefix = 0, keepSuffix = 1))).assert()
            .containsExactly("The column x is redacted: it keeps no characters.")
        val redacted = both.copy(keepPrefix = 0)
        bound(column("x", from = "o.phone", sensitivity = redacted)).columns.last().sensitivity.assert()
            .isEqualTo(redacted)
    }

    @Test
    fun `a shared dimension as the subject should join shared dimensions only`() {
        val regions = DatasetDefinition(
            sources = listOf(DatasetSource("r", REGIONS_ID), DatasetSource("o", ORDERS_ID)),
            subject = "r",
            joins = listOf(DatasetJoin("o", listOf(DatasetJoinKey("r.code", "o.region")))),
            columns = listOf(DatasetColumn("name", from = "r.name")),
        )
        problems(regions).assert().containsExactlyInAnyOrder(
            "The join of o brings a tenant's rows into a shared dimension's dataset, which has no tenant column to keep " +
                "them apart.",
            "The join of o reads the source $ORDERS_ID, whose rows belong to the owners or spaces its columns [owner] " +
                "name: an analyst's table has no access rule to hold them to, and the dataset's scope is its subject's " +
                "alone. Make it the subject, or join it with accessMode REFERENCE_ONLY, which takes an approver and " +
                "reads no sensitive value.",
        )
        val alone = bound(regions.copy(sources = regions.sources.take(1), joins = emptyList()))
        alone.tenantless.assert().isTrue()
    }

    @Test
    fun `a join should key on the tenant of a tenant's source joined before it`() {
        val noTenant = DEFINITION.copy(
            joins = listOf(
                DatasetJoin("m", listOf(DatasetJoinKey("o.member_id", "m.id"))),
                DEFINITION.joins[1],
            ),
        )
        problems(noTenant).single().assert().contains("The join of m keys on no tenant")
        // A shared dimension's column is no tenant to key on.
        val throughRegion = DEFINITION.copy(
            joins = listOf(
                DEFINITION.joins[1],
                DatasetJoin("m", listOf(DatasetJoinKey("r.code", "m.tenant_id"))),
            ),
        )
        problems(throughRegion).single().assert().contains("keys on no tenant")
        // The tenant column of one side paired with another column of the other keeps no tenant's rows apart.
        val halfTenant = DEFINITION.copy(
            joins = listOf(
                DatasetJoin("m", listOf(DatasetJoinKey("o.tenant", "m.id"))),
                DEFINITION.joins[1],
            ),
        )
        problems(halfTenant).single().assert().contains("The join of m keys on no tenant")
    }

    @Test
    fun `joins should bring each source in once, after what their keys read`() {
        problems(DEFINITION.copy(joins = DEFINITION.joins.take(1))).assert()
            .containsExactly("The source r is never joined.", "The column region reads r.name before r is joined.")
        problems(DEFINITION.copy(joins = DEFINITION.joins + DEFINITION.joins[1])).assert()
            .containsExactly("The join of r: a source is joined once.")
        problems(
            DEFINITION.copy(joins = DEFINITION.joins + DatasetJoin("o", listOf(DatasetJoinKey("o.tenant", "o.tenant"))))
        )
            .first().assert().isEqualTo("The join of o: the subject is not joined.")
        problems(
            DEFINITION.copy(joins = DEFINITION.joins + DatasetJoin("x", listOf(DatasetJoinKey("o.tenant", "x.tenant"))))
        )
            .assert().contains("The join of x: x is not an alias of the sources.")
        problems(DEFINITION.copy(joins = listOf(DEFINITION.joins[0], DatasetJoin("r", emptyList()))))
            .assert().containsExactly("The join of r has no key.")
        val before = DEFINITION.copy(
            joins = listOf(DatasetJoin("r", listOf(DatasetJoinKey("m.id", "r.code"))), DEFINITION.joins[0]),
        )
        problems(before).assert().contains("The join of r reads m.id before m is joined.")
        val crossed = DEFINITION.copy(
            joins = listOf(DEFINITION.joins[0], DatasetJoin("r", listOf(DatasetJoinKey("o.region", "o.region")))),
        )
        problems(crossed).assert().contains("The join of r reads o.region before o is joined.")
        val undeclaredPath = DEFINITION.copy(
            joins = listOf(
                DatasetJoin(
                    "m",
                    listOf(DatasetJoinKey("o.tenant", "m.tenant_id"), DatasetJoinKey("o.member_id", "m.state.id"))
                ),
                DEFINITION.joins[1],
            ),
        )
        problems(undeclaredPath).assert()
            .containsExactly("The join of m reads m.state.id: state.id is not declared by the schema of shop.member.")
        val expression = DEFINITION.copy(
            joins = listOf(DEFINITION.joins[0], DatasetJoin("r", listOf(DatasetJoinKey("lower(o.region)", "r.code")))),
        )
        problems(expression).assert().containsExactly("The join of r is lower(o.region): a reference <alias>.<column>.")
        val malformed = DEFINITION.copy(
            joins = listOf(DEFINITION.joins[0], DatasetJoin("r", listOf(DatasetJoinKey("o.", "r.code")))),
        )
        problems(malformed).single().assert().contains("ends with a dot")
    }

    @Test
    fun `the sources should be usable, under unique aliases, on one warehouse`() {
        val sources = DEFINITION.sources
        problems(DEFINITION.copy(sources = sources + DatasetSource("d", DRAFT_ID))).assert()
            .contains("The source $DRAFT_ID is a draft: it is reviewed first.")
        problems(DEFINITION.copy(sources = sources + DatasetSource("x", "nothing"))).assert()
            .contains("The catalog has no source nothing.")
        problems(DEFINITION, SOURCES + (MEMBERS_ID to null)).assert().contains("The catalog has no source $MEMBERS_ID.")
        problems(DEFINITION, SOURCES + (MEMBERS_ID to SourceState())).assert()
            .contains("The catalog has no source $MEMBERS_ID.")
        val missing = DatasetFixtures.analyst("regions", listOf(SourceColumn("code", "String")), tenantless = true)
            .apply { onSourcing(SourceTableMissing) }
        problems(
            DEFINITION,
            SOURCES + (REGIONS_ID to missing)
        ).assert().contains("The source $REGIONS_ID's table is gone.")
        problems(DEFINITION.copy(sources = sources + DatasetSource("o", ORDERS_ID))).assert()
            .contains("The alias o names one source only.")
        problems(DEFINITION.copy(sources = sources + DatasetSource("not-a-name", ORDERS_ID))).assert()
            .contains("The alias not-a-name is not a name: letters, digits and _.")
        val elsewhere = DatasetFixtures.analyst(
            "regions",
            listOf(SourceColumn("code", "String"), SourceColumn("name", "String")),
            tenantless = true,
            connection = "other",
        )
        problems(DEFINITION, SOURCES + (REGIONS_ID to elsewhere)).single().assert().contains("one warehouse only")
        problems(DEFINITION.copy(sources = emptyList(), joins = emptyList())).assert()
            .contains("A dataset reads one source at least.")
        problems(DEFINITION.copy(subject = "x")).assert().contains("The subject x is not an alias of the sources.")
    }

    @Test
    fun `each column should be a named value of the sources, or an expression of them`() {
        problems(
            column("1st", from = "o.amount")
        ).assert().containsExactly("The column 1st is not a name: letters, digits and _.")
        problems(column("tenant_id", from = "o.tenant")).single().assert().contains("the subject's scope column")
        problems(
            column("amount", from = "o.amount")
        ).assert().containsExactly("The column amount is declared once only.")
        problems(column("both", from = "o.amount", expression = "o.amount")).single().assert()
            .contains("either from a source's value or an expression")
        problems(column("neither")).single().assert().contains("either from a source's value or an expression")
        problems(column("x", from = "o.nothing")).single().assert()
            .isEqualTo("The column x reads o.nothing: nothing is not a column of analytics.orders.")
        problems(
            column("x", from = "o.amount.cents")
        ).single().assert().contains("amount is Decimal(18, 2), not a JSON value")
        problems(column("x", from = "y.amount")).single().assert().contains("y is not an alias of the sources")
        problems(column("x", expression = "sleep(3)")).single().assert().contains("calls sleep")
        problems(column("x", from = "o.amount", sensitivity = DatasetSensitivity(keepPrefix = -1))).single().assert()
            .contains("keeps no negative number")
        problems(DEFINITION.copy(columns = emptyList(), identity = null, eventTime = null)).assert()
            .containsExactly("A dataset shows one column at least.")
        problems(
            DEFINITION.copy(identity = "nothing")
        ).assert().containsExactly("nothing is not a column of the dataset.")
        problems(DEFINITION.copy(filters = listOf("o.nothing = 1", "o.amount >"))).assert().containsExactly(
            "The filter 1 reads o.nothing: nothing is not a column of analytics.orders.",
            "The filter 2: The expression [o.amount >] ends too early.",
        )
        // A decimal digit that is not ASCII is no number: a problem of the definition, not a failure (#7214).
        problems(DEFINITION.copy(filters = listOf("o.amount > ٣"))).assert()
            .containsExactly("The filter 1: The expression [o.amount > ٣] has ٣.")
    }

    @Test
    fun `a reference to an unusable source should add no problem of its own`() {
        problems(DEFINITION, SOURCES + (MEMBERS_ID to DatasetFixtures.DRAFT)).assert()
            .containsExactly("The source $MEMBERS_ID is a draft: it is reviewed first.")
    }

    @Test
    fun `an unreviewed value should not be sensitive, a strategy mask a full one`() {
        val strategy = DatasetFixtures.analyst(
            "orders",
            DatasetFixtures.ORDERS.columns,
            tenant = "tenant",
            sensitivity = listOf(
                FieldSensitivity("phone", SensitivityLevel.DISPLAY, keepPrefix = 3, strategy = "phone")
            ),
        )
        bound(DEFINITION, SOURCES + (ORDERS_ID to strategy)).columns.first { it.name == "phone" }.sensitivity.assert()
            .isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY))
    }

    @Test
    fun `a value a source declares a reference, or a Wow table's aggregate id, should refer to its aggregate`() {
        val orders = DatasetFixtures.analyst(
            "orders",
            DatasetFixtures.ORDERS.columns,
            tenant = "tenant",
            sensitivity = DatasetFixtures.ORDERS.sensitivity,
            references = listOf(me.ahoo.wow.analytics.catalog.api.source.SourceReference("member_id", "crm", "member")),
        )
        val members = DatasetFixtures.MEMBERS.let { wow ->
            SourceState().apply {
                onSourcing(
                    me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted(
                        connection = wow.connection,
                        engine = wow.engine,
                        database = wow.database,
                        table = wow.table,
                        tableUuid = wow.tableUuid,
                        tableEngine = wow.tableEngine,
                        columns = wow.columns + SourceColumn("aggregate_id", "String"),
                        enrichment = wow.enrichment!!,
                        tenantColumn = "tenant_id",
                        references = listOf(
                            me.ahoo.wow.analytics.catalog.api.source.SourceReference("state.cardId", "pay", "card"),
                        ),
                        declaredPaths = listOf("state.cardId"),
                        describedColumns = wow.columns + SourceColumn("aggregate_id", "String"),
                        tableReadMode = TableReadMode.FINAL,
                    ),
                )
            }
        }
        val columns = bound(
            DEFINITION.copy(
                columns = listOf(
                    DatasetColumn("member", from = "o.member_id"),
                    DatasetColumn("member_aggregate", from = "m.aggregate_id"),
                    DatasetColumn("card", from = "m.state.cardId"),
                    DatasetColumn("plain", from = "o.amount"),
                    DatasetColumn("computed", expression = "lower(o.member_id)"),
                ),
                identity = null,
                eventTime = null,
            ),
            SOURCES + (ORDERS_ID to orders) + (MEMBERS_ID to members),
        ).columns.associate { it.name to it.reference }
        columns.assert().isEqualTo(
            mapOf(
                "member" to DatasetReference("crm", "member"),
                "member_aggregate" to DatasetReference("shop", "member"),
                "card" to DatasetReference("pay", "card"),
                "plain" to null,
                "computed" to null,
            ),
        )
    }

    @Test
    fun `a Wow source whose aggregate an access policy governs should be read by no dataset of the catalog`() {
        val governed = SOURCES + (MEMBERS_ID to DatasetFixtures.members(access = "policy"))
        fun absent(sources: Map<String, SourceState?>) =
            (DatasetBinder.bind(DEFINITION, sources) as DatasetBinder.Result.Invalid).absent

        // Joined: the policy of the members decides their rows, which the catalog cannot evaluate.
        absent(governed).assert().isFalse()
        // Invalid for another reason, a source missing: no version is forbidden to serve for it.
        absent(SOURCES - ORDERS_ID).assert().isTrue()
        problems(DEFINITION, governed).single().assert()
            .contains("The source $MEMBERS_ID cannot be read by the catalog's datasets")
            .contains("the access policy of shop.member decides its rows")
            .contains("Serve this dataset from that service instead", "scope.access")
        // The subject alike.
        val members = DatasetDefinition(
            sources = listOf(DatasetSource("m", MEMBERS_ID)),
            subject = "m",
            columns = listOf(DatasetColumn("state", from = "m.state")),
        )
        problems(members, governed).single().assert().contains("the access policy of shop.member decides its rows")
        // A row of a Sink whose node has no query engine says nothing of a policy: read as one.
        problems(members, SOURCES + (MEMBERS_ID to DatasetFixtures.members(access = ""))).single().assert()
            .contains("does not say whether an access policy decides the rows of shop.member")
        // Its service says the default rule reads them: the dataset binds as before.
        bound(members).subject.id.assert().isEqualTo(MEMBERS_ID)
        // Only `default` says so: a value this catalog does not know, a pre-release row's `DEFAULT` among them, is a
        // policy's.
        listOf("DEFAULT", "inherited").forEach { access ->
            problems(members, SOURCES + (MEMBERS_ID to DatasetFixtures.members(access = access))).single().assert()
                .contains("the access policy of shop.member decides its rows")
        }
    }

    @Test
    fun `governed source with missing access_attributes or missing physical access columns emits the right refusal`() {
        fun governedMembers(
            extraColumns: List<SourceColumn>,
            accessAttributes: List<me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute> = emptyList(),
        ): SourceState = SourceState().apply {
            val baseColumns = listOf(
                SourceColumn("id", "String"),
                SourceColumn("tenant_id", "String"),
                SourceColumn("owner_id", "String"),
                SourceColumn("space_id", "String"),
                SourceColumn("state", "String"),
                SourceColumn("version", "UInt32"),
            )
            onSourcing(
                me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted(
                    connection = FakeCatalog.CONNECTION,
                    engine = "clickhouse",
                    database = FakeCatalog.DATABASE,
                    table = "shop__member__state",
                    tableUuid = "uuid-members",
                    tableEngine = "ReplacingMergeTree",
                    columns = baseColumns + extraColumns,
                    enrichment = me.ahoo.wow.analytics.catalog.api.source.WowEnrichment(
                        service = "shop-service",
                        context = "shop",
                        aggregate = "member",
                        role = "state",
                        ownership = "TENANT",
                        fingerprint = "f",
                        writer = "wow_sink",
                        writtenAt = "t",
                        access = "policy",
                        accessAttributes = accessAttributes,
                    ),
                    tenantColumn = "tenant_id",
                    ownerColumn = "owner_id",
                    spaceColumn = "space_id",
                    describedColumns = baseColumns + extraColumns,
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }

        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("m", MEMBERS_ID)),
            subject = "m",
            columns = listOf(DatasetColumn("id", from = "m.id")),
        )

        // Case 1: Physical access / access_* columns exist, but wow_catalog has no access_attributes metadata:
        // falls through to the owning-service refusal.
        val missingMetadata = governedMembers(
            extraColumns = listOf(
                SourceColumn("access", "String"),
                SourceColumn("access_region", "String"),
            ),
            accessAttributes = emptyList(),
        )
        val missingMetadataResult = DatasetBinder.bind(definition, SOURCES + (MEMBERS_ID to missingMetadata))
            as DatasetBinder.Result.Invalid
        missingMetadataResult.absent.assert().isFalse()
        missingMetadataResult.problems.single().assert()
            .contains("only the service that owns shop.member can evaluate the policy")
            .contains("scope.access")
            .doesNotContain("Upgrade the owning service")

        // Case 2: access_attributes is populated, but one or more physical access/access_* columns are missing.
        val missingAttrColumn = governedMembers(
            extraColumns = listOf(SourceColumn("access", "String")),
            accessAttributes = listOf(
                me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute("region", "string"),
            ),
        )
        val missingAttrResult = DatasetBinder.bind(definition, SOURCES + (MEMBERS_ID to missingAttrColumn))
            as DatasetBinder.Result.Invalid
        missingAttrResult.absent.assert().isFalse()
        missingAttrResult.problems.single().assert()
            .contains("access_region")
            .contains("ClickHouse")
            .doesNotContain("only the service that owns shop.member can evaluate the policy")

        val missingRawAccessColumn = governedMembers(
            extraColumns = listOf(SourceColumn("access_region", "String")),
            accessAttributes = listOf(
                me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute("region", "string"),
            ),
        )
        val missingRawAccessResult = DatasetBinder.bind(definition, SOURCES + (MEMBERS_ID to missingRawAccessColumn))
            as DatasetBinder.Result.Invalid
        missingRawAccessResult.absent.assert().isFalse()
        missingRawAccessResult.problems.single().assert()
            .contains("access")
            .contains("ClickHouse")

        // Case 3: Physical access_* column exists without raw access column and without access_attributes metadata.
        val attrOnlyMissingMetadata = governedMembers(
            extraColumns = listOf(SourceColumn("access_region", "String")),
            accessAttributes = emptyList(),
        )
        val attrOnlyResult = DatasetBinder.bind(definition, SOURCES + (MEMBERS_ID to attrOnlyMissingMetadata))
            as DatasetBinder.Result.Invalid
        attrOnlyResult.absent.assert().isFalse()
        attrOnlyResult.problems.single().assert()
            .contains("only the service that owns shop.member can evaluate the policy")
            .contains("scope.access")
            .doesNotContain("Upgrade the owning service")
    }

    @Test
    fun `in and not in filters or computed expressions with a null literal should be refused (#9412)`() {
        val orders = DatasetFixtures.analyst(
            "orders",
            listOf(
                SourceColumn("tenant", "String"),
                SourceColumn("status", "String"),
                SourceColumn("region", "LowCardinality(Nullable(String))"),
            ),
            tenant = "tenant",
        )
        val sources = mapOf("orders" to orders)
        fun definition(filters: List<String> = emptyList(), extraColumns: List<DatasetColumn> = emptyList()) =
            DatasetDefinition(
                sources = listOf(DatasetSource("o", "orders")),
                subject = "o",
                columns = listOf(DatasetColumn("status", from = "o.status")) + extraColumns,
                filters = filters,
            )

        problems(definition(filters = listOf("o.region in ('EU', null)")), sources).single().assert()
            .contains("The filter 1")
            .contains("has null in an in list: write is null with or instead")
        problems(definition(filters = listOf("o.region not in ('EU', null)")), sources).single().assert()
            .contains("The filter 1")
            .contains("has null in a not in list: write is not null with and instead")
        problems(
            definition(
                extraColumns = listOf(DatasetColumn("bucket", expression = "if(o.region in ('EU', null), 1, 0)"))
            ),
            sources,
        ).single().assert()
            .contains("The column bucket")
            .contains("has null in an in list: write is null with or instead")

        // Positive controls: lists without a null literal, explicit is null / is not null, and the string literal 'null'.
        bound(definition(filters = listOf("o.region in ('EU', 'US') or o.region is null")), sources)
            .filters.assert().hasSize(1)
        bound(definition(filters = listOf("o.region not in ('EU', 'US') and o.region is not null")), sources)
            .filters.assert().hasSize(1)
        bound(definition(filters = listOf("o.region in ('EU', 'null')")), sources)
            .filters.assert().hasSize(1)
    }
}
