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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.ops.api.parked.EntryAggregate
import me.ahoo.wow.ops.api.parked.EntryRetrySpec
import me.ahoo.wow.ops.api.parked.ParkedEntry
import me.ahoo.wow.ops.api.parked.ParkedRecorded
import me.ahoo.wow.ops.api.parked.ParkedStatus
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spring.boot.store.HostBackends
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * An ops service that holds an entry whose history a pre-release recorded: a request naming no parking by its
 * `parkingId`, but by the time it failed, or not at all, as the pre-releases recorded one (#7297). What must replay that
 * history cannot read it; what reads the stored records as they are still does.
 */
@OptIn(InternalWowApi::class) // writes the pre-release's records into the ops context's log as they are
class OpsPreReleaseHistoryTest {
    private val ops = startOps()

    @AfterEach
    fun close() {
        ops.close()
    }

    private val entry: ParkedEntry = WowJson.mapper.convertValue(
        mapOf(
            "service" to "shop-service",
            "context" to "shop",
            "subscription" to SAGA,
            "aggregate" to EntryAggregate("shop", "payment", Caller.DEFAULT_TENANT, "p-1"),
            "parkingId" to OpsContract.PARKING,
            "fromVersion" to 2,
            "fromPosition" to null,
            "reason" to "The gateway is unreachable.",
            "failedAt" to FAILED_AT,
            "retries" to 3,
            "retrySpec" to EntryRetrySpec(3, "PT1M", "PT2M"),
            "status" to ParkedStatus.EXHAUSTED,
            "recordedAt" to FAILED_AT + 1,
        ),
        ParkedEntry::class.java,
    )

    private val id = Ledger.parkedId(entry.service, entry.context, entry.subscription, entry.aggregate.toRef())

    /** The entry's history as a pre-release left it: recorded, then [requested] as that release wrote it. */
    private fun recordedBefore(requested: EventRecord) {
        val log = ops.server.bean<HostBackends>().contexts.getValue(Ledger.OPS_CONTEXT).log
        val ref = AggregateType(Ledger.OPS_CONTEXT, "parked").ref(Caller.PLATFORM_TENANT, id)
        val recorded =
            EventRecord("ops.parked.ParkedRecorded", 1, WowJson.mapper.writeValueAsString(ParkedRecorded(entry)))
        listOf(recorded, requested).forEachIndexed { index, event ->
            val version = index + 1
            val stream = EventStreamRecord(
                ref = ref,
                version = version,
                commandId = "pre-$version",
                requestId = "pre-$version",
                commandType = "ops.parked.Given",
                commitTime = FAILED_AT + 10L * version,
                events = listOf(event),
                scope = Scope.NONE,
            )
            runBlocking { log.append(stream) }.assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
    }

    @Test
    fun `an entry whose history holds a skip request naming no parking refuses what replays it, and reads as stored`() {
        val history = refusesReplayOf("""{"reason":"Refunded by hand."}""")
        history.last()["body"]["reason"].asString().assert().isEqualTo("Refunded by hand.")
        history.last()["body"].has("failedAt").assert().isFalse()
    }

    @Test
    fun `an entry whose history holds a skip request naming when its parking failed refuses it alike`() {
        val history = refusesReplayOf("""{"reason":"Refunded by hand.","failedAt":$FAILED_AT}""")
        history.last()["body"]["reason"].asString().assert().isEqualTo("Refunded by hand.")
        // Event reads answer only what the current event schema declares (`DeclaredOnly`), dropping the retired `failedAt`.
        history.last()["body"].has("failedAt").assert().isFalse()
    }

    /**
     * Holds an entry whose history ends with a pre-release's skip request of [body], which names no `parkingId`, to
     * refuse what must replay it; the events of the history as they are read.
     */
    private fun refusesReplayOf(body: String): List<JsonNode> {
        recordedBefore(EventRecord("ops.parked.SkipRequested", 1, body))

        // An operator's action replays the entry's history, which does not read: it fails and commits nothing.
        ops.post("/ops/parked/$id/retry", "{}", Who.OPERATOR).assertProblem(FAILED, FrameworkCodes.COMMAND_FAILED)
        // The history reads the records as they are stored.
        val history = ops.post(
            "/ops/parked/events/query",
            """{"kind":"list","filter":{"op":"eq","field":"aggregateId","value":"$id"}}""",
            Who.OPERATOR,
        ).assertOk().json["list"].values().map { it["events"].values().single() }
        history.map { it["name"].asString() }.assert()
            .containsExactly("ops.parked.ParkedRecorded", "ops.parked.SkipRequested")
        history.last()["body"].has("parkingId").assert().isFalse()
        // The service's next record of the entry fails in the ops service's intake, which parks the entry there: it
        // no longer follows its service.
        ops.publish(entry.recordedLater())
        eventually("the record parked by the ops intake") {
            ops.post("/wow/ops/parked/list", "{}", Who.OPERATOR).assertOk().json["entries"].values().any {
                it["subscription"].asString() == INTAKE && it["aggregate"]["id"].asString() == id
            }
        }
        return history
    }

    @Test
    fun `an ops service started on an empty store lists the entry again from its service's reconciliation publish`() {
        // The store holds nothing of the entry: the service's ledger still does, and drift reconciliation publishes it.
        ops.publish(entry.recordedLater())
        eventually("the entry listed again") {
            val state = ops.get("/ops/parked/$id/state", Who.OPERATOR)
            state.status == OK && state.json["state"]["parkingId"].asString() == OpsContract.PARKING
        }
        val state = ops.get("/ops/parked/$id/state", Who.OPERATOR)
        state.json["state"]["parkingId"].asString().assert().isEqualTo(OpsContract.PARKING)
        state.json["state"]["failedAt"].asLong().assert().isEqualTo(FAILED_AT)
        ops.post("/ops/parked/$id/skip", OpsContract.NAMED, Who.OPERATOR).assertOk()
    }

    /** The entry as its service publishes it on a later scan. */
    private fun ParkedEntry.recordedLater(): ParkedEntry = WowJson.mapper.convertValue(
        WowJson.mapper.convertValue(this, Map::class.java) + mapOf("recordedAt" to FAILED_AT + 100),
        ParkedEntry::class.java,
    )

    private companion object {
        const val SAGA = "PaymentGatewaySaga.onPaymentRequested"
        const val FAILED_AT = 1_760_000_000_000L
        const val OK = 200
        const val FAILED = 500

        /** The ops context's command intake, as the node's own ledger names it. */
        const val INTAKE = "ops.wow.commands"
    }
}
