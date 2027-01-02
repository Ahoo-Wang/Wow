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
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.chunks
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.DATES
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.ID
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.MICROS
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.MILLIS
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.SEMANTIC
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.SEMANTIC_FIELDS
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.storedProbes
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.OUT_OF_RANGE_REFUSED
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Instant

/**
 * The record cases of the dataset contract: the semantics matrix, records, the tenant column, single, offset and
 * keyset pages, counts, streams, NOR and expressions. They read only [DatasetQueryFixtures]'s fixtures and hooks;
 * see [DatasetQueryFixtures] for the chain of families it is part of.
 */
@WowSpi
abstract class DatasetRecordCases internal constructor() : DatasetQueryFixtures() {
    @TestFactory
    fun `filter semantics matrix`(): List<DynamicTest> {
        val semantic = blocking { target(SEMANTIC) }
        val unstored = SEMANTIC_FIELDS.keys.flatMap { SemanticProbe.ALL.getValue(it) - storedProbes(it).toSet() }
        val stores = DynamicTest.dynamicTest("the probes a dataset stores") {
            Assumptions.assumeTrue(unstored.isEmpty()) {
                "Not stored, as a dataset declares its array items not null: $unstored; the cases leave them out."
            }
        }
        // A dataset's arrays hold strings alone: the cases on an array of times are the snapshots'.
        return listOf(stores) + FilterSemantics.CASES.filter { it.shape in SEMANTIC_FIELDS }.map { case ->
            DynamicTest.dynamicTest(case.id) {
                standard(case.id, semanticDivergences, CANONICAL_SEMANTICS) {
                    val probes = storedProbes(case.shape)
                    val byId = probes.associateBy(QueryBackendSpec::probeId)
                    val filter = AndFilter(
                        listOf(
                            IdsFilter(probes.map(QueryBackendSpec::probeId)),
                            case.filter(QueryField(SEMANTIC_FIELDS.getValue(case.shape))),
                        ),
                    )
                    semantic.list(ListQuery(filter, limit = MAX_LIST))
                        .map { checkNotNull(byId[it.path(ID).stringValue()]) { "Unexpected record [$it]." }.name }
                        .toSet().assert().describedAs(case.id)
                        .isEqualTo(case.matches.intersect(probes.map { it.name }.toSet()))
                }
            }
        }
    }

    @Test
    fun `records sort, project and limit`() = blocking {
        val rows = orders.list(
            ListQuery(
                EqualFilter(TENANT_COLUMN, "t1"),
                projection = Projection(include = listOf(QueryField(ID), AMOUNT)),
                sort = listOf(Sort(AMOUNT, Sort.Direction.DESC)),
                limit = 3,
            ),
        )
        rows.map { it.path(ID).stringValue() }.assert().containsExactly("o3", "o2", "o1")
        rows.forEach { it.propertyNames().assert().containsExactlyInAnyOrder(ID, "amount") }
        rows.first().get("amount").decimalValue().assert().isEqualByComparingTo(BigDecimal("30.00"))
        Unit
    }

    @Test
    fun `the tenant filter reads the dataset's tenant column`() = blocking {
        orders.count(TenantIdFilter("t2")).assert().isEqualTo(1L)
        orders.count(TenantIdFilter("t1")).assert().isEqualTo(5L)
        Unit
    }

    @Test
    fun `a single record is the first in sort order, or none`() = blocking {
        val first = orders.backend.single(
            QueryAdmission.Trusted.single(
                SingleQuery(EqualFilter(TENANT_COLUMN, "t1"), sort = listOf(Sort(AMOUNT, Sort.Direction.ASC))),
                orders.schema,
            ),
        )
        first?.path(ID)?.stringValue().assert().isEqualTo("o4")
        orders.backend.single(QueryAdmission.Trusted.single(SingleQuery(EqualFilter(CITY, "Nowhere")), orders.schema))
            .assert().isNull()
        Unit
    }

    @Test
    fun `offset pages carry the total`() = blocking {
        val query = PagedQuery(
            MatchAllFilter,
            sort = listOf(Sort(QueryField(ID), Sort.Direction.ASC)),
            pagination = Pagination(2, 2),
            total = TotalMode.EXACT,
        )
        val page = orders.backend.paged(QueryAdmission.Trusted.paged(query, orders.schema))
        page.total.assert().isEqualTo(6L)
        page.list.map { it.path(ID).stringValue() }.assert().containsExactly("o3", "o4")
        Unit
    }

    @Test
    fun `offset pages over a sort with ties page every record once, ties in identity order`() = blocking {
        val all = orders.list(ListQuery(EqualFilter(TENANT_COLUMN, "t1"), limit = MAX_LIST))
            .map { it.path(ID).stringValue() }.sorted()
        val paged = (1..3).flatMap { index ->
            val query = PagedQuery(
                EqualFilter(TENANT_COLUMN, "t1"),
                // Every record ties on its tenant.
                sort = listOf(Sort(TENANT_COLUMN, Sort.Direction.ASC)),
                pagination = Pagination(index, 2),
                total = TotalMode.NONE,
            )
            orders.backend.paged(
                QueryAdmission.Trusted.paged(query, orders.schema)
            ).list.map { it.path(ID).stringValue() }
        }
        paged.assert().isEqualTo(all)
        orders.list(
            ListQuery(
                EqualFilter(TENANT_COLUMN, "t1"),
                sort = listOf(Sort(TENANT_COLUMN, Sort.Direction.ASC)),
                limit = 2
            ),
        ).map { it.path(ID).stringValue() }.assert().isEqualTo(all.take(2))
        Unit
    }

    @Test
    fun `counts are bounded by their limit`() = blocking {
        val count = orders.backend.countBounded(
            QueryAdmission.Trusted.count(CountQuery(MatchAllFilter, 3), orders.schema)
        )
        count.assert().isEqualTo(CountResult(3, exact = false))
        Unit
    }

    @Test
    fun `rows tied on a sort follow its last direction, in a list, a page and a cursor`() = blocking {
        // Tenant t1: o1 and o2 tie on Hangzhou, o3 and o4 on Beijing; o5 is alone in Shanghai.
        val t1 = EqualFilter(TENANT_COLUMN, "t1")
        fun list(sort: List<Sort>) =
            blocking { orders.list(ListQuery(t1, sort = sort, limit = MAX_LIST)).map { it.path(ID).stringValue() } }
        fun pages(sort: List<Sort>) = (1..3).flatMap { index ->
            val query = PagedQuery(t1, sort = sort, pagination = Pagination(index, 2), total = TotalMode.NONE)
            blocking {
                orders.backend.paged(QueryAdmission.Trusted.paged(query, orders.schema)).list
                    .map { it.path(ID).stringValue() }
            }
        }
        val descending = listOf(Sort(CITY, Sort.Direction.DESC))
        val ascending = listOf(Sort(CITY, Sort.Direction.ASC))
        // Descending, the identity descends too; ascending, it ascends.
        list(descending).assert().containsExactly("o5", "o2", "o1", "o4", "o3")
        pages(descending).assert().containsExactly("o5", "o2", "o1", "o4", "o3")
        list(ascending).assert().containsExactly("o3", "o4", "o1", "o2", "o5")
        pages(ascending).assert().containsExactly("o3", "o4", "o1", "o2", "o5")
        assumeSupported(orders.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        walk(descending.single()).assert().containsExactly("o5", "o6", "o2", "o1", "o4", "o3")
        Unit
    }

    /**
     * An identity is unique within its tenant alone, so a record's key is the tenant with the identity: a read across
     * tenants orders two tenants' records of one identity too, and a page never repeats or skips one of them.
     */
    @Test
    fun `records of two tenants sharing an identity keep one order, in a list, a page and a cursor`() = blocking {
        val shared = target(SHARED)
        fun ObjectNode.key() = path(TENANT_COLUMN.path).stringValue() + path(ID).stringValue()
        fun list(sort: List<Sort>, filter: FilterExpression = MatchAllFilter) =
            blocking { shared.list(ListQuery(filter, sort = sort, limit = MAX_LIST)).map { it.key() } }
        fun pages(sort: List<Sort>) = SHARED.rows.indices.flatMap { index ->
            val page = Pagination(index + 1, 1)
            val query = PagedQuery(MatchAllFilter, sort = sort, pagination = page, total = TotalMode.NONE)
            blocking { shared.backend.paged(QueryAdmission.Trusted.paged(query, shared.schema)).list.map { it.key() } }
        }
        fun single(sort: List<Sort>) = blocking {
            val query = SingleQuery(MatchAllFilter, sort = sort)
            shared.backend.single(QueryAdmission.Trusted.single(query, shared.schema))?.key()
        }
        fun by(field: QueryField<*>, direction: Sort.Direction) = listOf(Sort(field, direction))
        val identity = QueryField(ID)
        // The tenant before the identity, but for a sort that names the identity: the tenant then orders its ties.
        val expectations = mapOf(
            emptyList<Sort>() to listOf("t1a", "t1b", "t2a", "t2b"),
            by(CITY, Sort.Direction.ASC) to listOf("t1a", "t1b", "t2a", "t2b"),
            by(CITY, Sort.Direction.DESC) to listOf("t2b", "t2a", "t1b", "t1a"),
            by(TENANT_COLUMN, Sort.Direction.DESC) to listOf("t2b", "t2a", "t1b", "t1a"),
            by(identity, Sort.Direction.ASC) to listOf("t1a", "t2a", "t1b", "t2b"),
            by(identity, Sort.Direction.DESC) to listOf("t2b", "t1b", "t2a", "t1a"),
        )
        expectations.forEach { (sort, expected) ->
            list(sort).assert().describedAs("list $sort").isEqualTo(expected)
            pages(sort).assert().describedAs("pages $sort").isEqualTo(expected)
            single(sort).assert().describedAs("single $sort").isEqualTo(expected.first())
        }
        // Of one tenant, the identity alone orders the ties.
        list(by(CITY, Sort.Direction.DESC), TenantIdFilter("t2")).assert().containsExactly("t2b", "t2a")
        assumeSupported(shared.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        expectations.forEach { (sort, expected) ->
            val cursor = CursorQuery(MatchAllFilter, sort = sort, size = 1)
            shared.backend.chunks(QueryAdmission.Trusted.cursor(cursor, shared.schema)).toList()
                .map { it.record.key() }.assert().describedAs("cursor $sort").isEqualTo(expected)
        }
        Unit
    }

    /** ANY, FIRST and LAST choose among tied records by the same key, the identity before the tenant (#7899, #7933). */
    @Test
    fun `any, first and last choose one of two tenants' records sharing an identity`() = blocking {
        val row = target(SHARED).aggregate(
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.AnyValue(LABEL, "any"),
                    AggregationMetric.First(LABEL, "first", orderBy = CITY),
                    AggregationMetric.Last(LABEL, "last", orderBy = CITY),
                ),
            ),
        ).single()
        listOf("any", "first", "last").map { row.path(it).stringValue() }.assert().containsExactly("t1a", "t1a", "t2b")
        Unit
    }

    @Test
    fun `keyset pages walk every record once in sort order`() = blocking {
        assumeSupported(orders.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        walk(Sort(AMOUNT, Sort.Direction.DESC)).assert().containsExactly("o6", "o3", "o2", "o1", "o5", "o4")
        walk(Sort(CREATED_AT, Sort.Direction.ASC)).assert().containsExactly("o1", "o6", "o2", "o3", "o4", "o5")
        walk(Sort(CITY, Sort.Direction.ASC)).assert().containsExactly("o3", "o4", "o1", "o2", "o6", "o5")
        Unit
    }

    @Test
    fun `a date sorts by time, instants a millisecond apart included`() = blocking {
        val dates = target(DATES)
        val ascending = Sort(CREATED_AT, Sort.Direction.ASC)
        // By text, `…00.001Z` and `…00.010Z` would come before `…00Z`.
        dates.list(ListQuery(MatchAllFilter, sort = listOf(ascending))).map { it.path(ID).stringValue() }
            .assert().containsExactly("d2", "d1", "d3")
        assumeSupported(dates.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        walk(ascending, dates, size = 1).assert().containsExactly("d2", "d1", "d3")
        walk(Sort(CREATED_AT, Sort.Direction.DESC), dates, size = 1).assert().containsExactly("d3", "d1", "d2")
        Unit
    }

    @Test
    fun `a stream reads keyset chunks with positions and resumes strictly after one`() = blocking {
        assumeSupported(orders.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        val sort = listOf(Sort(AMOUNT, Sort.Direction.DESC))
        fun chunks(after: String? = null) = orders.backend.chunks(
            QueryAdmission.Trusted.cursor(
                CursorQuery(MatchAllFilter, sort = sort, size = 2, cursor = after),
                orders.schema
            ),
        )
        val all = chunks().toList()
        all.map { it.record.path(ID).stringValue() }.assert().isEqualTo(walk(sort.single()))
        all.indices.forEach { index ->
            chunks(
                all[index].position
            ).toList().map { it.position }.assert().isEqualTo(all.drop(index + 1).map { it.position })
        }
        Unit
    }

    @Test
    fun `a cursor over instants a microsecond apart walks each record once, in time order`() = blocking {
        val micros = target(MICROS)
        assumeSupported(micros.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        val sort = listOf(Sort(CREATED_AT, Sort.Direction.ASC))
        val ids = mutableListOf<String>()
        var cursor: String? = null
        do {
            val query = CursorQuery(MatchAllFilter, sort = sort, size = 1, cursor = cursor)
            val page = micros.backend.cursor(QueryAdmission.Trusted.cursor(query, micros.schema))
            ids += page.list.map { it.path(ID).stringValue() }
            cursor = page.nextCursor
        } while (cursor != null && ids.size <= MAX_LIST)
        ids.assert().containsExactly("u2", "u1", "u3")
        Unit
    }

    @Test
    fun `a date compares at its millisecond, two instants within one equal and one in the next apart`() = blocking {
        val millis = target(MILLIS)
        suspend fun ids(filter: FilterExpression): List<String> =
            millis.list(ListQuery(filter, limit = MAX_LIST)).map { it.path(ID).stringValue() }
        val within = arrayOf("m1", "m2")
        ids(EqualFilter(CREATED_AT, "2026-01-01T00:00:00.000500Z")).assert().containsExactlyInAnyOrder(*within)
        ids(EqualFilter(CREATED_AT, "2026-01-01T00:00:00Z")).assert().containsExactlyInAnyOrder(*within)
        ids(InFilter(CREATED_AT, listOf("2026-01-01T00:00:00.001Z"))).assert().containsExactly("m3")
        ids(NotEqualFilter(CREATED_AT, "2026-01-01T00:00:00.000900Z")).assert().containsExactly("m3")
        ids(GreaterThanFilter(CREATED_AT, "2026-01-01T00:00:00.000200Z")).assert().containsExactly("m3")
        ids(LessThanOrEqualFilter(CREATED_AT, "2026-01-01T00:00:00.000200Z")).assert()
            .containsExactlyInAnyOrder(*within)
        ids(BetweenFilter(CREATED_AT, "2026-01-01T00:00:00.000700Z", "2026-01-01T00:00:00.000700Z")).assert()
            .containsExactlyInAnyOrder(*within)
        Unit
    }

    @Test
    fun `NOR holds for a record whose condition has no value`() = blocking {
        val discount = QueryField("discount")
        val noTenth = NorFilter(listOf(EqualFilter(discount, BigDecimal("0.10"))))
        val byId = listOf(Sort(QueryField(ID), Sort.Direction.ASC))
        orders.list(ListQuery(AndFilter(listOf(EqualFilter(TENANT_COLUMN, "t1"), noTenth)), sort = byId))
            .map { it.path(ID).stringValue() }.assert().containsExactly("o1", "o3", "o4", "o5")
        Unit
    }

    @Test
    fun `an expression past the double range has no value, so no comparison matches it`() = blocking {
        fun times(factor: Double) = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            AggregationExpression.Field(AMOUNT),
            AggregationExpression.Constant(factor),
        )
        fun positive(factor: Double) = AndFilter(
            listOf(EqualFilter(TENANT_COLUMN, "t1"), ExpressionFilter(times(factor), ComparisonOperator.GT, 0.0)),
        )
        orders.schema.storage.omitsComputedOverflow.assert()
            .describedAs("storage.omitsComputedOverflow must match OUT_OF_RANGE_REFUSED absence")
            .isEqualTo(OUT_OF_RANGE_REFUSED !in semanticDivergences)
        orders.count(positive(1e300)).assert().isEqualTo(5L)
        if (OUT_OF_RANGE_REFUSED in semanticDivergences) {
            val refused = runCatching { orders.count(positive(Double.MAX_VALUE)) }.exceptionOrNull()
            (refused as? QueryError)?.errorCode.assert().describedAs("$refused")
                .isEqualTo(QueryErrors.OUT_OF_RANGE)
        } else {
            orders.count(positive(Double.MAX_VALUE)).assert().isEqualTo(0L)
        }
        Unit
    }

    /**
     * Text where code point order and UTF-16 code unit order part (#6772): every store orders it by code point, the
     * in-memory reference with them, in a sort and in a range.
     */
    @Test
    fun `a text sorts and compares by code point`() = blocking {
        val texts = target(TEXTS)
        val city = QueryField(TEXT_COLUMN)
        val ascending = TEXT_ROWS.map { it.first }
        fun ids(filter: FilterExpression, direction: Sort.Direction = Sort.Direction.ASC) = blocking {
            texts.list(ListQuery(filter, sort = listOf(Sort(city, direction)), limit = MAX_LIST))
                .map { it.path(ID).stringValue() }
        }
        ids(MatchAllFilter).assert().isEqualTo(ascending)
        ids(MatchAllFilter, Sort.Direction.DESC).assert().isEqualTo(ascending.reversed())
        ids(GreaterThanFilter(city, "\uFF21")).assert().containsExactly("emoji")
        Unit
    }

    @Test
    fun `boolean fields filter, project, sort, cursor-walk and group`() = blocking {
        val flags = target(FEATURES)
        val active = QueryField("active")
        val verified = QueryField("verified")
        val byId = listOf(Sort(QueryField(ID), Sort.Direction.ASC))
        flags.list(
            ListQuery(
                EqualFilter(active, true),
                projection = Projection(include = listOf(QueryField(ID), active)),
                sort = byId
            )
        )
            .also { rows ->
                rows.map { it.path(ID).stringValue() }.assert().containsExactly("f1", "f3")
                rows.forEach {
                    it.propertyNames().assert().containsExactlyInAnyOrder(ID, "active")
                    it.path("active").booleanValue().assert().isTrue()
                }
            }
        flags.list(ListQuery(NotEqualFilter(verified, true), sort = byId))
            .map { it.path(ID).stringValue() }.assert().containsExactly("f2", "f3", "f4")
        flags.list(ListQuery(IsNullFilter(verified), sort = byId))
            .map { it.path(ID).stringValue() }.assert().containsExactly("f3")
        flags.list(ListQuery(IsNotNullFilter(verified), sort = byId))
            .map { it.path(ID).stringValue() }.assert().containsExactly("f1", "f2", "f4")
        flags.list(
            ListQuery(
                MatchAllFilter,
                sort = listOf(Sort(active, Sort.Direction.ASC), Sort(QueryField(ID), Sort.Direction.ASC))
            )
        )
            .map { it.path(ID).stringValue() }.assert().containsExactly("f2", "f4", "f1", "f3")
        flags.aggregate(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(active, "active")),
                metrics = listOf(AggregationMetric.Count("count")),
                sort = listOf(Sort(QueryField("active"), Sort.Direction.ASC)),
            ),
        ).map { it.path("active").booleanValue() to it.path("count").longValue() }
            .assert().containsExactly(false to 2L, true to 2L)
        assumeSupported(flags.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        walk(Sort(active, Sort.Direction.DESC), flags, size = 1).assert().containsExactly("f3", "f1", "f4", "f2")
        Unit
    }

    @Test
    fun `float fields filter, project, sort, cursor-walk and aggregate`() = blocking {
        val features = target(FEATURES)
        val score = QueryField("score")
        val rating = QueryField("rating")
        val byId = listOf(Sort(QueryField(ID), Sort.Direction.ASC))
        features.list(
            ListQuery(
                BetweenFilter(score, 1.5, 4.0),
                projection = Projection(include = listOf(QueryField(ID), score)),
                sort = listOf(Sort(score, Sort.Direction.ASC)),
            ),
        ).also { rows ->
            rows.map { it.path(ID).stringValue() }.assert().containsExactly("f3", "f1")
            rows.forEach { it.propertyNames().assert().containsExactlyInAnyOrder(ID, "score") }
            rows.map { it.path("score").doubleValue() }.assert().containsExactly(1.5, 3.25)
        }
        features.list(ListQuery(GreaterThanFilter(score, 3.0), sort = byId))
            .map { it.path(ID).stringValue() }.assert().containsExactly("f1", "f4")
        features.list(ListQuery(IsNullFilter(rating), sort = byId))
            .map { it.path(ID).stringValue() }.assert().containsExactly("f2")
        features.list(ListQuery(IsNotNullFilter(rating), sort = byId))
            .map { it.path(ID).stringValue() }.assert().containsExactly("f1", "f3", "f4")
        val summary = features.aggregate(
            AggregationQuery(
                metrics = listOf(
                    numeric(AggregationFunction.SUM, score, "sum"),
                    numeric(AggregationFunction.AVG, score, "avg"),
                    numeric(AggregationFunction.MIN, score, "min"),
                    numeric(AggregationFunction.MAX, score, "max"),
                ),
            ),
        ).single()
        (summary.path("sum").doubleValue() - 10.0).assert().isBetween(-EPSILON, EPSILON)
        (summary.path("avg").doubleValue() - 2.5).assert().isBetween(-EPSILON, EPSILON)
        (summary.path("min").doubleValue() - 0.75).assert().isBetween(-EPSILON, EPSILON)
        (summary.path("max").doubleValue() - 4.5).assert().isBetween(-EPSILON, EPSILON)
        assumeSupported(features.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        walk(Sort(score, Sort.Direction.ASC), features, size = 1).assert().containsExactly("f2", "f3", "f1", "f4")
        Unit
    }

    /**
     * As a double, a 32-bit 0.1 is above 0.1 and a 32-bit 0.7 below 0.7: a position that keeps the short text of either
     * repeats its rows in one direction and leaves some out in the other (#10638).
     */
    @Test
    fun `a cursor and a stream by a 32-bit float give each record once, in both directions`() = blocking {
        givesEachOnce(SINGLES)
    }

    /** ClickHouse reads the text of 1.14 as the double above it, and that of 20/7 as the one below (#10805). */
    @Test
    fun `a cursor and a stream by a 64-bit float give each record once, in both directions`() = blocking {
        givesEachOnce(DOUBLES)
    }

    /** As the cursor above: an operand read as the double beside finds none of the records that hold it. */
    @Test
    fun `a filter by a 64-bit float compares it with the very double`() = blocking {
        val doubles = target(DOUBLES)
        mapOf(
            EqualFilter(SCORE, 1.14) to 2L,
            EqualFilter(SCORE, 20.0 / 7) to 2L,
            InFilter(SCORE, listOf(1.14, 20.0 / 7)) to 4L,
            // On the side where a misread operand counts the records that hold the number itself.
            GreaterThanFilter(SCORE, 20.0 / 7) to 0L,
            LessThanFilter(SCORE, 1.14) to 0L,
        ).forEach { (filter, count) -> doubles.count(filter).assert().describedAs("$filter").isEqualTo(count) }

        // SQL 32-bit float columns round operands to the nearest IEEE-754 Float32 value; in-memory stores doubles directly.
        val singles = target(SINGLES)
        mapOf(
            EqualFilter(SCORE, 0.1) to 2L,
            EqualFilter(SCORE, 0.7) to 2L,
            EqualFilter(SCORE, 12.0 / 7) to 2L,
            InFilter(SCORE, listOf(0.1, 0.7)) to 4L,
            GreaterThanFilter(SCORE, 0.1) to 4L,
            LessThanFilter(SCORE, 0.7) to 2L,
            LessThanFilter(SCORE, 0.1) to 0L,
            GreaterThanFilter(SCORE, 12.0 / 7) to 0L,
        ).forEach { (filter, count) ->
            singles.count(filter).assert().describedAs("FLOAT32 $filter").isEqualTo(count)
        }
        Unit
    }

    /** A PostgreSQL date or time column can hold `-infinity` and `infinity`; a cursor and a stream walk past them (#10810). */
    @Test
    fun `a cursor and a stream by a date give each record once when the column holds infinity`() = blocking {
        Assumptions.assumeTrue(storesInfiniteTimes, "Backend does not store infinite times.")
        givesEachOnce(INFINITE_DATES, CREATED_AT)
    }

    /** A cursor and a stream by [field] give each record of [table], whose rows are in its order, once. */
    private suspend fun givesEachOnce(table: DatasetTable, field: QueryField<*> = SCORE) {
        val target = target(table)
        assumeSupported(target.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        val ascending = table.rows.map { it.getValue(ID) }
        val read = Sort.Direction.entries.associateWith { direction ->
            val query = QueryAdmission.Trusted.cursor(byField(field, MatchAllFilter, direction), target.schema)
            // Limited, as a stream that repeats a record never ends.
            val stream = target.backend.chunks(query, limit = MAX_LIST).toList()
            mapOf(
                "cursor" to walk(Sort(field, direction), target, size = 1),
                "stream" to stream.map { it.record.path(ID).stringValue() },
            )
        }
        read.assert().isEqualTo(
            mapOf(
                Sort.Direction.ASC to mapOf("cursor" to ascending, "stream" to ascending),
                Sort.Direction.DESC to mapOf("cursor" to ascending.reversed(), "stream" to ascending.reversed()),
            ),
        )
    }

    @TestFactory
    fun `a float that is not finite fails the query that returns it`(): List<DynamicTest> {
        val onlyId = Projection(include = listOf(QueryField(ID)))
        val cases = nonFiniteRecordReadCases() + nonFiniteRecordFilterAndSortCases(onlyId)
        return refusesNotFinite(*cases.toTypedArray()) + nonFiniteSiblingFloatPredicate(onlyId)
    }

    private fun nonFiniteRecordReadCases(): List<NonFiniteCase> {
        val byId = listOf(Sort(QueryField(ID), Sort.Direction.ASC))
        return listOf(
            NonFiniteCase("a list", FIELD_FINITE_ERROR) { table, filter -> target(table).list(ListQuery(filter)) },
            NonFiniteCase("a single record", FIELD_FINITE_ERROR) { table, filter ->
                val target = target(table)
                val query = SingleQuery(filter, sort = byId)
                listOfNotNull(target.backend.single(QueryAdmission.Trusted.single(query, target.schema)))
            },
            NonFiniteCase("a page", FIELD_FINITE_ERROR) { table, filter ->
                val target = target(table)
                target.backend.paged(QueryAdmission.Trusted.paged(PagedQuery(filter, sort = byId), target.schema)).list
            },
            NonFiniteCase("a cursor ascending", FIELD_FINITE_ERROR) { table, filter ->
                walkByScore(table, filter, Sort.Direction.ASC)
            },
            NonFiniteCase("a cursor descending", FIELD_FINITE_ERROR) { table, filter ->
                walkByScore(table, filter, Sort.Direction.DESC)
            },
            NonFiniteCase("a stream ascending", FIELD_FINITE_ERROR) { table, filter ->
                streamByScore(table, filter, Sort.Direction.ASC)
            },
            NonFiniteCase("a stream descending", FIELD_FINITE_ERROR) { table, filter ->
                streamByScore(table, filter, Sort.Direction.DESC)
            },
        )
    }

    private fun nonFiniteRecordFilterAndSortCases(onlyId: Projection): List<NonFiniteCase> {
        val doubledScore = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            AggregationExpression.Field(SCORE),
            AggregationExpression.Constant(2.0),
        )
        val expectEmpty: (Any?) -> Unit = { (it as List<*>).assert().isEmpty() }
        return listOf(
            NonFiniteCase("filter score > 100", FIELD_FINITE_ERROR, expectEmpty) { table, filter ->
                target(table).list(ListQuery(AndFilter(listOf(filter, GreaterThanFilter(SCORE, 100.0))), onlyId))
            },
            NonFiniteCase("filter score < 100", FIELD_FINITE_ERROR) { table, filter ->
                target(table).list(ListQuery(AndFilter(listOf(filter, LessThanFilter(SCORE, 100.0))), onlyId))
            },
            NonFiniteCase("filter score < 100 before non-float conjunct", FIELD_FINITE_ERROR) { table, filter ->
                target(table).list(ListQuery(AndFilter(listOf(LessThanFilter(SCORE, 100.0), filter)), onlyId))
            },
            NonFiniteCase("filter score * 2 > 1", FIELD_FINITE_ERROR) { table, filter ->
                val expr = ExpressionFilter(doubledScore, ComparisonOperator.GT, 1.0)
                target(table).list(ListQuery(AndFilter(listOf(filter, expr)), onlyId))
            },
            NonFiniteCase(
                "count where score > 100",
                FIELD_FINITE_ERROR,
                expectFinite = { it.assert().isEqualTo(0L) },
            ) { table, filter ->
                target(table).count(AndFilter(listOf(filter, GreaterThanFilter(SCORE, 100.0))))
            },
            NonFiniteCase("sort score desc limit 1", FIELD_FINITE_ERROR) { table, filter ->
                target(table).list(ListQuery(filter, onlyId, listOf(Sort(SCORE, Sort.Direction.DESC)), limit = 1))
            },
            NonFiniteCase("sort score asc limit 1", FIELD_FINITE_ERROR) { table, filter ->
                target(table).list(ListQuery(filter, onlyId, listOf(Sort(SCORE, Sort.Direction.ASC)), limit = 1))
            },
            NonFiniteCase("or (id = s1 or score > 100)", FIELD_FINITE_ERROR, expectEmpty) { table, filter ->
                val or = OrFilter(listOf(EqualFilter(QueryField(ID), NOT_FINITE_ID), GreaterThanFilter(SCORE, 100.0)))
                target(table).list(ListQuery(AndFilter(listOf(filter, or)), onlyId))
            },
            NonFiniteCase("or (score > 100 or id = s1)", FIELD_FINITE_ERROR, expectEmpty) { table, filter ->
                val or = OrFilter(listOf(GreaterThanFilter(SCORE, 100.0), EqualFilter(QueryField(ID), NOT_FINITE_ID)))
                target(table).list(ListQuery(AndFilter(listOf(filter, or)), onlyId))
            },
            NonFiniteCase("nor (id = s1, score > 100)", FIELD_FINITE_ERROR) { table, filter ->
                val nor = NorFilter(listOf(EqualFilter(QueryField(ID), NOT_FINITE_ID), GreaterThanFilter(SCORE, 100.0)))
                target(table).list(ListQuery(AndFilter(listOf(filter, nor)), onlyId))
            },
        )
    }

    /** A false float conjunct in `AND` must not hide a sibling float column's stored `NaN` (#10747). */
    private fun nonFiniteSiblingFloatPredicate(onlyId: Projection): List<DynamicTest> = listOf(
        DynamicTest.dynamicTest("sibling float AND refuses NaN even when first float predicate is false (#10747)") {
            val ratio = QueryField("ratio")
            val table = DatasetTable(
                name = "sibling_float_nan",
                columns = listOf(
                    DatasetColumn(ID, DatasetColumn.Type.STRING),
                    DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                    DatasetColumn(SCORE.path, DatasetColumn.Type.FLOAT),
                    DatasetColumn(ratio.path, DatasetColumn.Type.FLOAT),
                ),
                rows = listOf(
                    mapOf(ID to "r1", TENANT_COLUMN.path to "t1", SCORE.path to 200.0, ratio.path to Double.NaN),
                    mapOf(ID to "r2", TENANT_COLUMN.path to "t1", SCORE.path to 50.0, ratio.path to 2.0),
                ),
            )
            val bothFloats = AndFilter(listOf(LessThanFilter(SCORE, 100.0), GreaterThanFilter(ratio, 1.0)))
            val excluded = AndFilter(listOf(bothFloats, NotEqualFilter(QueryField(ID), "r1")))
            blocking { target(table).list(ListQuery(excluded, projection = onlyId)) }
                .map { it.path(ID).stringValue() }.assert().containsExactly("r2")
            val failure = runCatching {
                blocking { target(table).list(ListQuery(bothFloats, projection = onlyId)) }
            }.exceptionOrNull()
            failure.assert().isInstanceOf(me.ahoo.wow.query.error.QueryExecutionException::class.java)
            failure?.message.assert().isEqualTo("Query result [ratio] must be finite.")
        },
    )

    /** The pages of one row a cursor by `score` answers, the column itself read by the position alone. */
    private suspend fun walkByScore(
        table: DatasetTable,
        filter: FilterExpression,
        direction: Sort.Direction,
    ): List<ObjectNode> {
        val target = target(table)
        assumeSupported(target.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        val rows = mutableListOf<ObjectNode>()
        var cursor: String? = null
        do {
            val query = byScore(filter, direction, cursor)
            val page = target.backend.cursor(QueryAdmission.Trusted.cursor(query, target.schema))
            rows += page.list
            cursor = page.nextCursor
        } while (cursor != null)
        return rows
    }

    /** As [walkByScore], the pages the server reads for itself to stream them. */
    private suspend fun streamByScore(
        table: DatasetTable,
        filter: FilterExpression,
        direction: Sort.Direction,
    ): List<ObjectNode> {
        val target = target(table)
        assumeSupported(target.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        val query = QueryAdmission.Trusted.cursor(byScore(filter, direction), target.schema)
        return target.backend.chunks(query).toList().map { it.record }
    }

    private fun byScore(filter: FilterExpression, direction: Sort.Direction, cursor: String? = null) =
        byField(SCORE, filter, direction, cursor)

    private fun byField(
        field: QueryField<*>,
        filter: FilterExpression,
        direction: Sort.Direction,
        cursor: String? = null,
    ) = CursorQuery(
        filter,
        projection = Projection(include = listOf(QueryField(ID))),
        sort = listOf(Sort(field, direction)),
        size = 1,
        cursor = cursor,
    )

    private companion object {
        const val FIELD_FINITE_ERROR = "Query result [score] must be finite."
        const val TEXT_COLUMN = "city"

        val FEATURES = DatasetTable(
            name = "features",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn("active", DatasetColumn.Type.BOOLEAN),
                DatasetColumn("verified", DatasetColumn.Type.BOOLEAN, nullable = true),
                DatasetColumn("score", DatasetColumn.Type.FLOAT),
                DatasetColumn("rating", DatasetColumn.Type.FLOAT, nullable = true),
            ),
            rows = listOf(
                mapOf(
                    ID to "f1",
                    TENANT_COLUMN.path to "t1",
                    "active" to true,
                    "verified" to true,
                    "score" to 3.25,
                    "rating" to 4.5
                ),
                mapOf(
                    ID to "f2",
                    TENANT_COLUMN.path to "t1",
                    "active" to false,
                    "verified" to false,
                    "score" to 0.75,
                    "rating" to null
                ),
                mapOf(
                    ID to "f3",
                    TENANT_COLUMN.path to "t1",
                    "active" to true,
                    "verified" to null,
                    "score" to 1.5,
                    "rating" to 2.0
                ),
                mapOf(
                    ID to "f4",
                    TENANT_COLUMN.path to "t1",
                    "active" to false,
                    "verified" to false,
                    "score" to 4.5,
                    "rating" to 5.0
                ),
            ),
        )

        /** 32-bit floats whose short text is not the double they compare as. */
        val SINGLES = scores("singles", DatasetColumn.Type.FLOAT32, 0.1, 0.7, 12.0 / 7)

        /** Negative infinities, a finite instant and positive infinities in ascending sort order (#10810). */
        val INFINITE_DATES = DatasetTable(
            name = "infinite_dates",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn(CREATED_AT.path, DatasetColumn.Type.DATE),
            ),
            rows = listOf(
                "a1" to Instant.MIN,
                "a2" to Instant.MIN,
                "f1" to Instant.parse("2025-01-01T00:00:00Z"),
                "z1" to Instant.MAX,
                "z2" to Instant.MAX,
            ).map { (id, at) -> mapOf(ID to id, TENANT_COLUMN.path to "t1", CREATED_AT.path to at) },
        )

        /** 64-bit floats whose text a storage may read as the double beside. */
        val DOUBLES = scores("doubles", DatasetColumn.Type.FLOAT, 1.14, 20.0 / 7)

        /** Two records of each of [scores], in their order. */
        private fun scores(name: String, type: DatasetColumn.Type, vararg scores: Double) = DatasetTable(
            name = name,
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn(SCORE.path, type),
            ),
            rows = scores.flatMap { listOf(it, it) }.mapIndexed { index, score ->
                mapOf(ID to "s$index", TENANT_COLUMN.path to "t1", SCORE.path to score)
            },
        )

        val LABEL = QueryField("label")

        /** Two tenants' records of the same two identities, all of one city, stored in no order of their key. */
        val SHARED = DatasetTable(
            name = "shared_identities",
            columns = listOf(ID, TENANT_COLUMN.path, CITY.path, LABEL.path)
                .map { DatasetColumn(it, DatasetColumn.Type.STRING) },
            rows = listOf("t2" to "a", "t1" to "b", "t1" to "a", "t2" to "b").map { (tenant, id) ->
                mapOf(ID to id, TENANT_COLUMN.path to tenant, CITY.path to "Hangzhou", LABEL.path to tenant + id)
            },
        )

        /** Each row's id and its text, in code point order: `Ａ` (U+FF21) before `😀` (U+1F600). */
        val TEXT_ROWS = listOf(
            "ascii" to "z",
            "private" to "\uE000",
            "fullwidth" to "\uFF21",
            "emoji" to "\uD83D\uDE00",
        )

        val TEXTS = DatasetTable(
            name = "texts",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn(TEXT_COLUMN, DatasetColumn.Type.STRING),
            ),
            rows = TEXT_ROWS.map { (id, text) -> mapOf(ID to id, TENANT_COLUMN.path to "t1", TEXT_COLUMN to text) },
        )
    }
}
