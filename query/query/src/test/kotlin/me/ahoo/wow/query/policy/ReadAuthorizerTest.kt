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

package me.ahoo.wow.query.policy

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.engine.ReadFacade
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.AccessFixtures.MANIFEST
import me.ahoo.wow.query.policy.AccessFixtures.NOTE
import me.ahoo.wow.query.policy.AccessFixtures.caller
import me.ahoo.wow.query.policy.AccessFixtures.record
import me.ahoo.wow.query.policy.AccessFixtures.state
import me.ahoo.wow.query.policy.AccessFixtures.stream
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.state.StateRead
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Who may read a model at all (D390 G): asked once per read, before anything is read, by every caller but trusted code. */
class ReadAuthorizerTest {
    private val asked = mutableListOf<Pair<String?, ReadAction>>()

    /** Lets a reader, a caller with the `reader` role, read; refuses everyone else. */
    private val readers = ReadAuthorizer { caller, read ->
        asked += caller.subject to read
        if ("reader" in caller.attributes["roles"].orEmpty()) {
            Authorization.Allowed
        } else {
            Authorization.Denied.of("${caller.subject} reads nothing here: it needs the reader role.")
        }
    }

    private val note = record(NOTE, "n-1", owner = "alice")
    private val storage = InMemoryQueryStorage().apply { save(note) }
    private val events = InMemoryEventQueryStorage({ type ->
        listOf(stream(NOTE, "n-1", emptyMap(), owner = "alice")).filter { it.ref.type == type }
    })

    private fun engine(vararg authorizers: ReadAuthorizer): QueryEngine = QueryEngine.Builder(MANIFEST)
        .snapshots(storage)
        .events(events)
        .accessPolicies(listOf(AccessFixtures.documents), AccessFixtures::aggregatesOf)
        .readAuthorizers(authorizers.toList())
        .build()

    private val reader = caller("alice", "roles" to listOf("reader"))
    private val stranger = caller("alice")

    private fun refused(read: suspend () -> Unit): QueryError =
        assertThrows<RuntimeException> { runBlocking { read() } }.let { it as QueryError }

    @Test
    fun `every query of every model asks first, and a refused caller reads nothing`(): Unit = runBlocking {
        val engine = engine(readers)
        val snapshots = engine.snapshots(NOTE)!!
        snapshots.list(ListQuery(MatchAllFilter, limit = 10), reader).toList().assert().hasSize(1)
        snapshots.count(CountQuery(MatchAllFilter), reader).count.assert().isEqualTo(1)
        engine.events(NOTE)!!.list(ListQuery(MatchAllFilter, limit = 10), reader).toList().assert().hasSize(1)
        asked.map { it.second }.assert().containsExactly(
            ReadAction.of(QueryModelRef.Snapshot(NOTE), QueryType.LIST, QueryEntry.IN_PROCESS),
            ReadAction.of(QueryModelRef.Snapshot(NOTE), QueryType.COUNT, QueryEntry.IN_PROCESS),
            ReadAction.of(QueryModelRef.Events(NOTE), QueryType.LIST, QueryEntry.IN_PROCESS),
        )
        val denied = refused { snapshots.single(SingleQuery(MatchAllFilter), stranger) }
        denied.errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        denied.message.assert().contains("needs the reader role")
        // A refusal is about who reads, never what the request asks: no violation of the request (#7029).
        denied.violations.assert().isEmpty()
        refused { engine.events(NOTE)!!.list(ListQuery(MatchAllFilter, limit = 10), stranger).toList() }
            .errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
    }

    @Test
    fun `a state read and a trace ask before the state is loaded`(): Unit = runBlocking {
        val reads = engine(readers).reads
        var loaded = 0
        suspend fun read(caller: QueryCaller, what: StateRead) = reads.observed(NOTE, what, caller) {
            reads.read(caller, {
                loaded++
                state(note)
            }, { it })
        }
        read(reader, StateRead.LATEST).assert().isInstanceOf(ReadFacade.Read.Visible::class.java)
        refused { read(stranger, StateRead.LATEST) }.errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        refused { read(stranger, StateRead.TRACE) }
        loaded.assert().isEqualTo(1)
        asked.map { it.second.operation }.assert().containsExactly(QueryType.STATE, QueryType.STATE, QueryType.TRACE)
        asked.map { it.second.ref }.distinct().assert().containsExactly(QueryModelRef.Snapshot(NOTE))
    }

    @Test
    fun `a model's descriptor asks first, and a refused caller sees neither its fields nor its budget`(): Unit =
        runBlocking {
            // D485 ⑧: the GET of a query route answered the descriptor to any caller signed in.
            val engine = engine(readers)
            val http = QueryCaller(reader.caller, entry = QueryEntry.HTTP)
            engine.snapshots(NOTE)!!.describe(QueryEntry.HTTP, http).fields.assert().isNotEmpty()
            asked.single().second.assert()
                .isEqualTo(ReadAction.of(QueryModelRef.Snapshot(NOTE), QueryType.DESCRIBE, QueryEntry.HTTP))
            val denied = refused {
                engine.events(NOTE)!!.describe(QueryEntry.HTTP, QueryCaller(stranger.caller, entry = QueryEntry.HTTP))
            }
            denied.errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            denied.violations.assert().isEmpty()
            asked.last().second.operation.assert().isEqualTo(QueryType.DESCRIBE)
            asked.last().second.ref.assert().isEqualTo(QueryModelRef.Events(NOTE))
            // Trusted code describes with no caller, and is not asked.
            engine.snapshots(NOTE)!!.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS).fields.assert().isNotEmpty()
            asked.assert().hasSize(2)
        }

    @Test
    fun `trusted code, which reads with no caller, is not asked`(): Unit = runBlocking {
        engine(readers).snapshots(NOTE)!!.list(ListQuery(MatchAllFilter, limit = 10), QueryCaller.IN_PROCESS).toList()
            .assert().hasSize(1)
        asked.assert().isEmpty()
    }

    @Test
    fun `the first refusal answers, and the authorizers after it are not asked`(): Unit = runBlocking {
        val app = ReadAuthorizer { caller, _ ->
            if (caller.app == null) {
                Authorization.Denied.of("The request names no application.", FrameworkCodes.QUERY_MALFORMED)
            } else {
                Authorization.Allowed
            }
        }
        val engine = engine(app, readers)
        refused { engine.snapshots(NOTE)!!.list(ListQuery(MatchAllFilter, limit = 10), reader).toList() }
            .errorCode.assert().isEqualTo(FrameworkCodes.QUERY_MALFORMED)
        asked.assert().isEmpty()
        ReadAuthorizer.allOf(emptyList()).assert().isSameAs(ReadAuthorizer.ALLOW_ALL)
        ReadAuthorizer.allOf(listOf(readers)).assert().isSameAs(readers)
    }

    @Test
    fun `allOf asks each authorizer while it allows, and a read every one allows is allowed`(): Unit = runBlocking {
        var askedFirst = 0
        val allowing = ReadAuthorizer { _, _ ->
            askedFirst++
            Authorization.Allowed
        }
        val both = ReadAuthorizer.allOf(listOf(allowing, readers))
        val read = ReadAction.of(QueryModelRef.Snapshot(NOTE), QueryType.LIST, QueryEntry.HTTP)
        both.authorize(checkNotNull(reader.caller), read).assert().isSameAs(Authorization.Allowed)
        both.authorize(checkNotNull(stranger.caller), read).assert().isInstanceOf(Authorization.Denied::class.java)
        askedFirst.assert().isEqualTo(2)
        asked.map { it.second }.assert().containsExactly(read, read)
        both.toString().assert().startsWith("ReadAuthorizer.allOf(")
    }

    @Test
    fun `a reader a calling service vouches for is told so on every read, and nested lookups drop it`(): Unit =
        runBlocking {
            // #7729: a peer's read for a caller's request, whose credential this node never saw.
            val engine = engine(readers)
            val vouched = QueryCaller(reader.caller, entry = QueryEntry.HTTP, vouched = true)
            engine.snapshots(NOTE)!!.list(ListQuery(MatchAllFilter, limit = 10), vouched).toList().assert().hasSize(1)
            engine.snapshots(NOTE)!!.describe(QueryEntry.HTTP, vouched).fields.assert().isNotEmpty()
            engine.reads.observed(NOTE, StateRead.LATEST, vouched) {
                engine.reads.read(vouched, { state(note) }, { it })
            }
            asked.map { it.second }.assert().containsExactly(
                ReadAction.of(QueryModelRef.Snapshot(NOTE), QueryType.LIST, QueryEntry.HTTP, vouched = true),
                ReadAction.of(QueryModelRef.Snapshot(NOTE), QueryType.DESCRIBE, QueryEntry.HTTP, vouched = true),
                ReadAction.of(QueryModelRef.Snapshot(NOTE), QueryType.STATE, QueryEntry.HTTP, vouched = true),
            )
            // The same caller its own port authenticated is not.
            engine.snapshots(NOTE)!!.count(CountQuery(MatchAllFilter), vouched.copy(vouched = false))
            asked.last().second.vouched.assert().isFalse()
            // A nested lookup is trusted code, with no caller to vouch for.
            vouched.inProcess().vouched.assert().isFalse()
        }

    @Test
    fun `a read and a refusal compare by their fields`() {
        val snapshotRef = QueryModelRef.Snapshot(NOTE)
        val eventsRef = QueryModelRef.Events(NOTE)
        val read = ReadAction.of(snapshotRef, QueryType.LIST, QueryEntry.HTTP)
        val same: Any = read
        val text: Any = read.toString()
        (read == same).assert().isTrue()
        (read == text).assert().isFalse()
        read.assert().isEqualTo(ReadAction.of(snapshotRef, QueryType.LIST, QueryEntry.HTTP))
            .hasSameHashCodeAs(ReadAction.of(snapshotRef, QueryType.LIST, QueryEntry.HTTP))
            .isNotEqualTo(ReadAction.of(eventsRef, QueryType.LIST, QueryEntry.HTTP))
            .isNotEqualTo(ReadAction.of(snapshotRef, QueryType.LIST, QueryEntry.HTTP, vouched = true))
        read.vouched.assert().isFalse()
        read.toString().assert().contains("vouched=false")
        ReadAction(snapshotRef, QueryType.LIST, QueryEntry.HTTP, true).assert()
            .isEqualTo(ReadAction.of(snapshotRef, QueryType.LIST, QueryEntry.HTTP, vouched = true))
        val denied = Authorization.Denied("no")
        val itself: Any = denied
        (denied == itself).assert().isTrue()
        (denied == text).assert().isFalse()
        denied.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        val again = Authorization.Denied.of("no")
        denied.assert().isEqualTo(again).hasSameHashCodeAs(again)
            .isNotEqualTo(Authorization.Denied.of("no", FrameworkCodes.QUERY_MALFORMED))
        denied.toString().assert().contains(FrameworkCodes.AUTH_FORBIDDEN)
    }

    @Test
    fun `a refusal accepts an application code and rejects a blank code`(): Unit = runBlocking {
        val denied = Authorization.Denied.of("Only clerks may read.", "app.clerks-only")
        denied.code.assert().isEqualTo("app.clerks-only")
        val engine = engine(ReadAuthorizer { _, _ -> denied })
        val refused = refused { engine.snapshots(NOTE)!!.list(ListQuery(MatchAllFilter, limit = 10), reader).toList() }
        refused.errorCode.assert().isEqualTo("app.clerks-only")
        refused.message.assert().isEqualTo("Only clerks may read.")
        assertThrows<IllegalArgumentException> { Authorization.Denied.of("no", " ") }
        Authorization.Denied.of("no").code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        ReadAction.of(
            QueryModelRef.Snapshot(NOTE),
            QueryType.STATE,
            QueryEntry.HTTP
        ).toString().assert().contains("STATE")
        Caller.ANONYMOUS.app.assert().isNull()
    }

    @Test
    fun `an unavailable dataset authorizes the caller and checks reserved subjects before refusing as unavailable`(): Unit =
        runBlocking {
            fun unavailableDataset(name: DatasetName, reason: String) = QueryDataset.of(name) {
                tenant("tenant_id")
                field("tenant_id") { types(QueryValueType.STRING) }
                lineage(QueryDatasetLineage.NONE)
                storage(WowJson.mapper.createObjectNode().put("table", name.name))
            }.withUnavailable(reason)

            val unavailable = unavailableDataset(DatasetName.of("analytics", "orders"), "rebuilding")
            val datasets = QueryDatasets(listOf(unavailable))
            val engine = QueryEngine.Builder(MANIFEST)
                .datasets(datasets, InMemoryDatasetStorage())
                .accessPolicies(listOf(AccessFixtures.documents), AccessFixtures::aggregatesOf)
                .readAuthorizers(listOf(readers))
                .build()
            val gateway = checkNotNull(engine.datasets[unavailable.name])
            val list = ListQuery(MatchAllFilter, limit = 10)
            val aggregation = AggregationQuery(metrics = listOf(AggregationMetric.Count("n")))
            val strangerHttp = QueryCaller(stranger.caller, entry = QueryEntry.HTTP, vouched = true)
            val operations: List<Pair<QueryType, suspend (QueryCaller) -> Unit>> = listOf(
                QueryType.SINGLE to { gateway.single(SingleQuery(MatchAllFilter), it) },
                QueryType.LIST to { gateway.list(list, it).toList() },
                QueryType.LIST to { gateway.resumes(list, it) },
                QueryType.LIST to { gateway.stream(list, it).toList() },
                QueryType.PAGED to { gateway.paged(PagedQuery(MatchAllFilter), it) },
                QueryType.CURSOR to { gateway.cursor(CursorQuery(MatchAllFilter), it) },
                QueryType.COUNT to { gateway.count(CountQuery(MatchAllFilter), it) },
                QueryType.AGGREGATION to { gateway.aggregate(aggregation, it).toList() },
                QueryType.DESCRIBE to { gateway.describe(QueryEntry.HTTP, it) },
            )
            // Denied caller gets AUTH_FORBIDDEN (never 503 unavailable) for every operation, including resumes & describe.
            operations.forEach { (_, run) ->
                refused { run(strangerHttp) }.errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            }
            asked.map { it.second }.assert().containsExactlyElementsOf(
                operations.map { (op, _) ->
                    ReadAction.of(QueryModelRef.Dataset(unavailable.name), op, QueryEntry.HTTP, vouched = true)
                },
            )
            // Reserved non-service subject is refused before ReadAuthorizer is even asked.
            val beforeReserved = asked.size
            val spoofed = QueryCaller(Caller.of(subject = "service:fake"), entry = QueryEntry.HTTP)
            refused { gateway.count(CountQuery(MatchAllFilter), spoofed) }
                .errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            refused { gateway.resumes(list, spoofed) }
                .errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            asked.size.assert().isEqualTo(beforeReserved)
            // Authorized caller and trusted in-process caller see unavailable (and resumes == false).
            val readerHttp = QueryCaller(reader.caller, entry = QueryEntry.HTTP)
            gateway.resumes(list, readerHttp).assert().isFalse()
            gateway.resumes(list, QueryCaller.IN_PROCESS).assert().isFalse()
            operations.filterIndexed { index, _ -> index != 2 }.forEach { (_, run) ->
                assertThrows<QueryDatasetUnavailableException> { runBlocking { run(readerHttp) } }
                assertThrows<QueryDatasetUnavailableException> { runBlocking { run(QueryCaller.IN_PROCESS) } }
            }
            // Dynamically added unavailable dataset also enforces the authorizer.
            val dynamic = unavailableDataset(DatasetName.of("analytics", "invoices"), "migrating")
            datasets.put(dynamic)
            refused { checkNotNull(engine.datasets[dynamic.name]).describe(QueryEntry.HTTP, strangerHttp) }
                .errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
}
