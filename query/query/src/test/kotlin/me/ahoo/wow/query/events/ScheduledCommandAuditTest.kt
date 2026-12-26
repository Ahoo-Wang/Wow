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

package me.ahoo.wow.query.events

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.engine.ReadFacade
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.observe.QueryAudit
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.state.StateRead
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * The audit of an `events` query and of a trace names the fields of the scheduled commands the read met, from the
 * schema of the command type each schedule names (#7437): the `events` model declares a schedule's body as an object
 * of no property, and which commands a schedule carries is known only from the records.
 */
class ScheduledCommandAuditTest {
    private val type = AggregateType("shop", "order")
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(Manifest.schemaRef("Order")),
                        commands = listOf(CommandManifest("Remind", schema = Manifest.schemaRef("Remind"))),
                        events = listOf(EventManifest("Placed", schema = Manifest.schemaRef("Placed"))),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Order" to objectOf("sku" to STRING),
            "Placed" to objectOf("sku" to STRING),
            "Remind" to objectOf(
                "phone" to sensitive("display"),
                "pin" to sensitive("confidential"),
                "note" to STRING,
            ),
        ),
    )
    private val masks = PayloadMasks(manifest)

    private val schedule = """{"key":"remind","rule":{"type":"after","millis":60000},""" +
        """"target":{"context":"shop","aggregate":"order","tenantId":"t","id":"o-1"},""" +
        """"commandType":"shop.order.Remind","command":{"phone":"$PHONE","pin":"$PIN","note":"call"}}"""
    private val placed = EventRecord("shop.order.Placed", 1, """{"sku":"s"}""")
    private val streams = listOf(
        stream("o-1", placed, EventRecord(Schedules.SCHEDULE_SET, 1, schedule)),
        stream("o-2", placed),
    )
    private val storage = InMemoryEventQueryStorage({ streams })
    private val binding = storage.binding(type)
    private val schema = QueryModelCompiler.of().compile(
        QuerySchemaContext(QueryModelRef.Events(type)),
        binding.storage
    )

    private val revealing = QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = true)
    private val plain = QueryCaller.IN_PROCESS

    private class Audits : QueryObserver {
        override val audits: Boolean = true
        val audited = mutableListOf<QueryAudit>()

        override fun onAudit(audit: QueryAudit) {
            audited += audit
        }
    }

    private fun stream(id: String, vararg events: EventRecord) = EventStreamRecord(
        ref = type.ref("t", id),
        version = 1,
        commandId = "cmd-$id",
        requestId = "req-$id",
        commandType = "shop.order.Place",
        commitTime = 1000L,
        events = events.toList(),
        scope = Scope.NONE,
    )

    /** The rows an `events` query of the aggregate [id] answers [caller], and its audit. */
    private fun query(id: String, caller: QueryCaller): Pair<List<JsonNode>, QueryAudit> {
        val audits = Audits()
        val gateway = EventQueryGateways.create(
            type,
            binding.backend,
            schema,
            observer = audits,
            entryPolicy = QueryEntryPolicy(inProcessTimeout = null),
            masks = masks,
        )
        val rows = runBlocking { gateway.list(ListQuery(AggregateIdFilter(id), limit = 10), caller).toList() }
        return rows to audits.audited.single()
    }

    @Test
    fun `an events query should name the fields of a scheduled command it masked`() {
        val (rows, audit) = query("o-1", plain)
        val command = rows.single()["events"][1]["body"]["command"]
        command["phone"].stringValue().assert().isNotEqualTo(PHONE)
        command["pin"].stringValue().assert().isNotEqualTo(PIN)
        audit.maskedFields.assert().contains("events.body.command.phone", "events.body.command.pin")
        audit.revealedFields.assert().isEmpty()
    }

    @Test
    fun `an events query revealing DISPLAY values should name those of a scheduled command it returned raw`() {
        val (rows, audit) = query("o-1", revealing)
        rows.single()["events"][1]["body"]["command"]["phone"].stringValue().assert().isEqualTo(PHONE)
        audit.revealedFields.assert().containsExactly("events.body.command.phone")
        audit.maskedFields.assert().contains("events.body.command.pin").doesNotContain("events.body.command.phone")
    }

    @Test
    fun `a read that meets no scheduled command should name none of a command's fields`(): Unit = runBlocking {
        val (_, audit) = query("o-2", revealing)
        (audit.maskedFields + audit.revealedFields).none { it.startsWith("events.body.command") }.assert().isTrue()
        val audits = Audits()
        ReadFacade({ null }, masks, audits).observed(type, StateRead.TRACE, revealing) {
            event(type, "shop.order.Placed", 1, WowJson.mapper.readTree("""{"sku":"s"}"""))
        }
        audits.audited.single().revealedFields.assert().isEmpty()
    }

    @Test
    fun `a trace should name the fields of a scheduled command it masked, and those it returned raw`(): Unit =
        runBlocking {
            val audits = Audits()
            val facade = ReadFacade({ null }, masks, audits)
            val revealed = facade.observed(type, StateRead.TRACE, revealing) {
                event(type, Schedules.SCHEDULE_SET, 1, WowJson.mapper.readTree(schedule))
            }
            facade.observed(type, StateRead.TRACE, plain) {
                event(type, Schedules.SCHEDULE_SET, 1, WowJson.mapper.readTree(schedule))
            }
            revealed["command"]["phone"].stringValue().assert().isEqualTo(PHONE)
            val (revealingRead, plainRead) = audits.audited
            revealingRead.revealedFields.assert().containsExactly("events.body.command.phone")
            revealingRead.maskedFields.assert().containsExactly("events.body.command.pin")
            plainRead.revealedFields.assert().isEmpty()
            plainRead.maskedFields.assert()
                .containsExactlyInAnyOrder("events.body.command.phone", "events.body.command.pin")
        }

    @Test
    fun `a single events query should name a scheduled command's fields, and none when it finds nothing`(): Unit =
        runBlocking {
            val audits = Audits()
            val gateway = EventQueryGateways.create(
                type,
                binding.backend,
                schema,
                observer = audits,
                entryPolicy = QueryEntryPolicy(inProcessTimeout = null),
                masks = masks,
            )
            gateway.single(SingleQuery(AggregateIdFilter("o-1")), revealing).assert().isNotNull()
            gateway.single(SingleQuery(AggregateIdFilter("o-9")), revealing).assert().isNull()
            val (found, missing) = audits.audited
            found.revealedFields.assert().containsExactly("events.body.command.phone")
            missing.revealedFields.assert().isEmpty()
            missing.maskedFields.assert().isEmpty()
        }

    @Test
    fun `a schedule of a command no schema names, or of none, should name no field of a command`(): Unit =
        runBlocking {
            val audits = Audits()
            val facade = ReadFacade({ null }, masks, audits)
            listOf(
                """{"commandType":"shop.order.Unknown","command":{"phone":"$PHONE"}}""",
                """{"commandType":7,"command":{"phone":"$PHONE"}}""",
                """{"command":{"phone":"$PHONE"}}""",
                """{"commandType":"shop.order.Remind","command":"$PHONE"}""",
                """{"commandType":"shop.order.Remind"}""",
            ).forEach { body ->
                facade.observed(type, StateRead.TRACE, revealing) {
                    event(type, Schedules.SCHEDULE_SET, 1, WowJson.mapper.readTree(body))
                }
            }
            audits.audited.assert().hasSize(5)
            audits.audited.forEach { audit ->
                (audit.maskedFields + audit.revealedFields).assert().isEmpty()
            }
        }

    @Test
    fun `a revealing read over a schedule of another context's command masks its DISPLAY fields and audits them as masked (#7830)`(): Unit =
        runBlocking {
            val crossMasks = crossContextMasks()
            val peerSchedule = scheduleOf("notice", "letter", "Text")
            val billingSchedule = scheduleOf("billing", "payment", "Charge")
            val crossStreams = listOf(
                stream("o-peer", placed, EventRecord(Schedules.SCHEDULE_SET, 1, peerSchedule)),
                stream("o-bill", placed, EventRecord(Schedules.SCHEDULE_SET, 1, billingSchedule)),
            )
            val crossStorage = InMemoryEventQueryStorage({ crossStreams }).binding(type)
            listOf("o-peer", "o-bill").forEach { id ->
                val audits = Audits()
                val gateway = EventQueryGateways.create(
                    type,
                    crossStorage.backend,
                    schema,
                    observer = audits,
                    entryPolicy = QueryEntryPolicy(inProcessTimeout = null),
                    masks = crossMasks,
                )
                val rows = gateway.list(ListQuery(AggregateIdFilter(id), limit = 10), revealing).toList()
                val command = rows.single()["events"][1]["body"]["command"]
                command["phone"].stringValue().assert().isNotEqualTo(PHONE)
                command["pin"].stringValue().assert().isNotEqualTo(PIN)
                val audit = audits.audited.single()
                audit.revealedFields.assert().isEmpty()
                audit.maskedFields.assert()
                    .containsExactlyInAnyOrder("events.body.command.phone", "events.body.command.pin")
            }
            val traceAudits = Audits()
            val traceBody = ReadFacade({ null }, crossMasks, traceAudits).observed(type, StateRead.TRACE, revealing) {
                event(type, Schedules.SCHEDULE_SET, 1, WowJson.mapper.readTree(peerSchedule))
            }
            traceBody["command"]["phone"].stringValue().assert().isNotEqualTo(PHONE)
            traceAudits.audited.single().revealedFields.assert().isEmpty()
            traceAudits.audited.single().maskedFields.assert()
                .containsExactlyInAnyOrder("events.body.command.phone", "events.body.command.pin")
        }

    private fun crossContextMasks(): PayloadMasks {
        val peer = Manifest(
            contexts = listOf(contextOf("notice", "letter", "Letter", "Text")),
            defs = mapOf(
                "Letter" to objectOf("id" to STRING),
                "Text" to objectOf("phone" to sensitive("display"), "pin" to sensitive("confidential")),
            ),
        )
        val multi = Manifest(
            contexts = manifest.contexts + contextOf("billing", "payment", "Payment", "Charge"),
            defs = manifest.defs + mapOf(
                "Payment" to objectOf("id" to STRING),
                "Charge" to objectOf("phone" to sensitive("display"), "pin" to sensitive("confidential")),
            ),
        )
        return PayloadMasks(multi, peers = listOf(peer))
    }

    private fun contextOf(context: String, aggregate: String, state: String, command: String) = ContextManifest(
        context,
        aggregates = listOf(
            AggregateManifest(
                aggregate,
                state = StateManifest(Manifest.schemaRef(state)),
                commands = listOf(CommandManifest(command, schema = Manifest.schemaRef(command))),
            ),
        ),
    )

    private fun scheduleOf(context: String, aggregate: String, command: String): String =
        """{"key":"k","rule":{"type":"after","millis":60000},""" +
            """"target":{"context":"$context","aggregate":"$aggregate","tenantId":"t","id":"1"},""" +
            """"commandType":"$context.$aggregate.$command","command":{"phone":"$PHONE","pin":"$PIN"}}"""

    private companion object {
        const val PHONE = "13812345678"
        const val PIN = "0000"
        val STRING = mapOf("type" to "string")

        fun sensitive(level: String) = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to level))

        fun objectOf(vararg properties: Pair<String, Any?>) =
            mapOf("type" to "object", "properties" to mapOf(*properties))
    }
}
