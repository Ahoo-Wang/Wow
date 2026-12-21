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

package me.ahoo.wow.query.engine

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.QueryGateway
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.query.observe.QueryAudit
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.state.StateRead
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode

/**
 * The audit of a state read and of a trace names the fields from the schema the read was masked by, whichever path
 * masked it (#7404): the snapshot query's or policy gateway's when the type has one, else the Manifest's masks.
 */
class ReadFacadeAuditTest {
    private val order = AggregateType("shop", "order")
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(Manifest.schemaRef("Order")),
                        // Its snapshots are not queried: no snapshot query gateway, and no policy gateway either.
                        snapshot = SnapshotManifest(enabled = false),
                        events = listOf(
                            EventManifest("Noted", schema = Manifest.schemaRef("Noted")),
                            EventManifest("Paid", schema = Manifest.schemaRef("Paid")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "Order" to objectOf("phone" to sensitive("display"), "pin" to sensitive("confidential")),
            "Noted" to objectOf("memo" to sensitive("display"), "code" to sensitive("confidential")),
            "Paid" to objectOf("iban" to sensitive("confidential"), "amount" to mapOf("type" to "integer")),
        ),
    )
    private val masks = PayloadMasks(manifest)
    private val revealing = QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = true)
    private val plain = QueryCaller.IN_PROCESS

    private class Audits : QueryObserver {
        override val audits: Boolean = true
        val audited = mutableListOf<QueryAudit>()

        override fun onAudit(audit: QueryAudit) {
            audited += audit
        }
    }

    private fun state(): Snapshot<JsonNode> = Snapshot.of(
        order.ref("acme", "o-1"),
        1,
        Scope.NONE,
        emptyMap(),
        false,
        null,
        1L,
        1L,
        WowJson.mapper.readTree("""{"phone":"$PHONE","pin":"$PIN"}"""),
    )

    @Test
    fun `a cross-tenant state read and trace are logged though no observer audits`(): Unit = runBlocking {
        val caller = QueryCaller(entry = QueryEntry.IN_PROCESS, crossTenant = CrossTenant.ALL)
        val logger = LoggerFactory.getLogger(QueryAudit.CROSS_TENANT_LOGGER) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            // No observer audits: the facade's observer is none.
            val facade = ReadFacade({ null }, masks)
            facade.observed(order, StateRead.LATEST, caller) { facade.read(caller, { state() }, { it }) }
            facade.observed(order, StateRead.TRACE, caller) { Unit }
            facade.observed(order, StateRead.LATEST, plain) { facade.read(plain, { state() }, { it }) }
        } finally {
            logger.detachAppender(appender)
        }
        appender.list.size.assert().isEqualTo(2)
        appender.list.all { it.level == Level.INFO }.assert().isTrue()
        appender.list.map { it.formattedMessage }.forEach { it.assert().contains("crossTenant=*", "outcome=COMPLETE") }
    }

    @Test
    fun `a revealing state read of a type with no gateway should name the fields the Manifest masked it by`(): Unit =
        runBlocking {
            val audits = Audits()
            val facade = ReadFacade({ null }, masks, audits)
            val read = facade.observed(order, StateRead.LATEST, revealing) {
                facade.read(revealing, { state() }, { it })
            } as ReadFacade.Read.Visible
            read.state["phone"].stringValue().assert().isEqualTo(PHONE)
            read.state["pin"].stringValue().assert().isNotEqualTo(PIN)
            val audit = audits.audited.single()
            audit.revealedFields.assert().containsExactly("state.phone")
            audit.maskedFields.assert().containsExactly("state.pin")
        }

    @Test
    fun `a read that reveals nothing should name nothing as revealed`(): Unit = runBlocking {
        val audits = Audits()
        val facade = ReadFacade({ null }, masks, audits)
        facade.observed(order, StateRead.LATEST, plain) { facade.read(plain, { state() }, { it }) }
        facade.observed(order, StateRead.TRACE, plain) { Unit }
        val (latest, trace) = audits.audited
        latest.revealedFields.assert().isEmpty()
        latest.maskedFields.assert().containsExactlyInAnyOrder("state.phone", "state.pin")
        trace.revealedFields.assert().isEmpty()
        trace.maskedFields.assert().containsExactlyInAnyOrder(
            "state.phone",
            "state.pin",
            "events.body.memo",
            "events.body.code",
            "events.body.iban",
        )
        // A revealing read of a type with no DISPLAY value reveals nothing either.
        val confidential = Manifest(
            contexts = manifest.contexts,
            defs = manifest.defs + ("Order" to objectOf("pin" to sensitive("confidential"))) +
                ("Noted" to objectOf("code" to sensitive("confidential"))) +
                ("Paid" to objectOf("iban" to sensitive("confidential"))),
        )
        ReadFacade({ null }, PayloadMasks(confidential), audits).observed(order, StateRead.TRACE, revealing) { Unit }
        audits.audited.last().revealedFields.assert().isEmpty()
        audits.audited.last().maskedFields.assert()
            .containsExactlyInAnyOrder("state.pin", "events.body.code", "events.body.iban")
    }

    @Test
    fun `a revealing trace should name the fields of its states and of each of its events' bodies`(): Unit =
        runBlocking {
            val audits = Audits()
            val facade = ReadFacade({ null }, masks, audits)
            facade.observed(order, StateRead.TRACE, revealing, rows = { it.size.toLong() }) {
                listOf(facade.event(revealing, order, "shop.order.Noted", 1, WowJson.mapper.readTree("{}")))
            }
            val audit = audits.audited.single()
            audit.rows.assert().isEqualTo(1L)
            audit.revealedFields.assert().containsExactlyInAnyOrder("state.phone", "events.body.memo")
            audit.maskedFields.assert()
                .containsExactlyInAnyOrder("state.pin", "events.body.code", "events.body.iban")
        }

    @Test
    fun `a trace of a type with a gateway should name its states' fields from the gateway's schema`(): Unit =
        runBlocking {
            val schema = ManifestFixtures.orderSchema()
            val gateway = mockk<QueryGateway> { coEvery { recordSchema() } returns schema }
            val audits = Audits()
            ReadFacade({ gateway }, masks, audits).observed(order, StateRead.TRACE, revealing) { Unit }
            val audit = audits.audited.single()
            // The fixture's state reveals its phone and email; the events' bodies are masked by the Manifest's masks.
            audit.revealedFields.assert()
                .containsExactlyInAnyOrder("state.phone", "state.email", "events.body.memo")
            audit.maskedFields.assert().contains("state.password", "events.body.code", "events.body.iban")
                .doesNotContain("state.pin")
        }

    @Test
    fun `an event whose whole body is sensitive should be named by the body's own path`(): Unit = runBlocking {
        val sealed = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "order",
                            state = StateManifest(Manifest.schemaRef("Order")),
                            events = listOf(EventManifest("Sealed", schema = Manifest.schemaRef("Sealed"))),
                        ),
                    ),
                ),
            ),
            defs = manifest.defs + ("Sealed" to sensitive("display")),
        )
        val audits = Audits()
        val facade = ReadFacade({ null }, PayloadMasks(sealed), audits)
        facade.event(plain, order, "shop.order.Sealed", 1, WowJson.mapper.readTree("\"$PHONE\"")).stringValue()
            .assert().isNotEqualTo(PHONE)
        facade.observed(order, StateRead.TRACE, revealing) { Unit }
        audits.audited.single().revealedFields.assert().containsExactlyInAnyOrder("state.phone", "events.body")
    }

    private companion object {
        const val PHONE = "13812345678"
        const val PIN = "0000"

        fun sensitive(level: String) = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to level))

        fun objectOf(vararg properties: Pair<String, Any?>) =
            mapOf("type" to "object", "properties" to mapOf(*properties))
    }
}
