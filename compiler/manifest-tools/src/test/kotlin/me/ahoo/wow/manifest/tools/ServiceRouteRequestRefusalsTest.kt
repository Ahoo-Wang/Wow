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

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonKey
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.WrittenModelRefusals
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.KeyDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.exc.InvalidDefinitionException
import java.util.Optional

/**
 * Service route `request` bodies are deserialized by `WowJson.mapper` at runtime, so the build refuses unreadable
 * values and unreadable map keys on them while keeping write-side round-trip rules off read-only requests (#9321).
 */
class ServiceRouteRequestRefusalsTest {
    data class PlainState(val id: String)

    data class RouteRequestWithOptionalFn(val name: String, val callback: () -> Unit = {})

    data class RouteRequestWithRequiredFn(val name: String, val callback: () -> Unit)

    data class RouteRequestWithFnList(val name: String, val callbacks: List<() -> Unit> = emptyList())

    data class RouteRequestWithFnMap(val name: String, val callbacks: Map<String, () -> Unit> = emptyMap())

    data class RouteRequestWithFnRef(val name: String, val callback: Optional<() -> Unit> = Optional.empty())

    data class RouteRequestWithPairFn(val name: String, val pair: Pair<String, () -> Unit> = "a" to {})

    data class RouteRequestWithWriteOnlyFn(
        val name: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val callback: () -> Unit = {},
    )

    data class UnreadableMapKey(val a: String, val b: String) {
        @JsonKey
        fun asKey(): String = "$a:$b"
    }

    data class RouteRequestWithUnreadableMapKey(val items: Map<UnreadableMapKey, String> = emptyMap())

    data class RouteRequestWithNestedUnreadableMapKey(val groups: List<Map<UnreadableMapKey, String>> = emptyList())

    data class RouteRequestWithWriteOnlyUnreadableMapKey(
        val name: String,
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        val items: Map<UnreadableMapKey, String> = emptyMap(),
    )

    data class RouteRequestWithComputedUnreadableMapKey(val name: String) {
        val derived: Map<UnreadableMapKey, String> get() = emptyMap()
    }

    data class ReadableMapKey(val raw: String) {
        @JsonKey
        fun asKey(): String = raw
    }

    class ReadableMapKeyDeserializer : KeyDeserializer() {
        override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = ReadableMapKey(key)
    }

    data class RouteRequestWithReadableMapKey(
        @param:JsonDeserialize(keyUsing = ReadableMapKeyDeserializer::class)
        val items: Map<ReadableMapKey, String> = emptyMap(),
    )

    class DelegatingRequest
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    constructor(val raw: String)

    data class AnyGetterRequest(val id: String) {
        @JsonAnyGetter
        fun extra(): Map<String, String> = mapOf("k" to "v")
    }

    @JsonFormat(shape = JsonFormat.Shape.OBJECT)
    enum class ObjectShapedEnum(val code: Int) { ACTIVE(1) }

    data class ObjectShapedEnumRequest(val status: ObjectShapedEnum)

    enum class PlainStatus { OPEN, CLOSED }

    data class IgnoredFnRequest(val name: String, @JsonIgnore val callback: () -> Unit = {})

    private fun complete(
        request: Class<*>? = null,
        command: Class<*>? = null,
        overrides: Map<String, String> = emptyMap(),
    ): Manifest = SchemaIntrospector(javaClass.classLoader, overrides, WrittenModels()).complete(
        Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "plan",
                            state = StateManifest(schemaRef(PlainState::class.java.name)),
                            commands = listOfNotNull(command).map {
                                CommandManifest("Submit", schema = schemaRef(it.name))
                            },
                        ),
                    ),
                    routes = listOfNotNull(request).map {
                        ServiceRouteManifest(
                            name = "submit",
                            route = RouteManifest("POST", "/submit"),
                            request = mapOf("\$ref" to schemaRef(it.name)),
                        )
                    },
                ),
            ),
        ),
    )

    @ParameterizedTest(name = "{0}")
    @MethodSource("unreadableRequests")
    fun `service route request holding unreadable value is refused at build time`(
        label: String,
        requestType: Class<*>,
        sampleBody: String,
    ) {
        assertThrows<InvalidDefinitionException> {
            WowJson.mapper.readValue(sampleBody, requestType)
        }
        val error = assertThrows<IllegalStateException> { complete(request = requestType) }
        error.message.assert().describedAs(label).contains(
            "Payloads whose classes read a value Wow's JSON has no reader for",
            "kotlin.jvm.functions.Function0",
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unreadableMapKeyRequests")
    fun `service route request holding unreadable map key is refused at build time`(
        label: String,
        requestType: Class<*>,
        sampleBody: String,
    ) {
        assertThrows<InvalidDefinitionException> {
            WowJson.mapper.readValue(sampleBody, requestType)
        }
        val error = assertThrows<IllegalStateException> { complete(request = requestType) }
        error.message.assert().describedAs(label).contains(
            "Payloads whose JSON Wow's state/command mappers write cannot be read back",
            "map key has no KeyDeserializer",
        )
    }

    @Test
    fun `service route request whose root deserializer cannot be built is refused unless declared`() {
        assertThrows<InvalidDefinitionException> {
            WowJson.mapper.readValue(
                """{"name":"n","items":{"a:b":"v"}}""",
                RouteRequestWithWriteOnlyUnreadableMapKey::class.java,
            )
        }
        val error = assertThrows<IllegalStateException> {
            complete(request = RouteRequestWithWriteOnlyUnreadableMapKey::class.java)
        }
        error.message.assert().contains(
            "Payloads whose classes read a value Wow's JSON has no reader for",
            RouteRequestWithWriteOnlyUnreadableMapKey::class.java.name,
        )
        complete(
            request = RouteRequestWithWriteOnlyUnreadableMapKey::class.java,
            overrides = mapOf(
                RouteRequestWithWriteOnlyUnreadableMapKey::class.java.name to """{"type":"object"}""",
            ),
        ).defs.assert().isNotEmpty()
    }

    @Test
    fun `read-only service route requests skip write-side round-trip refusals that still apply to commands`() {
        WowJson.mapper.readValue("\"hello\"", DelegatingRequest::class.java).raw.assert().isEqualTo("hello")
        complete(request = DelegatingRequest::class.java).defs.assert().isNotEmpty()
        assertThrows<IllegalStateException> { complete(command = DelegatingRequest::class.java) }
            .message.assert().contains("delegating or scalar creator")

        WowJson.mapper.readValue("""{"id":"1"}""", AnyGetterRequest::class.java)
            .assert().isEqualTo(AnyGetterRequest("1"))
        complete(request = AnyGetterRequest::class.java).defs.assert().isNotEmpty()
        assertThrows<IllegalStateException> { complete(command = AnyGetterRequest::class.java) }
            .message.assert().contains("@JsonAnyGetter without @JsonAnySetter")

        WowJson.mapper.readValue("""{"status":"ACTIVE"}""", ObjectShapedEnumRequest::class.java)
            .assert().isEqualTo(ObjectShapedEnumRequest(ObjectShapedEnum.ACTIVE))
        WrittenModelRefusals.requireSupported(
            all = emptyList(),
            statesAndEvents = emptyList(),
            commands = emptyList(),
            requests = listOf(ObjectShapedEnumRequest::class.java),
            declared = emptySet(),
            models = WrittenModels(),
        )
        assertThrows<IllegalStateException> {
            WrittenModelRefusals.requireSupported(
                all = emptyList(),
                statesAndEvents = emptyList(),
                commands = listOf(ObjectShapedEnumRequest::class.java),
                declared = emptySet(),
                models = WrittenModels(),
            )
        }.message.assert().contains("enum written as JSON object")
    }

    @Test
    fun `service route requests with readable map keys, computed unreadable maps, ignored functions, or overrides are accepted`() {
        WowJson.mapper.readValue("""{"items":{"k":"v"}}""", RouteRequestWithReadableMapKey::class.java)
            .assert().isEqualTo(RouteRequestWithReadableMapKey(mapOf(ReadableMapKey("k") to "v")))
        complete(request = RouteRequestWithReadableMapKey::class.java).defs.assert().isNotEmpty()

        WowJson.mapper.readValue("""{"name":"n"}""", RouteRequestWithComputedUnreadableMapKey::class.java)
            .assert().isEqualTo(RouteRequestWithComputedUnreadableMapKey("n"))
        complete(request = RouteRequestWithComputedUnreadableMapKey::class.java).defs.assert().isNotEmpty()

        WowJson.mapper.readValue("""{"name":"n"}""", IgnoredFnRequest::class.java)
            .name.assert().isEqualTo("n")
        complete(request = IgnoredFnRequest::class.java).defs.assert().isNotEmpty()

        complete(
            request = RouteRequestWithOptionalFn::class.java,
            overrides = mapOf("${RouteRequestWithOptionalFn::class.java.name}#callback" to """{"type":"object"}"""),
        ).defs.assert().isNotEmpty()

        WowJson.mapper.readValue("\"OPEN\"", PlainStatus::class.java).assert().isEqualTo(PlainStatus.OPEN)
        complete(request = PlainStatus::class.java).defs.assert().isNotEmpty()
    }

    companion object {
        @JvmStatic
        fun unreadableRequests(): List<Arguments> = listOf(
            Arguments.of(
                "optional Kotlin function type () -> Unit",
                RouteRequestWithOptionalFn::class.java,
                """{"name":"n","callback":{}}""",
            ),
            Arguments.of(
                "required Kotlin function type () -> Unit",
                RouteRequestWithRequiredFn::class.java,
                """{"name":"n","callback":{}}""",
            ),
            Arguments.of(
                "List<() -> Unit>",
                RouteRequestWithFnList::class.java,
                """{"name":"n","callbacks":[{}]}""",
            ),
            Arguments.of(
                "Map<String, () -> Unit>",
                RouteRequestWithFnMap::class.java,
                """{"name":"n","callbacks":{"a":{}}}""",
            ),
            Arguments.of(
                "Optional<() -> Unit>",
                RouteRequestWithFnRef::class.java,
                """{"name":"n","callback":{}}""",
            ),
            Arguments.of(
                "Pair<String, () -> Unit>",
                RouteRequestWithPairFn::class.java,
                """{"name":"n","pair":{"first":"a","second":{}}}""",
            ),
            Arguments.of(
                "WRITE_ONLY Kotlin function type () -> Unit",
                RouteRequestWithWriteOnlyFn::class.java,
                """{"name":"n","callback":{}}""",
            ),
        )

        @JvmStatic
        fun unreadableMapKeyRequests(): List<Arguments> = listOf(
            Arguments.of(
                "Map<@JsonKey without KeyDeserializer, String>",
                RouteRequestWithUnreadableMapKey::class.java,
                """{"items":{"a:b":"v"}}""",
            ),
            Arguments.of(
                "List<Map<@JsonKey without KeyDeserializer, String>>",
                RouteRequestWithNestedUnreadableMapKey::class.java,
                """{"groups":[{"a:b":"v"}]}""",
            ),
        )
    }
}
