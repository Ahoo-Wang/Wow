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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.read.MinVersionNotReachedException
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.read.CommittedStateReads
import me.ahoo.wow.query.engine.CommittedStates
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.observe.QueryLogObserver
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import kotlin.time.Duration.Companion.milliseconds

/**
 * A read of a minimum version answers alike through the public port's route and the node's in-process `QueryApi`
 * (#7538): one engine, one node's state reads, the same caller, and each case answered as the rule says.
 */
class StateMinVersionAgreementTest {
    private val engine = QueryEngine.Builder(queryManifest())
        .snapshots(InMemoryQueryStorage()) { it == cartType }
        .build()
    private val node = HttpNode(manifest = queryManifest(), maxReplay = 3, minVersionWait = 50.milliseconds) {
        HttpQueries.of(engine, displayShared = true)
    }
    private val api = InProcessQueryApi(
        engine,
        ReadModels(listOf(ReadModels.Model(cartType, Cart::class.java))),
        latest = CommittedStateReads { node.reads },
    )

    /** How a read of a minimum version ended: a state, not found, below the version, or refused with a problem. */
    private sealed interface Outcome {
        data class State(val version: Int, val owner: String?) : Outcome

        data object NotFound : Outcome

        data class NotReached(val version: Int) : Outcome

        data class Refused(val status: Int, val code: String) : Outcome
    }

    private fun overHttp(id: String, user: String, minVersion: Int?): Outcome {
        val path = minVersion?.let { "/shop/cart/$id/state?minVersion=$it" } ?: "/shop/cart/$id/state"
        val answer = node.get(path, user)
        val body = answer.body!!
        return when {
            answer.status == 200 -> Outcome.State(body["version"].asInt(), body["ownerId"].asString())
            answer.status == 409 -> Outcome.NotReached(body["version"].asInt())
            body["code"].asString() == FrameworkCodes.AGGREGATE_NOT_FOUND -> Outcome.NotFound
            else -> Outcome.Refused(answer.status, body["code"].asString())
        }
    }

    private fun inProcess(id: String, user: String, minVersion: Int?): Outcome = runBlocking {
        val carts = api.of(Caller(tenantId = TENANT, scope = Scope(user, null), subject = user)).snapshots<Cart>()
        try {
            val state = if (minVersion == null) carts.state(id) else carts.state(id, minVersion)
            state?.let { Outcome.State(it.version, it.scope.ownerId) } ?: Outcome.NotFound
        } catch (behind: MinVersionNotReachedException) {
            Outcome.NotReached(behind.version)
        } catch (refused: WowProblemException) {
            Outcome.Refused(refused.status, refused.code)
        }
    }

    @Test
    fun `a read of a minimum version answers alike over HTTP and in process`() {
        fun ref(id: String) = cartType.ref(TENANT, id)
        // Alice's carts: at their snapshot, behind it, passed to bob after it, far past it, and none.
        node.addItems(ref("c-at"), 3)
        node.snapshot(ref("c-at"), 3)
        node.addItems(ref("c-lag"), 3)
        node.snapshot(ref("c-lag"), 2)
        node.addItems(ref("c-moved"), 3)
        node.append(transferred(ref("c-moved"), 4, "bob"))
        node.snapshot(ref("c-moved"), 3)
        node.addItems(ref("c-far"), 6)
        node.snapshot(ref("c-far"), 1)
        // No snapshot and log past the replay bound (#7647).
        node.addItems(ref("c-no-snap"), 5)
        listOf<Pair<Triple<String, String, Int?>, Outcome>>(
            Triple("c-at", "alice", 3) to Outcome.State(3, "alice"),
            Triple("c-at", "carol", 3) to Outcome.NotFound,
            Triple("c-at", "alice", 4) to Outcome.NotReached(3),
            Triple("c-at", "carol", 4) to Outcome.NotFound,
            Triple("c-lag", "alice", 3) to Outcome.State(3, "alice"),
            // Hidden on the snapshot, shown at the log's head.
            Triple("c-moved", "bob", 4) to Outcome.State(4, "bob"),
            Triple("c-moved", "bob", 5) to Outcome.NotReached(4),
            // Shown on the snapshot, hidden at the head: never answered, never told the head's version.
            Triple("c-moved", "alice", 4) to Outcome.NotFound,
            Triple("c-moved", "alice", 5) to Outcome.NotFound,
            Triple("c-moved", "carol", 4) to Outcome.NotFound,
            // A catch-up past the bound: not found for a caller the snapshot hides, too long for one it shows.
            Triple("c-far", "carol", 6) to Outcome.NotFound,
            Triple("c-far", "alice", 6) to Outcome.Refused(400, FrameworkCodes.QUERY_INVALID),
            // No snapshot past the bound: refused with the same 400 problem over HTTP and in process (#7647).
            Triple("c-no-snap", "alice", null) to Outcome.Refused(400, FrameworkCodes.QUERY_INVALID),
            Triple("c-no-snap", "alice", 5) to Outcome.Refused(400, FrameworkCodes.QUERY_INVALID),
            Triple("c-none", "alice", 1) to Outcome.NotFound,
        ).forEach { (read, expected) ->
            val (id, user, minVersion) = read
            overHttp(id, user, minVersion).assert().describedAs("HTTP $read").isEqualTo(expected)
            inProcess(id, user, minVersion).assert().describedAs("in process $read").isEqualTo(expected)
        }
        // Plain latest read past the bound names no parameter and carries the unified replay-too-long violation.
        val refused = runBlocking {
            runCatching {
                api.of(Caller(tenantId = TENANT, scope = Scope("alice", null), subject = "alice"))
                    .snapshots<Cart>()
                    .state("c-no-snap")
            }.exceptionOrNull() as WowProblemException
        }
        refused.violations.single().code.assert().isEqualTo(QueryErrorCodes.REPLAY_TOO_LONG)
        refused.violations.single().path.assert().isEqualTo("")
    }

    @Test
    fun `an in-process state read outside the caller's tenant returns null without loading, catching up or waiting (#7647)`() {
        val ref = cartType.ref(TENANT, "c-tenant")
        node.addItems(ref, 2)
        node.snapshot(ref, 2)
        var calls = 0
        val delegate = CommittedStateReads { node.reads }
        val counting = object : CommittedStates {
            override suspend fun committed(ref: me.ahoo.wow.api.aggregate.AggregateRef): Snapshot<JsonNode>? {
                calls++
                return delegate.committed(ref)
            }

            override suspend fun committed(
                ref: me.ahoo.wow.api.aggregate.AggregateRef,
                minVersion: Int,
            ): Snapshot<JsonNode>? {
                calls++
                return delegate.committed(ref, minVersion)
            }

            override suspend fun caughtUp(
                ref: me.ahoo.wow.api.aggregate.AggregateRef,
            ): CommittedStates.CatchUp {
                calls++
                return delegate.caughtUp(ref)
            }
        }
        val countedApi = InProcessQueryApi(
            engine,
            ReadModels(listOf(ReadModels.Model(cartType, Cart::class.java))),
            latest = counting,
        )
        runBlocking {
            val otherTenant = countedApi.of(Caller(tenantId = "other", scope = Scope("alice", null), subject = "alice"))
                .snapshots<Cart>()
            otherTenant.state(ref).assert().isNull()
            otherTenant.state(ref, minVersion = 10).assert().isNull()
            otherTenant.state(cartType.ref(TENANT, "c-missing"), minVersion = 1).assert().isNull()
            calls.assert().isZero()
            // Trusted queries name no tenant and still read the state.
            countedApi.trusted().snapshots<Cart>().state(ref)!!.version.assert().isEqualTo(2)
            calls.assert().isEqualTo(1)
        }
    }

    @Test
    fun `an in-process state read of an aggregate whose history lost a version answers history-incomplete`() {
        val ref = cartType.ref(TENANT, "c-broken")
        node.addItems(ref, 3)
        node.lost = 2
        val caller = Caller(tenantId = TENANT, scope = Scope("alice", null), subject = "alice")
        runBlocking {
            val latest = runCatching { api.of(caller).snapshots<Cart>().state("c-broken") }
                .exceptionOrNull() as WowProblemException
            latest.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE)
            latest.status.assert().isEqualTo(500)
            latest.retry.assert().isEqualTo(RetryAdvice.NONE)
            latest.message.assert().isEqualTo("The history of $ref is incomplete: version 2 is missing.")

            val minVersion = runCatching { api.of(caller).snapshots<Cart>().state("c-broken", minVersion = 3) }
                .exceptionOrNull() as WowProblemException
            minVersion.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE)
            minVersion.status.assert().isEqualTo(500)
            minVersion.retry.assert().isEqualTo(RetryAdvice.NONE)
            minVersion.message.assert().isEqualTo("The history of $ref is incomplete: version 2 is missing.")
        }
    }

    @Test
    fun `an in-process read of a missing aggregate loads its snapshot only once`() {
        val caller = Caller(tenantId = TENANT, scope = Scope("alice", null), subject = "alice")
        node.snapshotsLoaded.set(0)
        runBlocking {
            api.of(caller).snapshots<Cart>().state("c-missing").assert().isNull()
        }
        node.snapshotsLoaded.get().assert().isEqualTo(1)
    }

    @Test
    fun `a read over HTTP below its version is the caller's to retry, logged at debug without a stack trace`() {
        behind("c-http")
        val logged = queryLog { overHttp("c-http", "alice", 4).assert().isEqualTo(Outcome.NotReached(3)) }
        logged.assertRejected("c-http")
    }

    @Test
    fun `a read in process below its version is the caller's to retry, logged at debug without a stack trace`() {
        behind("c-local")
        val logged = queryLog { inProcess("c-local", "alice", 4).assert().isEqualTo(Outcome.NotReached(3)) }
        logged.assertRejected("c-local")
    }

    /** Alice's cart [id] at version 3, its snapshot too: a read of version 4 waits, and stays below it. */
    private fun behind(id: String) {
        node.addItems(cartType.ref(TENANT, id), 3)
        node.snapshot(cartType.ref(TENANT, id), 3)
    }

    /** What the query log ([QueryLogObserver]) writes while [read] runs, at debug and above. */
    private fun queryLog(read: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(QueryLogObserver::class.java.name) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val level = logger.level
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            read()
        } finally {
            logger.detachAppender(appender)
            logger.level = level
        }
        return synchronized(appender) { appender.list.toList() }
    }

    /** One rejection of the read of cart [id] below its version: at debug, by its message, with no stack trace. */
    private fun List<ILoggingEvent>.assertRejected(id: String) {
        map { it.level }.assert().containsExactly(Level.DEBUG)
        single().formattedMessage.assert()
            .endsWith("rejected: ${cartType.ref(TENANT, id)} is at version 3, not yet at 4.")
        single().throwableProxy.assert().isNull()
    }
}
