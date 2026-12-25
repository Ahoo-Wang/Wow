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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.tck.EventQueryBackendSpec.Companion.OTHER_TENANT
import me.ahoo.wow.query.tck.EventQueryBackendSpec.Companion.T0
import me.ahoo.wow.query.tck.EventQueryBackendSpec.Companion.TENANT
import me.ahoo.wow.query.tck.EventQueryBackendSpec.Companion.key
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * The fixtures and hooks of the `events` contract ([EventQueryBackendSpec], the class a backend's test extends): the
 * backend's hooks ([store], [binding]), the test's own aggregate [type] and [manifest], the [Fixture] a test queries,
 * and the streams it stores ([stream], [event], [streams], [stampedStreams]).
 *
 * The contract's cases come in families, one class each: [EventAnalyticsCases] and [EventMatrixCases], then
 * [EventQueryBackendSpec] with the
 * records, the access attributes, the event conditions, sorts, pages, cursors and counts, the timeouts, the gateway
 * and the transport. They form one chain, in that order, each extending the one before, because a class has one
 * superclass and JUnit runs the cases a test class inherits. The order means nothing: every family reads only this
 * class's fixtures, hooks and constants, and the suite's public constants on [EventQueryBackendSpec], never a member
 * of the family it extends, so any order would run the same cases.
 */
@WowSpi
abstract class EventQueryFixtures internal constructor() {
    /**
     * Stores [streams], all of [type], where the backend under test reads them, each appended with the transport
     * bytes beside it, null for none: a log stores them apart from the facts, and a Sink is handed
     * them decoded with its record. A log also stores the keys a stream's commit changed
     * ([EventStreamRecord.keyChanges]), which a Sink is never handed.
     */
    protected abstract suspend fun store(streams: List<Append>)

    /** The events query backend of [type], with its storage adapter. */
    protected abstract fun binding(type: AggregateType): QueryBackendBinding<QueryBackend>

    /**
     * This backend's column in the backend matrix ([EventMatrixCases], #7612): the key Wow's tables of known differences
     * list a cell under, one of Wow's own columns. A backend outside Wow keeps its class name and lists none, so each
     * of its cells must give the row's expected answer: the same for every backend, or read from the backend's own
     * binding where the row's answer depends on what the store says (a sort no index leads is refused where the
     * field's `SORT` binding says `indexed == false`). A store that refuses before any request what it cannot run,
     * such as a search under OR (#7592), declares it in the snapshot and dataset fixtures' `semanticDivergences`.
     */
    protected open val matrixColumn: String = javaClass.simpleName

    /**
     * Stamps [ref]'s streams of the versions from [from] until [until] with [access] as of [asOf], as the access walk
     * stamps a history again (the store's `AccessStamps.stamp`); whether the store did. A store that keeps no stamps
     * answers false, and the tests of a stamp again pass over that part.
     */
    protected open suspend fun stamp(ref: AggregateRef, access: Map<String, Any?>, asOf: Int, from: Int, until: Int):
        Boolean = false

    /**
     * Voids [requestId] where an append of [ref] meets it, in the log the backend reads (the log's `voidRequest`);
     * whether the store did. A void holds a request key and is no stream: a backend that reads a log never answers it
     * as a record. A store that keeps no voids (a Sink) answers false, and the test of a void passes over.
     */
    protected open suspend fun void(ref: AggregateRef, requestId: String): Boolean = false

    /** The aggregate type of this test: a fresh context, so each test has its own log. */
    protected val type: AggregateType =
        AggregateType("tck_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX), "order")

    private val context = QuerySchemaContext(type, QueryModel.EVENTS)

    /** The test Manifest: the order's events with their schemas, `OrderPaid` at revision 2, `LegacyNoted` retired. */
    protected val manifest: Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                type.context,
                aggregates = listOf(
                    AggregateManifest(
                        type.name,
                        state = StateManifest(Manifest.schemaRef("tck.OrderState")),
                        events = listOf(
                            EventManifest("OrderCreated", schema = Manifest.schemaRef("tck.OrderCreated")),
                            EventManifest(
                                "ItemAdded",
                                aliases = listOf("LineAdded"),
                                schema = Manifest.schemaRef("tck.ItemAdded")
                            ),
                            EventManifest("OrderPaid", revision = 2, schema = Manifest.schemaRef("tck.OrderPaid")),
                            EventManifest("ItemLabelled", schema = Manifest.schemaRef("tck.ItemLabelled")),
                            EventManifest("ItemTagged", schema = Manifest.schemaRef("tck.ItemTagged")),
                        ),
                        retired = listOf("LegacyNoted"),
                        access = listOf(
                            AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                            AccessAttributeManifest("teams", AccessAttributeManifest.Type.STRING, multiple = true),
                            AccessAttributeManifest("dept", AccessAttributeManifest.Type.STRING),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "tck.OrderState" to mapOf("type" to "object"),
            "tck.OrderCreated" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "customerId" to mapOf(
                        "type" to "string",
                        SchemaDialect.SENSITIVE to mapOf("level" to "display"),
                        SchemaDialect.MASK to mapOf("keepPrefix" to 1),
                    ),
                    "amount" to INT,
                ),
            ),
            "tck.ItemAdded" to mapOf(
                "type" to "object",
                "properties" to mapOf("sku" to mapOf("type" to "string"), "qty" to INT),
            ),
            "tck.OrderPaid" to mapOf("type" to "object", "properties" to mapOf("amount" to INT)),
            // `meta.tag` a string in one, and below a free object in the other (#10159, #10196).
            "tck.ItemLabelled" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "meta" to mapOf("type" to "object", "properties" to mapOf("tag" to mapOf("type" to "string"))),
                ),
            ),
            "tck.ItemTagged" to mapOf("type" to "object", "properties" to mapOf("meta" to mapOf("type" to "object"))),
        ),
    )

    private val schemas = EventsQuerySchemas(manifest)

    /** The backend under test and the schema compiled over its facts, once the streams are stored. */
    protected class Fixture @InternalWowApi constructor(
        val backend: QueryBackend,
        @property:InternalWowApi val schema: QueryModelSchema,
    ) {
        suspend fun list(query: ListQuery): List<ObjectNode> =
            backend.list(QueryAdmission.Trusted.list(query, schema)).toList()

        suspend fun keys(filter: FilterExpression, sort: List<Sort> = emptyList()): List<String> =
            list(ListQuery(filter, sort = sort, limit = MAX_LIST)).map { it.key() }.sorted()

        suspend fun count(filter: FilterExpression): Long =
            checkNotNull(backend.countBounded(QueryAdmission.Trusted.count(CountQuery(filter), schema)).count)

        suspend fun aggregate(query: AggregationQuery): List<ObjectNode> =
            backend.aggregate(QueryAdmission.Trusted.aggregate(query, schema)).toList()
    }

    protected suspend fun given(
        streams: List<EventStreamRecord> = streams(),
        transported: (Int) -> Boolean = { false },
    ): Fixture {
        store(
            streams.mapIndexed { index, stream ->
                val carrying = transported(index)
                if (carrying) Append.of(stream.copyWith(keyChanges = KEY_CHANGES), TRANSPORT) else Append.of(stream)
            },
        )
        val binding = binding(type)
        val provider = QueryModelCompiler.of(events = schemas).compile(context, binding.storage)
        return Fixture(binding.backend, provider.schema())
    }

    /** One stream of this test's [type]. */
    protected fun stream(
        id: String,
        version: Int,
        commitTime: Long,
        events: List<EventRecord>,
        tenantId: String = TENANT,
        scope: Scope = Scope("owner-1"),
        operator: Operator? = null,
        access: Map<String, Any?>? = null,
    ) = EventStreamRecord(
        ref = type.ref(tenantId, id),
        version = version,
        commandId = "$id-command-$version",
        requestId = "$id-request-$version",
        commandType = "${type.context}.${type.name}.Command",
        commitTime = commitTime,
        events = events,
        scope = scope,
        operator = operator,
        access = access,
    )

    /** An event of this test's [type] named [name] (prefixed as the log stores it). */
    protected fun event(name: String, body: String, revision: Int = 1) =
        EventRecord("${type.context}.${type.name}.$name", revision, body)

    /** The streams most tests read (see the class). */
    protected fun streams(): List<EventStreamRecord> = listOf(
        stream(
            "o1",
            1,
            T0,
            listOf(event("OrderCreated", """{"customerId":"c-one","amount":10}""")),
            operator = Operator("user-1", TENANT, false),
        ),
        stream(
            "o1",
            2,
            T0 + 2,
            listOf(event("ItemAdded", """{"sku":"A","qty":2}"""), event("ItemAdded", """{"sku":"B","qty":3}"""))
        ),
        stream("o1", 3, T0 + 3, listOf(event("OrderPaid", """{"total":10}"""))),
        stream("o1", 4, T0 + 4, listOf(event("LegacyNoted", """{"note":"x"}"""))),
        stream(
            "o2",
            1,
            T0 + 1,
            listOf(event("OrderCreated", """{"customerId":"c-two","amount":20}""")),
            scope = Scope("owner-2")
        ),
        stream("o2", 2, T0 + 5, listOf(event("LineAdded", """{"sku":"A","qty":1}""")), scope = Scope("owner-2")),
        stream(
            "o3",
            1,
            T0 + 1,
            listOf(event("OrderCreated", """{"customerId":"c-three","amount":30}""")),
            tenantId = OTHER_TENANT,
        ),
    )

    /**
     * The streams of the body-path cases, one event each, every body holding `sku` and `qty` but `u5`'s: `u1` an
     * `ItemAdded`, the one event that declares them, at the Manifest's revision; `u2` an event the Manifest does not
     * know (`Renamed`, as a newer node writes it); `u3` an `ItemAdded` at revision 2, newer than the Manifest's 1;
     * `u4` an `OrderPaid` stored at revision 1, an older revision of an event that no longer declares them (its
     * revision 2 holds `amount`); `u5` an `OrderCreated`, which declares neither.
     */
    internal fun undeclaredStreams(): List<EventStreamRecord> = listOf(
        stream("u1", 1, T0, listOf(event("ItemAdded", """{"sku":"A","qty":1}"""))),
        stream("u2", 1, T0 + 1, listOf(event("Renamed", """{"sku":"$UNKNOWN_SKU","qty":5}"""))),
        stream("u3", 1, T0 + 2, listOf(event("ItemAdded", """{"sku":"$NEWER_SKU","qty":7}""", revision = 2))),
        stream("u4", 1, T0 + 3, listOf(event("OrderPaid", """{"sku":"$OLDER_SKU","qty":9}"""))),
        stream("u5", 1, T0 + 4, listOf(event("OrderCreated", """{"customerId":"c-five","amount":3}"""))),
    )

    internal fun <T> blocking(block: suspend () -> T): T = runBlocking { block() }

    internal fun name(local: String) = EqualFilter(QueryField("name"), "${type.context}.${type.name}.$local")

    internal fun events(predicate: FilterExpression) = ElementMatchFilter(EVENTS, predicate)

    internal fun rejected(code: String, block: suspend () -> Any?) = blocking {
        val error = runCatching { block() }.exceptionOrNull()
        (error is QuerySchemaValidationException).assert().describedAs("$error").isTrue()
        (error as QuerySchemaValidationException).violation?.code.assert().isEqualTo(code)
    }

    /**
     * `o1`'s single attribute `region` went from `east` to `west`, then to none, and its multiple `teams` from `[a, b]`
     * to `[b]`, then to `[]`, each stream as the log holds it; `o2` was appended before the log recorded them; `o3`
     * declares another attribute only. Every stamped stream holds the built-in `owner` and `space` too.
     */
    /**
     * Streams of the aggregates' current attributes, as the stamping keeps every stream of an aggregate: an aggregate's
     * streams share them, other aggregates hold others. `o6` is stamped with nothing: no owner, no space, its declared
     * attributes none or empty, so its `access` holds no value a store indexes, and it is stamped all the same.
     */
    internal fun stampedStreams(): List<EventStreamRecord> {
        val east = access("region" to "east", "teams" to listOf("a", "b"))
        return listOf(
            stream("o1", 1, T0, listOf(event("OrderCreated", "{}")), access = east),
            stream("o1", 2, T0 + 1, listOf(event("ItemAdded", "{}")), access = east),
            stream("o2", 1, T0, listOf(event("OrderCreated", "{}")), access = null),
            stream("o3", 1, T0, listOf(event("OrderCreated", "{}")), access = access("dept" to "eng")),
            stream(
                "o4",
                1,
                T0 + 1,
                listOf(event("OrderCreated", "{}")),
                access = access("region" to "west", "teams" to listOf("b"))
            ),
            stream(
                "o5",
                1,
                T0 + 2,
                listOf(event("OrderCreated", "{}")),
                access = access("region" to null, "teams" to emptyList<String>())
            ),
            stream(
                "o6",
                1,
                T0 + 2,
                listOf(event("OrderCreated", "{}")),
                scope = Scope.NONE,
                access = linkedMapOf(
                    "owner" to null,
                    "space" to null,
                    "region" to null,
                    "teams" to emptyList<String>(),
                ),
            ),
        )
    }

    /** The attributes of a stream of `owner-1` with [declared]. */
    internal fun access(vararg declared: Pair<String, Any?>): Map<String, Any?> =
        linkedMapOf<String, Any?>("owner" to "owner-1", "space" to null) + declared

    internal companion object {
        const val CONTEXT_SUFFIX = 12
        const val MAX_LIST = 100
        val EVENTS = QueryField("events")

        /** An `Int`, as the build writes its schema. */
        val INT = mapOf("type" to "integer", "format" to "int32")

        /** The body paths only `ItemAdded` declares ([undeclaredStreams]). */
        val SKU = QueryField("body.sku")
        val QTY = QueryField("body.qty")

        /** The `sku` each event of [undeclaredStreams] that does not declare it holds. */
        const val UNKNOWN_SKU = "sku-of-an-unknown-event"
        const val NEWER_SKU = "sku-of-a-newer-revision"
        const val OLDER_SKU = "sku-of-an-older-revision"

        /** The keys a commit reserved and released, as the kernel records them on its stream. */
        internal val KEY_CHANGES: KeyChanges = KeyChanges.of(
            reserved = listOf(
                ReservationKey.of("email", "a1".repeat(32)),
                ReservationKey.of("login", "b2".repeat(32), true),
            ),
            released = listOf(ReservationKey.of("email", "c3".repeat(32))),
            hold = "hold-of-both",
        )

        /** A transport as the runtime appends it: a wait past COMMITTED and a trace. */
        val TRANSPORT: ByteArray = TransportCodec.encode(
            Transport.of(
                wait = WaitContext.of(
                    "w-1",
                    Origin.of("order-service", "node-1"),
                    listOf(Hop.handled("projector", "tck"), Hop.snapshot()),
                    1_767_571_210_000L,
                ),
                trace = mapOf("traceparent" to "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"),
            ),
        )
    }
}
