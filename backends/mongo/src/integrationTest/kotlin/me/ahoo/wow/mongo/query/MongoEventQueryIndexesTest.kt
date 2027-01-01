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

package me.ahoo.wow.mongo.query

import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.mongo.MongoAccess
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoStore
import me.ahoo.wow.mongo.MongoStoreProvider
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.store.StoreConfig
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * The access indexes of a log collection: created as `ddl` says, sparse over each attribute's tenant-scoped key
 * (`access_key.<name>`, D420 / #8919), and taken by the `events` model's queries under an access policy (multikey for
 * a multiple attribute). Built-in attributes without a value are left out of `access` and `access_key`; declared
 * attributes without a value stay in `access` as explicit `null` or `[]` (for `isNull`/`isEmpty`, #7370) while adding
 * no entry to `access_key` or its sparse index.
 */
class MongoEventQueryIndexesTest {
    private val type = AggregateType("it_" + UUID.randomUUID().toString().replace("-", "").take(12), "order")
    private val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
    private val admin = MongoLogFixture.client.getDatabase(ADMIN)

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                type.context,
                aggregates = listOf(
                    AggregateManifest(
                        type.name,
                        state = StateManifest(Manifest.schemaRef("it.OrderState")),
                        access = listOf(
                            AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                            AccessAttributeManifest("teams", AccessAttributeManifest.Type.STRING, multiple = true),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf("it.OrderState" to mapOf("type" to "object")),
    )

    /**
     * Stream `n`, the first of its aggregate, of an owner and a space among a hundred, every third of neither (as E1's
     * aggregates are); every fourth has null `region` and empty `teams` (#8919); every fiftieth not stamped.
     */
    private fun stream(
        n: Int,
        region: String? = if (n % EMPTY_DECLARED == 0) null else "R${n % REGIONS}",
        teams: List<String> = if (n % EMPTY_DECLARED == 0) emptyList() else listOf("K${n % REGIONS}"),
    ): EventStreamRecord {
        val scope = if (n % NO_SCOPE == 0) Scope.NONE else Scope("u-${n % OWNERS}", "s-${n % OWNERS}")
        val access = AccessValues.ofStream(mapOf("region" to region, "teams" to teams), scope)
        return EventStreamRecord(
            ref = type.ref(if (n % 2 == 0) "t3" else "t4", "o-$n"),
            version = 1,
            commandId = "c-$n",
            requestId = "r-$n",
            commandType = "${type.context}.order.Create",
            commitTime = n.toLong(),
            events = listOf(EventRecord("${type.context}.order.Created", 1, "{}")),
            scope = scope,
            access = access.takeUnless { n % UNSTAMPED == 0 },
            appendId = "append-$n",
        )
    }

    /** The log of [ROWS] streams of [type] and its planned access indexes, created when [create] says. */
    private suspend fun planned(create: Boolean = true): Pair<MongoEventLog, List<MongoQueryIndex>> {
        val log = MongoLogFixture.log(PARTITIONS, type.context, listOf(type.name))
        for (chunk in (0 until ROWS).chunked(BATCH)) {
            log.appendAll(chunk.map { Append.of(stream(it)) })
        }
        val declarations = QueryIndexDeclaration.accessOf(manifest, type.context, type.name) +
            QueryIndexDeclaration.BUILT_IN_ACCESS
        val indexes = MongoQueryIndexes.planLog(type.context, type.name, QueryIndexPlan.of(schema(), declarations))
        if (create) {
            MongoQueryIndexManagement.manage(
                database,
                admin,
                Ddl.AUTO,
                collection().namespace.collectionName,
                indexes
            ) {
                log.createCollection(type.name)
            }
        }
        return log to indexes
    }

    private fun collection() = database.getCollection(MongoNames.of(MongoEventLog.PREFIX, type.context, type.name))

    /**
     * The entries of each index of the collection, as `validate` counts them: a mongos replies with each shard's own
     * counts under `raw`, which add up.
     */
    private fun keysPerIndex(): Map<String, Int> {
        val reply = database.runCommand(Document("validate", collection().namespace.collectionName))
        val replies = reply.get("raw", Document::class.java)?.values?.map { it as Document } ?: listOf(reply)
        return replies.flatMap { it.get("keysPerIndex", Document::class.java).entries }
            .groupBy({ it.key }, { (it.value as Number).toInt() })
            .mapValues { (_, counts) -> counts.sum() }
    }

    @Test
    fun `a store's events query indexes should be built on the primary at majority, waited for as long as they take`():
        Unit = runBlocking {
        MongoLogFixture.log(PARTITIONS, type.context, listOf(type.name))
        RecordingClient().use { recording ->
            // A store over a client of secondaryPreferred and w: 1, as a host may be given one.
            val store = MongoStore(
                StoreConfig.of("main", MongoStoreProvider.TYPE),
                recording.client,
                MongoLogFixture.DATABASE,
                operationTimeout = 7.seconds,
            )
            val declarations = QueryIndexDeclaration.accessOf(manifest, type.context, type.name) +
                QueryIndexDeclaration.BUILT_IN_ACCESS
            val plan = QueryIndexPlan.of(schema(), declarations)
            recording.sent.clear()
            val eventIndexes = checkNotNull(MongoQueries(store).events(StoreQueryOptions.DEFAULT).indexes)
            eventIndexes.manage(type, plan).created.assert().isNotEmpty()
            // As it then stands, through the port: nothing missing, building or unplanned, and nothing to drop.
            eventIndexes.inspect(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
            eventIndexes.dropUnplanned(type, plan).assert().isEmpty()
            // Listed from the primary, built at majority, each build waited for without a call's bound.
            val listing = recording.sent.first { it.name == "listIndexes" }
            listing.readPreference.assert().isNotEqualTo("secondaryPreferred")
            val builds = recording.sent.filter { it.name == "createIndexes" }
            builds.assert().isNotEmpty()
            builds.map { it.w }.distinct().assert().containsExactly("majority")
            builds.map { it.maxTimeMs }.distinct().assert().containsExactly(null)
            // Under validate/none, prepare creates no missing collection while still recording an existing unrecorded
            // log collection in the registry.
            val unprepared = AggregateType(type.context, "unprepared")
            listOf(Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                val configured = MongoStore(
                    StoreConfig.of("events-$ddl", MongoStoreProvider.TYPE, ddl = ddl),
                    MongoLogFixture.client,
                    MongoLogFixture.DATABASE,
                )
                configured.log(type.context, PARTITIONS)
                val configuredIndexes = checkNotNull(MongoQueries(configured).events(StoreQueryOptions.of(ddl)).indexes)
                runCatching { configuredIndexes.prepare(unprepared) }.exceptionOrNull()?.let { failure ->
                    ddl.assert().isEqualTo(Ddl.VALIDATE)
                    failure.assert().isInstanceOf(IllegalStateException::class.java)
                }
            }
            database.listCollectionNames().toList().assert()
                .doesNotContain(MongoQueryIndexes.logCollection(type.context, unprepared.name))
            val registry = database.getCollection(MongoEventLog.REGISTRY)
            val filter = Filters.and(Filters.eq("context", type.context), Filters.eq("aggregate", type.name))
            registry.deleteOne(filter).deletedCount.assert().isEqualTo(1L)
            val noneStore = MongoStore(
                StoreConfig.of("events-reregister", MongoStoreProvider.TYPE, ddl = Ddl.NONE),
                MongoLogFixture.client,
                MongoLogFixture.DATABASE,
            )
            noneStore.log(type.context, PARTITIONS)
            checkNotNull(MongoQueries(noneStore).events(StoreQueryOptions.of(Ddl.NONE)).indexes).prepare(type)
            registry.countDocuments(filter).assert().isEqualTo(1L)
        }
    }

    @Test
    fun `an earlier version's access indexes stay beside the managed ones, one of the same specification standing in`():
        Unit = runBlocking {
        val (log, indexes) = planned(create = false)
        indexes.map { it.keys }.assert().containsExactly(
            listOf("access_key.region"),
            listOf("access_key.teams"),
            listOf("access_key.owner"),
            listOf("access_key.space"),
        )
        indexes.map { QueryIndexNames.isManaged(it.name) }.distinct().assert().containsExactly(true)
        indexes.filter { it.sparse }.map { it.name.substringBefore(QueryIndexNames.MARK) }
            .assert().containsExactly("access_region", "access_teams", "access_owner", "access_space")
        // A collection an earlier version wrote holds its indexes under the declared names: the owner's of other
        // keys, the space's not sparse, the region's on access.region, and the teams' already sparse as planned.
        val partial = Document("version", Document("\$exists", true))
        log.createCollection(type.name)
        val earlier = IndexOptions().name("access_owner").partialFilterExpression(partial)
        collection().createIndex(Document("tenant_id", 1).append("access.owner", 1), earlier)
        collection().createIndex(Document("access_key.space", 1), IndexOptions().name("access_space"))
        collection().createIndex(
            Document("tenant_id", 1).append("access.region", 1),
            IndexOptions().name("access_region")
        )
        collection().createIndex(
            Document("access_key.teams", 1),
            IndexOptions().name("access_teams").sparse(true),
        )
        val name = collection().namespace.collectionName
        fun manage(ddl: Ddl) = MongoQueryIndexManagement.manage(database, admin, ddl, name, indexes)

        // MongoDB refuses a second index of one specification: the teams' index stands as the planned one.
        val built = indexes.filterNot { it.keys.contains("access_key.teams") }.map { it.name }
        manage(
            Ddl.VALIDATE
        ).assert().isEqualTo(QueryIndexReport(emptyList(), built, emptyList(), emptyList(), emptyList()))
        manage(Ddl.AUTO).created.assert().containsExactlyInAnyOrderElementsOf(built)
        manage(Ddl.VALIDATE).assert().isEqualTo(QueryIndexReport.NONE)
        // None of the earlier ones is managed: none is unplanned, and no drop removes one.
        MongoQueryIndexManagement.dropUnplanned(database, admin, Ddl.AUTO, name, indexes).assert().isEmpty()
        collection().listIndexes().map { it.getString("name") }.toList().assert()
            .containsAll(listOf("access_owner", "access_space", "access_region", "access_teams") + built)
    }

    @Test
    fun `the queries under a policy read the access indexes, a built-in's equality its tenant-scoped key`(): Unit =
        runBlocking {
            planned()
            val schema = schema()
            fun plan(filter: FilterExpression, tenants: List<String>? = listOf("t3")): String =
                collection().find(compiled(schema, filter, tenants)).limit(10).explain()
                    .get("queryPlanner", Document::class.java).get("winningPlan", Document::class.java).toJson()
            fun uses(stem: String) = "\"indexName\": \"$stem${QueryIndexNames.MARK}"
            val single = QueryField("access.region")
            val multiple = QueryField("access.teams")
            val owner = QueryField("access.owner")
            val space = QueryField("access.space")

            plan(EqualFilter(owner, "u-7")).assert().contains(uses("access_owner"))
            plan(EqualFilter(space, "s-7")).assert().contains(uses("access_space"))
            plan(EqualFilter(single, "R7")).assert().contains(uses("access_region"))
            plan(InFilter(single, listOf("R7", "R8"))).assert().contains(uses("access_region"))
            plan(StartsWithFilter(single, "R1")).assert().contains(uses("access_region"))
            plan(EqualFilter(multiple, "K7")).assert().contains(uses("access_teams"))
            plan(ContainsAllFilter(multiple, listOf("K7"))).assert().contains(uses("access_teams"))
            // A policy ORs its branches: each takes its own attribute's index.
            plan(OrFilter(listOf(EqualFilter(owner, "u-7"), EqualFilter(multiple, "K7"))))
                .assert().contains(uses("access_owner")).contains(uses("access_teams"))
            // A built-in's `$in` reads the keys of the tenant or tenants the query requires.
            plan(InFilter(owner, listOf("u-7", "u-8"))).assert().contains(uses("access_owner"))
                .contains(MongoAccess.key("t3", "u-7")).contains(MongoAccess.key("t3", "u-8"))
            plan(InFilter(owner, listOf("u-7")), tenants = listOf("t3", "t4")).assert().contains(uses("access_owner"))
                .contains(MongoAccess.key("t3", "u-7")).contains(MongoAccess.key("t4", "u-7"))
            // An operand admission lets through that is not a string, an equality to null or to a list, reads the
            // attribute itself; `eq null` matches what `isNull` does.
            fun compiledJson(filter: FilterExpression) = compiled(schema, filter).toBsonDocument().toJson()
            listOf(EqualFilter(owner, null), EqualFilter(owner, listOf("u-7", "u-8"))).forEach {
                compiledJson(it).assert().contains("\"access.owner\"").doesNotContain(MongoEventLog.ACCESS_KEY)
            }
            val unowned = collection().countDocuments(compiled(schema, IsNullFilter(owner)))
            unowned.assert().isPositive()
            collection().countDocuments(compiled(schema, EqualFilter(owner, null))).assert().isEqualTo(unowned)
            // The tenants a query requires: an `OR` that holds anything but tenants requires none, and an `AND` what all
            // its operands require.
            val t3 = TenantIdFilter("t3")
            val mixed = OrFilter(listOf(t3, EqualFilter(single, "R1")))
            plan(AndFilter(listOf(mixed, EqualFilter(owner, "u-7"))), tenants = null).assert()
                .doesNotContain(uses("access_owner"))
            val both = OrFilter(listOf(t3, TenantIdFilter("t4")))
            plan(AndFilter(listOf(both, t3, EqualFilter(owner, "u-7"))), tenants = null).assert()
                .contains(MongoAccess.key("t3", "u-7")).doesNotContain(MongoAccess.key("t4", "u-7"))
            // As intended: a query of every tenant has no tenant to scope a key with, and reads the attribute itself;
            // a negation and `isNull` read the attribute too, through another index's tenant range or a scan.
            plan(EqualFilter(owner, "u-7"), tenants = null).assert().doesNotContain(uses("access_owner"))
            plan(AndFilter(listOf(IsNotNullFilter(owner), NorFilter(listOf(EqualFilter(owner, "u-7"))))))
                .assert().doesNotContain(uses("access_owner"))
            plan(IsNullFilter(space)).assert().doesNotContain(uses("access_space"))
            plan(OrFilter(listOf(EqualFilter(owner, "u-7"), IsNullFilter(space))))
                .assert().doesNotContain(uses("access_owner"))
        }

    @Test
    fun `a stream without values for built-in or declared attributes adds no entry to their indexes, and every query finds its streams (#8919)`():
        Unit = runBlocking {
        planned()
        val schema = schema()
        val keys = keysPerIndex().mapKeys { (name, _) -> name.substringBefore(QueryIndexNames.MARK) }
        val stamped = (0 until ROWS).filter { it % UNSTAMPED != 0 }
        keys["access_owner"].assert().isEqualTo(stamped.count { it % NO_SCOPE != 0 })
        keys["access_space"].assert().isEqualTo(stamped.count { it % NO_SCOPE != 0 })
        // Empty declared attributes (null / []) stay in `access` for isNull/isEmpty, and add zero index entries (#8919).
        keys["access_region"].assert().isEqualTo(stamped.count { it % EMPTY_DECLARED != 0 })
        keys["access_teams"].assert().isEqualTo(stamped.count { it % EMPTY_DECLARED != 0 })
        // The equality finds what it found before: the key is the tenant's and the value's.
        val owner = EqualFilter(QueryField("access.owner"), "u-7")
        collection().countDocuments(compiled(schema, owner)).assert()
            .isEqualTo(stamped.count { it % 2 == 0 && it % NO_SCOPE != 0 && it % OWNERS == 7 }.toLong())
        val region = QueryField("access.region")
        val teams = QueryField("access.teams")
        collection().countDocuments(compiled(schema, EqualFilter(region, "R6"))).assert()
            .isEqualTo(stamped.count { it % 2 == 0 && it % EMPTY_DECLARED != 0 && it % REGIONS == 6 }.toLong())
        collection().countDocuments(compiled(schema, StartsWithFilter(region, "R6"))).assert()
            .isEqualTo(stamped.count { it % 2 == 0 && it % EMPTY_DECLARED != 0 && it % REGIONS == 6 }.toLong())
        collection().countDocuments(compiled(schema, ContainsAllFilter(teams, listOf("K6")))).assert()
            .isEqualTo(stamped.count { it % 2 == 0 && it % EMPTY_DECLARED != 0 && it % REGIONS == 6 }.toLong())
        // Declared IS_NULL (EXISTS AND IS_NULL) matches only stamped streams with explicit null, never unstamped ones.
        collection().countDocuments(compiled(schema, AndFilter(listOf(ExistsFilter(region), IsNullFilter(region)))))
            .assert().isEqualTo(stamped.count { it % 2 == 0 && it % EMPTY_DECLARED == 0 }.toLong())
        // Declared IS_EMPTY matches only stamped streams with explicit [].
        collection().countDocuments(compiled(schema, AndFilter(listOf(IsNotNullFilter(teams), IsEmptyFilter(teams)))))
            .assert().isEqualTo(stamped.count { it % 2 == 0 && it % EMPTY_DECLARED == 0 }.toLong())
        // `isNull` matches the attribute left out as a null, as it does a stream not stamped (a policy's query
        // guards those out with `access` IS NOT NULL; this filter is the bare one).
        collection().countDocuments(compiled(schema, IsNullFilter(QueryField("access.space")))).assert()
            .isEqualTo((0 until ROWS).count { it % 2 == 0 && (it % NO_SCOPE == 0 || it % UNSTAMPED == 0) }.toLong())
    }

    @Test
    fun `a stream without an owner or a space reads back with both null, appended or stamped`(): Unit = runBlocking {
        val log = MongoLogFixture.log(PARTITIONS, type.context, listOf(type.name))
        fun document(id: String) = checkNotNull(collection().find(Filters.eq("aggregate_id", id)).first())

        // Stream 12 has NO_SCOPE (12 % 3 == 0) and EMPTY_DECLARED (12 % 4 == 0): access_key is omitted completely.
        val emptyAll = stream(12)
        log.append(emptyAll)
        document("o-12").get("access", Document::class.java).keys.assert().containsExactly("region", "teams")
        document("o-12").containsKey(MongoEventLog.ACCESS_KEY).assert().isFalse()
        log.read(
            emptyAll.ref
        ).toList().single().access.assert().isEqualTo(emptyAll.access).containsKeys("owner", "space")

        val appended = stream(6)
        log.append(appended)
        document("o-6").get("access", Document::class.java).keys.assert().containsExactly("region", "teams")
        document("o-6").get(MongoEventLog.ACCESS_KEY, Document::class.java).assert().isEqualTo(
            Document("region", MongoAccess.key("t3", "R6")).append("teams", listOf(MongoAccess.key("t3", "K6"))),
        )
        suspend fun read() = log.read(appended.ref).toList().single().access
        read().assert().isEqualTo(appended.access).containsKeys("owner", "space")
        // The stream of an owner, a space and declared attributes keeps all their tenant-scoped keys, hidden from SPI.
        val owned = stream(8, region = "R8", teams = listOf("K8"))
        log.append(owned)
        val keys = Document("owner", MongoAccess.key("t3", "u-8"))
            .append("space", MongoAccess.key("t3", "s-8"))
            .append("region", MongoAccess.key("t3", "R8"))
            .append("teams", listOf(MongoAccess.key("t3", "K8")))
        document("o-8").get(MongoEventLog.ACCESS_KEY, Document::class.java).assert().isEqualTo(keys)
        log.read(owned.ref).toList().single().access.assert().isEqualTo(owned.access)

        val restamped = checkNotNull(stream(6, region = null, teams = emptyList()).access)
        log.accessWalks.stamp(
            AccessStamp(appended.ref, restamped, asOf = 1, epoch = 1, from = 1, until = 2)
        ).assert().isEqualTo(1)
        document("o-6").get("access", Document::class.java).keys.assert().containsExactly("region", "teams")
        document("o-6").containsKey(MongoEventLog.ACCESS_KEY).assert().isFalse()
        read().assert().isEqualTo(restamped)
        val noSpace = compiled(schema(), IsNullFilter(QueryField("access.space")))
        collection().countDocuments(noSpace).assert().isEqualTo(2L)

        // Equality and negation over a built-in access attribute match by tenant-scoped key.
        val ownedBy = EqualFilter(QueryField("access.owner"), "u-8")
        collection().countDocuments(compiled(schema(), ownedBy)).assert().isEqualTo(1L)
        val notOwnedBy = AndFilter(listOf(IsNotNullFilter(QueryField("access.owner")), NorFilter(listOf(ownedBy))))
        collection().countDocuments(compiled(schema(), notOwnedBy)).assert().isEqualTo(0L)
    }

/** The `events` schema of [type] over this log, as the query engine compiles it. */
    private suspend fun schema() = QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
        .compile(
            QuerySchemaContext(QueryModelRef.Events(type)),
            checkNotNull(
                MongoEventQueryStorage(
                    MongoLogFixture.client,
                    MongoLogFixture.DATABASE,
                    type.context
                ).binding(type)
            ).storage,
        )
        .schema()

/**
     * [filter] in [tenants], every tenant when null, compiled as an `events` query is, with the streams' scope, the
     * indexes' partial filter.
     */
    private fun compiled(
        schema: QueryModelSchema,
        filter: FilterExpression,
        tenants: List<String>? = listOf(
            "t3"
        )
    ): Bson {
        val required = tenants?.map(::TenantIdFilter)?.let { it.singleOrNull() ?: OrFilter(it) }
        val admitted = QueryAdmission.Trusted.list(
            ListQuery(AndFilter(listOfNotNull(required, filter)), limit = 10),
            schema,
        )
        return Filters.and(Filters.exists("version"), MongoMatchCompiler.compile(admitted.query.filter, admitted))
    }

    private companion object {
        const val PARTITIONS = 4
        const val ROWS = 2_000
        const val BATCH = 200
        const val OWNERS = 100
        const val REGIONS = 10
        const val UNSTAMPED = 50
        const val NO_SCOPE = 3
        const val EMPTY_DECLARED = 4
    }
}
