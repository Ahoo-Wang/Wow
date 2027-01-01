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

package me.ahoo.wow.query.tck

import kotlinx.coroutines.flow.toList
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryTimeoutException
import me.ahoo.wow.query.events.EventQueryGateways
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.policy.AccessFilters
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration

/**
 * The contract of an `events` query backend: every events backend passes it. A backend's test extends
 * it, stores the streams each test gives in [store], and supplies its binding of an aggregate type in [binding].
 *
 * A record is one stream ([me.ahoo.wow.query.events.EventStreamRecords.stored]); the schema is compiled as the Catalog
 * compiles it, from the test [manifest] ([EventsQuerySchemas]) and the backend's storage facts. Each test runs on its
 * own aggregate type (a fresh context). Queries are admitted through [QueryAdmission.Trusted] and run through the
 * core's query shapes, except the gateway tests, which run the whole admission and read each record as the model
 * shows it.
 *
 * The streams ([streams]): `o1` and `o2` of [TENANT], `o3` of [OTHER_TENANT]. `o1` v2 commits two `ItemAdded`; `o2` v2
 * one stored under its alias `LineAdded`; `o1` v3 an `OrderPaid` stored at revision 1 (the Manifest's is 2, so its
 * body paths are not filtered); `o1` v4 only the retired `LegacyNoted`.
 *
 * The cases come in families, each a parent class of this one ([EventQueryFixtures] lists them); this class
 * holds every family but the per-event analytics ([EventAnalyticsCases]).
 */
@WowSpi
abstract class EventQueryBackendSpec : EventMatrixCases() {
    // Records and system fields

    @Test
    fun `a record is one stream with its system fields and its events as stored`() = blocking {
        val fixture = given()
        val record = fixture.list(
            ListQuery(AndFilter(listOf(AggregateIdFilter("o1"), EqualFilter(VERSION, 1))))
        ).single()
        record.path("aggregateId").stringValue().assert().isEqualTo("o1")
        record.path("tenantId").stringValue().assert().isEqualTo(TENANT)
        record.path("version").intValue().assert().isEqualTo(1)
        record.path("commitTime").longValue().assert().isEqualTo(T0)
        record.path("commandId").stringValue().assert().isEqualTo("o1-command-1")
        record.path("requestId").stringValue().assert().isEqualTo("o1-request-1")
        record.path("commandType").stringValue().assert().isEqualTo("${type.context}.${type.name}.Command")
        record.path("ownerId").stringValue().assert().isEqualTo("owner-1")
        record.path("spaceId").isNull.assert().isTrue()
        record.path("operator").path("id").stringValue().assert().isEqualTo("user-1")
        record.path("operator").path("actedElsewhere").booleanValue().assert().isFalse()
        val event = record.path("events").single()
        event.path("name").stringValue().assert().isEqualTo("${type.context}.${type.name}.OrderCreated")
        event.path("revision").intValue().assert().isEqualTo(1)
        event.path("body").path("customerId").stringValue().assert().isEqualTo("c-one")
        Unit
    }

    @Test
    fun `system fields filter by aggregate, tenant, owner, version, commit time and operator`() = blocking {
        val fixture = given()
        fixture.keys(AggregateIdFilter("o2")).assert().containsExactly("o2@1", "o2@2")
        fixture.keys(TenantIdFilter(OTHER_TENANT)).assert().containsExactly("o3@1")
        fixture.keys(OwnerIdFilter("owner-2")).assert().containsExactly("o2@1", "o2@2")
        fixture.keys(GreaterThanOrEqualFilter(VERSION, 3)).assert().containsExactly("o1@3", "o1@4")
        fixture.keys(GreaterThanOrEqualFilter(COMMIT_TIME, T0 + 4)).assert().containsExactly("o1@4", "o2@2")
        fixture.keys(EqualFilter(QueryField("operator.id"), "user-1")).assert().containsExactly("o1@1")
        fixture.keys(EqualFilter(QueryField("requestId"), "o2-request-2")).assert().containsExactly("o2@2")
        Unit
    }

    // The access attributes each stream carries

    @Test
    fun `a record shows the access attributes its stream carries, null when it carries none`() = blocking {
        val records = given(stampedStreams()).list(ListQuery(MatchAllFilter, limit = MAX_LIST)).associateBy { it.key() }
        fun access(key: String) = records.getValue(key).path("access")
        access("o1@1").path("region").stringValue().assert().isEqualTo("east")
        access("o1@1").path("teams").toList().map { it.stringValue() }.assert().containsExactly("a", "b")
        access("o1@1").path("owner").stringValue().assert().isEqualTo("owner-1")
        access("o5@1").path("region").isNull.assert().isTrue()
        access("o5@1").path("teams").let { (it.isArray && it.isEmpty).assert().describedAs("$it").isTrue() }
        access("o2@1").isNull.assert().isTrue()
        access("o6@1").isObject.assert().isTrue()
        Unit
    }

    @Test
    fun `a record shows an owner, a space and a built-in attribute without a value as null`() = blocking {
        val fixture = given(stampedStreams())
        val records = fixture.list(ListQuery(MatchAllFilter, limit = MAX_LIST)).associateBy { it.key() }
        val bare = records.getValue("o6@1")
        bare.path("ownerId").isNull.assert().isTrue()
        bare.path("spaceId").isNull.assert().isTrue()
        bare.path("access").path("owner").isNull.assert().isTrue()
        bare.path("access").path("space").isNull.assert().isTrue()
        records.getValue("o1@1").path("access").path("space").isNull.assert().isTrue()

        // Whether the projection keeps the tenant or not, what it keeps and the stream has no value of is null.
        fun ObjectNode.showsNull(field: String) = (has(field) && path(field).isNull).assert()
            .describedAs("$field of $this").isTrue()
        val nullable = listOf("ownerId", "spaceId", "operator", "access")
        listOf(
            Projection(include = (listOf("aggregateId", "version") + nullable).map { QueryField(it) }),
            Projection(exclude = listOf(QueryField("tenantId"))),
        ).forEach { projection ->
            val projected = fixture.list(ListQuery(MatchAllFilter, projection = projection, limit = MAX_LIST))
                .associateBy { it.key() }
            projected.values.forEach { it.has("tenantId").assert().isFalse() }
            listOf("ownerId", "spaceId", "operator").forEach { projected.getValue("o6@1").showsNull(it) }
            projected.getValue("o2@1").showsNull("access")
        }
        // And one it does not keep is no field of the record.
        fixture.list(ListQuery(MatchAllFilter, projection = Projection(include = listOf(VERSION)), limit = MAX_LIST))
            .forEach { it.propertyNames().toList().assert().containsExactly("version") }
        Unit
    }

    @Test
    fun `an owner without a value is null to a filter, as a system field and as a built-in attribute`() = blocking {
        val fixture = given(stampedStreams())
        val owned = arrayOf("o1@1", "o1@2", "o3@1", "o4@1", "o5@1")
        fixture.keys(IsNullFilter(QueryField("ownerId"))).assert().containsExactly("o6@1")
        fixture.keys(IsNullFilter(QueryField("access.owner"))).assert().contains("o6@1").doesNotContain(*owned)
        Unit
    }

    @Test
    fun `access attributes select streams, a multiple one by any of its values, an unstamped stream by none`() =
        blocking {
            val fixture = given(stampedStreams())
            fixture.keys(EqualFilter(QueryField("access.region"), "east")).assert().containsExactly("o1@1", "o1@2")
            fixture.keys(InFilter(QueryField("access.region"), listOf("east", "west"))).assert()
                .containsExactly("o1@1", "o1@2", "o4@1")
            fixture.keys(EqualFilter(QueryField("access.teams"), "b")).assert().containsExactly("o1@1", "o1@2", "o4@1")
            fixture.keys(EqualFilter(QueryField("access.owner"), "owner-1")).assert()
                .containsExactly("o1@1", "o1@2", "o3@1", "o4@1", "o5@1")
            fixture.keys(IsNotNullFilter(QueryField("access"))).assert()
                .containsExactly("o1@1", "o1@2", "o3@1", "o4@1", "o5@1", "o6@1")
            fixture.count(EqualFilter(QueryField("access.teams"), "b")).assert().isEqualTo(3L)
            Unit
        }

    @Test
    fun `a policy's is null grants a stream stamped with the attribute null, not one stamped before it was declared`() =
        blocking {
            val fixture = given(stampedStreams())
            val region = AccessAttribute.single<Any, String>("region", String::class.java)
            // As an events query under the policy reads it (#7370): guarded by the presence of `access`.
            val isNull = AndFilter(
                listOf(
                    IsNotNullFilter(QueryField("access")),
                    AccessFilters.compile(AccessPredicate.Comparison(region, AccessOperator.IS_NULL)) {
                        QueryField("access.${it.name}")
                    },
                ),
            )
            // o3 was stamped before `region` was declared: no key, which grants neither way.
            fixture.keys(isNull).assert().containsExactly("o5@1", "o6@1")
            // The walk stamps o3 again, `region` declared now, without a value.
            val declared = access("dept" to "eng", "region" to null)
            if (stamp(type.ref(TENANT, "o3"), declared, asOf = 1, from = 1, until = 2)) {
                fixture.keys(isNull).assert().containsExactly("o3@1", "o5@1", "o6@1")
            }
            Unit
        }

    @Test
    fun `a caller's exists reads a declared attribute's key, null or not, and a built-in's value`() = blocking {
        val fixture = given(stampedStreams())
        fun stamped(filter: FilterExpression) = AndFilter(listOf(IsNotNullFilter(QueryField("access")), filter))
        // #7370: o5 and o6 hold `region` null, o3 was stamped before it was declared.
        val region = QueryField("access.region")
        fixture.keys(stamped(ExistsFilter(region))).assert().containsExactly("o1@1", "o1@2", "o4@1", "o5@1", "o6@1")
        fixture.keys(stamped(NotExistsFilter(region))).assert().containsExactly("o3@1")
        // A built-in without a value, which a store may leave out: not there, as on every store.
        val space = QueryField("access.space")
        fixture.keys(stamped(ExistsFilter(space))).assert().isEmpty()
        fixture.keys(stamped(NotExistsFilter(space))).assert()
            .containsExactly("o1@1", "o1@2", "o3@1", "o4@1", "o5@1", "o6@1")
        fixture.keys(stamped(NotExistsFilter(QueryField("access.owner")))).assert().containsExactly("o6@1")
        Unit
    }

    @Test
    fun `the pair of a policy's is null holds alone, under a NOR, inside an OR and beside other operands`() = blocking {
        val fixture = given(stampedStreams())
        fun stamped(filter: FilterExpression) = AndFilter(listOf(IsNotNullFilter(QueryField("access")), filter))
        // #7425: EXISTS and IS_NULL of `region`, which a backend may answer as one predicate: o5 and o6 hold it null.
        val region = QueryField("access.region")
        val pair = AndFilter(listOf(ExistsFilter(region), IsNullFilter(region)))
        fixture.keys(stamped(pair)).assert().containsExactly("o5@1", "o6@1")
        fixture.keys(stamped(NorFilter(listOf(pair)))).assert().containsExactly("o1@1", "o1@2", "o3@1", "o4@1")
        // Without the access-presence guard too: unstamped o2@1 has no access object (SQL NULL on PostgreSQL).
        fixture.keys(pair).assert().containsExactly("o5@1", "o6@1")
        fixture.keys(NorFilter(listOf(pair))).assert().containsExactly("o1@1", "o1@2", "o2@1", "o3@1", "o4@1")
        fixture.keys(stamped(OrFilter(listOf(pair, EqualFilter(region, "east"))))).assert()
            .containsExactly("o1@1", "o1@2", "o5@1", "o6@1")
        val owned = AndFilter(
            listOf(
                IsNotNullFilter(QueryField("access")),
                ExistsFilter(region),
                IsNullFilter(region),
                IsNotNullFilter(QueryField("access.owner")),
            ),
        )
        fixture.keys(owned).assert().containsExactly("o5@1")
        Unit
    }

    // Event conditions are element predicates over the array

    @Test
    fun `an element match on the event name selects the commits that hold one, aliases included`() = blocking {
        val fixture = given()
        fixture.keys(events(name("ItemAdded"))).assert().containsExactly("o1@2", "o2@2")
        fixture.count(events(name("ItemAdded"))).assert().isEqualTo(2L)
        Unit
    }

    @Test
    fun `an element match never matches a retired event`() = blocking {
        val fixture = given()
        fixture.keys(events(EqualFilter(QueryField("revision"), 1)))
            .assert().containsExactly("o1@1", "o1@2", "o1@3", "o2@1", "o2@2", "o3@1")
        Unit
    }

    @Test
    fun `an element match combines the name and a revision-stable body field on one event`() = blocking {
        val fixture = given()
        fixture.keys(events(AndFilter(listOf(name("ItemAdded"), GreaterThanOrEqualFilter(QueryField("body.qty"), 2)))))
            .assert().containsExactly("o1@2")
        fixture.keys(events(EqualFilter(QueryField("body.sku"), "A"))).assert().containsExactly("o1@2", "o2@2")
        Unit
    }

    @Test
    fun `a body field an upgraded event declares is not filtered`() {
        rejected(QueryErrorCodes.UNSUPPORTED_CAPABILITY) {
            given().list(ListQuery(events(EqualFilter(QueryField("body.amount"), 10))))
        }
    }

    /**
     * The stored body says nothing of whether the record read holds the path: `o1` v3 stores `OrderPaid` at revision 1
     * without `amount`, and a reader sees it upgraded, with it.
     */
    @Test
    fun `whether a body field an upgraded event declares is there is not asked of the stored body`() = blocking {
        val amount = QueryField("body.amount")
        val fixture = given()
        listOf(
            ExistsFilter(amount),
            NotExistsFilter(amount),
            IsNullFilter(amount),
            IsNotNullFilter(amount),
            EqualFilter(amount, null),
            NotEqualFilter(amount, null),
        ).forEach { presence ->
            rejected(QueryErrorCodes.UNSUPPORTED_CAPABILITY) { fixture.list(ListQuery(events(presence))) }
        }
        // A path of events at revision 1 alone still takes them, as it takes a comparison.
        fixture.keys(events(ExistsFilter(QueryField("body.sku")))).assert().containsExactly("o1@2", "o2@2")
        Unit
    }

    // A body path means that path in the events that declare it, at a revision this node knows

    @Test
    fun `a body condition matches only the events that declare its path, at a revision the node knows`() = blocking {
        val fixture = given(undeclaredStreams())
        fixture.keys(events(EqualFilter(SKU, "A"))).assert().containsExactly("u1@1")
        fixture.keys(events(EqualFilter(SKU, UNKNOWN_SKU))).assert().isEmpty()
        fixture.keys(events(EqualFilter(SKU, NEWER_SKU))).assert().isEmpty()
        fixture.keys(events(StartsWithFilter(SKU, "sku-of-"))).assert().isEmpty()
        fixture.keys(events(GreaterThanOrEqualFilter(QTY, 5))).assert().isEmpty()
        Unit
    }

    @Test
    fun `a body condition does not match an older revision of an event that no longer declares its path`() = blocking {
        val fixture = given(undeclaredStreams())
        fixture.keys(events(EqualFilter(SKU, OLDER_SKU))).assert().isEmpty()
        fixture.keys(events(AndFilter(listOf(name("OrderPaid"), GreaterThanFilter(QTY, 8))))).assert().isEmpty()
        Unit
    }

    @Test
    fun `a condition that matches an absent field reads the path as absent on the events that do not declare it`() =
        blocking {
            val fixture = given(undeclaredStreams())
            val undeclared = arrayOf("u2@1", "u3@1", "u4@1", "u5@1")
            fixture.keys(events(NotEqualFilter(SKU, UNKNOWN_SKU))).assert().containsExactly("u1@1", *undeclared)
            fixture.keys(events(NotInFilter(SKU, listOf("A", NEWER_SKU)))).assert().containsExactly(*undeclared)
            fixture.keys(events(NotExistsFilter(SKU))).assert().containsExactly(*undeclared)
            fixture.keys(events(IsNullFilter(SKU))).assert().containsExactly(*undeclared)
            Unit
        }

    @Test
    fun `an event field outside its element scope is rejected`() {
        rejected(QueryErrorCodes.ELEMENT_SCOPE_REQUIRED) {
            given().list(ListQuery(EqualFilter(QueryField("events.name"), "x")))
        }
    }

    // Sorts, pages, cursors and counts: the unit is the commit

    @Test
    fun `list sorts by the commit time and honors the limit`() = blocking {
        val fixture = given()
        fixture.list(ListQuery(MatchAllFilter, sort = listOf(Sort(COMMIT_TIME, Sort.Direction.DESC)), limit = 3))
            .map { it.key() }.assert().containsExactly("o2@2", "o1@4", "o1@3")
        Unit
    }

    @Test
    fun `an unsorted list of one aggregate comes in version order`() = blocking {
        val fixture = given()
        fixture.list(ListQuery(AggregateIdFilter("o1"), limit = MAX_LIST)).map { it.key() }
            .assert().containsExactly("o1@1", "o1@2", "o1@3", "o1@4")
        Unit
    }

    @Test
    fun `a sort by an event field is rejected`() {
        rejected(QueryErrorCodes.ELEMENT_SCOPE_REQUIRED) {
            given().list(
                ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("events.body.qty"), Sort.Direction.ASC)))
            )
        }
    }

    @Test
    fun `a void of a request is no record to a list, a page, a cursor, a count or an aggregation`() = blocking {
        val fixture = given()
        if (!void(type.ref(TENANT, "o1"), "voided-request")) return@blocking
        fixture.list(ListQuery(MatchAllFilter, limit = MAX_LIST)).map { it.key() }.assert().hasSize(7)
        fixture.count(MatchAllFilter).assert().isEqualTo(7L)
        val page = fixture.backend.paged(
            QueryAdmission.Trusted.paged(
                PagedQuery(MatchAllFilter, pagination = Pagination(1, MAX_LIST), total = TotalMode.EXACT),
                fixture.schema,
            ),
        )
        page.total.assert().isEqualTo(7L)
        if (fixture.schema.storage.paging.keyset != SupportMode.NONE) {
            val seen = mutableListOf<String>()
            var cursor: String? = null
            do {
                val admitted = QueryAdmission.Trusted.cursor(
                    CursorQuery(MatchAllFilter, size = 2, cursor = cursor),
                    fixture.schema,
                )
                val next = fixture.backend.cursor(admitted)
                seen += next.list.map { it.key() }
                cursor = next.nextCursor
            } while (cursor != null)
            seen.assert().containsExactly("o3@1", "o1@1", "o1@2", "o1@3", "o1@4", "o2@1", "o2@2")
        }
        fixture.aggregate(AggregationQuery(MatchAllFilter, metrics = listOf(AggregationMetric.Count("c"))))
            .single().path("c").longValue().assert().isEqualTo(7L)
        fixture.aggregate(AggregationQuery(TenantIdFilter(TENANT), metrics = listOf(AggregationMetric.Count("c"))))
            .single().path("c").longValue().assert().isEqualTo(6L)
        Unit
    }

    @Test
    fun `paged pages commits and counts them`() = blocking {
        val fixture = given()
        val query = PagedQuery(
            TenantIdFilter(TENANT),
            sort = listOf(Sort(COMMIT_TIME, Sort.Direction.ASC)),
            pagination = Pagination(2, 2),
            total = TotalMode.EXACT,
        )
        val page = fixture.backend.paged(QueryAdmission.Trusted.paged(query, fixture.schema))
        page.list.map { it.key() }.assert().containsExactly("o1@2", "o1@3")
        page.total.assert().isEqualTo(6L)
        fixture.count(MatchAllFilter).assert().isEqualTo(7L)
        Unit
    }

    @Test
    fun `a cursor traverses every commit once by tenant, aggregate and version`() = blocking {
        val fixture = given()
        assumeSupported(fixture.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        val seen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val admitted = QueryAdmission.Trusted.cursor(
                CursorQuery(MatchAllFilter, size = 2, cursor = cursor),
                fixture.schema
            )
            val page = fixture.backend.cursor(admitted)
            seen += page.list.map { "${it.path("tenantId").stringValue()}/${it.key()}" }
            cursor = page.nextCursor
        } while (cursor != null)
        seen.assert().containsExactly(
            "$OTHER_TENANT/o3@1",
            "$TENANT/o1@1",
            "$TENANT/o1@2",
            "$TENANT/o1@3",
            "$TENANT/o1@4",
            "$TENANT/o2@1",
            "$TENANT/o2@2",
        )
        Unit
    }

    @Test
    fun `a projection drops or keeps the events as a whole`() = blocking {
        val fixture = given()
        val record = fixture.list(
            ListQuery(AggregateIdFilter("o2"), projection = Projection(exclude = listOf(EVENTS)), limit = MAX_LIST),
        ).first()
        record.has("events").assert().isFalse()
        record.path("aggregateId").stringValue().assert().isEqualTo("o2")
        Unit
    }

    @Test
    fun `a commit's numbers read as committed, whatever the projection keeps beside its events`() = blocking {
        // A trailing zero, more digits than a double holds, and whole numbers past 64 bits (#10813).
        val body = """{"total":2.50,"weight":12345678901234567890.123456789,""" +
            """"wei":10000000000000000002,"debt":-9223372036854775809}"""
        val fixture = given(listOf(stream("n1", 1, T0, listOf(event("OrderCreated", body)))))
        listOf(
            Projection(),
            Projection(include = listOf(EVENTS)),
            Projection(exclude = listOf(QueryField("commandId"))),
        ).forEach { projection ->
            val stored = fixture.list(ListQuery(MatchAllFilter, projection, limit = 1)).single()
                .path("events").path(0).path("body")
            listOf(stored.path("total"), stored.path("weight")).map { it.decimalValue() }
                .assert().describedAs("$projection")
                .containsExactly(BigDecimal("2.50"), BigDecimal("12345678901234567890.123456789"))
            listOf(stored.path("wei"), stored.path("debt"))
                .map { WowJson.mapper.treeToValue(it, BigInteger::class.java) }
                .assert().describedAs("$projection")
                .containsExactly(BigInteger("10000000000000000002"), BigInteger("-9223372036854775809"))
        }
        Unit
    }

    @Test
    fun `a commit's numbers read as committed after its access attributes are stamped again`() = blocking {
        val body = """{"total":100.00,"weight":12345678901234567890.123456789}"""
        val before = stream("n2", 1, T0, listOf(event("OrderCreated", body)), access = access("owner" to "owner-1"))
        val fixture = given(listOf(before))
        if (stamp(before.ref, access("owner" to "owner-2"), asOf = 2, from = 1, until = 2)) {
            val record = fixture.list(ListQuery(MatchAllFilter, limit = 1)).single()
            record.path("access").path("owner").stringValue().assert().isEqualTo("owner-2")
            val stored = record.path("events").path(0).path("body")
            listOf(stored.path("total"), stored.path("weight")).map { it.decimalValue() }.assert()
                .containsExactly(BigDecimal("100.00"), BigDecimal("12345678901234567890.123456789"))
        }
        Unit
    }

    @Test
    fun `a projection inside the events is rejected`() {
        rejected(QueryErrorCodes.STORAGE_UNSUPPORTED) {
            given().list(
                ListQuery(MatchAllFilter, projection = Projection(include = listOf(QueryField("events.name"))))
            )
        }
    }

    // Timeouts

    @Test
    fun `an expired timeout fails a list with the timeout error`() = blocking {
        val fixture = given()
        // No time left: zero, not a positive timeout too short to meet, which bounds a query as at least a
        // millisecond (#6334) and an in-memory answer can meet.
        val error = runCatching {
            fixture.backend.list(
                QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), fixture.schema).withTimeout(Duration.ZERO),
            ).toList()
        }.exceptionOrNull()
        (error as QueryTimeoutException).errorCode.assert().isEqualTo(QueryErrors.TIMEOUT)
        Unit
    }

    // The gateway reads each record as the model shows it

    @Test
    fun `the gateway reads each event as the aggregate reads it now and masks its body`() = blocking {
        val fixture = given()
        val prefix = "${type.context}.${type.name}."
        val gateway = EventQueryGateways.create(
            type,
            fixture.backend,
            FixedQueryModelSchemaProvider(fixture.schema),
            masks = PayloadMasks(manifest),
            reading = { record ->
                when (record.name.removePrefix(prefix)) {
                    "LegacyNoted" -> null
                    "LineAdded" -> EventRecord(prefix + "ItemAdded", 1, record.body)
                    "OrderPaid" -> EventRecord(record.name, 2, record.body.replace("total", "amount"))
                    else -> record
                }
            },
        )
        val records = gateway.list(ListQuery(TenantIdFilter(TENANT), limit = MAX_LIST), QueryCaller.IN_PROCESS).toList()
            .associateBy { it.key() }
        records.getValue(
            "o1@1"
        ).path("events")[0].path("body").path("customerId").stringValue().assert().isEqualTo("c****")
        records.getValue("o2@2").path("events")[0].path("name").stringValue().assert().isEqualTo(prefix + "ItemAdded")
        records.getValue("o1@3").path("events")[0].let { paid ->
            paid.path("revision").intValue().assert().isEqualTo(2)
            paid.path("body").path("amount").intValue().assert().isEqualTo(10)
        }
        records.getValue("o1@4").path("events").isEmpty.assert().isTrue()
        gateway.count(
            CountQuery(events(name("ItemAdded"))),
            QueryCaller.IN_PROCESS
        ).assert().isEqualTo(CountResult(2, true))
        val descriptor = gateway.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS)
        descriptor.model.assert().isEqualTo(QueryModel.EVENTS)
        Unit
    }

    // What a log stores of a stream beside the facts it serves

    /**
     * Every other stream is appended with the keys its commit reserved and released, and carrying a transport (a wait
     * with its origin and remaining hops, and a trace): the events query reads neither, so its records, counts, pages,
     * cursor, aggregations and expanded aggregations are what they are without them, and no record shows a field of
     * either.
     */
    @Test
    fun `streams appended with changed keys and a transport read as the facts a query serves alone`() = blocking {
        val fixture = given(transported = { it % 2 == 0 })
        val records = fixture.list(ListQuery(MatchAllFilter, limit = MAX_LIST))
        records.map { it.key() }.sorted().assert()
            .containsExactly("o1@1", "o1@2", "o1@3", "o1@4", "o2@1", "o2@2", "o3@1")
        records.forEach { record ->
            record.propertyNames().filter { it in UNSERVED_FIELDS }.assert().describedAs(record.key()).isEmpty()
        }
        val first = records.single { it.key() == "o1@1" }
        first.path("commandId").stringValue().assert().isEqualTo("o1-command-1")
        first.path("events").single().path("body").path("customerId").stringValue().assert().isEqualTo("c-one")
        fixture.count(MatchAllFilter).assert().isEqualTo(7L)
        fixture.keys(AggregateIdFilter("o2")).assert().containsExactly("o2@1", "o2@2")
        val paged = PagedQuery(
            TenantIdFilter(TENANT),
            sort = listOf(Sort(COMMIT_TIME, Sort.Direction.ASC)),
            pagination = Pagination(2, 2),
            total = TotalMode.EXACT,
        )
        val page = fixture.backend.paged(QueryAdmission.Trusted.paged(paged, fixture.schema))
        page.list.map { it.key() }.assert().containsExactly("o1@2", "o1@3")
        page.total.assert().isEqualTo(6L)
        if (fixture.schema.storage.paging.keyset != SupportMode.NONE) {
            val seen = mutableListOf<String>()
            var cursor: String? = null
            do {
                val admitted = QueryAdmission.Trusted.cursor(
                    CursorQuery(MatchAllFilter, size = 2, cursor = cursor),
                    fixture.schema,
                )
                val next = fixture.backend.cursor(admitted)
                seen += next.list.map { it.key() }
                cursor = next.nextCursor
            } while (cursor != null)
            seen.assert().containsExactly("o3@1", "o1@1", "o1@2", "o1@3", "o1@4", "o2@1", "o2@2")
        }
        fixture.aggregate(AggregationQuery(TenantIdFilter(TENANT), metrics = listOf(AggregationMetric.Count("c"))))
            .single().path("c").longValue().assert().isEqualTo(6L)
        fixture.aggregate(
            AggregationQuery(
                elements = listOf(AggregationElement(EVENTS, name("ItemAdded"))),
                metrics = listOf(
                    AggregationMetric.Count("items"),
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("body.qty")),
                        "qty",
                    ),
                ),
            ),
        ).single().let { row ->
            row.path("items").longValue().assert().isEqualTo(3L)
            row.path("qty").doubleValue().assert().isEqualTo(6.0)
        }
        Unit
    }

    companion object {
        const val TENANT: String = "tenant"
        const val OTHER_TENANT: String = "other-tenant"

        /** 2026-01-05T00:00:00Z. */
        const val T0: Long = 1_767_571_200_000L
        private val VERSION = QueryField("version")
        private val COMMIT_TIME = QueryField("commitTime")

        /** The stored names and the members of a stream's changed keys and of its transport: no record shows any. */
        private val UNSERVED_FIELDS =
            setOf(
                "keyChanges",
                "key_changes",
                "reserved",
                "released",
                "sourceAppendId",
                "source_append_id",
                "transport",
                "wait",
                "trace",
            )

        /** A record's `aggregateId@version`. */
        fun ObjectNode.key(): String = "${path("aggregateId").stringValue()}@${path("version").intValue()}"
    }
}
