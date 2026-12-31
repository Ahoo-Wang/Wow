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

package me.ahoo.wow.ops.server

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.ledger.ApplyParkedRetrySpec
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.MarkParkedRecoverable
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.ledger.SkipParked
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.ops.api.parked.EntryAggregate
import me.ahoo.wow.ops.api.parked.EntryRetrySpec
import me.ahoo.wow.ops.api.parked.ParkedEntry
import me.ahoo.wow.ops.api.parked.ParkedResolution
import me.ahoo.wow.ops.api.parked.ParkedStatus
import me.ahoo.wow.ops.api.parked.RecordResolved
import me.ahoo.wow.ops.domain.parked.ParkedRejections
import me.ahoo.wow.ops.domain.parked.ParkedState
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.test.server.Answer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.util.UUID

/**
 * The ops service end to end over HTTP (decision D141): an owning service's ledger publishes its entries
 * to `wow.ops.commands`, an operator finds them through the snapshot query routes and acts on them, and each action
 * goes back to the owning context's command topic as the ledger's system command. Each test works on a context of its
 * own, so the tests share the server without seeing each other's entries. It runs on the memory backend
 * ([OpsMemoryTest]) and on PostgreSQL (`OpsPostgresTest`).
 */
@OptIn(InternalWowApi::class) // reads the ledger's commands on their topic (CommandWire)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class OpsContract {
    /** The ops server the requests go to. */
    protected abstract val ops: OpsNode

    @AfterAll
    fun closeOps() {
        ops.close()
    }

    private fun context(): String = "shop-${UUID.randomUUID().toString().take(8)}"

    private fun entry(
        context: String,
        id: String,
        status: String = ParkedStatus.EXHAUSTED,
        subscription: String = SAGA,
        failedAt: Long = FAILED_AT,
        reason: String = "The gateway is unreachable.",
        skipOnly: Boolean = false,
        parkingId: String = PARKING,
    ): ParkedEntry = WowJson.mapper.convertValue(
        // A ledger entry is a wire record whose constructor is Wow's own (decision D216): read it from its JSON.
        mapOf(
            "service" to "$context-service",
            "context" to context,
            "subscription" to subscription,
            "aggregate" to EntryAggregate(context, "payment", Caller.DEFAULT_TENANT, id),
            "parkingId" to parkingId,
            "fromVersion" to 2,
            "fromPosition" to null,
            "skipOnly" to skipOnly,
            "reason" to reason,
            "failedAt" to failedAt,
            "retries" to 3,
            "retrySpec" to EntryRetrySpec(3, "PT1M", "PT2M"),
            "status" to status,
            "recordedAt" to failedAt + 1,
        ),
        ParkedEntry::class.java,
    )

    /** That [id]'s parking [parkingId] of [context] came to [outcome], as its service publishes it. */
    private fun resolution(
        context: String,
        id: String,
        outcome: String,
        parkingId: String = PARKING
    ) = ParkedResolution(
        service = "$context-service",
        context = context,
        subscription = SAGA,
        aggregate = EntryAggregate(context, "payment", Caller.DEFAULT_TENANT, id),
        parkingId = parkingId,
        outcome = outcome,
        resolvedAt = FAILED_AT + HOUR,
    )

    /** The snapshot of entry [id], or null while ops has none. */
    private fun state(id: String, who: Who = Who.OPERATOR): tools.jackson.databind.JsonNode? {
        val answer = ops.get("/ops/parked/$id/state", who)
        if (answer.status == NOT_FOUND) return null
        return answer.assertOk().json["state"]
    }

    private fun query(filter: String, who: Who = Who.OPERATOR): Answer =
        ops.post(QUERY, """{"kind":"list","filter":$filter,"sort":[{"field":"aggregateId","direction":"asc"}]}""", who)

    private fun recorded(context: String, vararg ids: String) {
        val wanted = ids.toSet()
        eventually("$wanted listed") {
            query(eq("state.context", context)).assertOk().ids.toSet() == wanted
        }
    }

    @Test
    fun `an operator should list the entries the services publish, and filter them by context, subscription, status and time`() {
        val context = context()
        val exhausted = ops.publish(entry(context, "p-1"))
        val scheduled = ops.publish(entry(context, "p-2", status = ParkedStatus.SCHEDULED, failedAt = FAILED_AT + HOUR))
        val other = ops.publish(
            entry(context, "p-3", subscription = "OtherSaga.onEvent", failedAt = FAILED_AT + 2 * HOUR)
        )
        recorded(context, exhausted, scheduled, other)

        val byStatus = and(eq("state.context", context), eq("state.status", ParkedStatus.EXHAUSTED))
        query(byStatus).assertOk().ids.assert().containsExactlyInAnyOrder(exhausted, other)
        query(and(eq("state.context", context), eq("state.subscription", SAGA))).assertOk().ids.assert()
            .containsExactlyInAnyOrder(exhausted, scheduled)
        val since = """{"op":"gte","field":"state.failedAt","value":${FAILED_AT + HOUR}}"""
        query(and(eq("state.context", context), since)).assertOk().ids.assert()
            .containsExactlyInAnyOrder(scheduled, other)

        // The detail: the entry as its ledger published it.
        val detail = state(exhausted)!!
        detail["service"].asString().assert().isEqualTo("$context-service")
        detail["subscription"].asString().assert().isEqualTo(SAGA)
        detail["aggregate"]["id"].asString().assert().isEqualTo("p-1")
        detail["parkingId"].asString().assert().isEqualTo(PARKING)
        detail["reason"].asString().assert().contains("unreachable")
        detail["retrySpec"]["maxRetries"].asInt().assert().isEqualTo(3)
        // A viewer reads the entries too. A caller of another tenant holding an ops role, a platform role, reads none
        // and acts on none: the edge refuses it before anything is read (#7510).
        query(eq("state.context", context), Who.VIEWER).assertOk().ids.assert().hasSize(3)
        query(eq("state.context", context), Who.OUTSIDER).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        ops.get("/ops/parked/$exhausted/state", Who.OUTSIDER).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        ops.post("/ops/parked/$exhausted/retry", "{}", Who.OUTSIDER).assertProblem(FORBIDDEN, "wow.auth.forbidden")
    }

    @Test
    fun `an operator's retry should go back to the owning context as the ledger's command, and the entry resolve`() {
        val context = context()
        val id = ops.publish(entry(context, "p-1"))
        eventually("$id recorded") { state(id) != null }

        ops.post("/ops/parked/$id/retry", """{"reason":"The gateway is back."}""", Who.OPERATOR).assertOk()
        state(id)!!["requested"].asString().assert().isEqualTo(ParkedState.RETRY)
        eventually("the retry sent to $context") { ops.ledgerCommands(context).isNotEmpty() }
        val retry = ops.ledgerCommands(context).single()
        retry.type.assert().isEqualTo(Ledger.RETRY_PARKED)
        retry.ref.assert().isEqualTo(Ledger.targetOf(context, id))
        retry.operator!!.id.assert().isEqualTo("alice")
        WowJson.mapper.treeToValue(retry.body, RetryParked::class.java).assert()
            .isEqualTo(
                // The parking the operator acted on, which the owning service refuses when it holds another.
                RetryParked.of(
                    SAGA,
                    EntryAggregate(context, "payment", Caller.DEFAULT_TENANT, "p-1").toRef(),
                    PARKING
                ),
            )

        // The owning service retried it and publishes that it is resolved.
        ops.resolve(resolution(context, "p-1", ParkedResolution.RETRIED))
        eventually("$id resolved") { state(id)!!["status"].asString() == ParkedStatus.RESOLVED }
        state(id)!!["outcome"].asString().assert().isEqualTo(ParkedResolution.RETRIED)
        query(and(eq("state.context", context), eq("state.status", ParkedStatus.RESOLVED))).assertOk().ids.assert()
            .containsExactly(id)
        // Nothing is parked to act on any more.
        ops.post("/ops/parked/$id/skip", NAMED, Who.OPERATOR).assertProblem(CONFLICT, ParkedRejections.RESOLVED)
    }

    @Test
    fun `an action on a parking resolved and parked again in the same millisecond should be stale, sending nothing`() {
        val context = context()
        val id = ops.publish(entry(context, "p-1"))
        eventually("$id recorded") { state(id) != null }
        ops.resolve(resolution(context, "p-1", ParkedResolution.RETRIED))
        eventually("$id resolved") { state(id)!!["status"].asString() == ParkedStatus.RESOLVED }
        // The aggregate parks again, at the same time to the millisecond: the entry holds another parking.
        ops.publish(entry(context, "p-1", parkingId = "park-2"))
        eventually("$id parked again") { state(id)!!["parkingId"].asString() == "park-2" }
        state(id)!!["failedAt"].asLong().assert().isEqualTo(FAILED_AT)

        ACTIONS.forEach { (action, members) ->
            ops.post("/ops/parked/$id/$action", "{$members\"parkingId\":\"$PARKING\"}", Who.OPERATOR)
                .assertProblem(CONFLICT, ParkedRejections.STALE)
        }
        state(id)!!["requested"]?.takeUnless { it.isNull }.assert().isNull()
        // Then a skip that names it: the one command the owning context receives is that skip, of that parking.
        ops.post("/ops/parked/$id/skip", """{"parkingId":"park-2"}""", Who.OPERATOR).assertOk()
        eventually("the skip sent to $context") { ops.ledgerCommands(context).isNotEmpty() }
        val skip = ops.ledgerCommands(context).single()
        skip.type.assert().isEqualTo(Ledger.SKIP_PARKED)
        WowJson.mapper.treeToValue(skip.body, SkipParked::class.java).parkingId.assert().isEqualTo("park-2")
    }

    @Test
    fun `an action that names a failure time or a blank parking should be refused, recording and sending nothing`() {
        val context = context()
        val id = ops.publish(entry(context, "p-1"))
        eventually("$id recorded") { state(id) != null }

        ACTIONS.forEach { (action, members) ->
            // The time a parking was named by before: no member of an action any more.
            ops.post("/ops/parked/$id/$action", "{$members\"failedAt\":$FAILED_AT}", Who.OPERATOR)
                .assertProblem(BAD_REQUEST, FrameworkCodes.COMMAND_MALFORMED)
            listOf("", "  ").forEach { blank ->
                ops.post("/ops/parked/$id/$action", "{$members\"parkingId\":\"$blank\"}", Who.OPERATOR)
                    .assertProblem(BAD_REQUEST, FrameworkCodes.COMMAND_INVALID)
                    .json["violations"].values().map { it["path"].asString() }
                    .assert().describedAs(action).containsExactly("parkingId")
            }
        }
        state(id)!!["requested"]?.takeUnless { it.isNull }.assert().isNull()
        ops.ledgerCommands(context).assert().isEmpty()
    }

    @Test
    fun `an action the owning service refuses should be recorded on the entry, for the console to show (D226)`() {
        val context = context()
        val id = ops.publish(entry(context, "p-1"))
        eventually("$id recorded") { state(id) != null }

        ops.post("/ops/parked/$id/retry", "{}", Who.OPERATOR).assertOk()
        eventually("the retry sent to $context") { ops.ledgerCommands(context).isNotEmpty() }
        val retry = ops.ledgerCommands(context).single()
        // What the owning service takes it by: a command derived by the ops context's saga, its receipts back there.
        retry.causation.assert().isNotNull()
        retry.replyTo!!.context.assert().isEqualTo(Ledger.OPS_CONTEXT)

        ops.refuse(retry, "wow.auth.forbidden", "Taken from the ops context's saga alone.")
        eventually("$id refused") { state(id)!!["refusedAction"]?.asString() == Ledger.RETRY_PARKED }
        val refused = state(id)!!
        refused["refusalCode"].asString().assert().isEqualTo("wow.auth.forbidden")
        refused["refusalReason"].asString().assert().isEqualTo("Taken from the ops context's saga alone.")
        refused["requested"]?.takeUnless { it.isNull }.assert().isNull()
        // The operator may ask again, which clears the refusal.
        ops.post("/ops/parked/$id/skip", NAMED, Who.OPERATOR).assertOk()
        state(id)!!["refusedAction"]?.takeUnless { it.isNull }.assert().isNull()
    }

    @Test
    fun `the refusal of an earlier request that comes late should leave the later one alike pending`() {
        val context = context()
        val id = ops.publish(entry(context, "p-1"))
        eventually("$id recorded") { state(id) != null }

        // Two requests of the same action on the same parking, which the owning service refuses in the other order.
        repeat(2) { ops.post("/ops/parked/$id/retry", NAMED, Who.OPERATOR).assertOk() }
        eventually("both retries sent to $context") { ops.ledgerCommands(context).size == 2 }
        val (first, second) = ops.ledgerCommands(context).sortedBy { it.replyTo!!.version }
        ops.refuse(first, FrameworkCodes.LEDGER_STALE, "The first.")
        eventually("the first refusal in the history") { eventsOf(id).count { it == ACTION_REFUSED } == 1 }
        state(id)!!.let {
            it["requested"].asString().assert().isEqualTo(ParkedState.RETRY)
            it["refusedAction"]?.takeUnless { action -> action.isNull }.assert().isNull()
        }

        ops.refuse(second, FrameworkCodes.LEDGER_STALE, "The second.")
        eventually("the second refusal shown") { state(id)!!["refusalReason"]?.asString() == "The second." }
        state(id)!!["requested"]?.takeUnless { it.isNull }.assert().isNull()
        eventsOf(id).count { it == ACTION_REFUSED }.assert().isEqualTo(2)
    }

    /** The names of the events of entry [id], oldest first, each commit's one. */
    private fun eventsOf(id: String): List<String> = ops.post(
        "/ops/parked/events/query",
        """{"kind":"list","filter":${eq("aggregateId", id)}}""",
        Who.OPERATOR,
    ).assertOk().json["list"].values().map { stream -> stream["events"].values().single()["name"].asString() }

    @Test
    fun `skip, mark-recoverable and apply-retry-spec should go back as the ledger's commands of the same name`() {
        val context = context()
        val id = ops.publish(entry(context, "p-1"))
        eventually("$id recorded") { state(id) != null }
        val aggregate = EntryAggregate(context, "payment", Caller.DEFAULT_TENANT, "p-1")

        ops.post("/ops/parked/$id/mark-recoverable", """{"recoverable":"unrecoverable"}""", Who.OPERATOR).assertOk()
        ops.post(
            "/ops/parked/$id/apply-retry-spec",
            """{"maxRetries":5,"initialBackoff":"1m"}""",
            Who.OPERATOR
        ).assertOk()
        ops.post("/ops/parked/$id/skip", """{"reason":"Refunded by hand.","parkingId":"$PARKING"}""", Who.OPERATOR)
            .assertOk()
        eventually("three commands sent to $context") { ops.ledgerCommands(context).size == 3 }
        val sent = ops.ledgerCommands(context).associateBy { it.type }
        // Each names the parking the entry records, which the owning service refuses once it holds another.
        WowJson.mapper.treeToValue(
            sent.getValue(Ledger.MARK_PARKED_RECOVERABLE).body,
            MarkParkedRecoverable::class.java,
        )
            .assert()
            .isEqualTo(MarkParkedRecoverable.of(SAGA, aggregate.toRef(), PARKING, Recoverable.UNRECOVERABLE))
        WowJson.mapper.treeToValue(sent.getValue(Ledger.APPLY_PARKED_RETRY_SPEC).body, ApplyParkedRetrySpec::class.java)
            .assert()
            .isEqualTo(
                ApplyParkedRetrySpec.of(
                    SAGA,
                    aggregate.toRef(),
                    PARKING,
                    maxRetries = 5,
                    initialBackoff = "1m",
                ),
            )
        WowJson.mapper.treeToValue(sent.getValue(Ledger.SKIP_PARKED).body, SkipParked::class.java)
            .assert().isEqualTo(SkipParked.of(SAGA, aggregate.toRef(), PARKING))

        // An invalid argument is the entry's rejection, and sends nothing.
        ops.post("/ops/parked/$id/mark-recoverable", """{"recoverable":"maybe"}""", Who.OPERATOR)
            .assertProblem(UNPROCESSABLE, ParkedRejections.INVALID)
        // A retry spec's input is refused at admission, each under its member (ApplyRetrySpecInputTest has the rest).
        ops.post("/ops/parked/$id/apply-retry-spec", """{"maxRetries":-1,"initialBackoff":"PT1.5M"}""", Who.OPERATOR)
            .assertProblem(BAD_REQUEST, FrameworkCodes.COMMAND_INVALID)
            .json["violations"].values().map { it["path"].asString() }
            .assert().containsExactlyInAnyOrder("maxRetries", "initialBackoff")
        ops.post("/ops/parked/$id/apply-retry-spec", """{"maxRetries":2147483648}""", Who.OPERATOR)
            .assertProblem(BAD_REQUEST, FrameworkCodes.COMMAND_MALFORMED)
    }

    @Test
    fun `a skip that names no parking should be refused, recording and sending nothing`() {
        val context = context()
        val id = ops.publish(entry(context, "p-1"))
        eventually("$id recorded") { state(id) != null }

        // A skip discards what was parked: it names the parking the operator saw, or is not taken.
        ops.post("/ops/parked/$id/skip", """{"reason":"Refunded by hand."}""", Who.OPERATOR)
            .assertProblem(BAD_REQUEST, FrameworkCodes.COMMAND_MALFORMED)
        state(id)!!["requested"]?.takeUnless { it.isNull }.assert().isNull()
        // Then a skip that names it: the one command the owning context receives is that skip.
        ops.post("/ops/parked/$id/skip", NAMED, Who.OPERATOR).assertOk()
        eventually("the skip sent to $context") { ops.ledgerCommands(context).isNotEmpty() }
        ops.ledgerCommands(context).map { it.type }.assert().containsExactly(Ledger.SKIP_PARKED)
    }

    @Test
    fun `a skip-only entry should refuse retry with 409 while taking skip`() {
        val context = context()
        val id = ops.publish(
            entry(
                context,
                "p-skip",
                status = ParkedStatus.UNRECOVERABLE,
                reason = "Partition 0 no longer retains offset 7.",
                skipOnly = true,
            ),
        )
        eventually("$id recorded") { state(id) != null }

        ops.post("/ops/parked/$id/retry", NAMED, Who.OPERATOR).assertProblem(CONFLICT, ParkedRejections.SKIP_ONLY)
        state(id)!!["requested"]?.takeUnless { it.isNull }.assert().isNull()

        ops.post("/ops/parked/$id/skip", NAMED, Who.OPERATOR).assertOk()
        eventually("the skip sent to $context") { ops.ledgerCommands(context).isNotEmpty() }
        ops.ledgerCommands(context).map { it.type }.assert().containsExactly(Ledger.SKIP_PARKED)
    }

    @Test
    fun `an operator should count the entries by error type and subscription, and read an entry's history`() {
        val context = context()
        val connect = "java.net.ConnectException: Connection refused"
        val first = ops.publish(entry(context, "p-1", reason = "$connect: gateway-1"))
        val second = ops.publish(entry(context, "p-2", reason = "$connect: gateway-2"))
        val other = ops.publish(
            entry(
                context,
                "p-3",
                subscription = "OtherSaga.onEvent",
                reason = "java.lang.IllegalStateException: closed"
            )
        )
        recorded(context, first, second, other)

        // The failure clusters: the entries counted by what failed and where.
        val clusters = ops.post(
            QUERY,
            """{"kind":"aggregate","filter":${eq("state.context", context)},"groupBy":[""" +
                """{"type":"terms","field":"state.errorType","alias":"errorType"},""" +
                """{"type":"terms","field":"state.subscription","alias":"subscription"}],""" +
                """"metrics":[{"type":"count","alias":"count"}],"sort":[{"field":"count","direction":"desc"}]}""",
            Who.OPERATOR,
        ).assertOk().json["rows"].values().map {
            Triple(it["errorType"].asString(), it["subscription"].asString(), it["count"].asLong())
        }
        clusters.assert().containsExactly(
            Triple("java.net.ConnectException", SAGA, 2L),
            Triple("java.lang.IllegalStateException", "OtherSaga.onEvent", 1L),
        )

        // The history: the entry's own event streams, oldest first.
        ops.post("/ops/parked/$first/retry", """{"reason":"The gateway is back."}""", Who.OPERATOR).assertOk()
        eventsOf(first).assert().containsExactly("ops.parked.ParkedRecorded", "ops.parked.RetryRequested")
    }

    @Test
    fun `only an operator should act, and nobody should forge a record over HTTP`() {
        val context = context()
        val id = ops.publish(entry(context, "p-1"))
        eventually("$id recorded") { state(id) != null }

        ops.get("/ops/parked/$id/state", Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
        query(eq("state.context", context), Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
        ops.post("/ops/parked/$id/retry", "{}", Who.NOBODY).assertProblem(UNAUTHORIZED, "wow.auth.unauthenticated")
        ops.post("/ops/parked/$id/retry", "{}", Who.VIEWER).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        ops.post("/ops/parked/$id/skip", NAMED, Who.VIEWER).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        val resolution = resolution(context, "p-1", ParkedResolution.RESOLVED)
        val forged = WowJson.mapper.writeValueAsString(RecordResolved(resolution))
        // The records are internal commands (X-63): the public port serves none of their routes, as an unknown path.
        listOf(
            "/ops/parked/$id/record-resolved",
            "/ops/parked/$id/record-parked",
            "/ops/parked/record-parked",
            "/ops/parked/$id/record-action-refused",
        ).forEach { path ->
            val answer = ops.post(path, forged, Who.OPERATOR)
            answer.status.assert().describedAs(answer.text).isEqualTo(NOT_FOUND)
            answer.json["detail"].asString().assert().isEqualTo("No route POST $path.")
        }
        // The internal port takes them from a service's own call alone, which the ops authorizer refuses a record as
        // any other caller: a service of the platform's tenant, where the entries are. A caller's request is refused
        // one, by the client before it is sent (#7692).
        val itself = ops.peerCommands(Caller.ofService(OpsNode.PEER_SERVICE, Caller.PLATFORM_TENANT))
        val refused = assertThrows<CommandRejectedException> {
            runBlocking { itself.wait(RecordResolved(resolution), id) }
        }
        // A service of another tenant names a tenant the type, fixed to the platform's (#7510), does not take.
        assertThrows<CommandRejectedException> {
            runBlocking {
                ops.peerCommands(Caller.ofService(OpsNode.PEER_SERVICE)).wait(RecordResolved(resolution), id)
            }
        }.code.assert().isEqualTo("wow.command.malformed")
        assertThrows<IllegalArgumentException> {
            runBlocking { ops.peerCommands(Caller.of(subject = "alice")).wait(RecordResolved(resolution), id) }
        }.message.assert().contains("Caller.ofService")
        refused.code.assert().isEqualTo("wow.auth.forbidden")
        refused.result.error!!.message.assert().contains("ops.parked.RecordResolved is published by the owning service")
        state(id)!!["status"].asString().assert().isEqualTo(ParkedStatus.EXHAUSTED)
        ops.ledgerCommands(context).assert().isEmpty()
    }

    @Test
    fun `a caller with neither ops role should read nothing (UI-1)`() {
        val context = context()
        val id = ops.publish(entry(context, "p-1"))
        eventually("$id recorded") { state(id) != null }

        listOf(Who.ROLELESS, Who.STRANGER).forEach { reader ->
            query(eq("state.context", context), reader).assertProblem(FORBIDDEN, "wow.auth.forbidden")
            ops.get("/ops/parked/$id/state", reader).assertProblem(FORBIDDEN, "wow.auth.forbidden")
        }
    }

    @Test
    fun `the node's own parked entries should be an operator's to read`() {
        ops.post("/wow/ops/parked/list", "{}", Who.OPERATOR).assertOk().json["entries"].isArray.assert().isTrue()
    }

    private fun eq(field: String, value: String): String = """{"op":"eq","field":"$field","value":"$value"}"""

    private fun and(vararg filters: String): String = """{"op":"and","operands":[${filters.joinToString(",")}]}"""

    companion object {
        const val QUERY = "/ops/parked/snapshot/query"
        const val SAGA = "PaymentGatewaySaga.onPaymentRequested"
        const val FAILED_AT = 1_760_000_000_000L

        /** The parking of an entry a test does not park again, and the body of an action that names it. */
        const val PARKING = "park-1"
        const val NAMED = """{"parkingId":"$PARKING"}"""

        /** Each action on an entry, with the members its body holds besides the parking. */
        private val ACTIONS = mapOf(
            "retry" to "",
            "skip" to "",
            "mark-recoverable" to "\"recoverable\":\"unrecoverable\",",
            "apply-retry-spec" to "\"maxRetries\":1,",
        )
        private const val ACTION_REFUSED = "ops.parked.ActionRefused"
        const val HOUR = 3_600_000L
        const val BAD_REQUEST = 400
        const val UNPROCESSABLE = 422
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
    }
}
