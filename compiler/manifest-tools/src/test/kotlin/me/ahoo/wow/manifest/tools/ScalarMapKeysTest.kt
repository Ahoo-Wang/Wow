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

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonKey
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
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

@JvmInline
value class MapKeyDurationWrapper(val raw: kotlin.time.Duration)

class MapKeyGenericJsonValue<T>(@get:JsonValue val value: T)

class MapKeyWrappedKotlinDuration(val sku: String, val byTimeout: Map<MapKeyDurationWrapper, String>)

class TimeZoneIdKeySerializer : ValueSerializer<TimeZone>() {
    override fun serialize(value: TimeZone, gen: JsonGenerator, ctxt: SerializationContext) {
        gen.writeName(value.id)
    }
}

class MapKeyTimeZoneWithSerializer(
    val sku: String,
    @field:JsonSerialize(keyUsing = TimeZoneIdKeySerializer::class)
    val byZone: Map<TimeZone, String>,
)

class MapKeyInnerPart(val leaf: String)
class MapKeyMidPart(@field:JsonUnwrapped val inner: MapKeyInnerPart)

/** A `@JsonKey` map key class whose unused bean properties hold shapes that are irrelevant to key text (#7840). */
class MapKeyWithUnwrappedAndFormattedFields(
    @get:JsonKey val code: String,
    @field:JsonUnwrapped(prefix = "p_") val mid: MapKeyMidPart,
    @field:JsonFormat(shape = JsonFormat.Shape.ARRAY) val pair: MapKeyInnerPart,
)

class MapWithJsonKeyBeanProps(val sku: String, val entries: Map<MapKeyWithUnwrappedAndFormattedFields, String>)

/**
 * Verifies #7840:
 * - Scalar map keys whose written key text does not match their value (`TimeZone`, `kotlin.time.Duration`, Kotlin
 *   unsigned integers, `Number`) are refused unless the property provides a custom `keyUsing` serializer.
 * - `WrittenTypes` does not walk a map key class as a bean.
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

        MapKeys.isText(MapKeyGenericJsonValue::class.java).assert().isFalse()
        MapKeys.isText(JavaCode::class.java).assert().isTrue()
        MapKeys.isText(JavaCardValue::class.java).assert().isFalse()
    }

    @Test
    fun `custom keyUsing serializer still permits TimeZone keys and valid text scalars pass isText`() {
        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(MapKeyTimeZoneWithSerializer::class.java))
        defOf(completed, MapKeyTimeZoneWithSerializer::class.java).assert().containsKey("properties")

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
    fun `WrittenTypes does not walk a JsonKey map key class as a bean`() {
        val paths = mutableListOf<String>()
        WrittenTypes { step ->
            paths += step.path
            false
        }.walk(MapWithJsonKeyBeanProps::class.java)
        paths.any { it.contains("{key}") }.assert().isFalse()

        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(MapWithJsonKeyBeanProps::class.java))
        defOf(completed, MapWithJsonKeyBeanProps::class.java).assert().containsKey("properties")
    }
}
