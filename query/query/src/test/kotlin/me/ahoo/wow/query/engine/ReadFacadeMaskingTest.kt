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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * A replay and a trace mask as the latest read masks for the same caller (#7300): a state of the history and an event
 * body keep their `DISPLAY` values raw for a caller that reveals them, and mask them for any other; a `CONFIDENTIAL`
 * value is masked for both.
 */
class ReadFacadeMaskingTest {
    private val cart = AggregateType("shop", "cart")
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "cart",
                        state = StateManifest(Manifest.schemaRef("Cart")),
                        events = listOf(EventManifest("Noted", schema = Manifest.schemaRef("Noted"))),
                    ),
                ),
            ),
        ),
        defs = mapOf("Cart" to sensitiveObject(), "Noted" to sensitiveObject()),
    )
    private val facade = ReadFacade({ null }, PayloadMasks(manifest))
    private val revealing = QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = true)
    private val plain = QueryCaller.IN_PROCESS

    private fun tree(): JsonNode = WowJson.mapper.readTree("""{"phone":"$PHONE","pin":"$PIN"}""")

    private fun state(): Snapshot<JsonNode> =
        Snapshot.of(cart.ref(TENANT, "c-1"), 2, Scope.NONE, emptyMap(), false, null, 1L, 2L, tree())

    @Test
    fun `a state of the history is masked as the latest state is, for the same caller`(): Unit = runBlocking {
        val history = facade.history(revealing, state())
        history.assert().isEqualTo(facade.admitted(revealing, state()))
        history["phone"].stringValue().assert().isEqualTo(PHONE)
        history["pin"].stringValue().assert().isNotEqualTo(PIN)
        facade.history(plain, state()).assert().isEqualTo(facade.admitted(plain, state()))
        facade.history(plain, state())["phone"].stringValue().assert().isEqualTo(MASKED_PHONE)
    }

    @Test
    fun `an event body of a trace is masked for its caller as the latest state is`() {
        val revealed = facade.event(revealing, cart, "shop.cart.Noted", 1, tree())
        revealed["phone"].stringValue().assert().isEqualTo(PHONE)
        revealed["pin"].stringValue().assert().isNotEqualTo(PIN)
        facade.event(plain, cart, "shop.cart.Noted", 1, tree())["phone"].stringValue().assert()
            .isEqualTo(MASKED_PHONE)
    }

    @Test
    fun `a state read whose schemas the Manifest does not hold answers state and bodies null`(): Unit = runBlocking {
        // A fragment the build did not write: the state's and the event's references name schemas `$defs` lacks.
        val reads = ReadFacade({ null }, PayloadMasks(manifest.copyWith(defs = emptyMap())))
        listOf(plain, revealing).forEach { caller ->
            val read = reads.read(caller, { state() }, { it })
            read.assert().isInstanceOf(ReadFacade.Read.Visible::class.java)
            (read as ReadFacade.Read.Visible).state.isNull.assert().isTrue()
            reads.history(caller, state()).isNull.assert().isTrue()
            reads.event(caller, cart, "shop.cart.Noted", 1, tree()).isNull.assert().isTrue()
        }
    }

    private companion object {
        const val TENANT = "acme"
        const val PHONE = "13812345678"
        const val MASKED_PHONE = "13*********"
        const val PIN = "0000"

        fun sensitive(level: String) = mapOf(
            "type" to "string",
            "x-wow-sensitive" to mapOf("level" to level),
            "x-wow-mask" to mapOf("keepPrefix" to 2, "keepSuffix" to 0),
        )

        fun sensitiveObject() = mapOf(
            "type" to "object",
            "properties" to mapOf("phone" to sensitive("display"), "pin" to sensitive("confidential")),
        )
    }
}
