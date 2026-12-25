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

package me.ahoo.wow.tck.reservation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The [ReservationStore] contract (documentation/designs/01-programming-model.md §7) every backend passes: a row is a
 * text, read as it was written and replaced only while it is still that text. What the texts say is Wow's own, and
 * [ReservationHoldsSpec] runs its rule over the store and its log. A backend's test extends it and supplies a store
 * from [createStore].
 */
@WowSpi
abstract class ReservationStoreSpec {
    /** The store. Tests may share its storage: each uses namespaces of its own. */
    protected abstract fun createStore(): ReservationStore

    /**
     * A store over the same storage as [createStore] whose next `replace` lands in storage and then loses its answer
     * (calls [lost] and throws as a dropped connection does), or null when this backend has no answer to lose or the
     * kit cannot reach its writes.
     */
    protected open fun losingAnswer(lost: () -> Unit): ReservationStore? = null

    private val namespace = "ns-" + UUID.randomUUID()
    private val scope = ReservationScope.of(USER, TENANT, namespace)

    // The keys by their digests in [scope]. A case that names one in another scope passes the same digest there: a store
    // keeps the keys of two scopes apart by the scopes, never by the digests alone.
    private val alice = scope.digestOf("alice")
    private val bob = scope.digestOf("bob")

    private val store: ReservationStore by lazy { createStore() }

    @Test
    fun `a key without a row reads as null, and one with a row as its text`(): Unit = runBlocking {
        store.read(scope, alice).assert().isNull()
        store.replace(scope, alice, null, ONE).assert().isTrue()
        store.read(scope, alice).assert().isEqualTo(ONE)
        store.read(scope, bob).assert().isNull()
    }

    @Test
    fun `an insert of a key that has a row changes nothing, whatever its text`(): Unit = runBlocking {
        store.replace(scope, alice, null, ONE).assert().isTrue()
        store.replace(scope, alice, null, TWO).assert().isFalse()
        store.replace(scope, alice, null, ONE).assert().isFalse()
        store.read(scope, alice).assert().isEqualTo(ONE)
    }

    @Test
    fun `a row is replaced only while it is still the text it was`(): Unit = runBlocking {
        store.replace(scope, alice, ONE, TWO).assert().describedAs("a row that is not there").isFalse()
        store.read(scope, alice).assert().isNull()
        store.replace(scope, alice, null, ONE).assert().isTrue()
        store.replace(scope, alice, ONE, TWO).assert().isTrue()
        store.replace(scope, alice, ONE, THREE).assert().describedAs("a text it no longer is").isFalse()
        store.read(scope, alice).assert().isEqualTo(TWO)
        store.replace(scope, alice, TWO, TWO).assert().describedAs("by the text it is").isTrue()
        store.read(scope, alice).assert().isEqualTo(TWO)
    }

    @Test
    fun `a row is deleted only while it is still the text it was, and its key is then free again`(): Unit = runBlocking {
        store.replace(scope, alice, ONE, null).assert().describedAs("a row that is not there").isFalse()
        store.replace(scope, alice, null, ONE).assert().isTrue()
        store.replace(scope, alice, TWO, null).assert().describedAs("a text it is not").isFalse()
        store.read(scope, alice).assert().isEqualTo(ONE)
        store.replace(scope, alice, ONE, null).assert().isTrue()
        store.read(scope, alice).assert().isNull()
        store.replace(scope, alice, ONE, null).assert().describedAs("deleted already").isFalse()
        store.replace(scope, alice, null, TWO).assert().isTrue()
        store.read(scope, alice).assert().isEqualTo(TWO)
    }

    /** A store that parses a text and writes it again, as a JSON column does, reads another one than was written. */
    @Test
    fun `a text is kept and compared character by character`(): Unit = runBlocking {
        listOf(
            """{"b":1,"a":2}""",
            """ { "a" : 1 , "a" : 2 } """,
            """{"n":1.0,"e":1e2,"big":12345678901234567890123}""",
            """{"nul":"\u0000","quote":"\"","slash":"\/","surrogate":"\ud83d"}""",
            """{"text":"ü é 한 😀 \u00fc"}""",
            "{\"lines\":\n\t[]}\n",
            """{"path":"${'$'}set.a.b","percent":"%_?"}""",
            """{"long":"${"x".repeat(LONG)}"}""",
        ).forEachIndexed { at, text ->
            val digest = scope.digestOf("text-$at")
            store.replace(scope, digest, null, text).assert().describedAs(text).isTrue()
            store.read(scope, digest).assert().isEqualTo(text)
            store.replace(scope, digest, "$text ", ONE).assert().describedAs("$text with a blank more").isFalse()
            store.replace(scope, digest, text.uppercase(), ONE).assert().describedAs("$text in capitals").isFalse()
            store.replace(scope, digest, text, ONE).assert().describedAs(text).isTrue()
            store.replace(scope, digest, ONE, text).assert().describedAs(text).isTrue()
            store.replace(scope, digest, text, null).assert().describedAs(text).isTrue()
        }
    }

    @Test
    fun `a read of what a majority holds finds a write once it was answered`(): Unit = runBlocking {
        store.read(scope, alice, majority = true).assert().isNull()
        store.replace(scope, alice, null, ONE).assert().isTrue()
        store.read(scope, alice, majority = true).assert().isEqualTo(ONE)
        store.replace(scope, alice, ONE, TWO).assert().isTrue()
        store.read(scope, alice, majority = true).assert().isEqualTo(TWO)
        store.replace(scope, alice, TWO, null).assert().isTrue()
        store.read(scope, alice, majority = true).assert().isNull()
    }

    @Test
    fun `of many inserts of one key at once exactly one lands`(): Unit = runBlocking {
        val texts = (1..CONTENDERS).map { """{"writer":$it}""" }
        val inserted = atOnce(texts) { store.replace(scope, alice, null, it) }
        inserted.count { it }.assert().isEqualTo(1)
        store.read(scope, alice).assert().isEqualTo(texts[inserted.indexOf(true)])
    }

    @Test
    fun `of many replaces and deletes of one text at once exactly one lands`(): Unit = runBlocking {
        store.replace(scope, alice, null, ONE).assert().isTrue()
        val texts = (1..CONTENDERS).map { writer -> """{"writer":$writer}""".takeIf { writer % 2 == 0 } }
        val replaced = atOnce(texts) { store.replace(scope, alice, ONE, it) }
        replaced.count { it }.assert().isEqualTo(1)
        store.read(scope, alice).assert().isEqualTo(texts[replaced.indexOf(true)])
    }

    /** Each writer reads the row and replaces what it read until it lands: a store that loses one ends below them all. */
    @Test
    fun `no change is lost among many writers of one row`(): Unit = runBlocking {
        fun text(count: Int) = """{"count":$count}"""
        fun count(text: String) = text.removeSurrounding("""{"count":""", "}").toInt()
        store.replace(scope, alice, null, text(0)).assert().isTrue()
        atOnce((1..CONTENDERS).toList()) {
            do {
                val read = checkNotNull(store.read(scope, alice))
            } while (!store.replace(scope, alice, read, text(count(read) + 1)))
        }
        store.read(scope, alice).assert().isEqualTo(text(CONTENDERS))
    }

    @Test
    fun `a key is its aggregate type's, its tenant's and its namespace's own`(): Unit = runBlocking {
        val scopes = listOf(
            scope,
            ReservationScope.of(USER, TENANT, "$namespace-other"),
            ReservationScope.of(USER, "tenant-b", namespace),
            ReservationScope.of(USER, ReservationScope.SYSTEM_TENANT, namespace),
            ReservationScope.of(AggregateType("ctx", "team"), TENANT, namespace),
            // Joined, the parts of these two are one text.
            ReservationScope.of(USER, "a:b", "c-$namespace"),
            ReservationScope.of(USER, "a", "b:c-$namespace"),
            // What a store may take for an operator or a path.
            ReservationScope.of(USER, "${'$'}tenant.x", "${'$'}$namespace"),
        )
        scopes.forEachIndexed { at, other ->
            store.replace(other, alice, null, """{"scope":$at}""").assert().describedAs("$other").isTrue()
        }
        scopes.forEachIndexed { at, other -> store.read(other, alice).assert().isEqualTo("""{"scope":$at}""") }
        store.replace(scope, alice, """{"scope":0}""", null).assert().isTrue()
        scopes.drop(1).forEach { store.read(it, alice).assert().describedAs("$it").isNotNull() }
    }

    /**
     * A key is often an email or a user name, and what a store writes is backed up and stays: so a key itself, passed
     * in its digest's place, is refused by both members, and neither written nor told.
     */
    @Test
    fun `a key passed in its digest's place is refused and never written`(): Unit = runBlocking {
        listOf("alice@example.com", "", alice.uppercase(), alice.dropLast(1), alice + "0").forEach { text ->
            listOf<suspend () -> Any?>(
                { store.read(scope, text) },
                { store.read(scope, text, majority = true) },
                { store.replace(scope, text, null, ONE) },
                { store.replace(scope, text, ONE, TWO) },
                { store.replace(scope, text, ONE, null) },
            ).forEach { operation ->
                val refusal = assertThrows<IllegalArgumentException> { runBlocking { operation() } }.message
                refusal.assert().contains("digest").doesNotContain("alice@example.com")
            }
        }
        store.read(scope, scope.digestOf("alice@example.com")).assert().isNull()
    }

    @Test
    fun `a replace that says neither what the row is nor what it becomes is refused`() {
        assertThrows<IllegalArgumentException> { runBlocking { store.replace(scope, alice, null, null) } }
    }

    @Test
    fun `a replace whose write lost its answer stands, and never returns false`(): Unit = runBlocking {
        val digest = scope.digestOf("lost-answer")
        lostReplace(digest, before = null, after = ONE)
        lostReplace(digest, before = ONE, after = TWO)
        lostReplace(digest, before = TWO, after = null)
    }

    private suspend fun lostReplace(digest: String, before: String?, after: String?) {
        val lost = AtomicBoolean()
        val probe = losingAnswer { lost.set(true) }
        Assumptions.assumeTrue(
            probe != null,
            "losingAnswer is null: this backend has no answer to lose, or the kit cannot reach its writes.",
        )
        val answer = try {
            checkNotNull(probe).replace(scope, digest, before, after)
        } catch (
            // A throw signals an unknown outcome; only a false value would be wrong when the write landed.
            @Suppress("TooGenericExceptionCaught", "SwallowedException")
            thrown: Exception,
        ) {
            null
        }
        lost.get().assert().describedAs("losingAnswer's store lost the answer of its write").isTrue()
        store.read(scope, digest, majority = true).assert().isEqualTo(after)
        answer?.let { it.assert().describedAs("a replace whose write landed must not return false").isTrue() }
    }

    /** What [op] answers of each of [items], all of them at once. */
    private suspend fun <T, R> atOnce(items: List<T>, op: suspend (T) -> R): List<R> =
        coroutineScope { items.map { async(Dispatchers.Default) { op(it) } }.awaitAll() }

    private companion object {
        const val TENANT = "tenant-a"
        const val CONTENDERS = 32

        /** Past what a store keeps in a row itself, or may take for a short text. */
        const val LONG = 20_000
        const val ONE = """{"n":1}"""
        const val TWO = """{"n":2}"""
        const val THREE = """{"n":3}"""
        val USER = AggregateType("ctx", "user")
    }
}
