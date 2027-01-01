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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.route.RouteRefusal
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.route.MalformedRouteRequestException
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.freshness.ReadFreshnessSource
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test

/**
 * The `Wow-Freshness` of a service route's answer, `200` and `204` alike: the worst its handler reported to
 * `call.freshness`, in whatever order and from whatever thread, and no header at all when it reported none or refused.
 */
class ServiceRouteFreshnessTest {
    private val manifest = queryManifest().let { manifest ->
        val context = manifest.contexts.single()
        manifest.copyWith(
            contexts = listOf(
                context.copyWith(
                    errors = context.errors + ErrorManifest(CLOSED, 409, "The shop is closed."),
                    routes = ANSWERS.keys.map { name ->
                        ServiceRouteManifest(
                            name = name,
                            route = RouteManifest("GET", "/$CONTEXT/answers/$name"),
                            response = mapOf("type" to "object").takeUnless { name == UNIT },
                            responseOptional = name == NONE,
                            errors = listOf(CLOSED),
                        )
                    },
                ),
            ),
        )
    }

    /** How fresh the node's snapshot and events queries are. */
    private class Signals : ReadFreshnessSource {
        @Volatile
        var snapshots: FreshnessSignal = FreshnessSignal.CURRENT

        @Volatile
        var events: FreshnessSignal = FreshnessSignal.CURRENT

        override fun snapshots(type: AggregateType): FreshnessSignal = snapshots

        override fun events(type: AggregateType): FreshnessSignal = events

        override fun dataset(dataset: QueryDataset): FreshnessSignal = FreshnessSignal.UNKNOWN
    }

    private val signals = Signals()
    private val log = InMemoryEventLog(partitions = 2)
    private val engine = QueryEngine.Builder(manifest)
        .snapshots(InMemoryQueryStorage())
        .events(InMemoryEventQueryStorage.of(log))
        .freshness(signals)
        .build()

    /** What every route does with its call before it answers. */
    @Volatile
    private var reads: suspend (RouteCall) -> Unit = {}

    private val handlers = ANSWERS.keys.map { name ->
        object : ServiceRouteHandler {
            override val context: String = CONTEXT
            override val name: String = name

            override suspend fun handle(call: RouteCall, request: RouteRequest): Any? {
                reads(call)
                return when (name) {
                    BODY -> mapOf("answered" to true)
                    UNIT -> Unit
                    else -> null
                }
            }
        }
    }

    private val node = HttpNode(
        manifest = manifest,
        log = log,
        serviceRoutes = ServiceRoutes(handlers, queries = InProcessQueryApi(engine, ReadModels.NONE)),
    ) { HttpQueries.of(engine, displayShared = true) }

    /** Calls each route, whose handler does [reads], and checks that each answer's `Wow-Freshness` is [expected]. */
    private fun assertAnswers(expected: String?, said: Any, reads: suspend (RouteCall) -> Unit) {
        this.reads = reads
        ANSWERS.forEach { (name, status) ->
            val answer = node.get("/$CONTEXT/answers/$name")
            answer.status.assert().describedAs("$name, $said: ${answer.body}").isEqualTo(status)
            (answer.body?.get("answered")?.asBoolean() == true).assert().describedAs("$name, $said")
                .isEqualTo(name == BODY)
            answer.freshness().assert().describedAs("$name, $said").isEqualTo(listOfNotNull(expected))
        }
    }

    private fun Answer.freshness(): List<String> = headers[WowHeaders.FRESHNESS].orEmpty()

    @Test
    fun `a route that reports nothing answers no Wow-Freshness, its queries unobserved among them`() {
        assertAnswers(null, "no query") { }
        signals.snapshots = FreshnessSignal.HELD
        assertAnswers(null, "an unobserved query") { call -> call.queries.snapshots(cartType).count(ALL) }
    }

    @Test
    fun `a route that reports one freshness answers it`() {
        ORDER.forEach { freshness ->
            assertAnswers(freshness.wire, freshness) { call -> call.freshness.read(freshness) }
        }
    }

    @Test
    fun `a route that reports two answers the worse, in either order`() {
        ORDER.indices.forEach { first ->
            ORDER.indices.forEach { second ->
                val worst = ORDER[maxOf(first, second)]
                assertAnswers(worst.wire, "${ORDER[first]} then ${ORDER[second]}") { call ->
                    call.freshness.read(ORDER[first])
                    call.freshness.read(ORDER[second])
                }
            }
        }
    }

    @Test
    fun `a route that reports in parallel answers the worst of it`() {
        ORDER.forEachIndexed { worst, expected ->
            // Every freshness up to the worst one, many times over, told at once from the threads of two dispatchers.
            val told = List(TOLD_IN_PARALLEL) { ORDER[it % (worst + 1)] }
            assertAnswers(expected.wire, "$expected in parallel") { call ->
                coroutineScope {
                    val start = CompletableDeferred<Unit>()
                    val telling = told.mapIndexed { index, freshness ->
                        async(if (index % 2 == 0) Dispatchers.Default else Dispatchers.IO) {
                            start.await()
                            call.freshness.read(freshness)
                        }
                    }
                    start.complete(Unit)
                    telling.awaitAll()
                }
            }
        }
    }

    @Test
    fun `a route whose queries observe call freshness answers the worst of them, one after another or in parallel`() {
        listOf(
            Triple(FreshnessSignal.CURRENT, FreshnessSignal.CURRENT, "current"),
            Triple(FreshnessSignal.CURRENT, FreshnessSignal.UNKNOWN, "unknown"),
            Triple(FreshnessSignal.UNKNOWN, FreshnessSignal.REBUILDING, "rebuilding"),
            Triple(FreshnessSignal.REBUILDING, FreshnessSignal.LAGGING, "behind"),
            Triple(FreshnessSignal.CURRENT, FreshnessSignal.HELD, "behind"),
        ).flatMap { (one, other, worst) -> listOf(Triple(one, other, worst), Triple(other, one, worst)) }
            .forEach { (snapshots, events, worst) ->
                signals.snapshots = snapshots
                signals.events = events
                assertAnswers(worst, "$snapshots then $events") { call ->
                    val queries = call.queries.observing(call.freshness)
                    queries.snapshots(cartType).count(ALL)
                    queries.events(cartType).count(ALL)
                }
                assertAnswers(worst, "$snapshots and $events in parallel") { call ->
                    val queries = call.queries.observing(call.freshness)
                    coroutineScope {
                        listOf(
                            async(Dispatchers.Default) { queries.snapshots(cartType).count(ALL) },
                            async(Dispatchers.IO) { queries.events(cartType).count(ALL) },
                        ).awaitAll()
                    }
                }
            }
    }

    @Test
    fun `what one call reported is not the next one's`() {
        assertAnswers("behind", "the first call") { call -> call.freshness.read(ReadFreshness.BEHIND) }
        assertAnswers("current", "the second call") { call -> call.freshness.read(ReadFreshness.CURRENT) }
        assertAnswers(null, "the third call") { }
    }

    @Test
    fun `a refusal or a failure carries no Wow-Freshness, whatever was reported before it`() {
        listOf(
            RouteRefusal(CLOSED, "The shop is closed.") to 409,
            MalformedRouteRequestException("day", "The day does not read.") to 400,
            WowProblemException("crm.member.gone", 410, RetryAdvice.NONE, null, "Gone.") to 410,
            StorageUnavailableException("The snapshots are down.") to 503,
            IllegalStateException("The route failed.") to 500,
        ).forEach { (failure, status) ->
            reads = { call ->
                call.freshness.read(ReadFreshness.BEHIND)
                throw failure
            }
            ANSWERS.keys.forEach { name ->
                val refused = node.get("/$CONTEXT/answers/$name")
                refused.status.assert().describedAs("$name, $failure: ${refused.body}").isEqualTo(status)
                refused.freshness().assert().describedAs("$name, $failure").isEmpty()
            }
        }
    }

    private companion object {
        const val CLOSED = "shop.closed"
        const val BODY = "body"
        const val UNIT = "unit"
        const val NONE = "none"

        /** Each route by what its handler answers, a body, `Unit` or null, with the status of it. */
        val ANSWERS = mapOf(BODY to 200, UNIT to 204, NONE to 204)

        /** From the freshness that is the least bad for a reader to the worst. */
        val ORDER = listOf(
            ReadFreshness.CURRENT,
            ReadFreshness.UNKNOWN,
            ReadFreshness.REBUILDING,
            ReadFreshness.BEHIND,
        )
        const val TOLD_IN_PARALLEL = 64
        val ALL = CountQuery(MatchAllFilter)
    }
}
