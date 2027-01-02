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

package me.ahoo.wow.spi.call

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize

/**
 * The request ids of the calls a decision sends while deciding (decision D314 ④, as #6734 amended it): derived from
 * the command, the same in every attempt of an execution, and a call decided again must be the call that first took
 * its index.
 */
class DecidingCommandTest {
    data class Reserve(val sku: String, val quantity: Int)

    /** A body that is no data class: two of the same fields are not equal, and are written as the same JSON. */
    class Note(val text: String)

    /** A body with a write-only value, which its target reads and no read answers (#7574). */
    class Pinned(val sku: String, @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String)

    /** A body holding a @Sensitive value (#8114). */
    data class Register(val name: String, @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val phone: String)

    data class Line(val sku: String, val qty: Int)

    data class Order(val lines: List<Line>, val meta: Map<String, Any> = emptyMap())

    data class Shaped(val obj: Any, val arr: Any)

    class ScopedCredentials(
        val grant: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val grants: MutableMap<String, String>,
    )

    class AnyProps(
        val sku: String,
        private val extra: Map<String, String>,
    ) {
        @JsonAnyGetter
        fun extra(): Map<String, String> = extra
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    data class WrappedReserve(val sku: String)

    class Token(@JsonValue val value: String)

    class Tags(@JsonValue val items: List<String>)

    /** Equal by `sku` alone, while JSON also carries `remark` outside the primary constructor. */
    data class AnnotatedReserve(val sku: String) {
        var remark: String = ""
    }

    data class BatchReserve(val skus: MutableList<String>)

    @JsonSerialize(using = FailingSerializer::class)
    class FailingBody(val secret: String, val fail: Boolean = true)

    class FailingSerializer : ValueSerializer<FailingBody>() {
        override fun serialize(value: FailingBody, gen: JsonGenerator, ctxt: SerializationContext) {
            if (value.fail) error("boom-${value.secret}")
            gen.writeString(value.secret)
        }
    }

    @JsonSerialize(using = OomSerializer::class)
    class OomBody(val label: String)

    class OomSerializer : ValueSerializer<OomBody>() {
        override fun serialize(value: OomBody, gen: JsonGenerator, ctxt: SerializationContext): Unit =
            throw OutOfMemoryError("exhausted")
    }

    @JsonSerialize(using = OverflowSerializer::class)
    class OverflowBody(val label: String)

    class OverflowSerializer : ValueSerializer<OverflowBody>() {
        override fun serialize(value: OverflowBody, gen: JsonGenerator, ctxt: SerializationContext): Unit =
            throw StackOverflowError("deep-recursion")
    }

    private val ref = AggregateType("shop", "order").ref("t", "o-1")
    private val stock = AggregateType("stock", "item")

    private fun deciding() = DecidingCommand(ref, "r-1")

    private fun reserve(quantity: Int = 1) = CommandRequest.of(Reserve("sku-1", quantity), "i-1", stock)

    @Test
    fun `each attempt takes the indices from 0 again, and an id of its own takes none`() {
        val deciding = deciding()
        val first = listOf(deciding.nextRequestId(reserve()), deciding.nextRequestId(reserve(2)))
        deciding.nextAttempt()
        val second = listOf(deciding.nextRequestId(reserve()), deciding.nextRequestId(reserve(2)))

        first.assert().isEqualTo(second)
        first.assert().containsExactly(
            DecidingCommand.requestIdOf(ref.type, ref.tenantId, "r-1", 0),
            DecidingCommand.requestIdOf(ref.type, ref.tenantId, "r-1", 1),
        )
        runBlocking {
            withContext(deciding) {
                deciding.nextAttempt()
                CommandRequest.of(Reserve("sku-1", 9), "i-1", stock, requestId = "own").let { requestIdOf(it) }
                    .assert().isEqualTo("own")
                requestIdOf(reserve()).assert().isEqualTo(first[0])
            }
        }
    }

    @Test
    fun `every execution of a request derives the same request ids, whatever aggregate id it was given`() {
        // Admission gives each attempt of a creation that names no aggregate a new id: the derivation leaves it out.
        val first = deciding()
        val retried = DecidingCommand(ref.type.ref(ref.tenantId, "o-2"), "r-1")
        listOf(retried.nextRequestId(reserve()), retried.nextRequestId(reserve(2))).assert()
            .containsExactly(first.nextRequestId(reserve()), first.nextRequestId(reserve(2)))
        // Another request, tenant or aggregate type is another request.
        val id = deciding().nextRequestId(reserve())
        DecidingCommand(ref, "r-2").nextRequestId(reserve()).assert().isNotEqualTo(id)
        DecidingCommand(ref.type.ref("t2", "o-1"), "r-1").nextRequestId(reserve()).assert().isNotEqualTo(id)
        DecidingCommand(AggregateType("shop", "cart").ref("t", "o-1"), "r-1").nextRequestId(reserve()).assert()
            .isNotEqualTo(id)
    }

    @Test
    fun `a call decided again with the same body written alike is the same call`() {
        val deciding = deciding()
        val note = CommandRequest.of(Note("hello"), "i-1", stock)
        val id = deciding.nextRequestId(note)
        deciding.nextAttempt()
        deciding.nextRequestId(CommandRequest.of(Note("hello"), "i-1", stock)).assert().isEqualTo(id)
    }

    @Test
    fun `a call decided again to another target, of another type or with another body fails, naming both`() {
        val note = CommandRequest.of(Note("1"), "i-1", stock)
        listOf(
            reserve() to reserve(2),
            reserve() to CommandRequest.of(Note("1"), "i-1", stock),
            reserve() to CommandRequest.of(Reserve("sku-1", 1), "i-2", stock),
            reserve() to CommandRequest.of(Reserve("sku-1", 1), "i-1", AggregateType("stock", "lot")),
            reserve() to CommandRequest.of(Reserve("sku-1", 1), "i-1", stock, targetScope = TargetScope.of("other")),
            reserve() to CommandRequest.of(
                Reserve("sku-1", 1),
                "i-1",
                stock,
                targetScope = TargetScope.of(scope = Scope("bob", null)),
            ),
            note to CommandRequest.of(Note("2"), "i-1", stock),
            // A target named by its type alone (a creation), by its id alone, or by neither (both from the class).
            reserve() to CommandRequest.of(Reserve("sku-1", 1), type = stock),
            CommandRequest.of(Reserve("sku-1", 1), "i-1") to CommandRequest.of(Reserve("sku-1", 2), "i-1"),
            reserve() to CommandRequest.of(Reserve("sku-1", 1)),
        ).forEach { (first, changed) ->
            val deciding = deciding()
            deciding.nextRequestId(first)
            deciding.nextAttempt()
            val failure = runCatching { deciding.nextRequestId(changed) }.exceptionOrNull()
            failure.assert().describedAs("$changed").isInstanceOf(Misuse.State::class.java)
            failure!!.message.assert()
                .contains("shop.order", "r-1", "call #1", "attemptKey()")
                .doesNotContain("sku-1")
        }
    }

    @Test
    fun `a call decided again with another write-only value is another call, its message keeping values out`() {
        val deciding = deciding()
        deciding.nextRequestId(CommandRequest.of(Pinned("sku-1", "1234"), "i-1", stock))
        deciding.nextAttempt()

        val failure = runCatching { deciding.nextRequestId(CommandRequest.of(Pinned("sku-1", "5678"), "i-1", stock)) }
            .exceptionOrNull()

        failure.assert().isInstanceOf(Misuse.State::class.java)
        failure!!.message.assert()
            .contains("differing at: pin")
            .doesNotContain("sku-1", "1234", "5678")
    }

    @Test
    fun `a call decided again with another sensitive value names the differing path and no body value`() {
        val deciding = deciding()
        deciding.nextRequestId(CommandRequest.of(Register("ann", "555-0100"), "i-1", stock))
        deciding.nextAttempt()

        val failure = runCatching {
            deciding.nextRequestId(CommandRequest.of(Register("ann", "555-0199"), "i-1", stock))
        }.exceptionOrNull()

        failure.assert().isInstanceOf(Misuse.State::class.java)
        failure!!.message.assert()
            .contains("Register to stock.item/i-1", "differing at: phone")
            .doesNotContain("ann", "555-0100", "555-0199")
    }

    @Test
    fun `differing bodies report only top-level declared properties and never nested or dynamic keys or values`() {
        val secret = "s3cret"
        // Nested array element differences report only the top-level property name
        run {
            val deciding = deciding()
            val lines = listOf(Line("a", 1), Line("b", 2), Line("c-$secret", 3))
            deciding.nextRequestId(CommandRequest.of(Order(lines), "i-1", stock))
            deciding.nextAttempt()
            val changed = listOf(Line("a", 1), Line("b", 2), Line("d-$secret", 3))
            val failure = runCatching { deciding.nextRequestId(CommandRequest.of(Order(changed), "i-1", stock)) }
                .exceptionOrNull()
            failure.assert().isInstanceOf(Misuse.State::class.java)
            failure!!.message.assert().contains("differing at: lines)").doesNotContain("sku", secret)
        }
        // Map keys colliding case-insensitively with nested property names (Line.qty) stay unexposed
        run {
            val deciding = deciding()
            val firstMeta = mapOf("Qty" to "1-$secret", "gone-$secret" to secret)
            deciding.nextRequestId(CommandRequest.of(Order(listOf(Line("a", 1)), firstMeta), "i-1", stock))
            deciding.nextAttempt()
            val nextMeta = mapOf("Qty" to "2-$secret", "bad\n$secret" to secret)
            val next = Order(listOf(Line("a", 1), Line("b", 2)), nextMeta)
            val failure = runCatching { deciding.nextRequestId(CommandRequest.of(next, "i-1", stock)) }
                .exceptionOrNull()
            failure.assert().isInstanceOf(Misuse.State::class.java)
            failure!!.message.assert()
                .contains("differing at: lines, meta)")
                .doesNotContain("Qty", "qty", "{key}", secret, "gone", "bad", "\n")
        }
        // Shape changes (object -> scalar, array -> scalar) name the differing top-level property without values
        run {
            val deciding = deciding()
            val first = Shaped(mapOf("k" to secret), listOf(secret))
            val second = Shaped("flat-$secret", "flat-$secret")
            deciding.nextRequestId(CommandRequest.of(first, "i-1", stock))
            deciding.nextAttempt()
            val failure = runCatching { deciding.nextRequestId(CommandRequest.of(second, "i-1", stock)) }
                .exceptionOrNull()
            failure.assert().isInstanceOf(Misuse.State::class.java)
            failure!!.message.assert().contains("differing at: obj, arr)").doesNotContain(secret)
        }
        // Mutated write-only map whose dynamic key ("Grant") matches a declared property in another case stays redacted
        run {
            val deciding = deciding()
            val grants = mutableMapOf("alice@example.com" to "read-$secret")
            val request = CommandRequest.of(ScopedCredentials("read-$secret", grants), "i-1", stock)
            deciding.nextRequestId(request)
            grants["alice@example.com"] = "write-$secret"
            grants["bob@example.com"] = "admin-$secret"
            grants["Grant"] = "owner-$secret"
            deciding.nextAttempt()
            val failure = runCatching { deciding.nextRequestId(request) }.exceptionOrNull()
            failure.assert().isInstanceOf(Misuse.State::class.java)
            failure!!.message.assert()
                .contains("differing at: grants)")
                .doesNotContain("Grant", "{key}", "alice@example.com", "bob@example.com", secret)
        }
    }

    @Test
    fun `differing bodies report body placeholder when root properties are dynamic, wrapped or non-object`() {
        val secret = "s3cret"
        run {
            val deciding = deciding()
            deciding.nextRequestId(CommandRequest.of(Token("t1-$secret"), "i-1", stock))
            deciding.nextAttempt()
            val failure = runCatching { deciding.nextRequestId(CommandRequest.of(Token("t2-$secret"), "i-1", stock)) }
                .exceptionOrNull()
            failure.assert().isInstanceOf(Misuse.State::class.java)
            failure!!.message.assert().contains("differing at: (body))").doesNotContain(secret)
        }
        run {
            val deciding = deciding()
            deciding.nextRequestId(CommandRequest.of(Tags(listOf("a-$secret")), "i-1", stock))
            deciding.nextAttempt()
            val failure = runCatching {
                deciding.nextRequestId(CommandRequest.of(Tags(listOf("a-$secret", "b-$secret")), "i-1", stock))
            }.exceptionOrNull()
            failure.assert().isInstanceOf(Misuse.State::class.java)
            failure!!.message.assert().contains("differing at: (body))").doesNotContain(secret)
        }
        // @JsonAnyGetter entries colliding case-insensitively with declared root properties report (body)
        run {
            val deciding = deciding()
            val first = AnyProps("sku-1", mapOf("Sku" to "v1-$secret"))
            val second = AnyProps("sku-1", mapOf("Sku" to "v2-$secret"))
            deciding.nextRequestId(CommandRequest.of(first, "i-1", stock))
            deciding.nextAttempt()
            val failure = runCatching { deciding.nextRequestId(CommandRequest.of(second, "i-1", stock)) }
                .exceptionOrNull()
            failure.assert().isInstanceOf(Misuse.State::class.java)
            failure!!.message.assert().contains("differing at: (body))").doesNotContain("Sku", "sku", secret)
        }
        // A wrapper-object root key that is not a declared property reports (body)
        run {
            val deciding = deciding()
            deciding.nextRequestId(CommandRequest.of(WrappedReserve("a-$secret"), "i-1", stock))
            deciding.nextAttempt()
            val failure = runCatching {
                deciding.nextRequestId(CommandRequest.of(WrappedReserve("b-$secret"), "i-1", stock))
            }.exceptionOrNull()
            failure.assert().isInstanceOf(Misuse.State::class.java)
            failure!!.message.assert().contains("differing at: (body))").doesNotContain("sku", secret)
        }
    }

    /** A body Wow's JSON cannot write: its getter throws. */
    class Unwritable {
        @Suppress("unused")
        val broken: String get() = error("not readable")
    }

    @Test
    fun `a call decided again as another class or target with an unwritable body fails, naming its class`() {
        listOf(
            reserve() to CommandRequest.of(Unwritable(), "i-1", stock),
            CommandRequest.of(Unwritable(), "i-1", stock) to CommandRequest.of(Unwritable(), "i-2", stock),
        ).forEach { (first, changed) ->
            val deciding = deciding()
            deciding.nextRequestId(first)
            deciding.nextAttempt()
            val failure = runCatching { deciding.nextRequestId(changed) }.exceptionOrNull()
            failure.assert().describedAs("$changed").isInstanceOf(Misuse.State::class.java)
            failure!!.message.assert().contains("sent Unwritable to stock.item/i-").doesNotContain("sku-1")
        }
    }

    @Test
    fun `two calls of a body CommandBodyJson cannot write fail without leaking values or exception text`() {
        val secret = "s3cret"
        val sameFailing = FailingBody("same-$secret", fail = true)
        listOf(
            FailingBody("a-$secret", fail = true) to FailingBody("b-$secret", fail = true),
            FailingBody("a-$secret", fail = false) to FailingBody("b-$secret", fail = true),
            sameFailing to sameFailing,
        ).forEach { (first, second) ->
            val deciding = deciding()
            deciding.nextRequestId(CommandRequest.of(first, "i-1", stock))
            deciding.nextAttempt()
            val failure = runCatching { deciding.nextRequestId(CommandRequest.of(second, "i-1", stock)) }
                .exceptionOrNull()
            failure.assert().isInstanceOf(Misuse.State::class.java)
            failure!!.message.assert()
                .contains("the two differ in a body Wow's JSON cannot write, which is not shown")
                .doesNotContain(secret, "boom-")
        }

        val oomDeciding = deciding()
        assertThrownBy<OutOfMemoryError> {
            oomDeciding.nextRequestId(CommandRequest.of(OomBody("a"), "i-1", stock))
        }.hasMessage("exhausted")
    }

    @Test
    fun `equal command objects whose serialized JSON differs fail with Misuse State without leaking values`() {
        val deciding = deciding()
        val first = AnnotatedReserve("sku-1").apply { remark = "first-secret" }
        val second = AnnotatedReserve("sku-1").apply { remark = "second-secret" }
        first.assert().isEqualTo(second)

        deciding.nextRequestId(CommandRequest.of(first, "i-1", stock))
        deciding.nextAttempt()

        val failure = runCatching { deciding.nextRequestId(CommandRequest.of(second, "i-1", stock)) }.exceptionOrNull()
        failure.assert().isInstanceOf(Misuse.State::class.java)
        failure!!.message.assert()
            .contains("differing at: remark")
            .doesNotContain("sku-1", "first-secret", "second-secret")
    }

    @Test
    fun `mutating a sent command body's list after sending compares retries against the JSON originally sent`() {
        // Mutating the first body's list after sending causes no false mismatch when a retry sends the original JSON.
        run {
            val deciding = deciding()
            val skus = mutableListOf("sku-1", "sku-2")
            val firstId = runBlocking {
                withContext(deciding.onThread()) {
                    runBlocking { requestIdOf(CommandRequest.of(BatchReserve(skus), "i-1", stock))!! }
                }
            }
            skus += "sku-after-send"
            deciding.nextAttempt()
            val retryId = deciding.nextRequestId(
                CommandRequest.of(BatchReserve(mutableListOf("sku-1", "sku-2")), "i-1", stock),
            )
            retryId.assert().isEqualTo(firstId)
        }
        // Mutating the same command instance and resending it fails against what was actually sent first.
        run {
            val deciding = deciding()
            val body = BatchReserve(mutableListOf("sku-1"))
            val request = CommandRequest.of(body, "i-1", stock)
            deciding.nextRequestId(request)
            body.skus += "sku-secret"
            deciding.nextAttempt()
            val failure = runCatching { deciding.nextRequestId(request) }.exceptionOrNull()
            failure.assert().isInstanceOf(Misuse.State::class.java)
            failure!!.message.assert()
                .contains("differing at: skus")
                .doesNotContain("sku-1", "sku-secret")
        }
    }

    /** A body its target reads (a computed value is left out of that) and Wow's JSON cannot write. */
    class Priced(val sku: String, val quantity: Int) {
        @Suppress("unused")
        val total: Int get() = error("no price")
    }

    @Test
    fun `two calls with a throwing computed getter still name the differing read path without values`() {
        val deciding = deciding()
        deciding.nextRequestId(CommandRequest.of(Priced("sku-1", 1), "i-1", stock))
        deciding.nextAttempt()

        val failure = runCatching { deciding.nextRequestId(CommandRequest.of(Priced("sku-1", 2), "i-1", stock)) }
            .exceptionOrNull()

        failure.assert().isInstanceOf(Misuse.State::class.java)
        failure!!.message.assert()
            .contains("sent Priced to stock.item/i-1 as its call #1", "differing at: quantity")
            .doesNotContain("sku-1", "no price", "write-only")
    }

    /** Another class of [Note]'s simple name, written as the same JSON. */
    object Other {
        class Note(val text: String)
    }

    @Test
    fun `a call decided again as another class of the same name and JSON blames no write-only value`() {
        val deciding = deciding()
        deciding.nextRequestId(CommandRequest.of(Note("1"), "i-1", stock))
        deciding.nextAttempt()

        val failure = runCatching { deciding.nextRequestId(CommandRequest.of(Other.Note("1"), "i-1", stock)) }
            .exceptionOrNull()

        failure.assert().isInstanceOf(Misuse.State::class.java)
        failure!!.message.assert().doesNotContain("write-only")
            .contains(Note::class.java.name, Other.Note::class.java.name)
    }

    @Test
    fun `a call decided again in another target scope names the scopes, and blames no write-only value`() {
        val deciding = deciding()
        deciding.nextRequestId(reserve())
        deciding.nextAttempt()
        val changed = CommandRequest.of(Reserve("sku-1", 1), "i-1", stock, targetScope = TargetScope.of("other"))

        val failure = runCatching { deciding.nextRequestId(changed) }.exceptionOrNull()

        failure!!.message.assert().contains("target scope", "other").doesNotContain("write-only")
    }

    @Test
    fun `a call an earlier attempt did not make takes its index as the first one`() {
        val deciding = deciding()
        deciding.nextRequestId(reserve())
        deciding.nextAttempt()
        val first = deciding.nextRequestId(reserve())
        val added = deciding.nextRequestId(CommandRequest.of(Note("new"), "i-1", stock))
        deciding.nextAttempt()
        deciding.nextRequestId(reserve()).assert().isEqualTo(first)
        deciding.nextRequestId(CommandRequest.of(Note("new"), "i-1", stock)).assert().isEqualTo(added)
    }

    @Test
    fun `a body serializer that overflows the stack is treated as unwritable rather than fatal`() {
        val deciding = deciding()
        deciding.nextRequestId(CommandRequest.of(OverflowBody("secret-alpha"), "i-1", stock))
        deciding.nextAttempt()
        val failure = runCatching {
            deciding.nextRequestId(CommandRequest.of(OverflowBody("secret-beta"), "i-1", stock))
        }.exceptionOrNull()
        failure.assert().isInstanceOf(Misuse.State::class.java)
        failure!!.message.assert().doesNotContain("deep-recursion", "secret-alpha", "secret-beta")
    }

    @Test
    fun `outside a decision a client chooses the request id itself`(): Unit = runBlocking {
        requestIdOf(reserve()).assert().isNull()
        requestIdOf(CommandRequest.of(Reserve("sku-1", 1), "i-1", stock, requestId = "own")).assert().isEqualTo("own")
    }

    private suspend fun requestIdOf(request: CommandRequest<*>): String? =
        currentCoroutineContext().requestIdOf(request)
}
