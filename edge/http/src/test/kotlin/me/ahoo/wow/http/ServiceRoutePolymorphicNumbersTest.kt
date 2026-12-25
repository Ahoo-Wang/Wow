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

package me.ahoo.wow.http

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import kotlin.reflect.typeOf

/**
 * Polymorphic service-route request bodies whose custom [ValueDeserializer] replays buffered numbers from a
 * `TokenBuffer`: overflowing exponents become `400 wow.route.malformed` on both Jackson 3.1 and 3.2, while plain
 * `Double` keeps `Infinity` and a deserializer's own [NumberFormatException] on well-formed JSON stays `500` (#11151).
 */
class ServiceRoutePolymorphicNumbersTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(DecimalCustom::class, name = "decimal"),
        JsonSubTypes.Type(NumberCustom::class, name = "number"),
        JsonSubTypes.Type(ExactCustom::class, name = "exact"),
        JsonSubTypes.Type(BigIntCustom::class, name = "bigint"),
        JsonSubTypes.Type(TreeCustom::class, name = "tree"),
        JsonSubTypes.Type(PlainDouble::class, name = "double"),
        JsonSubTypes.Type(BuggyCustom::class, name = "buggy"),
    )
    sealed interface PolyRequest

    @JsonDeserialize(using = DecimalCustomDeserializer::class)
    data class DecimalCustom(val value: String) : PolyRequest

    @JsonDeserialize(using = NumberCustomDeserializer::class)
    data class NumberCustom(val value: String) : PolyRequest

    @JsonDeserialize(using = ExactCustomDeserializer::class)
    data class ExactCustom(val value: String) : PolyRequest

    @JsonDeserialize(using = BigIntCustomDeserializer::class)
    data class BigIntCustom(val value: String) : PolyRequest

    @JsonDeserialize(using = TreeCustomDeserializer::class)
    data class TreeCustom(val value: String) : PolyRequest

    data class PlainDouble(val value: Double) : PolyRequest

    @JsonDeserialize(using = BuggyCustomDeserializer::class)
    data class BuggyCustom(val value: Int) : PolyRequest

    abstract class FieldDeserializer<T>(
        private val read: (JsonParser, DeserializationContext) -> Any,
        private val wrap: (String) -> T,
    ) : ValueDeserializer<T>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): T {
            var seen = ""
            var token = if (p.currentToken() == JsonToken.START_OBJECT) p.nextToken() else p.currentToken()
            while (token != null && token != JsonToken.END_OBJECT) {
                val field = p.currentName()
                p.nextToken()
                if (field == "value") seen = read(p, ctxt).toString() else p.skipChildren()
                token = p.nextToken()
            }
            return wrap(seen)
        }
    }

    class DecimalCustomDeserializer : FieldDeserializer<DecimalCustom>({ p, _ -> p.decimalValue }, ::DecimalCustom)
    class NumberCustomDeserializer : FieldDeserializer<NumberCustom>({ p, _ -> p.numberValue }, ::NumberCustom)
    class ExactCustomDeserializer : FieldDeserializer<ExactCustom>({ p, _ -> p.numberValueExact }, ::ExactCustom)
    class BigIntCustomDeserializer : FieldDeserializer<BigIntCustom>({ p, _ -> p.bigIntegerValue }, ::BigIntCustom)
    class TreeCustomDeserializer : FieldDeserializer<TreeCustom>({ p, ctxt -> ctxt.readTree(p) }, ::TreeCustom)

    class BuggyCustomDeserializer : ValueDeserializer<BuggyCustom>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): BuggyCustom {
            var seen = 0
            var token = if (p.currentToken() == JsonToken.START_OBJECT) p.nextToken() else p.currentToken()
            while (token != null && token != JsonToken.END_OBJECT) {
                val field = p.currentName()
                p.nextToken()
                if (field == "value") seen = p.string.toInt() else p.skipChildren()
                token = p.nextToken()
            }
            return BuggyCustom(seen)
        }
    }

    private val received = mutableListOf<PolyRequest>()

    private val manifest: Manifest = cartManifest().let { base ->
        val context = base.contexts.single()
        base.copyWith(
            contexts = listOf(
                context.copyWith(
                    routes = listOf(
                        ServiceRouteManifest(
                            name = "poly",
                            route = RouteManifest("POST", "/$CONTEXT/poly"),
                            request = mapOf("type" to "object"),
                        ),
                    ),
                ),
            ),
        )
    }

    private val node = HttpNode(
        manifest = manifest,
        serviceRoutes = ServiceRoutes(
            listOf(
                object : ServiceRouteHandler {
                    override val context: String = CONTEXT
                    override val name: String = "poly"
                    override suspend fun handle(call: RouteCall, request: RouteRequest): Any {
                        received += request.body<PolyRequest>(typeOf<PolyRequest>())
                        return Unit
                    }
                },
            ),
        ),
    )

    @Test
    fun `polymorphic route body with overflowing exponent before discriminator returns 400 malformed`() {
        val literals = listOf("1e2147483648", "-1e2147483648", "1e-2147483648", "1e999999999999")
        val kinds = listOf("decimal", "number", "exact", "bigint", "tree")
        for (kind in kinds) {
            for (literal in literals) {
                val body = """{"value":$literal,"kind":"$kind"}"""
                val refused = node.post("/$CONTEXT/poly", body)
                refused.status.assert().describedAs(body).isEqualTo(400)
                val problem = checkNotNull(refused.body)
                problem["code"].asString().assert().describedAs(body).isEqualTo(FrameworkCodes.ROUTE_MALFORMED)
                problem["detail"].asString().assert().describedAs(body)
                    .isEqualTo("The body does not read as the route's request")
            }
        }
        // Control: discriminator first also refuses with 400.
        node.post("/$CONTEXT/poly", """{"kind":"decimal","value":1e2147483648}""").status.assert().isEqualTo(400)
        received.assert().isEmpty()

        // Plain Double subtype keeps documented Infinity reading even with discriminator last.
        node.post("/$CONTEXT/poly", """{"value":1e2147483648,"kind":"double"}""").status.assert().isEqualTo(204)
        received.assert().containsExactly(PlainDouble(Double.POSITIVE_INFINITY))

        // Deserializer's own NumberFormatException on well-formed JSON stays 500.
        node.post("/$CONTEXT/poly", """{"value":"abc","kind":"buggy"}""").status.assert().isEqualTo(500)
    }
}
