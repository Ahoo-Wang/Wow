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

package me.ahoo.wow.http

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.CursorPage
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.PagedList
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.query.ListResult
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryOutOfRangeException
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import kotlin.time.toKotlinDuration

/** The snapshot query routes (decisions D127, D129, D130, D150). */
class QueryRoutesTest {
    private val node = QueryNode()

    private fun ids(answer: Answer): List<String> {
        answer.status.assert().isEqualTo(200)
        return answer.body!!["list"].values().map { it["aggregateId"].asString() }
    }

    @Test
    fun `a list should answer the caller's own records, not deleted, in the order asked`() {
        node.save("c-1", items = 3)
        node.save("c-2", owner = "bob")
        node.save("c-3", items = 1)
        node.save("c-4", deleted = true)
        val answer = node.query(
            """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"state.items","direction":"desc"}]}"""
        )
        answer.contentType.assert().isEqualTo("application/json")
        ids(answer).assert().containsExactly("c-1", "c-3")
        answer.body!!["limited"].asBoolean().assert().isFalse()
        answer.body!!["list"][0]["state"]["items"].asInt().assert().isEqualTo(3)
        answer.body!!["list"][0]["ownerId"].asString().assert().isEqualTo("alice")
        // Bob sees only his.
        ids(node.query("""{"kind":"list","filter":{"op":"match-all"}}""", user = "bob")).assert().containsExactly("c-2")
        // A query of its own deletion state reads the deleted ones.
        ids(node.query("""{"kind":"list","filter":{"op":"deletion","state":"deleted"}}""")).assert()
            .containsExactly("c-4")
    }

    @Test
    fun `another tenant's records should not be visible`() {
        node.save("c-1")
        node.save("c-9", tenant = "other")
        ids(node.query("""{"kind":"list","filter":{"op":"match-all"}}""")).assert().containsExactly("c-1")
    }

    @Test
    fun `Wow-Scope should query another scope only for a caller who may act across scopes`() {
        node.save("c-1")
        node.save("c-2", owner = "bob")
        val scope = mapOf(WowHeaders.SCOPE to "owner=\"bob\"")
        ids(node.query("""{"kind":"list","filter":{"op":"match-all"}}""", headers = scope + ("X-Admin" to "yes")))
            .assert().containsExactly("c-2")
        node.query("""{"kind":"list","filter":{"op":"match-all"}}""", headers = scope)
            .assertQueryProblem(403, FrameworkCodes.AUTH_FORBIDDEN)
        val sorted = """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"aggregateId","direction":"asc"}]}"""
        // A tenant with no owner and no space reads every owner of it.
        val none = "tenant=\"acme\", owner=?0, space=?0"
        ids(node.query(sorted, headers = mapOf(WowHeaders.SCOPE to none, "X-Admin" to "yes")))
            .assert().containsExactly("c-1", "c-2")
        // A tenant alone keeps the caller's own owner (#7498): alice's cart alone.
        ids(node.query(sorted, headers = mapOf(WowHeaders.SCOPE to "tenant=\"acme\"", "X-Admin" to "yes")))
            .assert().containsExactly("c-1")
        node.query("""{"kind":"list","filter":{"op":"match-all"}}""", headers = mapOf(WowHeaders.SCOPE to "owner"))
            .assertQueryProblem(400, FrameworkCodes.REQUEST_MALFORMED)
    }

    @Test
    fun `a fixed tenant should be queried whatever the caller's, and another named one refused`() {
        val fixed = QueryNode(tenants = TenantPolicy.fixed(mapOf(cartType to "platform")))
        fixed.save("c-1", tenant = "platform")
        fixed.save("c-2")
        ids(fixed.query("""{"kind":"list","filter":{"op":"match-all"}}""")).assert().containsExactly("c-1")
        fixed.query(
            """{"kind":"list","filter":{"op":"match-all"}}""",
            headers = mapOf(WowHeaders.SCOPE to "tenant=\"other\"", "X-Admin" to "yes"),
        ).assertQueryProblem(400, FrameworkCodes.QUERY_MALFORMED)
        // The caller's own tenant alone is its own tenant and scope: no target, so the fixed tenant (#7498).
        ids(
            fixed.query(
                """{"kind":"list","filter":{"op":"match-all"}}""",
                headers = mapOf(WowHeaders.SCOPE to "tenant=\"acme\""),
            ),
        ).assert().containsExactly("c-1")
    }

    @Test
    fun `a cross-tenant query is off by default and only for a caller who may act across scopes`() {
        val list = """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"aggregateId","direction":"asc"}]}"""
        node.query(list, headers = mapOf(WowHeaders.SCOPE to "tenant=*", "X-Admin" to "yes"))
            .assertQueryProblem(403, FrameworkCodes.AUTH_FORBIDDEN)
        val across = QueryNode(crossTenant = true)
        across.save("c-1")
        across.save("c-2", tenant = "t2")
        across.save("c-3", tenant = "t3", owner = "bob")
        across.query(list, headers = mapOf(WowHeaders.SCOPE to "tenant=*"))
            .assertQueryProblem(403, FrameworkCodes.AUTH_FORBIDDEN)
        // Every owner of every tenant: an operator's console lists with no owner and no space.
        val everyOwner = mapOf(WowHeaders.SCOPE to "tenant=*, owner=?0, space=?0", "X-Admin" to "yes")
        ids(across.query(list, headers = everyOwner)).assert().containsExactly("c-1", "c-2", "c-3")
        ids(across.query(list, headers = mapOf(WowHeaders.SCOPE to "tenant=(t2 t3), owner=?0", "X-Admin" to "yes")))
            .assert().containsExactly("c-2", "c-3")
        // An operator with an owner id naming the tenants alone reads its own owner's across them (#7498).
        ids(across.query(list, headers = mapOf(WowHeaders.SCOPE to "tenant=*", "X-Admin" to "yes")))
            .assert().containsExactly("c-1", "c-2")
        ids(across.query(list, headers = mapOf(WowHeaders.SCOPE to "tenant=(t2 t3)", "X-Admin" to "yes")))
            .assert().containsExactly("c-2")
        ids(across.query(list, headers = mapOf(WowHeaders.SCOPE to "tenant=*, owner=bob", "X-Admin" to "yes")))
            .assert().containsExactly("c-3")
        across.query(list, headers = mapOf(WowHeaders.SCOPE to "tenant=()", "X-Admin" to "yes"))
            .assertQueryProblem(400, FrameworkCodes.REQUEST_MALFORMED)
    }

    @Test
    fun `a fixed-tenant type never leaks another tenant to a cross-tenant query`() {
        val fixed = QueryNode(tenants = TenantPolicy.fixed(mapOf(cartType to "platform")), crossTenant = true)
        fixed.save("c-1", tenant = "platform")
        fixed.save("c-2")
        fixed.save("c-3", tenant = "t2")
        val admin = "X-Admin" to "yes"
        val list = """{"kind":"list","filter":{"op":"match-all"}}"""
        ids(fixed.query(list, headers = mapOf(WowHeaders.SCOPE to "tenant=*", admin))).assert().containsExactly("c-1")
        ids(fixed.query(list, headers = mapOf(WowHeaders.SCOPE to "tenant=(t2 platform)", admin)))
            .assert().containsExactly("c-1")
        fixed.query(
            """{"kind":"count","filter":{"op":"match-all"}}""",
            headers = mapOf(WowHeaders.SCOPE to "tenant=*", admin)
        )
            .body!!["count"].asLong().assert().isEqualTo(1L)
        fixed.query(list, headers = mapOf(WowHeaders.SCOPE to "tenant=(t2 acme)", admin))
            .assertQueryProblem(400, FrameworkCodes.QUERY_MALFORMED)
    }

    @Test
    fun `paged, single and count should answer their shapes, the count bounded`() {
        (1..5).forEach { node.save("c-$it", items = it) }
        val paged = node.query(
            """{"kind":"paged","filter":{"op":"match-all"},"sort":[{"field":"state.items","direction":"asc"}],"pagination":{"index":2,"size":2}}""",
        )
        paged.status.assert().isEqualTo(200)
        paged.body!!["total"].asLong().assert().isEqualTo(5)
        paged.body!!["exact"].asBoolean().assert().isTrue()
        paged.body!!["list"].values().map { it["aggregateId"].asString() }.assert().containsExactly("c-3", "c-4")

        val single = node.query("""{"kind":"single","filter":{"op":"eq","field":"state.items","value":4}}""")
        single.status.assert().isEqualTo(200)
        single.body!!["aggregateId"].asString().assert().isEqualTo("c-4")
        // A query result, not a statement that an aggregate does not exist (review R4-Q, Q-4).
        node.query("""{"kind":"single","filter":{"op":"eq","field":"state.items","value":40}}""")
            .assertQueryProblem(404, FrameworkCodes.QUERY_NOT_FOUND)

        val bounded = node.query("""{"kind":"count","filter":{"op":"match-all"},"limit":3}""")
        bounded.status.assert().isEqualTo(200)
        bounded.body!!["count"].asLong().assert().isEqualTo(3)
        bounded.body!!["exact"].asBoolean().assert().isFalse()
        val exact = node.query("""{"kind":"count","filter":{"op":"match-all"}}""")
        exact.body!!["count"].asLong().assert().isEqualTo(5)
        exact.body!!["exact"].asBoolean().assert().isTrue()
    }

    @Test
    fun `a cursor should page through every record once`() {
        (1..5).forEach { node.save("c-$it", items = it) }
        val seen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val after = cursor?.let { ""","cursor":"$it"""" }.orEmpty()
            val page = node.query(
                """{"kind":"cursor","filter":{"op":"match-all"},"sort":[{"field":"state.items","direction":"desc"}],"size":2$after}""",
            )
            page.status.assert().isEqualTo(200)
            seen += page.body!!["list"].values().map { it["aggregateId"].asString() }
            cursor = page.body!!["nextCursor"].takeUnless { it.isNull }?.asString()
        } while (cursor != null)
        seen.assert().containsExactly("c-5", "c-4", "c-3", "c-2", "c-1")
        node.query("""{"kind":"cursor","filter":{"op":"match-all"},"cursor":"garbage"}""")
            .assertQueryProblem(400, FrameworkCodes.QUERY_INVALID)
            .violations().assert().contains(QueryErrorCodes.INVALID_CURSOR)
    }

    @Test
    fun `an aggregation should answer its rows`() {
        node.save("c-1", items = 2)
        node.save("c-2", items = 3)
        val answer = node.query(
            """{"kind":"aggregate","filter":{"op":"match-all"},"metrics":[{"type":"numeric","function":"sum","expression":{"type":"field","field":"state.items"},"alias":"items"}]}""",
        )
        answer.status.assert().isEqualTo(200)
        answer.body!!["rows"][0]["items"].asLong().assert().isEqualTo(5)
    }

    @Test
    fun `an aggregation without a sort and more groups than its limit should be wow-query-too-many-groups`() {
        node.save("c-1", items = 2)
        node.save("c-2", items = 3)
        val groups = """"groupBy":[{"type":"terms","field":"state.items","alias":"items"}],""" +
            """"metrics":[{"type":"count","alias":"carts"}],"limit":1"""
        node.query("""{"kind":"aggregate","filter":{"op":"match-all"},$groups}""")
            .assertQueryProblem(400, FrameworkCodes.QUERY_TOO_MANY_GROUPS)
        // A sort makes the cut a top-N the query asked for.
        val top = node.query(
            """{"kind":"aggregate","filter":{"op":"match-all"},$groups,""" +
                """"sort":[{"field":"items","direction":"desc"}]}""",
        )
        top.status.assert().isEqualTo(200)
        top.body!!["rows"].values().map { it["items"].asInt() }.assert().containsExactly(3)
    }

    @Test
    fun `a list naming no limit should run with the default list size and say when it was limited`() {
        // 101 matching rows without a limit: cut at the default list size (100) with limited=true.
        val hundredOne = QueryNode()
        (1..101).forEach { hundredOne.save("c-$it", items = it) }
        val cut = hundredOne.query("""{"kind":"list","filter":{"op":"match-all"}}""")
        ids(cut).assert().hasSize(HttpQueries.DEFAULT_LIST_SIZE)
        cut.body!!["limited"].asBoolean().assert().isTrue()
        // All 101 requested explicitly: whole, limited=false.
        val whole = hundredOne.query("""{"kind":"list","filter":{"op":"match-all"},"limit":101}""")
        ids(whole).assert().hasSize(101)
        whole.body!!["limited"].asBoolean().assert().isFalse()

        val small = QueryNode(defaultListSize = 2)
        (1..3).forEach { small.save("c-$it") }
        val smallCut = small.query("""{"kind":"list","filter":{"op":"match-all"}}""")
        ids(smallCut).assert().hasSize(2)
        smallCut.body!!["limited"].asBoolean().assert().isTrue()
        val smallExact = small.query("""{"kind":"list","filter":{"op":"match-all"},"limit":3}""")
        ids(smallExact).assert().hasSize(3)
        smallExact.body!!["limited"].asBoolean().assert().isFalse()
        // At maxListSize, look-ahead still runs after admission without exceeding the budget.
        val capped = QueryNode(
            entryPolicy = QueryEntryPolicy(http = QueryBudget(QueryBudget.HTTP_LABEL, maxListSize = 2)),
            defaultListSize = 2,
        )
        (1..3).forEach { capped.save("c-$it") }
        val atMax = capped.query("""{"kind":"list","filter":{"op":"match-all"},"limit":2}""")
        ids(atMax).assert().hasSize(2)
        atMax.body!!["limited"].asBoolean().assert().isTrue()
        // Unbounded (defaultListSize = 0, maxListSize = 0) returns every match with limited=false.
        val open = QueryNode(
            entryPolicy = QueryEntryPolicy(http = QueryBudget(QueryBudget.HTTP_LABEL, maxListSize = 0)),
            defaultListSize = 0,
        )
        (1..3).forEach { open.save("c-$it") }
        val all = open.query("""{"kind":"list","filter":{"op":"match-all"}}""")
        ids(all).assert().hasSize(3)
        all.body!!["limited"].asBoolean().assert().isFalse()

        node.query("""{"kind":"list","filter":{"op":"match-all"},"limit":5000}""")
            .assertQueryProblem(400, FrameworkCodes.QUERY_INVALID)
            .violations().assert().contains(QueryErrorCodes.SIZE_OUT_OF_RANGE)
    }

    @Test
    fun `a cursor page naming no size should take the default list size, at most the page size`() {
        val small = QueryNode(defaultListSize = 2)
        (1..3).forEach { small.save("c-$it") }
        small.query("""{"kind":"cursor"}""").body!!["list"].size().assert().isEqualTo(2)
        small.query("""{"kind":"cursor","size":3}""").body!!["list"].size().assert().isEqualTo(3)
        // A default list size above the HTTP page size pages by the page size.
        val bounded = QueryNode(
            entryPolicy = QueryEntryPolicy(http = QueryBudget(QueryBudget.HTTP_LABEL, maxPageSize = 1)),
            defaultListSize = 2,
        )
        (1..3).forEach { bounded.save("c-$it") }
        bounded.query("""{"kind":"cursor"}""").body!!["list"].size().assert().isEqualTo(1)
        // Neither a default list size nor a page size: the gateway pages by a stream chunk, here every match.
        val open = QueryNode(
            entryPolicy = QueryEntryPolicy(http = QueryBudget(QueryBudget.HTTP_LABEL, maxPageSize = 0)),
            defaultListSize = 0,
        )
        (1..3).forEach { open.save("c-$it") }
        open.query("""{"kind":"cursor"}""").body!!["list"].size().assert().isEqualTo(3)
    }

    @Test
    fun `a list should stream as server-sent events`() {
        (1..3).forEach { node.save("c-$it", items = it) }
        val streamed = node.stream(
            """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"state.items","direction":"asc"}]}""",
        )
        streamed.status.assert().isEqualTo(200)
        streamed.contentType.assert().startsWith("text/event-stream")
        streamed.events.map { it.event }.assert().containsExactly("row", "row", "row", "end")
        // Each record's id is the cursor token of its position (decision D253), and the stream says it is complete.
        streamed.rows.map { it.id }.assert().doesNotContainNull().doesNotHaveDuplicates()
        streamed.rows.map { it.data["aggregateId"].asString() }.assert().containsExactly("c-1", "c-2", "c-3")
        streamed.end!!["reason"].asString().assert().isEqualTo("complete")
        streamed.end!!["resumable"].asBoolean().assert().isFalse()
        // No match: an empty stream, complete at once.
        node.stream(
            """{"kind":"list","filter":{"op":"eq","field":"state.items","value":9}}"""
        ).events.map { it.event }.assert().containsExactly("end")
        // Admission fails before the stream starts: a problem.
        node.stream("""{"kind":"list","filter":{"op":"eq","field":"state.unknown","value":9}}""").let {
            it.status.assert().isEqualTo(400)
            it.contentType.assert().isEqualTo("application/problem+json")
            json.readTree(it.body)["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_INVALID)
        }
    }

    @Test
    fun `a streamed list that fails after its first record should end with an error event`() {
        val failing = QueryNode(snapshots = { FailingList(it) })
        val streamed = failing.stream("""{"kind":"list","filter":{"op":"match-all"},"limit":10}""")
        streamed.status.assert().isEqualTo(200)
        streamed.events.map { it.event }.assert().containsExactly("row", "error")
        // A stream that cannot be resumed carries no positions.
        streamed.events.first().id.assert().isNull()
        streamed.events.last().data["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
        // Not streamed, the same failure is a problem.
        failing.query(
            """{"kind":"list","filter":{"op":"match-all"}}"""
        ).assertQueryProblem(500, FrameworkCodes.QUERY_FAILED)
    }

    @Test
    fun `a computed value its backend cannot hold should be answered as a 400 out-of-range problem (#7012)`() {
        // A store's own failure (PostgreSQL's 22003), which the query routes answer by the error catalog's status.
        val outOfRange = QueryNode(snapshots = { OutOfRange(it) })
        listOf(
            """{"kind":"count","filter":{"op":"match-all"}}""",
            """{"kind":"list","filter":{"op":"match-all"}}""",
            """{"kind":"paged","filter":{"op":"match-all"}}""",
        ).forEach { body ->
            outOfRange.query(body).assertQueryProblem(400, FrameworkCodes.QUERY_OUT_OF_RANGE)
        }
    }

    @Test
    fun `only a list should be answered as an event stream`() {
        node.http.client.post().uri("/shop/cart/snapshot/query")
            .header("X-User", "alice")
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .bodyValue("""{"kind":"count","filter":{"op":"match-all"}}""")
            .answer().status.assert().isEqualTo(406)
    }

    @Test
    fun `a body that does not read as a query should be wow-query-malformed with its code`() {
        fun malformed(body: String?, code: String, path: String = "body") {
            val problem = node.query(body).assertQueryProblem(400, FrameworkCodes.QUERY_MALFORMED)
            problem.body!!["violations"][0]["code"].asString().assert().isEqualTo(code)
            problem.body!!["violations"][0]["path"].asString().assert().isEqualTo(path)
        }
        malformed(null, QueryErrorCodes.EMPTY_BODY)
        malformed("{", QueryErrorCodes.INVALID_JSON)
        malformed("[1]", QueryErrorCodes.BODY_NOT_OBJECT)
        malformed("""{"filter":{"op":"match-all"}}""", QueryErrorCodes.INVALID_VALUE, "kind")
        malformed("""{"kind":"lists","filter":{"op":"match-all"}}""", QueryErrorCodes.UNKNOWN_VALUE, "kind")
        malformed("""{"kind":1,"filter":{"op":"match-all"}}""", QueryErrorCodes.UNKNOWN_VALUE, "kind")
        malformed(
            """{"kind":"list","filter":{"op":"match-all"},"condition":{}}""",
            QueryErrorCodes.UNKNOWN_PROPERTY,
            "condition"
        )
        malformed("""{"kind":"list","filter":null}""", QueryErrorCodes.INVALID_VALUE, "filter")
        // A property given twice is refused, never read as its last value: a list is not answered as a count.
        malformed(
            """{"kind":"list","kind":"count","filter":{"op":"match-all"}}""",
            QueryErrorCodes.DUPLICATE_PROPERTY,
            "kind",
        )
        malformed(
            """{"kind":"list","filter":{"op":"eq","field":"state.items","value":1,"value":7}}""",
            QueryErrorCodes.DUPLICATE_PROPERTY,
            "filter.value",
        )
        // An equality that names no value is refused, never read as is-null.
        malformed(
            """{"kind":"list","filter":{"op":"eq","field":"state.items"}}""",
            QueryErrorCodes.INVALID_REQUEST,
            "filter",
        )
        // 9.x's filter, without 10.x's: refused as unknown, never read as a query of every record.
        malformed(
            """{"kind":"count","condition":{"field":"state.status","operator":"eq","value":"PAID"}}""",
            QueryErrorCodes.UNKNOWN_PROPERTY,
            "condition"
        )
        malformed("""{"kind":"list","filter":{"op":"NOPE"}}""", QueryErrorCodes.UNKNOWN_TYPE, "filter")
        malformed(
            """{"kind":"paged","filter":{"op":"match-all"},"total":"MAYBE"}""",
            QueryErrorCodes.UNKNOWN_VALUE,
            "total"
        )
        malformed("""{"kind":"count","filter":{"op":"match-all"},"limit":0}""", QueryErrorCodes.INVALID_REQUEST)
        // The protocol's bounds hold when the query is built: 400 with a query code, never a server error.
        malformed("""{"kind":"list","filter":{"op":"match-all"},"limit":0}""", QueryErrorCodes.INVALID_REQUEST)
        malformed(
            """{"kind":"paged","filter":{"op":"match-all"},"pagination":{"index":0,"size":10}}""",
            QueryErrorCodes.INVALID_REQUEST,
            "pagination",
        )
        malformed(
            """{"kind":"paged","filter":{"op":"match-all"},"pagination":{"index":1,"size":0}}""",
            QueryErrorCodes.INVALID_REQUEST,
            "pagination",
        )
        val sorts = (0..Sort.MAX_FIELDS).joinToString(",") { """{"field":"state.f$it","direction":"asc"}""" }
        malformed("""{"kind":"single","filter":{"op":"match-all"},"sort":[$sorts]}""", QueryErrorCodes.INVALID_REQUEST)
        node.http.client.post().uri("/shop/cart/snapshot/query").header("X-User", "alice")
            .header("Content-Type", "text/plain").bodyValue("{}").answer().status.assert().isEqualTo(415)
    }

    @Test
    fun `a query the model refuses should be wow-query-invalid with each violation's code`() {
        val problem = node.query("""{"kind":"list","filter":{"op":"eq","field":"state.unknown","value":1}}""")
            .assertQueryProblem(400, FrameworkCodes.QUERY_INVALID)
        problem.body!!["violations"][0]["code"].asString().assert().isEqualTo(QueryErrorCodes.UNKNOWN_FIELD)
        problem.body!!["violations"][0]["path"].asString().assert().isEqualTo("state.unknown")
        problem.body!!["type"].asString().assert().isEqualTo("urn:wow:error:wow.query.invalid")
    }

    @Test
    fun `a query past its budget's timeout should be wow-query-timeout`() {
        val slow = QueryNode(
            storage = InMemoryQueryStorage(delay = Duration.ofMillis(500)),
            entryPolicy = QueryEntryPolicy(
                http = QueryBudget(QueryBudget.HTTP_LABEL, timeout = Duration.ofMillis(50).toKotlinDuration())
            ),
        )
        val timedOut = slow.query(
            """{"kind":"count","filter":{"op":"match-all"}}"""
        ).assertQueryProblem(504, FrameworkCodes.QUERY_TIMEOUT)
        // Not worth running again as it is (decision D254 ③): no Retry-After.
        timedOut.headers.getFirst(HttpHeaders.RETRY_AFTER).assert().isNull()
    }

    @Test
    fun `a backend failure should be wow-query-failed without its detail`() {
        val failing = QueryNode(snapshots = { FailingList(it) })
        val problem = failing.query("""{"kind":"count","filter":{"op":"match-all"}}""")
            .assertQueryProblem(500, FrameworkCodes.QUERY_FAILED)
        problem.body!!["detail"].asString().assert().isEqualTo("The query failed.")
        failing.query("""{"kind":"paged","filter":{"op":"match-all"}}""")
            .assertQueryProblem(500, FrameworkCodes.QUERY_FAILED)
            .body!!["detail"].asString().assert().isEqualTo("The backend is down.")
    }

    @Test
    fun `a request without credentials should be 401`() {
        node.query("""{"kind":"list","filter":{"op":"match-all"}}""", user = null)
            .assertQueryProblem(401, FrameworkCodes.AUTH_UNAUTHENTICATED)
        node.describe(user = null).assertQueryProblem(401, FrameworkCodes.AUTH_UNAUTHENTICATED)
    }

    @Test
    fun `the descriptor should be answered with its version as ETag, and 304 when it is named`() {
        val described = node.describe()
        described.status.assert().isEqualTo(200)
        described.body!!["model"].asString().assert().isEqualTo("snapshot")
        val version = described.body!!["version"].asString()
        version.assert().startsWith("sha256:")
        described.headers.eTag.assert().isEqualTo("\"$version\"")
        // Who may read it is the caller's: a shared cache must not answer another caller.
        described.headers.cacheControl.assert().isEqualTo("private, no-cache")
        described.body!!["limits"]["defaultListSize"].asInt().assert().isEqualTo(HttpQueries.DEFAULT_LIST_SIZE)
        described.body!!["fields"].values().map { it["path"].asString() }.assert().contains("state.items", "ownerId")
        node.describe(headers = mapOf("If-None-Match" to "\"$version\"")).let {
            it.status.assert().isEqualTo(304)
            it.headers.eTag.assert().isEqualTo("\"$version\"")
            it.headers.cacheControl.assert().isEqualTo("private, no-cache")
        }
        node.describe(headers = mapOf("If-None-Match" to "\"sha256:other\", W/\"$version\"")).status.assert()
            .isEqualTo(304)
        node.describe(headers = mapOf("If-None-Match" to "\"sha256:other\"")).status.assert().isEqualTo(200)
        // A tighter budget is another descriptor.
        QueryNode(entryPolicy = QueryEntryPolicy(http = QueryBudget(QueryBudget.HTTP_LABEL, maxListSize = 10)))
            .describe().headers.eTag.assert().isNotEqualTo("\"$version\"")
    }

    @Test
    fun `a model no backend serves should have no route`() {
        val none = QueryNode(snapshots = { null })
        none.query("""{"kind":"list","filter":{"op":"match-all"}}""").status.assert().isEqualTo(404)
        none.describe().status.assert().isEqualTo(404)
        none.describe(model = "events").status.assert().isEqualTo(200)
    }

    @Test
    fun `query failure logs never include exception or failure messages`() {
        val marker = "SECRET-QUERY-MARKER-619"
        val logger = org.slf4j.LoggerFactory.getLogger(me.ahoo.wow.http.query.QueryHandler::class.java) as
            ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply {
            start()
        }
        logger.addAppender(appender)
        try {
            val failing = QueryNode(
                snapshots = {
                    object : QueryGateway by it {
                        override suspend fun paged(query: PagedQuery, caller: QueryCaller): PagedList<ObjectNode> =
                            throw QueryExecutionException("exec-$marker", IllegalStateException("cause-$marker"))

                        override suspend fun listResult(query: ListQuery, caller: QueryCaller): ListResult =
                            throw QueryExecutionException("no-cause-$marker")

                        override suspend fun count(query: CountQuery, caller: QueryCaller): CountResult =
                            throw IllegalStateException("unexpected-$marker")
                    }
                },
            )
            failing.query("""{"kind":"paged","filter":{"op":"match-all"}}""")
                .assertQueryProblem(500, FrameworkCodes.QUERY_FAILED)
            failing.query("""{"kind":"list","filter":{"op":"match-all"}}""")
                .assertQueryProblem(500, FrameworkCodes.QUERY_FAILED)
            failing.query("""{"kind":"count","filter":{"op":"match-all"}}""")
                .assertQueryProblem(500, FrameworkCodes.QUERY_FAILED)
        } finally {
            logger.detachAppender(appender)
        }
        appender.list.isNotEmpty().assert().isTrue()
        appender.list.forEach { event ->
            event.formattedMessage.assert().doesNotContain(marker)
            var proxy = event.throwableProxy
            while (proxy != null) {
                proxy.message.orEmpty().assert().doesNotContain(marker)
                proxy = proxy.cause
            }
        }
    }
}

/** The violation codes of a problem. */
fun Answer.violations(): List<String> = body!!["violations"].values().map { it["code"].asString() }

/** Asserts this is the problem of [code] with [status]. */
fun Answer.assertQueryProblem(status: Int, code: String): Answer {
    this.status.assert().isEqualTo(status)
    contentType.assert().isEqualTo("application/problem+json")
    body!!["code"].asString().assert().isEqualTo(code)
    body!!["status"].asInt().assert().isEqualTo(status)
    return this
}

/** A gateway whose list fails after its first record, whose page fails as the backend, and whose count crashes. */
/** A backend whose computed value went beyond a double's range, as PostgreSQL fails such a statement. */
private class OutOfRange(private val delegate: QueryGateway) : QueryGateway by delegate {
    override suspend fun count(query: CountQuery, caller: QueryCaller): CountResult = throw QueryOutOfRangeException()

    override suspend fun resumes(query: ListQuery, caller: QueryCaller): Boolean = false

    override fun list(query: ListQuery, caller: QueryCaller): Flow<ObjectNode> = flow { throw QueryOutOfRangeException() }

    override suspend fun listResult(query: ListQuery, caller: QueryCaller): ListResult = throw QueryOutOfRangeException()

    override suspend fun paged(query: PagedQuery, caller: QueryCaller): PagedList<ObjectNode> =
        throw QueryOutOfRangeException()
}

private class FailingList(private val delegate: QueryGateway) : QueryGateway by delegate {
    override suspend fun resumes(query: ListQuery, caller: QueryCaller): Boolean = false

    override fun list(query: ListQuery, caller: QueryCaller): Flow<ObjectNode> = flow {
        emit(json.createObjectNode().put("aggregateId", "c-1"))
        throw QueryExecutionException("The backend is down.")
    }

    override suspend fun listResult(query: ListQuery, caller: QueryCaller): ListResult =
        throw QueryExecutionException("The backend is down.")

    override suspend fun paged(query: PagedQuery, caller: QueryCaller): PagedList<ObjectNode> =
        throw QueryExecutionException("The backend is down.")

    override suspend fun count(query: CountQuery, caller: QueryCaller): CountResult =
        error("A bug with internal detail.")

    override suspend fun single(query: SingleQuery, caller: QueryCaller): ObjectNode? = delegate.single(query, caller)

    override suspend fun cursor(query: CursorQuery, caller: QueryCaller): CursorPage<ObjectNode> =
        delegate.cursor(query, caller)

    override fun aggregate(query: AggregationQuery, caller: QueryCaller): Flow<ObjectNode> =
        delegate.aggregate(query, caller)
}
