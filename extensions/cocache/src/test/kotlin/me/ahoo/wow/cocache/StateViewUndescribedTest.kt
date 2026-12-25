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
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.mask.PayloadMasks
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import tools.jackson.databind.DatabindException

/** A view of `shop.wallet` that keeps whatever it is given, so a test sees what the sink cached. */
@StateView("shop.wallet")
data class WalletView(val note: String, val cards: List<Map<String, String>> = emptyList(), val code: Any? = null)

/** A view of `shop.wallet` that requires its token, an object. */
@StateView("shop.wallet")
data class TokenView(val note: String, val token: Map<String, String>)

/** A view of `shop.wallet` whose lines each require a code. */
@StateView("shop.wallet")
data class LinesView(val note: String, val lines: List<LineView> = emptyList())

data class LineView(val code: String)

/** A view of `shop.wallet` whose id is a UUID. */
@StateView("shop.wallet")
data class IdView(val note: String, val id: java.util.UUID)

/** A view of `shop.wallet` whose count is a number. */
@StateView("shop.wallet")
data class CountView(val note: String, val count: Int? = null)

/**
 * What the state view cache holds of a value Wow's JSON writes otherwise than its schema describes (#7827): the cache
 * holds what a read of the owner returns, so its entry carries no sensitive or write-only value the schema does not
 * describe where it stands, and a state the view no longer reads once masked is evicted, not cached raw nor parked.
 */
class StateViewUndescribedTest {
    private val runtime = runtimeOn(InMemoryBackend())
    private val wallet = AggregateType("shop", "wallet")
    private val key = StateKey("t", "w-1")

    @AfterEach
    fun close() {
        runtime.close()
    }

    /** A Manifest of `shop.wallet`, whose state is the class of [properties] beside its `note`, with [defs]. */
    private fun manifestOf(properties: Map<String, Any?>, defs: Map<String, Any?> = emptyMap()) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest("wallet", state = StateManifest(Manifest.schemaRef("shop.Wallet")))
                ),
            ),
        ),
        defs = defs + ("shop.Wallet" to classOf("Wallet", *(mapOf("note" to STRING) + properties).toList().toTypedArray())),
    )

    private fun <V : Any> sinkOf(view: Class<V>, manifest: Manifest, caches: StateViewCaches) =
        StateViewSink(
            view,
            caches.writerOf(view),
            PayloadMasks(manifest).stateMaskOf(wallet, revealsDisplay = false),
            EPOCH_CLOCK,
        )

    @Test
    fun `a value class over a class and a value of another kind are cached as a read answers them`() = runBlocking<Unit> {
        // #7819's shape as the generator described it before #7831, and a sensitive string where an object is declared.
        val manifest = manifestOf(
            mapOf(
                "cards" to mapOf("type" to "array", "items" to ref("shop.Holder")),
                "code" to mapOf("type" to "object", "x-wow-class" to "shop.Code"),
            ),
            mapOf(
                "shop.Holder" to classOf("Holder", "card" to ref("shop.Card")),
                "shop.Card" to classOf("Card", "number" to SECRET, "cvv" to mapOf("type" to "string", "writeOnly" to true)),
            ),
        )
        val caches = StateViewCaches(CoCacheFactory(runtime)) { error("no miss is read") }
        sinkOf(WalletView::class.java, manifest, caches).write(
            listOf(
                recordOf(
                    wallet.ref("t", "w-1"),
                    1,
                    """{"note":"n","cards":[{"number":"4111","cvv":"123"}],"code":"s3cr3t"}"""
                )
            ),
        )
        val cached = caches.of<WalletView>().get(key)
        cached.assert().isEqualTo(WalletView("n", emptyList(), null))
        cached.toString().assert().doesNotContain("4111", "123", "s3cr3t")
    }

    @Test
    fun `a state the view no longer reads once masked is evicted, not cached raw nor failing the write`() =
        runBlocking<Unit> {
            // A value class with a `@JsonValue` function, described as its string and written as an object, which the
            // view reads: masked, it is left out, and the view requires it.
            val manifest = manifestOf(mapOf("token" to STRING))
            var misses = 0
            val caches = StateViewCaches(CoCacheFactory(runtime)) {
                misses++
                error("the owner's read leaves the token out too")
            }
            val logger = LoggerFactory.getLogger(StateViewSink::class.java.name) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                val sink = sinkOf(TokenView::class.java, manifest, caches)
                sink.write(listOf(recordOf(wallet.ref("t", "w-1"), 1, """{"note":"n","token":{"secret":"s3cr3t"}}""")))
                assertThrows<IllegalStateException> { caches.of<TokenView>().get(key) }
                misses.assert().isOne()
                val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
                warnings.assert().hasSize(1)
                warnings.single().assert().contains(
                    TokenView::class.java.name,
                    "write-only",
                    "schema does not describe",
                )
            } finally {
                logger.detachAppender(appender)
            }
        }

    @Test
    fun `a state whose array element the mask left a required value out of is evicted too`() = runBlocking<Unit> {
        // Each line described as a class of `label` alone, written as a class of `code`.
        val manifest = manifestOf(
            mapOf("lines" to mapOf("type" to "array", "items" to ref("shop.Line"))),
            mapOf("shop.Line" to classOf("Line", "label" to STRING)),
        )
        val caches = StateViewCaches(CoCacheFactory(runtime)) { error("the owner's read leaves the code out too") }
        sinkOf(LinesView::class.java, manifest, caches)
            .write(listOf(recordOf(wallet.ref("t", "w-1"), 1, """{"note":"n","lines":[{"code":"s3cr3t"}]}""")))
        assertThrows<IllegalStateException> { caches.of<LinesView>().get(key) }
    }

    @Test
    fun `an evicted key that held an earlier state is read from the owner, never as that earlier state`() =
        runBlocking<Unit> {
            val manifest = manifestOf(
                mapOf("lines" to mapOf("type" to "array", "items" to ref("shop.Line"))),
                mapOf("shop.Line" to classOf("Line", "label" to STRING)),
            )
            var misses = 0
            val caches = StateViewCaches(CoCacheFactory(runtime)) {
                misses++
                error("the owner's read leaves the code out too")
            }
            val sink = sinkOf(LinesView::class.java, manifest, caches)
            val first = recordOf(wallet.ref("t", "w-1"), 1, """{"note":"first","lines":[]}""")
            sink.write(listOf(first))
            caches.of<LinesView>().get(key).assert().isEqualTo(LinesView("first"))
            sink.write(listOf(recordOf(wallet.ref("t", "w-1"), 2, """{"note":"n","lines":[{"code":"s3cr3t"}]}""")))
            // Every read is the owner's, which fails as the owner's read of that state does.
            repeat(2) { assertThrows<IllegalStateException> { caches.of<LinesView>().get(key) } }
            misses.assert().isEqualTo(2)
            // The earlier state delivered again is not taken back as current.
            sink.write(listOf(first))
            assertThrows<IllegalStateException> { caches.of<LinesView>().get(key) }
        }

    @Test
    fun `a state the view does not read for a cause other than what the mask left out fails the write as before`() =
        runBlocking<Unit> {
            // The mask leaves out `extra`, which the view does not hold, and masks the id, which no UUID reads.
            val manifest = manifestOf(mapOf("id" to SECRET))
            val caches = StateViewCaches(CoCacheFactory(runtime)) { error("no miss is read") }
            val sink = sinkOf(IdView::class.java, manifest, caches)
            val id = java.util.UUID.randomUUID()
            assertThrows<DatabindException> {
                sink.write(listOf(recordOf(wallet.ref("t", "w-1"), 1, """{"note":"n","id":"$id","extra":1}""")))
            }
        }

    @Test
    fun `a state the view does not read, masked or not, fails the write as before`() = runBlocking<Unit> {
        val caches = StateViewCaches(CoCacheFactory(runtime)) { error("no miss is read") }
        val sink = sinkOf(CountView::class.java, manifestOf(mapOf("count" to STRING)), caches)
        assertThrows<DatabindException> {
            sink.write(listOf(recordOf(wallet.ref("t", "w-1"), 1, """{"note":"n","count":"many"}""")))
        }
        // A root of another kind is masked whole; the stored one is no view either.
        assertThrows<DatabindException> { sink.write(listOf(recordOf(wallet.ref("t", "w-1"), 1, "\"s3cr3t\""))) }
    }

    private companion object {
        val STRING = mapOf("type" to "string")
        val SECRET = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))

        fun ref(key: String) = mapOf("\$ref" to Manifest.schemaRef(key))

        fun classOf(name: String, vararg properties: Pair<String, Any?>): Map<String, Any?> =
            mapOf("type" to "object", "x-wow-class" to "shop.$name", "properties" to mapOf(*properties))
    }
}
