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

package me.ahoo.wow.cocache

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.ObjectNode

/** The view the contract generates of `shop.vault`'s state, whose `secret` is write-only: no field of it (#8858). */
@StateView("shop.vault")
data class VaultStateView(val id: String)

/** The view the contract generates of `shop.pin`'s state, whose every property is write-only: a plain class. */
@StateView("shop.pin")
class PinStateView

/** A hand-written view of `shop.vault` that wrongly requires its write-only `secret` property (#9008). */
@StateView("shop.vault")
data class VaultRequiringWriteOnlyView(val id: String, val secret: String)

/**
 * The state view cache of aggregates whose states hold write-only properties ([CONTRACT]), read through the views
 * their contract generates: the owner's commit written by its sink, and a reader's miss read from the owner.
 */
class StateViewWriteOnlyReadTest {
    private val backend = InMemoryBackend()
    private val owner = runtimeOn(backend)
    private val reader = runtimeOn(backend)
    private val vault = AggregateType("shop", "vault")
    private val pin = AggregateType("shop", "pin")
    private val masks = PayloadMasks(CONTRACT)

    @AfterEach
    fun close() {
        owner.close()
        reader.close()
    }

    /** A reader's caches whose miss loads [committed] as a read of the owner answers it: masked. */
    private fun missLoading(type: AggregateType, id: String, committed: String): StateViewCaches {
        val mask = masks.stateMaskOf(type, revealsDisplay = false)
        val answered = mask?.invoke(WowJson.mapper.readTree(committed).deepCopy())
        val snapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
        coEvery { snapshots.state(id) } returns rawStateOf(id, 1, answered.toString(), type = type)
        return StateViewCaches(CoCacheFactory(reader)) { queryApiOf(snapshots, type) }
    }

    /** The owner's sink of [view] on the commit [committed] of [type]'s aggregate [id]. */
    private suspend fun <V : Any> commit(view: Class<V>, type: AggregateType, id: String, committed: String) {
        val writes = StateViewCaches(CoCacheFactory(owner)) { error("the owner loads nothing") }
        StateViewSink(view, writes.writerOf(view), masks.stateMaskOf(type, revealsDisplay = false), EPOCH_CLOCK)
            .write(listOf(recordOf(type.ref("t", id), 1, committed)))
    }

    private fun readerCaches() = StateViewCaches(CoCacheFactory(reader)) { error("a reader's miss loads nothing") }

    @Test
    fun `a reader should read a miss as the view, as the owner answers it`() = runBlocking<Unit> {
        missLoading(vault, "v-1", """{"id":"v-1","secret":"s3cr3t"}""").of<VaultStateView>()
            .get(StateKey("t", "v-1")).toString().assert().isEqualTo("VaultStateView(id=v-1)")
    }

    @Test
    fun `the owner's commit should be in the cache its readers share`() = runBlocking<Unit> {
        commit(VaultStateView::class.java, vault, "v-1", """{"id":"v-1","secret":"s3cr3t"}""")
        readerCaches().of<VaultStateView>().get(StateKey("t", "v-1")).toString().assert()
            .isEqualTo("VaultStateView(id=v-1)")
    }

    @Test
    fun `a reader should read a miss of a state of write-only properties alone as its plain view`() =
        runBlocking<Unit> {
            missLoading(pin, "p-1", """{"pin":"1234"}""").of<PinStateView>().get(StateKey("t", "p-1"))
                .assert().isInstanceOf(PinStateView::class.java)
        }

    @Test
    fun `the owner's commit of a state of write-only properties alone should be in the cache`() = runBlocking<Unit> {
        commit(PinStateView::class.java, pin, "p-1", """{"pin":"1234"}""")
        readerCaches().of<PinStateView>().get(StateKey("t", "p-1")).assert().isInstanceOf(PinStateView::class.java)
    }

    @Test
    fun `a view requiring a write-only property evicts and warns once naming both write-only and schema causes`() =
        runBlocking<Unit> {
            val logger = LoggerFactory.getLogger(StateViewSink::class.java.name) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                var misses = 0
                val caches = StateViewCaches(CoCacheFactory(owner)) {
                    misses++
                    error("the owner's read removes the write-only secret too")
                }
                val sink = StateViewSink(
                    VaultRequiringWriteOnlyView::class.java,
                    caches.writerOf(VaultRequiringWriteOnlyView::class.java),
                    masks.stateMaskOf(vault, revealsDisplay = false),
                    EPOCH_CLOCK,
                )
                sink.write(listOf(recordOf(vault.ref("t", "v-1"), 1, """{"id":"v-1","secret":"s3cr3t"}""")))
                sink.write(listOf(recordOf(vault.ref("t", "v-2"), 1, """{"id":"v-2","secret":"other"}""")))

                assertThrows<IllegalStateException> {
                    caches.of<VaultRequiringWriteOnlyView>().get(StateKey("t", "v-1"))
                }
                misses.assert().isOne()

                val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
                warnings.assert().hasSize(1)
                warnings.single().assert().contains(
                    VaultRequiringWriteOnlyView::class.java.name,
                    "write-only",
                    "drop the field",
                    "schema does not describe",
                )
            } finally {
                logger.detachAppender(appender)
            }
        }

    private companion object {
        /** The contract of `shop.vault` and `shop.pin` as the plugin completes it: the marked properties required. */
        val CONTRACT = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest("vault", state = StateManifest(Manifest.schemaRef("shop.vault"))),
                        AggregateManifest("pin", state = StateManifest(Manifest.schemaRef("shop.pin"))),
                    ),
                ),
            ),
            defs = mapOf(
                "shop.vault" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "id" to mapOf("type" to "string"),
                        "secret" to mapOf("type" to "string", "writeOnly" to true),
                    ),
                    "required" to listOf("id", "secret"),
                    "x-wow-class" to "shop.VaultState",
                ),
                "shop.pin" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("pin" to mapOf("type" to "string", "writeOnly" to true)),
                    "required" to listOf("pin"),
                    "x-wow-class" to "shop.PinState",
                ),
            ),
        )
    }
}
