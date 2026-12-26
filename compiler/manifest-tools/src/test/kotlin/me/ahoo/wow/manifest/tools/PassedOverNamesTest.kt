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

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.EventReadsTest.ListedMap
import me.ahoo.wow.manifest.tools.EventReadsTest.StatusAlias
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.commandFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import java.util.Optional

@JvmInline
value class ListedMapBox(val tags: ListedMap)

/**
 * Edge cases of [me.ahoo.wow.manifest.tools.probe.PassedOverNames] (#11000): unwrapped members in both directions of
 * computed-alias collisions, write-only unwrapped command properties, wrapped maps, builder-read `@JsonAnySetter`
 * classes, `@JsonAppend` alias collisions, and unread shapes that must still build.
 */
class PassedOverNamesTest {
    data class Summary(val status: String = "")

    /** Computed unwrapped member writes `status`, which is a former name of `state` (`R1-1a`). */
    data class ComputedUnwrappedCollision(val sku: String, @JsonAlias("status") val state: String = "") {
        @get:JsonUnwrapped
        val summary: Summary get() = Summary(state)
    }

    /** Outer computed getter writes `state`, which is a former name of unwrapped `StatusAlias.status` (`R1-1b`). */
    data class OuterComputedOverUnwrappedAlias(val sku: String, @get:JsonUnwrapped val pay: StatusAlias) {
        val state: String get() = "c${pay.status}"
    }

    /** `@JsonAppend` writes a former name (`R1-6`). */
    @JsonAppend(attrs = [JsonAppend.Attr("note")])
    data class AppendedAlias(val sku: String, @JsonAlias("note") val remark: String = "")

    /** Wrapped `ListedMap` shapes (`R1-2`). */
    data class HeldListedMapValueClass(val box: ListedMapBox)

    data class JsonValueListedMap(@get:JsonValue val tags: ListedMap) {
        companion object {
            @JvmStatic
            @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
            fun of(tags: ListedMap) = JsonValueListedMap(tags)
        }
    }

    data class HeldJsonValueListedMap(val wrapped: JsonValueListedMap)

    data class AnyGetterListedMap(
        val sku: String,
        @get:JsonAnyGetter @param:JsonAnySetter val more: Map<String, ListedMap> = emptyMap(),
    )

    data class OptionalListedMap(val tags: Optional<ListedMap> = Optional.empty())
    data class NestedListedMap(val by: Map<String, ListedMap> = emptyMap())

    /** Write-only unwrapped command property left out by `@JsonIncludeProperties` (`R1-3`). */
    data class SecretIn(@param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String = "")

    @JsonIncludeProperties("sku", "pay")
    data class CommandWriteOnlyUnwrappedListed(
        val sku: String,
        @get:JsonUnwrapped(prefix = "p_") val pay: SecretIn,
    )

    /** Unwrapped member with `@JsonAnySetter` under `@JsonIncludeProperties` (`R1-3`). */
    class OpenUnwrapped(val code: String = "") {
        private val more = LinkedHashMap<String, Any?>()

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            more[name] = value
        }

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more
    }

    @JsonIncludeProperties("sku", "code", "pay")
    data class UnwrappedOpenListed(val sku: String, @get:JsonUnwrapped val pay: OpenUnwrapped)

    /** Builder-read `@JsonAnySetter`: ignoral on built class is harmless; ignoral on builder hides names (`R1-4`). */
    @JsonDeserialize(builder = BuiltOpenSafe.Builder::class)
    data class BuiltOpenSafe(val sku: String, @get:JsonAnyGetter val more: Map<String, Any?> = emptyMap()) {
        @get:JsonIgnore
        val helper: Int get() = sku.length

        @JsonPOJOBuilder(withPrefix = "with")
        class Builder {
            private var sku: String = ""
            private val more = LinkedHashMap<String, Any?>()

            fun withSku(sku: String) = apply { this.sku = sku }

            @JsonAnySetter
            fun put(name: String, value: Any?) {
                more[name] = value
            }

            fun build() = BuiltOpenSafe(sku, more)
        }
    }

    @JsonDeserialize(builder = BuiltOpenHidden.Builder::class)
    data class BuiltOpenHidden(val sku: String, @get:JsonAnyGetter val more: Map<String, Any?> = emptyMap()) {
        @JsonPOJOBuilder(withPrefix = "with")
        class Builder {
            private var sku: String = ""
            private val more = LinkedHashMap<String, Any?>()

            fun withSku(sku: String) = apply { this.sku = sku }

            @JsonIgnore
            fun withCode(@Suppress("UNUSED_PARAMETER") code: String) = this

            @JsonAnySetter
            fun put(name: String, value: Any?) {
                more[name] = value
            }

            fun build() = BuiltOpenHidden(sku, more)
        }
    }

    /** Unread shapes that must still build (`R1-5`). */
    @JsonIncludeProperties("sku", "summary")
    data class ComputedUnwrappedUnderList(val sku: String) {
        @get:JsonUnwrapped
        val summary: StatusAlias get() = StatusAlias(sku)
    }

    data class ComputedListedMap(val sku: String) {
        val tags: ListedMap get() = ListedMap()
    }

    class CustomListedMapReader : ValueDeserializer<CustomReadListedMap>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomReadListedMap =
            CustomReadListedMap(ctxt.readTree(p).path("sku").stringValue(""))
    }

    @JsonDeserialize(using = CustomListedMapReader::class)
    data class CustomReadListedMap(val sku: String, val tags: ListedMap = ListedMap())

    private fun buildEvent(type: Class<*>) = SchemaIntrospector(javaClass.classLoader).complete(eventFragment(type))

    private fun buildCommand(type: Class<*>) =
        SchemaIntrospector(javaClass.classLoader).complete(commandFragment(type))

    @TestFactory
    fun `unwrapped alias collisions, wrapped maps, and builder-ignored any-setters stop the build`(): List<DynamicTest> {
        val outer = PassedOverNamesTest::class.java.name
        val listedMap = "the map ${ListedMap::class.java.name}, which gets no name but those of an " +
            "@JsonIncludeProperties list: drop the list"
        return listOf(
            ComputedUnwrappedCollision::class.java to
                "'status' of $outer\$ComputedUnwrappedCollision.state, " +
                "which $outer\$ComputedUnwrappedCollision also writes and does not read: " +
                "mark its getter @get:JsonIgnore or drop it.",
            OuterComputedOverUnwrappedAlias::class.java to
                "'state' of ${StatusAlias::class.java.name}.status, " +
                "which $outer\$OuterComputedOverUnwrappedAlias also writes and does not read: " +
                "mark its getter @get:JsonIgnore or drop it.",
            AppendedAlias::class.java to
                "'note' of $outer\$AppendedAlias.remark, " +
                "which $outer\$AppendedAlias also writes and does not read: " +
                "drop or rename the @JsonAppend attribute.",
            HeldListedMapValueClass::class.java to "$listedMap.",
            HeldJsonValueListedMap::class.java to "$listedMap.",
            AnyGetterListedMap::class.java to "$listedMap.",
            OptionalListedMap::class.java to "$listedMap.",
            NestedListedMap::class.java to "$listedMap.",
            BuiltOpenHidden::class.java to
                "'code' of $outer\$BuiltOpenHidden\$Builder, which the class ignores beside its any-setter " +
                "without naming in @JsonIgnoreProperties: drop it or name it in @JsonIgnoreProperties.",
            BuiltOpenHiddenVar::class.java to
                "'code' of $outer\$BuiltOpenHiddenVar\$Builder, which the class ignores beside its any-setter " +
                "without naming in @JsonIgnoreProperties: drop it or name it in @JsonIgnoreProperties.",
            OpenIgnoredSetter::class.java to
                "'code' of $outer\$OpenIgnoredSetter, which the class ignores beside its any-setter " +
                "without naming in @JsonIgnoreProperties: drop it or name it in @JsonIgnoreProperties.",
            UnwrappedOpenListed::class.java to
                "the any-setter of $outer\$OpenUnwrapped, which gets no name but those of an " +
                "@JsonIncludeProperties list: drop the list.",
        ).map { (type, expected) ->
            dynamicTest(type.simpleName) {
                assertThrows<IllegalStateException> { buildEvent(type) }.message.assert()
                    .contains("shop.plan event Noted (${type.name}): $expected")
            }
        }
    }

    @Test
    fun `a write-only unwrapped command property left out by an include list stops the build`() {
        val refusal = assertThrows<IllegalStateException> {
            buildCommand(CommandWriteOnlyUnwrappedListed::class.java)
        }.message
        refusal.assert().contains(
            "'p_secret' of ${SecretIn::class.java.name}.secret, which an @JsonIncludeProperties list leaves out: " +
                "name it there.",
        )
    }

    class OpenIgnoredSetter(val sku: String = "") {
        val more = LinkedHashMap<String, Any?>()

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            more[name] = value
        }

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more

        @JsonIgnore
        fun setCode(@Suppress("UNUSED_PARAMETER") code: String) = Unit
    }

    @JsonDeserialize(builder = BuiltOpenHiddenVar.Builder::class)
    data class BuiltOpenHiddenVar(val sku: String, @get:JsonAnyGetter val more: Map<String, Any?> = emptyMap()) {
        @JsonPOJOBuilder(withPrefix = "with")
        class Builder {
            private var sku: String = ""
            private val more = LinkedHashMap<String, Any?>()

            @JsonIgnore
            var code: String = ""

            fun withSku(sku: String) = apply { this.sku = sku }

            @JsonAnySetter
            fun put(name: String, value: Any?) {
                more[name] = value
            }

            fun build() = BuiltOpenHiddenVar(sku, more)
        }
    }

    class OpenPrivateIgnoredField(val sku: String = "") {
        @Suppress("UnusedPrivateProperty")
        @JsonIgnore
        private val cache: String = ""
        val more = LinkedHashMap<String, Any?>()

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            more[name] = value
        }

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more
    }

    @TestFactory
    fun `unread unwrapped members, unread or custom-read maps, and built-class ignorals build`(): List<DynamicTest> =
        listOf(
            BuiltOpenSafe::class.java,
            OpenPrivateIgnoredField::class.java,
            ComputedUnwrappedUnderList::class.java,
            ComputedListedMap::class.java,
            CustomReadListedMap::class.java,
        ).map { type ->
            dynamicTest(type.simpleName) {
                buildEvent(type).contexts.assert().hasSize(1)
            }
        }
}
