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
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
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

    /** Computed unwrapped member writes `status`, which is a former name of `state`. */
    data class ComputedUnwrappedCollision(val sku: String, @JsonAlias("status") val state: String = "") {
        @get:JsonUnwrapped
        val summary: Summary get() = Summary(state)
    }

    /** Outer computed getter writes `state`, which is a former name of unwrapped `StatusAlias.status`. */
    data class OuterComputedOverUnwrappedAlias(val sku: String, @get:JsonUnwrapped val pay: StatusAlias) {
        val state: String get() = "c${pay.status}"
    }

    /** Closed outer class holding an open unwrapped class that writes a former name (`note`). */
    class OpenComputedNote(val code: String = "") {
        private val more = LinkedHashMap<String, Any?>()

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            more[name] = value
        }

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more

        val note: String get() = "c$code"
    }

    data class ClosedOuterOpenUnwrappedAlias(
        @JsonAlias("note") val remark: String = "",
        @get:JsonUnwrapped val inner: OpenComputedNote,
    )

    /** `@JsonAppend` writes a former name. */
    @JsonAppend(attrs = [JsonAppend.Attr("note")])
    data class AppendedAlias(val sku: String, @JsonAlias("note") val remark: String = "")

    /** Wrapped `ListedMap` shapes reached through containers, wrappers, any-getters, and polymorphic unions. */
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
    data class ListedListedMap(val items: List<ListedMap> = emptyList())
    data class NestedListedMap(val by: Map<String, ListedMap> = emptyMap())

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = UnionPlain::class, name = "plain"),
        JsonSubTypes.Type(value = UnionWithMap::class, name = "map"),
    )
    sealed interface TaggedUnion

    data class UnionPlain(val sku: String) : TaggedUnion
    data class UnionWithMap(val tags: ListedMap) : TaggedUnion
    data class HeldUnionListedMap(val item: TaggedUnion)

    /** Write-only unwrapped command properties and nested unwrapped prefix/suffix left out by `@JsonIncludeProperties`. */
    data class SecretIn(@param:JsonProperty(access = WRITE_ONLY) val secret: String = "")

    @JsonIncludeProperties("sku", "pay")
    data class CommandWriteOnlyUnwrappedListed(
        val sku: String,
        @get:JsonUnwrapped(prefix = "p_") val pay: SecretIn,
    )

    data class InnerUnwrappedSecret(@get:JsonUnwrapped(prefix = "b_", suffix = "_y") val inner: SecretIn)

    @JsonIncludeProperties("sku", "outer")
    data class CommandMultiLevelUnwrappedListed(
        val sku: String,
        @get:JsonUnwrapped val outer: InnerUnwrappedSecret,
    )

    /** Unwrapped member with `@JsonAnySetter` under `@JsonIncludeProperties`. */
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

    /** Builder-read `@JsonAnySetter`: ignoral on built class is harmless; ignoral on builder hides names. */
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

    @JsonDeserialize(builder = BuiltOpenListedIgnored.Builder::class)
    data class BuiltOpenListedIgnored(val sku: String, @get:JsonAnyGetter val more: Map<String, Any?> = emptyMap()) {
        @JsonPOJOBuilder(withPrefix = "with")
        @JsonIgnoreProperties("code")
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

            fun build() = BuiltOpenListedIgnored(sku, more)
        }
    }

    /** `@JsonDeserialize(as = ...)` targeting a concrete subclass with `@JsonAnySetter` and `@JsonIgnore`. */
    @JsonDeserialize(`as` = BagSub::class)
    interface Bag {
        val sku: String
    }

    class BagSub(override val sku: String = "") : Bag {
        private val more = LinkedHashMap<String, Any?>()

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            more[name] = value
        }

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more

        @get:JsonIgnore
        val note: Int get() = sku.length
    }

    /** Kotlin `is`-prefixed boolean getter ignored beside `@JsonAnySetter`: refused as `isLarge` only. */
    class OpenIgnoredIsGetter(val sku: String = "") {
        private val more = LinkedHashMap<String, Any?>()

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            more[name] = value
        }

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more

        @get:JsonIgnore
        val isLarge: Boolean get() = sku.length > 5
    }

    @JsonIgnoreProperties("isLarge")
    class OpenListedIsGetter(val sku: String = "") {
        private val more = LinkedHashMap<String, Any?>()

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            more[name] = value
        }

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more

        @get:JsonIgnore
        val isLarge: Boolean get() = sku.length > 5
    }

    /**
     * `@JsonIgnore` on private map + `@JsonAnyGetter` `getAdditionalProperties()` beside `@JsonAnySetter`: Jackson
     * 3.1 drops `additionalProperties` while 3.2 routes it to the any-setter, so the build must refuse it on both.
     */
    class OpenIgnoredAnyGetterField(val sku: String = "") {
        @JsonIgnore
        private val additionalProperties: MutableMap<String, Any?> = LinkedHashMap()

        @JsonAnyGetter
        fun getAdditionalProperties(): Map<String, Any?> = additionalProperties

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            additionalProperties[name] = value
        }
    }

    /** Idiomatic private map + `@JsonAnyGetter` `getAdditionalProperties()` (no `@JsonIgnore`) must build on both. */
    class OpenAnyGetterSafe(val sku: String = "") {
        private val additionalProperties: MutableMap<String, Any?> = LinkedHashMap()

        @JsonAnyGetter
        fun getAdditionalProperties(): Map<String, Any?> = additionalProperties

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            additionalProperties[name] = value
        }
    }

    /** `@JsonIgnore` on private map + `@JsonAnyGetter` under a different method name (`entries`) must build on both. */
    class OpenIgnoredFieldDifferentAnyGetter(val sku: String = "") {
        @JsonIgnore
        private val additionalProperties: MutableMap<String, Any?> = LinkedHashMap()

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = additionalProperties

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            additionalProperties[name] = value
        }
    }

    /** Renamed accessor with `@set:JsonIgnore` beside `@JsonAnySetter`: merged by implicit name into `memo`. */
    class OpenRenamedIgnoredSetter(
        val sku: String = "",
        @param:JsonProperty("memo") @get:JsonProperty("memo") @set:JsonIgnore var note: String = "",
    ) {
        private val more = LinkedHashMap<String, Any?>()

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            more[name] = value
        }

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more
    }

    /** Plain `isFlag()` boolean method and `@JvmField` field with `@JsonIgnore` beside `@JsonAnySetter`. */
    class OpenIgnoredMiscAccessors(val sku: String = "") {
        @JvmField
        @JsonIgnore
        val rawFlag: Int = 1

        private val more = LinkedHashMap<String, Any?>()

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            more[name] = value
        }

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more

        @JsonIgnore
        fun isFlag(): Boolean = sku.isNotEmpty()
    }

    /** `@JsonIgnore` void 0-arg helper beside `@JsonAnySetter` is not a property and must build. */
    class OpenIgnoredVoidHelper(val sku: String = "") {
        private val more = LinkedHashMap<String, Any?>()

        @JsonAnySetter
        fun put(name: String, value: Any?) {
            more[name] = value
        }

        @JsonAnyGetter
        fun entries(): Map<String, Any?> = more

        @JsonIgnore
        fun reset() = Unit
    }

    /** Unread shapes that must still build. */
    @JsonIncludeProperties("sku", "summary")
    data class ComputedUnwrappedUnderList(val sku: String) {
        @get:JsonUnwrapped
        val summary: StatusAlias get() = StatusAlias(sku)
    }

    data class ComputedListedMap(val sku: String) {
        val tags: ListedMap get() = ListedMap()
    }

    class CustomListedMapReader : ValueDeserializer<CustomReadListedMap>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomReadListedMap {
            val tree = ctxt.readTree(p)
            val tags = ListedMap()
            tree.path("tags").properties().forEach { (key, value) -> tags[key] = value.stringValue("") }
            return CustomReadListedMap(tree.path("sku").stringValue(""), tags)
        }
    }

    @JsonDeserialize(using = CustomListedMapReader::class)
    data class CustomReadListedMap(val sku: String, val tags: ListedMap = ListedMap())

    private fun buildEvent(type: Class<*>) = SchemaIntrospector(javaClass.classLoader).complete(eventFragment(type))

    private fun buildCommand(type: Class<*>) =
        SchemaIntrospector(javaClass.classLoader).complete(commandFragment(type))

    @TestFactory
    fun `unwrapped alias collisions and wrapped maps stop the build`(): List<DynamicTest> {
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
            ClosedOuterOpenUnwrappedAlias::class.java to
                "'note' of $outer\$ClosedOuterOpenUnwrappedAlias.remark, " +
                "which $outer\$OpenComputedNote also writes and does not read: drop that getter.",
            AppendedAlias::class.java to
                "'note' of $outer\$AppendedAlias.remark, " +
                "which $outer\$AppendedAlias also writes and does not read: " +
                "drop or rename the @JsonAppend attribute.",
            HeldListedMapValueClass::class.java to "$listedMap.",
            HeldJsonValueListedMap::class.java to "$listedMap.",
            AnyGetterListedMap::class.java to "$listedMap.",
            OptionalListedMap::class.java to "$listedMap.",
            ListedListedMap::class.java to "$listedMap.",
            NestedListedMap::class.java to "$listedMap.",
            HeldUnionListedMap::class.java to "$listedMap.",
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

    @TestFactory
    fun `ignored properties beside an any-setter stop the build`(): List<DynamicTest> {
        val outer = PassedOverNamesTest::class.java.name
        fun hidden(name: String, holder: String): String =
            "'$name' of $outer\$$holder, which the class ignores beside its any-setter without naming in " +
                "@JsonIgnoreProperties: drop it or name it in @JsonIgnoreProperties"
        return listOf(
            BuiltOpenHidden::class.java to "${hidden("code", "BuiltOpenHidden\$Builder")}.",
            BuiltOpenHiddenVar::class.java to "${hidden("code", "BuiltOpenHiddenVar\$Builder")}.",
            OpenIgnoredSetter::class.java to "${hidden("code", "OpenIgnoredSetter")}.",
            Bag::class.java to "${hidden("note", "BagSub")}.",
            OpenIgnoredIsGetter::class.java to "${hidden("isLarge", "OpenIgnoredIsGetter")}.",
            OpenIgnoredAnyGetterField::class.java to
                "${hidden("additionalProperties", "OpenIgnoredAnyGetterField")}.",
            OpenIgnoredMiscAccessors::class.java to listOf("isFlag", "rawFlag")
                .joinToString("; shop.plan event Noted ($outer\$OpenIgnoredMiscAccessors): ") {
                    hidden(it, "OpenIgnoredMiscAccessors")
                } + ".",
        ).map { (type, expected) ->
            dynamicTest(type.simpleName) {
                val message = assertThrows<IllegalStateException> { buildEvent(type) }.message
                message.assert().contains("shop.plan event Noted (${type.name}): $expected")
                if (type == OpenIgnoredIsGetter::class.java) {
                    message.assert().doesNotContain("'large'")
                }
            }
        }
    }

    @TestFactory
    fun `write-only unwrapped command properties left out by an include list stop the build`(): List<DynamicTest> =
        listOf(
            CommandWriteOnlyUnwrappedListed::class.java to
                "'p_secret' of ${SecretIn::class.java.name}.secret, which an @JsonIncludeProperties list leaves out: " +
                "name it there.",
            CommandMultiLevelUnwrappedListed::class.java to
                "'b_secret_y' of ${SecretIn::class.java.name}.secret, which an @JsonIncludeProperties list " +
                "leaves out: name it there.",
        ).map { (type, expected) ->
            dynamicTest(type.simpleName) {
                assertThrows<IllegalStateException> { buildCommand(type) }.message.assert().contains(expected)
            }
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
    fun `safe any-setter shapes, unread unwrapped members, and unread or custom-read maps build`(): List<DynamicTest> =
        listOf(
            BuiltOpenSafe::class.java,
            BuiltOpenListedIgnored::class.java,
            OpenPrivateIgnoredField::class.java,
            OpenAnyGetterSafe::class.java,
            OpenIgnoredFieldDifferentAnyGetter::class.java,
            OpenIgnoredVoidHelper::class.java,
            OpenListedIsGetter::class.java,
            OpenRenamedIgnoredSetter::class.java,
            ComputedUnwrappedUnderList::class.java,
            ComputedListedMap::class.java,
        ).map { type ->
            dynamicTest(type.simpleName) {
                buildEvent(type).contexts.assert().hasSize(1)
            }
        } + dynamicTest(CustomReadListedMap::class.java.simpleName) {
            // ListedMap's @JsonIncludeProperties("a") drops other keys on default serialization (so an event holding it
            // is lossy on replay); as a command, PassedOverNames still runs MapWalk and exempts its custom reader.
            buildCommand(CustomReadListedMap::class.java).contexts.assert().hasSize(1)
        }
}
