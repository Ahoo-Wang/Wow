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
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.DatabindException

/**
 * #8049: `wow.request.malformed` carries the Jackson member path (`orderItems[0].deliveryTime.deliveryCycle.end`,
 * `[0].count`) when the cause chain holds a [DatabindException] with usable path segments, without leaking input
 * values or class names, and falls back to [FailureProblems.BODY] otherwise.
 */
class MalformedBodyPathTest {
    data class DeliveryCycle(val start: Int, val end: Int)

    data class DeliveryTime(val deliveryCycle: DeliveryCycle)

    data class OrderItem(val deliveryTime: DeliveryTime)

    data class OrderRequest(val orderItems: List<OrderItem>)

    data class Counted(val count: Int)

    data class KeyedCounts(val counts: Map<String, Int>)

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
    fun `a map key segment is joined with a dot and never leaks the bad value`() {
        val failure = assertThrows<DatabindException> {
            HttpJson.mapper.readValue("""{"counts":{"home":"bad-map-value"}}""", KeyedCounts::class.java)
        }
        problems.problemOf(bodyInput(failure, annotated = true))
            .assertMalformedPath("counts.home", "bad-map-value", "KeyedCounts")
    }

    @Test
    fun `a root-level array formats the leading index without a leading dot`() {
        val listType = object : TypeReference<List<Counted>>() {}
        val failure = assertThrows<DatabindException> {
            HttpJson.mapper.readValue("""[{"count":"bad-array-val"}]""", listType)
        }
        problems.problemOf(bodyInput(failure, annotated = true))
            .assertMalformedPath("[0].count", "bad-array-val", "Counted")
    }

    @Test
    fun `broken JSON syntax and empty databind paths fall back to body`() {
        val syntax = assertThrows<JacksonException> { HttpJson.mapper.readValue("{bad", Counted::class.java) }
        problems.problemOf(bodyInput(syntax, annotated = true))
            .assertMalformedPath(FailureProblems.BODY, "{bad")

        val rootMismatch = assertThrows<DatabindException> { HttpJson.mapper.readValue("[1]", Counted::class.java) }
        problems.problemOf(bodyInput(rootMismatch, annotated = false))
            .assertMalformedPath(FailureProblems.BODY, "Counted")
    }

    @Test
    fun `unknown or blank databind reference segments are skipped, falling back to body when none remain`() {
        val onlyUnknown = DatabindException.from(null as tools.jackson.core.JsonParser?, "bad").apply {
            prependPath(JacksonException.Reference(null, -1))
            prependPath(JacksonException.Reference(null, "   "))
        }
        problems.problemOf(bodyInput(onlyUnknown, annotated = true))
            .assertMalformedPath(FailureProblems.BODY)

        val mixed = DatabindException.from(null as tools.jackson.core.JsonParser?, "bad").apply {
            prependPath(JacksonException.Reference(null, "count"))
            prependPath(JacksonException.Reference(null, -1))
            prependPath(JacksonException.Reference(null, 0))
            prependPath(JacksonException.Reference(null, ""))
        }
        problems.problemOf(bodyInput(mixed, annotated = true))
            .assertMalformedPath("[0].count")
    }

    private companion object {
        const val REASON = "Failed to read HTTP message"
    }
}
