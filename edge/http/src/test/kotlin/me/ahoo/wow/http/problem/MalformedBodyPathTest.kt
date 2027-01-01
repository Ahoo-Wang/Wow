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

package me.ahoo.wow.http.problem

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.http.HttpJson
import me.ahoo.wow.http.cartManifest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.core.DefaultParameterNameDiscoverer
import org.springframework.core.MethodParameter
import org.springframework.core.codec.DecodingException
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.server.ServerWebInputException
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.DatabindException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.exc.InvalidTypeIdException
import tools.jackson.databind.exc.UnrecognizedPropertyException
import tools.jackson.databind.exc.ValueInstantiationException

/**
 * #8049: `wow.request.malformed` carries the Jackson member path (`orderItems[0].deliveryTime.deliveryCycle.end`,
 * `[0].count`, `counts.{key}`) when the cause chain holds a [DatabindException] with usable, bounded path segments,
 * without leaking input values, map keys or class names, and falls back to [FailureProblems.BODY] otherwise.
 */
class MalformedBodyPathTest {
    data class DeliveryCycle(val start: Int, val end: Int)

    data class DeliveryTime(val deliveryCycle: DeliveryCycle)

    data class OrderItem(val deliveryTime: DeliveryTime)

    data class OrderRequest(val orderItems: List<OrderItem>)

    data class Counted(val count: Int)

    data class KeyedCounts(val counts: Map<String, Int>)

    data class KeyedCycles(val orders: Map<String, DeliveryCycle>)

    data class Cell(val b: Int)

    data class Grid(val a: List<List<Cell>>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Payment.Card::class, name = "card"))
    sealed interface Payment {
        data class Card(val last4: Int) : Payment
    }

    data class Checkout(val payment: Payment)

    data class BoundedRange(val start: Int, val end: Int) {
        init {
            require(end >= start) { "secret-init-invariant: $end < $start" }
        }
    }

    data class BoundedOrder(val range: BoundedRange)

    class Routes {
        @Suppress("UNUSED_PARAMETER", "FunctionOnlyReturningConstant")
        fun accept(@RequestBody body: OrderRequest): String = "ok"
    }

    private val problems = FailureProblems.of(cartManifest(), ErrorStatuses(cartManifest()), emptyList())

    private fun bodyParameter(): MethodParameter {
        val method = Routes::class.java.getMethod("accept", OrderRequest::class.java)
        return MethodParameter(method, 0).apply { initParameterNameDiscovery(DefaultParameterNameDiscoverer()) }
    }

    private fun bodyInput(cause: Throwable, annotated: Boolean): ServerWebInputException {
        val decoding = DecodingException("JSON decoding error: ${cause.message}", cause)
        return ServerWebInputException::class.java
            .getConstructor(String::class.java, MethodParameter::class.java, Throwable::class.java)
            .newInstance(REASON, if (annotated) bodyParameter() else null, decoding)
    }

    private fun Problem.assertMalformedPath(expectedPath: String, vararg forbidden: String) {
        status.assert().isEqualTo(400)
        code.assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        detail.assert().isEqualTo(REASON)
        violations.assert().containsExactly(Violation.of(expectedPath, FrameworkCodes.REQUEST_MALFORMED, REASON))
        val text = "$detail ${violations.single().message} ${violations.single().path}"
        forbidden.forEach { secret -> text.assert().doesNotContain(secret) }
    }

    @Test
    fun `a missing nested required field carries its Jackson member path without leaking class names`() {
        val json = """{"orderItems":[{"deliveryTime":{"deliveryCycle":{"start":1}}}]}"""
        val failure = assertThrows<DatabindException> { HttpJson.mapper.readValue(json, OrderRequest::class.java) }
        listOf(true, false).forEach { annotated ->
            problems.problemOf(bodyInput(failure, annotated)).assertMalformedPath(
                "orderItems[0].deliveryTime.deliveryCycle.end",
                "OrderRequest",
                "DeliveryCycle",
                "MismatchedInputException",
            )
        }
    }

    @Test
    fun `a wrong scalar type carries its member path and never leaks the input value`() {
        val topLevel = assertThrows<DatabindException> {
            HttpJson.mapper.readValue("""{"count":"not-a-number"}""", Counted::class.java)
        }
        problems.problemOf(bodyInput(topLevel, annotated = true))
            .assertMalformedPath("count", "not-a-number", "Counted", "InvalidFormatException")

        val nested = assertThrows<DatabindException> {
            HttpJson.mapper.readValue(
                """{"orderItems":[{"deliveryTime":{"deliveryCycle":{"start":"secret-bad-val","end":2}}}]}""",
                OrderRequest::class.java,
            )
        }
        problems.problemOf(bodyInput(nested, annotated = false))
            .assertMalformedPath("orderItems[0].deliveryTime.deliveryCycle.start", "secret-bad-val", "DeliveryCycle")
    }

    @Test
    fun `map and JsonNode keys are redacted as placeholder segments so user keys are never echoed`() {
        val homeFailure = assertThrows<DatabindException> {
            HttpJson.mapper.readValue("""{"counts":{"home":"bad-map-value"}}""", KeyedCounts::class.java)
        }
        problems.problemOf(bodyInput(homeFailure, annotated = true))
            .assertMalformedPath("counts.{key}", "home", "bad-map-value", "KeyedCounts")

        val sensitiveFailure = assertThrows<DatabindException> {
            HttpJson.mapper.readValue(
                """{"counts":{"tok\r\n\u0000alice@example.com":"bad"}}""",
                KeyedCounts::class.java,
            )
        }
        problems.problemOf(bodyInput(sensitiveFailure, annotated = true))
            .assertMalformedPath("counts.{key}", "alice@example.com", "tok", "bad")

        val nestedInMap = assertThrows<DatabindException> {
            HttpJson.mapper.readValue("""{"orders":{"secret-order-key":{"start":1}}}""", KeyedCycles::class.java)
        }
        problems.problemOf(bodyInput(nestedInMap, annotated = false))
            .assertMalformedPath("orders.{key}.end", "secret-order-key")

        listOf<Any>(
            HttpJson.mapper.createObjectNode(),
            Map::class.java,
            JsonNode::class.java,
        ).forEach { container ->
            val rootData = DatabindException.from(null as JsonParser?, "bad").apply {
                prependPath(JacksonException.Reference(container, "secret-key"))
            }
            problems.problemOf(bodyInput(rootData, annotated = true))
                .assertMalformedPath("{key}", "secret-key")
        }
    }

    /** Takes any name it has no property of. */
    class OpenCounted(val count: Int) {
        private val more = mutableMapOf<String, Int>()

        @JsonAnySetter
        fun put(name: String, value: Int) = more.set(name, value)
    }

    @Test
    fun `a name a JsonAnySetter takes is redacted as a map's key is, a property of its class staying named`() {
        val taken = assertThrows<DatabindException> {
            HttpJson.mapper.readValue("""{"count":1,"secret-extra-key":"bad"}""", OpenCounted::class.java)
        }
        problems.problemOf(bodyInput(taken, annotated = true))
            .assertMalformedPath("{key}", "secret-extra-key", "bad", "OpenCounted")

        // A name that is not shown has no bounds to break.
        val oversized = assertThrows<DatabindException> {
            HttpJson.mapper.readValue("""{"count":1,"${"k".repeat(600)}":"bad"}""", OpenCounted::class.java)
        }
        problems.problemOf(bodyInput(oversized, annotated = false)).assertMalformedPath("{key}", "kkk")

        val known = assertThrows<DatabindException> {
            HttpJson.mapper.readValue("""{"count":"bad"}""", OpenCounted::class.java)
        }
        problems.problemOf(bodyInput(known, annotated = true)).assertMalformedPath("count", "bad", "OpenCounted")
    }

    @Test
    fun `root-level and multi-dimensional arrays format indices cleanly`() {
        val listType = object : TypeReference<List<Counted>>() {}
        val rootArray = assertThrows<DatabindException> {
            HttpJson.mapper.readValue("""[{"count":"bad-array-val"}]""", listType)
        }
        problems.problemOf(bodyInput(rootArray, annotated = true))
            .assertMalformedPath("[0].count", "bad-array-val", "Counted")

        val matrix = assertThrows<DatabindException> {
            HttpJson.mapper.readValue("""{"a":[[{"b":1},{"b":"bad-cell"}]]}""", Grid::class.java)
        }
        problems.problemOf(bodyInput(matrix, annotated = false))
            .assertMalformedPath("a[0][1].b", "bad-cell", "Cell")
    }

    @Test
    fun `unrecognized properties keep bounded names and fall back to body on control characters or oversized names`() {
        val strict = HttpJson.mapper.readerFor(Counted::class.java)
            .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

        val valid = assertThrows<UnrecognizedPropertyException> {
            strict.readValue<Counted>("""{"count":1,"unknownField":2}""")
        }
        problems.problemOf(bodyInput(valid, annotated = true))
            .assertMalformedPath("unknownField", "Counted")

        val maxLengthName = "a".repeat(128)
        val atBound = assertThrows<UnrecognizedPropertyException> {
            strict.readValue<Counted>("""{"count":1,"$maxLengthName":2}""")
        }
        problems.problemOf(bodyInput(atBound, annotated = true)).assertMalformedPath(maxLengthName)

        val tooLongName = "a".repeat(129)
        val oversized = assertThrows<UnrecognizedPropertyException> {
            strict.readValue<Counted>("""{"count":1,"$tooLongName":2}""")
        }
        problems.problemOf(bodyInput(oversized, annotated = true))
            .assertMalformedPath(FailureProblems.BODY, tooLongName)

        listOf("""{"count":1,"bad\r\nname":2}""", """{"count":1,"bad\u0000name":2}""").forEach { json ->
            val withControl = assertThrows<UnrecognizedPropertyException> { strict.readValue<Counted>(json) }
            problems.problemOf(bodyInput(withControl, annotated = true))
                .assertMalformedPath(FailureProblems.BODY, "bad", "name")
        }
    }

    @Test
    fun `polymorphic subtype fields and invalid type ids report their path without leaking values`() {
        val subtypeField = assertThrows<DatabindException> {
            HttpJson.mapper.readValue("""{"payment":{"kind":"card","last4":"bad-digits"}}""", Checkout::class.java)
        }
        problems.problemOf(bodyInput(subtypeField, annotated = true))
            .assertMalformedPath("payment.last4", "bad-digits", "Card", "Payment")

        val unknownType = assertThrows<InvalidTypeIdException> {
            HttpJson.mapper.readValue("""{"payment":{"kind":"crypto-secret"}}""", Checkout::class.java)
        }
        problems.problemOf(bodyInput(unknownType, annotated = false))
            .assertMalformedPath("payment", "crypto-secret", "Payment")
    }

    @Test
    fun `init require failures report the member path without leaking the init message`() {
        val failure = assertThrows<ValueInstantiationException> {
            HttpJson.mapper.readValue("""{"range":{"start":10,"end":5}}""", BoundedOrder::class.java)
        }
        problems.problemOf(bodyInput(failure, annotated = true))
            .assertMalformedPath("range", "secret-init-invariant", "BoundedRange", "BoundedOrder")
    }

    @Test
    fun `broken JSON syntax, empty databind paths and oversized total paths fall back to body`() {
        val syntax = assertThrows<JacksonException> { HttpJson.mapper.readValue("{bad", Counted::class.java) }
        problems.problemOf(bodyInput(syntax, annotated = true))
            .assertMalformedPath(FailureProblems.BODY, "{bad")

        val rootMismatch = assertThrows<DatabindException> { HttpJson.mapper.readValue("[1]", Counted::class.java) }
        problems.problemOf(bodyInput(rootMismatch, annotated = false))
            .assertMalformedPath(FailureProblems.BODY, "Counted")

        val deepArray = DatabindException.from(null as JsonParser?, "bad").apply {
            repeat(180) { prependPath(JacksonException.Reference(null, 0)) }
        }
        problems.problemOf(bodyInput(deepArray, annotated = true))
            .assertMalformedPath(FailureProblems.BODY)
    }

    @Test
    fun `unknown or blank databind reference segments are skipped, falling back to body when none remain`() {
        val onlyUnknown = DatabindException.from(null as JsonParser?, "bad").apply {
            prependPath(JacksonException.Reference(null, -1))
            prependPath(JacksonException.Reference(null, "   "))
        }
        problems.problemOf(bodyInput(onlyUnknown, annotated = true))
            .assertMalformedPath(FailureProblems.BODY)

        // A name is told only where the class that declares it is.
        mapOf(Counted::class.java to "[0].count", null to "[0].{key}").forEach { (owner, path) ->
            val mixed = DatabindException.from(null as JsonParser?, "bad").apply {
                prependPath(JacksonException.Reference(owner, "count"))
                prependPath(JacksonException.Reference(null, -1))
                prependPath(JacksonException.Reference(null, 0))
                prependPath(JacksonException.Reference(null, ""))
            }
            problems.problemOf(bodyInput(mixed, annotated = true)).assertMalformedPath(path)
        }
    }

    class MixInBag(val orderCode: String = "") {
        private val extra = mutableMapOf<String, Int>()

        fun put(name: String, value: Int) {
            extra[name] = value
        }
    }

    abstract class MixInBagAnnotations {
        @JsonAnySetter
        abstract fun put(name: String, value: Int)
    }

    @Test
    fun `application routes using a host naming strategy or mix-in keep declared names and redact data keys`() {
        val snakeMapper = HttpJson.mapper.rebuild()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .addMixIn(MixInBag::class.java, MixInBagAnnotations::class.java)
            .build()

        val snakeOrder = assertThrows<DatabindException> {
            snakeMapper.readerFor(OrderRequest::class.java).readValue<OrderRequest>(
                """{"order_items":[{"delivery_time":{"delivery_cycle":{"start":1}}}]}""",
            )
        }
        problems.problemOf(bodyInput(snakeOrder, annotated = true))
            .assertMalformedPath("order_items[0].delivery_time.delivery_cycle.end", "OrderRequest")

        val snakeMap = assertThrows<DatabindException> {
            snakeMapper.readerFor(KeyedCounts::class.java)
                .readValue<KeyedCounts>("""{"counts":{"secret-customer-key":"bad"}}""")
        }
        problems.problemOf(bodyInput(snakeMap, annotated = true))
            .assertMalformedPath("counts.{key}", "secret-customer-key", "bad")

        val mixInAny = assertThrows<DatabindException> {
            snakeMapper.readerFor(MixInBag::class.java)
                .readValue<MixInBag>("""{"order_code":"ok","secret-extra-key":"bad"}""")
        }
        problems.problemOf(bodyInput(mixInAny, annotated = true))
            .assertMalformedPath("{key}", "secret-extra-key", "bad")
    }

    /** Its properties are read into the private fields beside their getters. */
    class Parcel {
        val orderCode: Int = 0
        val deliveryTime: DeliveryTime? = null
        var trackingNumber: Int = 0
            private set
    }

    /** As [Parcel], and it takes any name it has no property of. */
    class OpenParcel {
        val orderCode: Int = 0
        var trackingNumber: Int = 0
            private set
        private val more = mutableMapOf<String, Int>()

        @JsonAnySetter
        fun put(name: String, value: Int) = more.set(name, value)
    }

    @Test
    fun `a property read into a field beside its getter keeps the name that a host naming strategy gives it`() {
        val snakeMapper = HttpJson.mapper.rebuild()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build()

        mapOf(
            """{"order_code":"bad"}""" to "order_code",
            """{"tracking_number":"bad"}""" to "tracking_number",
            """{"delivery_time":{"delivery_cycle":{"start":1}}}""" to "delivery_time.delivery_cycle.end",
        ).forEach { (json, path) ->
            val failure = assertThrows<DatabindException>(json) {
                snakeMapper.readerFor(Parcel::class.java).readValue<Parcel>(json)
            }
            problems.problemOf(bodyInput(failure, annotated = true)).assertMalformedPath(path, "bad", "Parcel")
        }

        val taken = assertThrows<DatabindException> {
            snakeMapper.readerFor(OpenParcel::class.java)
                .readValue<OpenParcel>("""{"order_code":1,"tracking_number":2,"secret-extra-key":"bad"}""")
        }
        problems.problemOf(bodyInput(taken, annotated = true))
            .assertMalformedPath("{key}", "secret-extra-key", "bad", "OpenParcel")
    }

    private companion object {
        const val REASON = "Failed to read HTTP message"
    }
}
