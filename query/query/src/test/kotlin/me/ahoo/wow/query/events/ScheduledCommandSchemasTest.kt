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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.mask.written
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/**
 * The schema a schedule's command is masked by (#7711): the first command of its type a Manifest names with its schema
 * decides. Where the read side does not decide every removal of that schema, or cannot compile it for any reason, the
 * command is answered `null`, as one the node holds no schema of, in an event's read, an events query and a writer's
 * mask alike, and no later Manifest that names the type by an alias answers it by its own schema.
 */
class ScheduledCommandSchemasTest {
    private val type = AggregateType("shop", "order")
    private val pin = mapOf("type" to "string", "writeOnly" to true)
    private val string = mapOf("type" to "string")

    private fun cls(name: String, vararg properties: Pair<String, Any?>): Map<String, Any?> =
        mapOf("type" to "object", "x-wow-class" to "shop.$name", "properties" to mapOf(*properties))

    private fun ref(name: String) = mapOf("\$ref" to Manifest.schemaRef(name))

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(Manifest.schemaRef("Order")),
                        commands = listOf(
                            CommandManifest("Charge", schema = Manifest.schemaRef("Charge")),
                            CommandManifest("Walk", schema = Manifest.schemaRef("Walk")),
                            CommandManifest("Remark", schema = Manifest.schemaRef("Remark")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Order" to cls("Order", "sku" to string),
            // A removal below a union: undecided.
            "Charge" to cls(
                "Charge",
                "payment" to mapOf("oneOf" to listOf(cls("Card", "pin" to pin), cls("Voucher", "code" to string))),
            ),
            // A recursive type that holds a write-only property: no read reaches below the recursion.
            "Walk" to cls("Walk", "node" to ref("Node")),
            "Node" to cls("Node", "next" to ref("Node"), "pin" to pin),
            // A schema the read side compiles: its command answered with what it declares.
            "Remark" to cls("Remark", "note" to string),
        ),
    )

    /** A peer's contract that names the node's `Charge` by an alias, with a schema that keeps the name readable. */
    private val peer = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(Manifest.schemaRef("Order")),
                        commands = listOf(
                            CommandManifest(
                                "Pay",
                                schema = Manifest.schemaRef("Pay"),
                                aliases = listOf("shop.order.Charge"),
                            ),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Order" to cls("Order", "sku" to string),
            "Pay" to cls("Pay", "payment" to cls("Card", "pin" to string)),
        ),
    )

    private val masks = PayloadMasks(manifest, peers = listOf(peer))

    private fun schedule(command: String, body: String) =
        """{"commandType":"shop.order.$command","command":$body}"""

    private val charge = schedule("Charge", """{"payment":{"pin":"1234"}}""")
    private val walk = schedule("Walk", """{"node":{"pin":"1234","next":{"pin":"5678"}}}""")
    private val remark = schedule("Remark", """{"note":"n","added":"a"}""")

    /** The command a schedule [event] answers, read and published. */
    private fun answered(event: String): List<String> = listOf(
        masks.event(type, Schedules.SCHEDULE_SET, 1, WowJson.mapper.readTree(event))["command"].toString(),
        checkNotNull(masks.eventMaskOf(type, Schedules.SCHEDULE_SET, revealsDisplay = false)).written(
            WowJson.mapper.readTree(event),
        )["command"].toString(),
    )

    @Test
    fun `the first schema of a command type decides, an undecided one answered null and by no alias`() {
        answered(charge).assert().containsOnly("null")
    }

    @Test
    fun `a command schema the read side cannot compile is answered null, read and published`() {
        answered(walk).assert().containsOnly("null")
    }

    /** The WARN and higher events of [PayloadMasks]' log while [block] runs. */
    private fun logged(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(PayloadMasks::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        return try {
            block()
            synchronized(appender) { appender.list.toList() }.filter { it.level.isGreaterOrEqual(Level.WARN) }
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `a command schema that does not compile is said once for the name it is asked by, with the reason, no value`() {
        val warned = logged {
            answered(walk)
            answered(walk)
        }
        warned.map { it.level }.assert().containsExactly(Level.WARN)
        warned.single().formattedMessage.assert()
            .contains("shop.order.Walk", "below the recursive reference")
            .doesNotContain("1234", "5678")
    }

    @Test
    fun `an events query answers such a command null and a command of a schema it compiles by its schema`() {
        val stream = EventStreamRecord(
            ref = type.ref("t", "o-1"),
            version = 1,
            commandId = "cmd-1",
            requestId = "req-1",
            commandType = "shop.order.Place",
            commitTime = 1000L,
            events = listOf(
                EventRecord(Schedules.SCHEDULE_SET, 1, walk),
                EventRecord(Schedules.SCHEDULE_SET, 1, charge),
                EventRecord(Schedules.SCHEDULE_SET, 1, remark),
            ),
            scope = Scope.NONE,
        )
        val binding = InMemoryEventQueryStorage({ listOf(stream) }).binding(type)
        val gateway = EventQueryGateways.create(
            type,
            binding.backend,
            QueryModelCompiler.of().compile(QuerySchemaContext(QueryModelRef.Events(type)), binding.storage),
            entryPolicy = QueryEntryPolicy(inProcessTimeout = null),
            masks = masks,
        )
        val query = ListQuery(AggregateIdFilter("o-1"), limit = 10)
        val rows = runBlocking { gateway.list(query, QueryCaller.IN_PROCESS).toList() }
        rows.single()["events"].values().map { it["body"]["command"].toString() }.assert()
            .containsExactly("null", "null", """{"note":"n"}""")
    }
}
