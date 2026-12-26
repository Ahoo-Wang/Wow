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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonKey
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenPlaces
import me.ahoo.wow.manifest.tools.schema.MapKeys
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.KeyDeserializer
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.util.StdConverter
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import java.util.UUID

class MapKeyTimeZone(val sku: String, val byZone: Map<TimeZone, String>)
class MapKeyKotlinDuration(val sku: String, val byDuration: Map<kotlin.time.Duration, String>)
class MapKeyUByte(val sku: String, val byCode: Map<UByte, String>)
class MapKeyUShort(val sku: String, val byCode: Map<UShort, String>)
class MapKeyUInt(val sku: String, val byCode: Map<UInt, String>)
class MapKeyULong(val sku: String, val byCode: Map<ULong, String>)
class MapKeyNumber(val sku: String, val byNum: Map<Number, String>)
class MapKeyByteArray(val sku: String, val byBytes: Map<ByteArray, String>)

@JvmInline
value class MapKeyDurationWrapper(val raw: kotlin.time.Duration)

class MapKeyGenericJsonValue<T>(@get:JsonValue val value: T)

class MapKeyWrappedKotlinDuration(val sku: String, val byTimeout: Map<MapKeyDurationWrapper, String>)

class TimeZoneIdKeySerializer : ValueSerializer<TimeZone>() {
    override fun serialize(value: TimeZone, gen: JsonGenerator, ctxt: SerializationContext) {
        gen.writeName(value.id)
    }
}

class TimeZoneIdKeyDeserializer : KeyDeserializer() {
    override fun deserializeKey(key: String, ctxt: DeserializationContext): Any = TimeZone.getTimeZone(key)
}

class MapKeyTimeZoneWithSerializer(
    val sku: String,
    @field:JsonSerialize(keyUsing = TimeZoneIdKeySerializer::class)
    @field:JsonDeserialize(keyUsing = TimeZoneIdKeyDeserializer::class)
    val byZone: Map<TimeZone, String>,
)

class MapKeyTimeZoneSerializerOnly(
    val sku: String,
    @field:JsonSerialize(keyUsing = TimeZoneIdKeySerializer::class)
    val byZone: Map<TimeZone, String>,
)

class MapKeyInnerPart(val leaf: String)
class MapKeyMidPart(@field:JsonUnwrapped val inner: MapKeyInnerPart)

class MapKeyWithUnwrappedDeserializer : KeyDeserializer() {
    override fun deserializeKey(key: String, ctxt: DeserializationContext): Any =
        MapKeyWithUnwrappedAndFormattedFields(key, MapKeyMidPart(MapKeyInnerPart("")), MapKeyInnerPart(""))
}

/** A `@JsonKey` map key class whose unused bean properties hold shapes that are irrelevant to key text (#7840). */
@JsonDeserialize(keyUsing = MapKeyWithUnwrappedDeserializer::class)
class MapKeyWithUnwrappedAndFormattedFields(
    @get:JsonKey val code: String,
    @field:JsonUnwrapped(prefix = "p_") val mid: MapKeyMidPart,
    @field:JsonFormat(shape = JsonFormat.Shape.ARRAY) val pair: MapKeyInnerPart,
)

class MapWithJsonKeyBeanProps(val sku: String, val entries: Map<MapKeyWithUnwrappedAndFormattedFields, String>)

/** A `@JsonKey` map key class with extra properties and NO `KeyDeserializer`: writes key text but cannot read back. */
data class UnreadableJsonKey(
    @get:JsonKey val code: String,
    val label: String,
)

/** A `@JsonKey` map key class with a single-String `@JsonCreator` factory so Jackson can deserialize keys. */
data class ReadableJsonKey(
    @get:JsonKey val code: String,
    val label: String,
) {
    companion object {
        @JvmStatic
        @JsonCreator
        fun fromKey(key: String): ReadableJsonKey = ReadableJsonKey(key, "")
    }
}

class StateWithUnreadableJsonKey(val sku: String, val entries: Map<UnreadableJsonKey, String>)
class StateWithNestedUnreadableJsonKey(val sku: String, val groups: List<Map<UnreadableJsonKey, String>>)
class StateWithReadableJsonKey(val sku: String, val entries: Map<ReadableJsonKey, String>)
class StateWithComputedUnreadableKey(val sku: String) {
    val computed: Map<UnreadableJsonKey, String> get() = emptyMap()
}

class CustomMapValueDeserializer : ValueDeserializer<Map<UnreadableJsonKey, String>>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Map<UnreadableJsonKey, String> {
        p.skipChildren()
        return emptyMap()
    }
}

class StateWithCustomMapDeserializer(
    val sku: String,
    @field:JsonDeserialize(using = CustomMapValueDeserializer::class)
    val entries: Map<UnreadableJsonKey, String>,
)

class CustomOwnerDeserializer : ValueDeserializer<StateWithCustomOwnerDeserializer>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): StateWithCustomOwnerDeserializer {
        p.skipChildren()
        return StateWithCustomOwnerDeserializer("s", emptyMap())
    }
}

@JsonDeserialize(using = CustomOwnerDeserializer::class)
class StateWithCustomOwnerDeserializer(val sku: String, val entries: Map<UnreadableJsonKey, String>)

class CustomMapConverter : StdConverter<Map<String, String>, Map<UnreadableJsonKey, String>>() {
    override fun convert(value: Map<String, String>): Map<UnreadableJsonKey, String> =
        value.mapKeys { (k, _) -> UnreadableJsonKey(k, "") }
}

class StateWithCustomMapConverter(
    val sku: String,
    @field:JsonDeserialize(converter = CustomMapConverter::class)
    val entries: Map<UnreadableJsonKey, String>,
)

class StateWithUnreadableAndComputed(
    val sku: String,
    val entries: Map<UnreadableJsonKey, String>,
) {
    val computed: Map<UnreadableJsonKey, String> get() = emptyMap()
}

class ScalarMapPlainState(val id: String)

/**
 * Verifies #7840:
 * - Scalar map keys whose written key text does not match their value (`TimeZone`, `kotlin.time.Duration`, Kotlin
 *   unsigned integers, `Number`, `ByteArray`) are refused unless the property provides a custom `keyUsing` serializer.
 * - `WrittenPlaces` does not walk a map key class as a bean.
 * - Readable map keys (`@JsonKey` or `keyUsing`) without a Jackson `KeyDeserializer` are refused on states, events,
 *   and commands (exempting computed getters, custom deserializers, and write-only service route responses).
 */
class ScalarMapKeysTest {
    @Test
    fun `unkeyed scalars stop schema generation as map keys with actionable messages`() {
        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(MapKeyTimeZone::class.java))
        }.hasMessageContaining("keys a map by java.util.TimeZone", "toString", "key serializer")

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(MapKeyKotlinDuration::class.java))
        }.hasMessageContaining("keys a map by kotlin.time.Duration", "internal raw encoding", "key serializer")

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(MapKeyWrappedKotlinDuration::class.java))
        }.hasMessageContaining("keys a map by ${MapKeyDurationWrapper::class.java.name}")

        listOf(
            MapKeyUByte::class.java to "kotlin.UByte",
            MapKeyUShort::class.java to "kotlin.UShort",
            MapKeyUInt::class.java to "kotlin.UInt",
            MapKeyULong::class.java to "kotlin.ULong",
        ).forEach { (holder, keyName) ->
            assertThrownBy<IllegalStateException> {
                SchemaIntrospector(javaClass.classLoader).complete(stateFragment(holder))
            }.hasMessageContaining("keys a map by $keyName", "signed primitive", "key serializer")
        }

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(MapKeyNumber::class.java))
        }.hasMessageContaining("keys a map by java.lang.Number", "key serializer")

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(MapKeyByteArray::class.java))
        }.hasMessageContaining("keys a map by [B", "toString", "key serializer")

        MapKeys.isText(MapKeyGenericJsonValue::class.java).assert().isFalse()
        MapKeys.isText(JavaCode::class.java).assert().isTrue()
        MapKeys.isText(JavaCardValue::class.java).assert().isFalse()
    }

    @Test
    fun `custom keyUsing serializer paired with keyUsing deserializer permits TimeZone keys and valid text scalars pass`() {
        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(MapKeyTimeZoneWithSerializer::class.java))
        defOf(completed, MapKeyTimeZoneWithSerializer::class.java).assert().containsKey("properties")

        val sample = MapKeyTimeZoneWithSerializer("s", mapOf(TimeZone.getTimeZone("UTC") to "v"))
        val roundTripped = StateJson.mapper.readValue(
            StateJson.mapper.writeValueAsString(sample),
            MapKeyTimeZoneWithSerializer::class.java,
        )
        roundTripped.byZone.keys.single().id.assert().isEqualTo("UTC")

        listOf(
            String::class.java,
            Int::class.javaObjectType,
            Long::class.javaObjectType,
            UUID::class.java,
            Instant::class.java,
            Duration::class.java,
            ZoneId::class.java,
        ).forEach { type ->
            MapKeys.isText(type).assert().describedAs(type.name).isTrue()
        }
    }

    @Test
    fun `WrittenPlaces does not walk a JsonKey map key class as a bean`() {
        val paths = mutableListOf<String>()
        WrittenPlaces(WrittenModels()) { step ->
            paths += step.path
            false
        }.walk(MapWithJsonKeyBeanProps::class.java)
        paths.any { it.contains("{key}") }.assert().isFalse()

        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(MapWithJsonKeyBeanProps::class.java))
        defOf(completed, MapWithJsonKeyBeanProps::class.java).assert().containsKey("properties")
    }

    @Test
    fun `map keys without a KeyDeserializer fail round-trip checks on states, events, and commands (#7840)`() {
        val introspector = SchemaIntrospector(javaClass.classLoader)
        assertThrownBy<IllegalStateException> {
            introspector.complete(stateFragment(StateWithUnreadableJsonKey::class.java))
        }.hasMessageContaining(
            "${StateWithUnreadableJsonKey::class.java.name}.entries{key} (${UnreadableJsonKey::class.java.name}): " +
                "map key has no KeyDeserializer",
        )

        assertThrownBy<IllegalStateException> {
            introspector.complete(stateFragment(StateWithNestedUnreadableJsonKey::class.java))
        }.hasMessageContaining(
            "${StateWithNestedUnreadableJsonKey::class.java.name}.groups[]{key} (${UnreadableJsonKey::class.java.name})",
        )

        assertThrownBy<IllegalStateException> {
            introspector.complete(stateFragment(MapKeyTimeZoneSerializerOnly::class.java))
        }.hasMessageContaining(
            "${MapKeyTimeZoneSerializerOnly::class.java.name}.byZone{key} (java.util.TimeZone): " +
                "map key has no KeyDeserializer",
        )

        assertThrownBy<IllegalStateException> {
            introspector.complete(payloadFragment(event = StateWithUnreadableJsonKey::class.java))
        }.hasMessageContaining("map key has no KeyDeserializer")

        assertThrownBy<IllegalStateException> {
            introspector.complete(payloadFragment(command = StateWithUnreadableJsonKey::class.java))
        }.hasMessageContaining("map key has no KeyDeserializer")

        // Readable @JsonKey (single-String @JsonCreator) passes and round-trips through StateJson.
        val readable = introspector.complete(stateFragment(StateWithReadableJsonKey::class.java))
        defOf(readable, StateWithReadableJsonKey::class.java).assert().containsKey("properties")
        val sampleReadable = StateWithReadableJsonKey("s", mapOf(ReadableJsonKey("k1", "lbl") to "v"))
        val decoded = StateJson.mapper.readValue(
            StateJson.mapper.writeValueAsString(sampleReadable),
            StateWithReadableJsonKey::class.java,
        )
        decoded.entries.keys.single().code.assert().isEqualTo("k1")

        // Computed getter, custom map deserializer/converter, custom owner deserializer, and write-only responses pass.
        introspector.complete(stateFragment(StateWithComputedUnreadableKey::class.java))
        introspector.complete(stateFragment(StateWithCustomMapDeserializer::class.java))
        introspector.complete(stateFragment(StateWithCustomMapConverter::class.java))
        introspector.complete(stateFragment(StateWithCustomOwnerDeserializer::class.java))
        introspector.complete(payloadFragment(response = StateWithUnreadableJsonKey::class.java))

        // On an unreadable owner, only the readable map property is reported — the computed getter is skipped.
        val mixedError = assertThrownBy<IllegalStateException> {
            introspector.complete(stateFragment(StateWithUnreadableAndComputed::class.java))
        }
        mixedError.message()
            .contains("${StateWithUnreadableAndComputed::class.java.name}.entries{key}")
            .doesNotContain(".computed{key}")
    }

    private fun payloadFragment(
        event: Class<*>? = null,
        command: Class<*>? = null,
        response: Class<*>? = null,
    ): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "keys",
                        state = StateManifest(schemaRef(ScalarMapPlainState::class.java.name)),
                        commands = listOfNotNull(command).map {
                            CommandManifest(it.simpleName, schema = schemaRef(it.name))
                        },
                        events = listOfNotNull(event).map {
                            EventManifest(it.simpleName, schema = schemaRef(it.name))
                        },
                    ),
                ),
                routes = listOfNotNull(
                    response?.let {
                        ServiceRouteManifest(
                            name = "out",
                            route = RouteManifest("GET", "/out"),
                            response = mapOf("\$ref" to schemaRef(it.name)),
                        )
                    },
                ),
            ),
        ),
    )
}
