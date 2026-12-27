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

package me.ahoo.wow.http.ops

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.AccessScope
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.TrustedQueries
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.query.error.QueryTimeoutException
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.state.StateHistoryIncompleteException
import me.ahoo.wow.runtime.state.StateReads
import me.ahoo.wow.runtime.state.StateReplayLimitException
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What [OpsAggregateAccess] decides beyond who owns an aggregate, which `OperatorMatrixTest` walks through every route:
 * how a policy reads the attributes a state stores, what a state that does not read means, and whose a job's run is.
 */
class OpsAggregateAccessTest {
    enum class Level { LOW, HIGH }

    class Document

    private val level = AccessAttribute.single<Document, Level>("level", Level::class.java)
    private val pages = AccessAttribute.single<Document, Int>("pages", Int::class.javaObjectType)
    private val sharedWith = AccessAttribute.multiple<Document, String>("sharedWith", String::class.java)

    /** One the model does not declare, as a policy built against another version of the state may name. */
    private val retired = AccessAttribute.single<Document, String>("retired", String::class.java)

    private fun modelOf(ownership: Ownership): AggregateModel<Document> = aggregate("office", "document") {
        ownership(ownership)
        initial { Document() }
        access(level) { null }
        access(pages) { null }
        access(sharedWith) { emptyList() }
    }

    private val ref = modelOf(Ownership.OWNER).type.ref(TENANT, "d-1")
    private val alice = Caller.owner("alice", TENANT)
    private val clerk = Caller.of(TENANT, subject = "clerk", tenantLevel = true)
    private val stored = mapOf("level" to "HIGH", "pages" to 12L, "sharedWith" to listOf("alice", "bob"))

    private fun stateOf(ref: AggregateRef, scope: Scope, access: Map<String, Any?> = emptyMap()): Snapshot<JsonNode> =
        Snapshot.of(ref, 1, scope, access, false, null, 0, 0, HttpJson.mapper.createObjectNode())

    /** State reads that answer [read] of the latest state alone. */
    private fun reading(read: (AggregateRef) -> Snapshot<JsonNode>?): StateReads =
        object : StateReads by StateReads.NONE {
            override suspend fun latest(ref: AggregateRef): Snapshot<JsonNode>? = read(ref)
        }

    private fun accessOf(
        model: AggregateModel<*>,
        policy: AccessPolicy<*>? = null,
        read: (AggregateRef) -> Snapshot<JsonNode>?,
    ): OpsAggregateAccess = OpsAggregateAccess.of(
        ModelRegistry(listOf(model)),
        reading(read),
        if (policy == null) WritePolicies.NONE else WritePolicies { type -> policy.takeIf { type == model.type } },
    )

    /** Whether [predicate], of a policy, grants alice a document that stores [access]. */
    private fun grants(
        access: Map<String, Any?> = stored,
        ownership: Ownership = Ownership.OWNER,
        predicate: AccessScope<Document>.(Caller) -> AccessPredicate,
    ): Boolean = runBlocking {
        val policy = accessPolicy<Document> { readWrite(predicate) }
        val reached = accessOf(modelOf(ownership), policy) { stateOf(it, Scope("alice", "s1"), access) }
        val reads = reached.allows(alice, ref, write = false)
        reached.allows(alice, ref, write = true).assert().isEqualTo(reads)
        reads
    }

    @Test
    fun `a policy compares each stored attribute as the type its state declares`() {
        grants { level eq Level.HIGH }.assert().isTrue()
        grants { level eq Level.LOW }.assert().isFalse()
        grants { not(level eq Level.LOW) }.assert().isTrue()
        grants { pages eq 12 }.assert().isTrue()
        grants { sharedWith contains "alice" }.assert().isTrue()
        grants { sharedWith contains "carol" }.assert().isFalse()
        grants { caller -> ownerAndSpace(caller) }.assert().isTrue()
        grants(stored + ("level" to null)) { level.isNull() }.assert().isTrue()
    }

    @Test
    fun `an attribute the aggregate does not have grants nothing, however a policy compares it`() {
        // Stored before the state declared it, of another type than it declares now, or never declared.
        listOf(stored - "level", stored + ("level" to "UNHEARD_OF")).forEach { access ->
            grants(access) { level.isNull() }.assert().describedAs("$access").isFalse()
            grants(access) { not(level eq Level.LOW) }.assert().describedAs("$access").isFalse()
        }
        grants(stored + ("sharedWith" to "alice")) { not(sharedWith contains "carol") }.assert().isFalse()
        grants { retired.isNull() }.assert().isFalse()
        grants(stored + ("retired" to "x")) { retired eq "x" }.assert().isFalse()
        // A tenant's aggregate has no owner to compare, not even none.
        grants(ownership = Ownership.TENANT) { AccessAttribute.OWNER.isNull() }.assert().isFalse()
        grants(ownership = Ownership.TENANT) { not(AccessAttribute.OWNER eq "bob") }.assert().isFalse()
        grants(ownership = Ownership.TENANT) { AccessAttribute.SPACE eq "s1" }.assert().isTrue()
    }

    @Test
    fun `a state that does not read is no state, whatever keeps it from being read`(): Unit = runBlocking {
        val open = accessPolicy<Document> { readWrite { allowAll() } }
        val model = modelOf(Ownership.OWNER)
        listOf(
            StateReplayLimitException(ref, 10),
            StateHistoryIncompleteException(ref, "The log lost version 2 of $ref."),
            IllegalStateException("The event does not read."),
            NotImplementedError("No reader."),
        ).forEach { failure ->
            val byDefault = accessOf(model) { throw failure }
            byDefault.allows(alice, ref, write = false).assert().describedAs("$failure").isFalse()
            byDefault.allows(clerk, ref, write = true).assert().describedAs("$failure").isTrue()
            accessOf(model, open) { throw failure }.allows(clerk, ref, write = false).assert().isFalse()
        }
    }

    @Test
    fun `a store that is out, a cancellation and a fatal error are no answer about the aggregate`() {
        listOf(
            StorageUnavailableException("The log is unavailable."),
            StorageTimeoutException(java.time.Duration.ofSeconds(1)),
            QueryTimeoutException(java.time.Duration.ofSeconds(1)),
            IllegalStateException("Busy.", StorageBusyException("The store runs as many queries as it allows.")),
            CancellationException("The request went away."),
            OutOfMemoryError("Java heap space"),
        ).forEach { failure ->
            val reached = accessOf(modelOf(Ownership.OWNER)) { throw failure }
            assertThrows<Throwable> { runBlocking { reached.allows(alice, ref, write = false) } }.javaClass
                .assert().isEqualTo(failure.javaClass)
        }
    }

    @Test
    fun `a peer outage passes and names no aggregate, a refusal or its own failure hides it`(): Unit = runBlocking {
        val elsewhere = AggregateType("archive", "document").ref(TENANT, "d-1")
        fun queriesThrowing(failure: Throwable): NodeQueryApi = object : NodeQueryApi {
            override fun of(caller: Caller): Queries = throw failure
            override fun of(caller: Caller, target: TargetScope): Queries = throw failure
            override fun trusted(): TrustedQueries = error("unused")
        }
        fun peerAccess(failure: Throwable) = OpsAggregateAccess.of(
            ModelRegistry(emptyList()),
            StateReads.NONE,
            WritePolicies.NONE,
            queriesThrowing(failure),
        )

        // As the client words them, naming the aggregate it asked for.
        fun problem(code: String, status: Int, retryAfter: Duration? = null, cause: Throwable? = null) =
            WowProblemException(
                code,
                status,
                if (retryAfter == null) RetryAdvice.NONE else RetryAdvice.NEW_REQUEST,
                retryAfter,
                "The state of $elsewhere ended as $code.",
                cause = cause,
            )

        val outages = listOf(
            problem(FrameworkCodes.PEER_UNAVAILABLE, 503, 1.seconds),
            problem(FrameworkCodes.QUERY_TIMEOUT, 504),
            problem(FrameworkCodes.QUERY_BUSY, 429, 2.seconds),
            problem("http.502", 502),
        )
        outages.forEach { outage ->
            // Thrown by itself, or as the cause of another failure.
            listOf(outage, IllegalStateException("$elsewhere does not read.", outage)).forEach { failure ->
                val thrown = assertThrows<WowProblemException> {
                    peerAccess(failure).allows(alice, elsewhere, write = false)
                }
                thrown.code.assert().isEqualTo(outage.code)
                thrown.status.assert().isEqualTo(outage.status)
                thrown.retry.assert().isEqualTo(outage.retry)
                thrown.retryAfter.assert().isEqualTo(outage.retryAfter)
                thrown.message.assert().isEqualTo("A peer that decides who may read an aggregate did not answer.")
                thrown.cause.assert().isSameAs(failure)
            }
        }
        // Nor does a problem pass that is none itself, but was caused by a store that is out.
        val down = StorageUnavailableException("The store is unavailable.")
        assertThrows<StorageUnavailableException> {
            peerAccess(problem("wow.internal", 500, cause = down)).allows(alice, elsewhere, write = false)
        }.assert().isSameAs(down)

        listOf(
            problem(FrameworkCodes.AUTH_UNAUTHENTICATED, 401),
            problem(FrameworkCodes.AUTH_FORBIDDEN, 403),
            problem(FrameworkCodes.AGGREGATE_NOT_FOUND, 404),
            // The aggregate's own failure, whatever status it comes with, and one that may be.
            problem(FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE, 500),
            problem(FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE, 503, 1.seconds),
            problem("wow.internal", 500),
        ).forEach { hiding ->
            peerAccess(hiding).allows(alice, elsewhere, write = false).assert().describedAs("$hiding").isFalse()
        }
    }

    @Test
    fun `the entry of a job's manual run is whose its instance is`(): Unit = runBlocking {
        val jobs = ScheduleJobModel.model("office", emptyList())
        val instance = ScheduleJobs.typeOf("office").ref(TENANT, "report")
        val run = instance.type.ref(TENANT, ScheduleJobModel.manualRunId("report", "1"))
        val reached = accessOf(jobs) { asked -> stateOf(asked, Scope(spaceId = "s1")).takeIf { asked == instance } }
        fun inSpace(space: String?) = Caller.of(TENANT, Scope("alice", space), subject = "alice")

        listOf(instance, run).forEach { entry ->
            // A job belongs to its tenant: its space is compared, and no owner is.
            reached.allows(inSpace("s1"), entry, write = true).assert().isTrue()
            reached.allows(inSpace(null), entry, write = true).assert().isTrue()
            reached.allows(inSpace("s2"), entry, write = true).assert().isFalse()
        }
    }

    @Test
    fun `an aggregate no one tells of is reached by no one, and the default checks the tenant alone`(): Unit =
        runBlocking {
            val elsewhere = AggregateType("archive", "document").ref(TENANT, "d-1")
            val admin = Caller.of("other", subject = "admin", crossScope = true)
            val reached = accessOf(modelOf(Ownership.OWNER)) { stateOf(it, Scope("alice")) }
            listOf(alice, clerk, admin).forEach { caller ->
                listOf(false, true).forEach { write -> reached.allows(caller, elsewhere, write).assert().isFalse() }
            }

            OpsAggregateAccess.TENANTS.allows(alice, ref, write = true).assert().isTrue()
            OpsAggregateAccess.TENANTS.allows(admin, ref, write = true).assert().isTrue()
            OpsAggregateAccess.TENANTS.allows(Caller.owner("alice", "other"), ref, write = false).assert().isFalse()
        }

    @Test
    fun `writes judge on the log head so a lagged snapshot never outlives an ownership move or attribute change`(): Unit =
        runBlocking {
            val bob = Caller.owner("bob", TENANT)
            val staleAccess = mapOf("level" to "HIGH", "pages" to 12L, "sharedWith" to listOf("alice"))
            val headAccess = mapOf("level" to "LOW", "pages" to 12L, "sharedWith" to listOf("bob"))
            val stale = stateOf(ref, Scope("alice"), staleAccess)
            val head = stateOf(ref, Scope("bob"), headAccess)
            val reads = object : StateReads by StateReads.NONE {
                override suspend fun latest(ref: AggregateRef): Snapshot<JsonNode> = stale
                override suspend fun caughtUp(ref: AggregateRef): StateReads.CatchUp = StateReads.CatchUp.Head(head)
            }
            val model = modelOf(Ownership.OWNER)
            val byDefault = OpsAggregateAccess.of(ModelRegistry(listOf(model)), reads, WritePolicies.NONE)
            byDefault.allows(alice, ref, write = true).assert().isFalse()
            byDefault.allows(bob, ref, write = true).assert().isTrue()

            val policy = accessPolicy<Document> { readWrite { caller -> sharedWith contains caller.scope.ownerId!! } }
            val byPolicy = OpsAggregateAccess.of(
                ModelRegistry(listOf(model)),
                reads,
                WritePolicies { type -> policy.takeIf { type == model.type } },
            )
            byPolicy.allows(alice, ref, write = true).assert().isFalse()
            byPolicy.allows(bob, ref, write = true).assert().isTrue()

            val missingHead = object : StateReads by StateReads.NONE {
                override suspend fun latest(ref: AggregateRef): Snapshot<JsonNode> = stale
                override suspend fun caughtUp(ref: AggregateRef): StateReads.CatchUp = StateReads.CatchUp.Missing
            }
            val orphan = OpsAggregateAccess.of(ModelRegistry(listOf(model)), missingHead, WritePolicies.NONE)
            orphan.allows(alice, ref, write = true).assert().isFalse()
        }
}
