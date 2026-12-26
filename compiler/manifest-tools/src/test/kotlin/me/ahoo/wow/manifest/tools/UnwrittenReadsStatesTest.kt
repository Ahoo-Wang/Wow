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
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonBackReference
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonManagedReference
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.DashNamedProperties
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder

/**
 * A state's class reads only what Wow's JSON writes of it, under the name it reads it by, the writer of its snapshot, of
 * the state a node shares and of a state event's state (#9078, #9143): a value Wow's JSON leaves out fails the
 * generation whatever default the class gives it, as on an event, since a decide function on a state loaded from a
 * snapshot would read the default; only a managed back reference, which its reader sets from its holder, builds. Each
 * row holds the build's answer to the snapshot's own round trip: a refused state's value does not come back, an
 * accepted state's does.
 */
class UnwrittenReadsStatesTest {
    /** The issue's state: a write-only creator parameter of no default. */
    data class WriteOnlyState(
        val note: String,
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String,
    )

    /** A nullable write-only creator parameter of no default: read back as `null`. */
    data class NullableWriteOnly(
        val note: String,
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String?,
    )

    /** A private constructor property, which Wow's JSON does not write. */
    data class PrivateValue(val note: String, private val secret: String) {
        fun secretOf(): String = secret
    }

    data class HoldsWriteOnly(val note: String, val inner: WriteOnlyState)

    data class ListsWriteOnly(val note: String, val items: List<WriteOnlyState>)

    /** A write-only creator parameter with a default: its snapshot reads the default back (#9143). */
    data class DefaultedWriteOnly(
        val note: String,
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String = "default",
    )

    data class NullDefaultedWriteOnly(
        val note: String,
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String? = null,
    )

    /** A write-only `var` of a default. */
    class WriteOnlyVar(val note: String) {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var secret: String = "default"
    }

    data class Plain(val note: String, val secret: String)

    /** The issue's state: a write-only `var` its events set, of a default. */
    class Vault {
        var opened: Boolean = false

        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var pin: String = "DEFAULT"
    }

    /** A private constructor property of a default. */
    data class PrivateDefaulted(val note: String, private val secret: String = "default") {
        fun secretOf(): String = secret
    }

    /** An internal constructor property: Kotlin writes it under a mangled name (`region$<module>`), reads `region`. */
    class InternalValue(val note: String, internal val region: String = "default")

    /** A value only a setter reads: no getter writes it. */
    class SetterOnly(val note: String) {
        private var kept: String = "default"

        fun setSecret(value: String) {
            kept = value
        }

        fun secretOf(): String = kept
    }

    @JvmInline
    value class Dept(val value: String)

    /** A body `var` of a value class's type: Kotlin mangles its setter, and its value is read under its name (#9175). */
    class ValueClassVar(val note: String) {
        var dept: Dept = Dept("d")
    }

    /** A Boolean `var isOpen`: Kotlin's setter is `setOpen`, and its value is read under `isOpen` (#9175). */
    class IsBooleanVar(val note: String) {
        var isOpen: Boolean = false
    }

    /**
     * An internal `var` constructor property: its creator reads `region`, its setter `region$<module>`, which Wow's
     * JSON writes, so a snapshot sets it again after the constructor gave it its default.
     */
    class InternalVar(val note: String, internal var region: String = "default")

    /** A constructor property whose getter and setter are named apart from it: written and read as `pinCode`. */
    class JvmNamedVar(
        val note: String,
        @get:JvmName("getPinCode") @set:JvmName("setPinCode") var pin: String = "default",
    )

    /** On an event, the same two: read and written under their names, as on a state (#9175). */
    class KotlinSettersEvent(val note: String) {
        var dept: Dept = Dept("d")
        var isOpen: Boolean = false
    }

    /** A state whose every value is write-only: Wow's JSON writes it as `{}`. */
    data class AllWriteOnly(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String = "default")

    /** A state whose one value is a write-only field: Jackson writes it by its empty bean's serializer, `{}`. */
    class OnlyWriteOnlyField {
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        private var code: String = "default"

        fun codeOf(): String = code
    }

    /** A value whose every property is write-only, held by a state. */
    data class HoldsAllWriteOnly(val note: String, val inner: AllWriteOnly)

    /** A computed getter Wow's JSON does not write: not read either, so no value is lost. */
    data class IgnoredComputed(val note: String) {
        @get:JsonIgnore
        val shout: String get() = note.uppercase()
    }

    /** A back reference: its reader sets it from the object that holds it, whatever the JSON holds. */
    class Child(val name: String) {
        @JsonBackReference
        var parent: Parent? = null
    }

    class Parent(val note: String) {
        @JsonManagedReference
        var child: Child? = null
    }

    data class UnwrappedWriteOnly(
        val shown: String = "",
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String,
    )

    /** A value written in its owner's place (`@JsonUnwrapped`) whose class reads a write-only value of no default. */
    class HoldsUnwrapped(val note: String) {
        @JsonUnwrapped
        var inner: UnwrappedWriteOnly = UnwrappedWriteOnly(secret = "s")
    }

    /** A value written in its owner's place whose class writes nothing: its one value is write-only. */
    class OnlyWriteOnlyBody {
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var pin: String = "default"
    }

    class HoldsUnwrappedNothingWritten(val note: String) {
        @field:JsonUnwrapped
        var body: OnlyWriteOnlyBody = OnlyWriteOnlyBody()
    }

    /** Writes `shown` and unwraps a value whose class writes nothing (#9192). */
    class MidUnwrappedNothingWritten {
        @field:JsonUnwrapped
        var body: OnlyWriteOnlyBody = OnlyWriteOnlyBody()

        var shown: String = "x"
    }

    /** Second level: unwraps a value that itself unwraps one whose class writes nothing (#9192). */
    class HoldsNestedUnwrappedNothingWritten(val note: String) {
        @field:JsonUnwrapped
        var mid: MidUnwrappedNothingWritten = MidUnwrappedNothingWritten()
    }

    /** Reaches the same unwrapped inner object both unwrapped and as a direct property. */
    class HoldsUnwrappedAndDirect(val note: String) {
        @field:JsonUnwrapped
        var mid: MidUnwrappedNothingWritten = MidUnwrappedNothingWritten()

        var direct: MidUnwrappedNothingWritten = MidUnwrappedNothingWritten()
    }

    data class UnwrappedDefaulted(
        val shown: String = "",
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String = "default",
    )

    class HoldsUnwrappedDefaulted(val note: String) {
        @JsonUnwrapped
        var inner: UnwrappedDefaulted = UnwrappedDefaulted(secret = "s")
    }

    /** A state its builder builds, whose builder reads a secret the state writes none of, and holds none of it. */
    @JsonDeserialize(builder = BuiltState.Builder::class)
    class BuiltState(val note: String, @get:JsonIgnore val secret: String) {
        @JsonPOJOBuilder(withPrefix = "with")
        class Builder {
            private var note: String = ""
            private var secret: String? = null

            fun withNote(value: String): Builder = apply { note = value }

            fun withSecret(value: String): Builder = apply { secret = value }

            fun build(): BuiltState = BuiltState(note, checkNotNull(secret) { "no secret" })
        }
    }

    /** Entries an `@JsonAnySetter` reads into a map of the class's own, which no any-getter writes. */
    class AnySetterState(val note: String) {
        private val entries = LinkedHashMap<String, Any?>()

        @JsonAnySetter
        fun put(key: String, value: Any?) {
            entries[key] = value
        }

        fun entriesOf(): Map<String, Any?> = entries
    }

    /**
     * A dash-named Kotlin property: Wow's JSON writes it as `card`, by its getter's name cut at the dash, and reads
     * `card-id`, so its snapshot does not read back. Refused by the check of its own cause, the getter's name, which
     * runs before this one ([DashNamedProperties]).
     */
    @Suppress("ConstructorParameterNaming")
    data class DashState(val `card-id`: String)

    private fun fragment(state: Class<*>, event: Class<*>? = null) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "plan",
                        state = StateManifest(schemaRef(state.name)),
                        events = listOfNotNull(event?.let { EventManifest("noted", schema = schemaRef(it.name)) }),
                    ),
                ),
            ),
        ),
    )

    private fun complete(
        state: Class<*>,
        event: Class<*>? = null,
        overrides: Map<String, String> = emptyMap(),
    ): Result<Manifest> = runCatching {
        SchemaIntrospector(javaClass.classLoader, overrides, WrittenModels()).complete(fragment(state, event))
    }

    /** What the snapshot's writer writes of [value], read back by its reader; the failure when it does not read. */
    private fun roundTrip(value: Any): Result<Any> = runCatching {
        StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(value), value.javaClass)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refused")
    fun `a state that reads a value of no default Wow's JSON leaves out should fail the generation`(
        name: String,
        state: Any,
        secretOf: (Any) -> Any?,
        site: String,
    ) {
        val refusal = complete(state.javaClass).exceptionOrNull()
        refusal.assert().describedAs(name).isInstanceOf(IllegalStateException::class.java)
        refusal!!.message.assert().contains(
            "States whose classes read a value Wow's JSON leaves out: shop.plan state (${state.javaClass.name}): $site",
            "whatever default the class gives it: a decide function on a state loaded from a snapshot reads the default",
            "a secret stays stored and is masked where it is read: mark it @Sensitive",
        )
        val back = roundTrip(state)
        (back.isFailure || secretOf(back.getOrThrow()) != secretOf(state)).assert()
            .describedAs("$name: the snapshot of $state reads back as $back")
            .isTrue()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("accepted")
    fun `a state whose snapshot reads back should build`(
        name: String,
        state: Any,
        secretOf: (Any) -> Any?,
        overrides: Map<String, String>,
    ) {
        complete(state.javaClass, overrides = overrides).exceptionOrNull().assert().describedAs(name).isNull()
        secretOf(roundTrip(state).getOrThrow()).assert().describedAs("$name: its snapshot reads back")
            .isEqualTo(secretOf(state))
    }

    @Test
    fun `an event whose Kotlin setters Jackson names apart should build, its values read back under their names`() {
        complete(Plain::class.java, KotlinSettersEvent::class.java).exceptionOrNull().assert().isNull()
        val event = KotlinSettersEvent("n").also {
            it.dept = Dept("x")
            it.isOpen = true
        }
        val back = roundTrip(event).getOrThrow() as KotlinSettersEvent
        (back.dept to back.isOpen).assert().isEqualTo(Dept("x") to true)
    }

    @Test
    fun `an event whose constructor property a written setter sets again should build`() {
        complete(Plain::class.java, InternalVar::class.java).exceptionOrNull().assert().isNull()
        complete(Plain::class.java, JvmNamedVar::class.java).exceptionOrNull().assert().isNull()
        (roundTrip(InternalVar("n", "r")).getOrThrow() as InternalVar).region.assert().isEqualTo("r")
    }

    @Test
    fun `an event that unwraps a value whose class writes nothing should fail the generation, as a state`() {
        complete(Plain::class.java, HoldsUnwrappedNothingWritten::class.java).exceptionOrNull()?.message.assert()
            .contains("Events whose classes read a value Wow's JSON leaves out", "pin, a setter of")
        complete(Plain::class.java, HoldsNestedUnwrappedNothingWritten::class.java).exceptionOrNull()?.message.assert()
            .contains(
                "Events whose classes read a value Wow's JSON leaves out",
                "pin, a setter of ${OnlyWriteOnlyBody::class.java.name}",
            )
    }

    @Test
    fun `an internal value's refusal should say it is written under another name`() {
        complete(InternalValue::class.java).exceptionOrNull()?.message.assert().contains(
            "region, a constructor parameter of ${InternalValue::class.java.name}",
            "an internal one, which Kotlin writes under a mangled name",
        )
        StateJson.mapper.writeValueAsString(InternalValue("n", "r")).assert().doesNotContain("\"region\"")
    }

    @Test
    fun `a dash-named state should fail the generation by its getter's name, before the values it reads`() {
        val refusal = complete(DashState::class.java).exceptionOrNull()
        refusal.assert().isInstanceOf(IllegalStateException::class.java)
        refusal!!.message.assert().startsWith("Kotlin properties named with a dash")
            .contains(
                "${DashState::class.java.name}#card-id (written as 'card')",
                "@get:JsonProperty(\"card-id\")",
            )
            .doesNotContain("States whose classes read a value Wow's JSON leaves out")
        roundTrip(DashState("k")).isFailure.assert().describedAs("its snapshot does not read back").isTrue()
    }

    /** State with `@JsonAnyGetter` + `@JsonAnySetter` beside a write-only `var` (#9180). */
    class AnyGetterWithWriteOnly {
        private val extra = linkedMapOf<String, Any?>()

        @JsonAnyGetter
        fun extras(): Map<String, Any?> = extra

        @JsonAnySetter
        fun put(key: String, value: Any?) {
            extra[key] = value
        }

        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var pin: String = "default"
    }

    /** State with `@JsonAnyGetter` beside a private constructor param, internal param, and setter-only member (#9180). */
    class AnyGetterWithMembers(
        val id: String = "i",
        private val secret: String = "s",
        internal val region: String = "r",
    ) {
        private var memo: String = ""
        private val extra = linkedMapOf<String, Any?>()

        fun setMemo(value: String) {
            memo = value
        }

        @JsonAnyGetter
        fun extras(): Map<String, Any?> = extra

        @JsonAnySetter
        fun put(key: String, value: Any?) {
            extra[key] = value
        }

        fun summary(): String = "$secret:$region:$memo"
    }

    /** State with `@JsonAnyGetter` + `@JsonAnySetter` and no unwritten properties: still accepted. */
    class AnyGetterClean(val id: String = "i") {
        private val extra = linkedMapOf<String, Any?>()

        @JsonAnyGetter
        fun extras(): Map<String, Any?> = extra

        @JsonAnySetter
        fun put(key: String, value: Any?) {
            extra[key] = value
        }
    }

    /** State with a forward `@JsonManagedReference` marked `WRITE_ONLY`: must NOT get the back-reference exemption (#9180). */
    class ForwardManagedChild(val name: String = "c") {
        @JsonBackReference
        var parent: ForwardManagedWriteOnly? = null
    }

    class ForwardManagedWriteOnly(val note: String = "n") {
        @JsonManagedReference
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var child: ForwardManagedChild? = null
    }

    /** State holding the same all-write-only Java class twice plus delegating/uninstantiable UnknownSerializer beans (#9180). */
    class HoldsJavaAllWriteOnly(
        val id: String = "i",
        val field: JavaAllWriteOnlyFixtures.WriteOnlyField = JavaAllWriteOnlyFixtures.WriteOnlyField(),
        val second: JavaAllWriteOnlyFixtures.WriteOnlyField = JavaAllWriteOnlyFixtures.WriteOnlyField(),
        val delegating: JavaAllWriteOnlyFixtures.DelegatingOnly = JavaAllWriteOnlyFixtures.DelegatingOnly("d"),
        val uninstantiable: JavaAllWriteOnlyFixtures.UninstantiableOnly = JavaAllWriteOnlyFixtures.UninstantiableOnly(
            "u"
        ),
    )

    class UnwrapsJavaAllWriteOnly(val id: String = "i") {
        @field:JsonUnwrapped
        var inner: JavaAllWriteOnlyFixtures.WriteOnlyField = JavaAllWriteOnlyFixtures.WriteOnlyField()
    }

    @Test
    fun `an object with @JsonAnyGetter is still checked for unwritten properties on states and events (#9180)`() {
        val models = WrittenModels()
        for (writer in listOf(UnwrittenReads.Writer.SNAPSHOT, UnwrittenReads.Writer.WOW_JSON)) {
            UnwrittenReads.problems("p", AnyGetterWithWriteOnly::class.java, writer, models)
                .map { it.what }
                .assert()
                .containsExactly("pin, a setter of ${AnyGetterWithWriteOnly::class.java.name}")

            UnwrittenReads.problems("p", AnyGetterWithMembers::class.java, writer, models)
                .map { it.what }
                .assert()
                .containsExactlyInAnyOrder(
                    "secret, a constructor parameter of ${AnyGetterWithMembers::class.java.name}",
                    "region, a constructor parameter of ${AnyGetterWithMembers::class.java.name}",
                    "memo, a setter of ${AnyGetterWithMembers::class.java.name}",
                )

            UnwrittenReads.problems("p", AnyGetterClean::class.java, writer, models).assert().isEmpty()
        }
        // Snapshot round trip confirms `pin` is lost even with @JsonAnyGetter.
        val original = AnyGetterWithWriteOnly().apply { pin = "9999" }
        val back = StateJson.mapper.readValue(
            StateJson.mapper.writeValueAsString(original),
            AnyGetterWithWriteOnly::class.java,
        )
        back.pin.assert().isEqualTo("default")
    }

    @Test
    fun `a Java class whose every property is write-only is checked even through UnknownSerializer (#9180)`() {
        val models = WrittenModels()
        val fieldType = JavaAllWriteOnlyFixtures.WriteOnlyField::class.java
        val setterType = JavaAllWriteOnlyFixtures.SetterOnly::class.java
        val anySetterType = JavaAllWriteOnlyFixtures.AnySetterOnly::class.java
        val creatorType = JavaAllWriteOnlyFixtures.CreatorOnly::class.java
        val backRefType = JavaAllWriteOnlyFixtures.BackReferenceOnly::class.java

        for (writer in listOf(UnwrittenReads.Writer.SNAPSHOT, UnwrittenReads.Writer.WOW_JSON)) {
            UnwrittenReads.problems("p", fieldType, writer, models).map { it.what }
                .assert().containsExactly("pin, a field of ${fieldType.name}")
            UnwrittenReads.problems("p", HoldsJavaAllWriteOnly::class.java, writer, models).map { it.what }
                .assert().containsExactly("field.pin, a field of ${fieldType.name}")
            UnwrittenReads.problems("p", UnwrapsJavaAllWriteOnly::class.java, writer, models).map { it.what }
                .assert().containsExactly("pin, a field of ${fieldType.name}")
            UnwrittenReads.problems("p", setterType, writer, models).map { it.what }
                .assert().containsExactly("pin, a setter of ${setterType.name}")
            UnwrittenReads.problems("p", anySetterType, writer, models).map { it.what }
                .assert().containsExactly("the entries the @JsonAnySetter of ${anySetterType.name} reads")
            UnwrittenReads.problems("p", creatorType, writer, models).map { it.what }
                .assert().containsExactly("pin, a constructor parameter of ${creatorType.name}")
        }
        // Back reference in an all-write-only Java class is still exempt on SNAPSHOT, refused on WOW_JSON.
        UnwrittenReads.problems("p", backRefType, UnwrittenReads.Writer.SNAPSHOT, models).assert().isEmpty()
        UnwrittenReads.problems("p", backRefType, UnwrittenReads.Writer.WOW_JSON, models).map { it.what }
            .assert().containsExactly("parent, a setter of ${backRefType.name}")

        // On COMMAND_BODY: CommandBodyJson writes a write-only field, so WriteOnlyField passes, while SetterOnly fails.
        UnwrittenReads.problems("p", fieldType, UnwrittenReads.Writer.COMMAND_BODY, models).assert().isEmpty()
        UnwrittenReads.problems("p", setterType, UnwrittenReads.Writer.COMMAND_BODY, models).map { it.what }
            .assert().containsExactly("pin, a setter of ${setterType.name}")

        // Even with schemaOverrides bypassing WrittenModelRefusals, Manifest completion still refuses it.
        val error = complete(
            fieldType,
            overrides = mapOf(fieldType.name to """{"type":"object"}"""),
        ).exceptionOrNull()
        error.assert().isInstanceOf(IllegalStateException::class.java)
        error!!.message.assert().contains("pin, a field of ${fieldType.name}")
    }

    @Test
    fun `a forward @JsonManagedReference marked write-only is refused on states and events (#9180)`() {
        val models = WrittenModels()
        for (writer in listOf(UnwrittenReads.Writer.SNAPSHOT, UnwrittenReads.Writer.WOW_JSON)) {
            UnwrittenReads.problems("p", ForwardManagedWriteOnly::class.java, writer, models)
                .map { it.what }
                .assert()
                .containsExactly("child, a field of ${ForwardManagedWriteOnly::class.java.name}")
        }
        // Control: @JsonBackReference on Child is still accepted on SNAPSHOT.
        UnwrittenReads.problems("p", Parent::class.java, UnwrittenReads.Writer.SNAPSHOT, models).assert().isEmpty()
    }

    @Test
    fun `an unwrapped type also held directly is checked once without looping`() {
        val error = complete(HoldsUnwrappedAndDirect::class.java).exceptionOrNull()
        error.assert().isInstanceOf(IllegalStateException::class.java)
        error!!.message.assert().contains(
            "States whose classes read a value Wow's JSON leaves out",
            "direct.pin, a setter of ${OnlyWriteOnlyBody::class.java.name}",
        )
    }

    companion object {
        private val writeOnly = WriteOnlyState("n", "s")

        private fun codeOf(state: Any) =
            state.javaClass.getDeclaredField("code").apply { isAccessible = true }

        private fun row(state: Any, site: String, secretOf: (Any) -> Any?): Arguments =
            Arguments.of(state.javaClass.simpleName, state, secretOf, site)

        @JvmStatic
        fun refused(): List<Arguments> = ofNoDefault() + defaulted()

        /** The rows of a value its class gives no default of: it fails to read, or reads back `null` (#9078). */
        private fun ofNoDefault(): List<Arguments> = listOf(
            row(writeOnly, "secret, a constructor parameter of ${WriteOnlyState::class.java.name}") {
                (it as WriteOnlyState).secret
            },
            row(
                NullableWriteOnly("n", "s"),
                "secret, a constructor parameter of ${NullableWriteOnly::class.java.name}"
            ) {
                (it as NullableWriteOnly).secret
            },
            row(PrivateValue("n", "s"), "secret, a constructor parameter of ${PrivateValue::class.java.name}") {
                (it as PrivateValue).secretOf()
            },
            row(
                HoldsWriteOnly("n", writeOnly),
                "inner.secret, a constructor parameter of ${WriteOnlyState::class.java.name}"
            ) {
                (it as HoldsWriteOnly).inner.secret
            },
            row(
                ListsWriteOnly("n", listOf(writeOnly)),
                "items[].secret, a constructor parameter of ${WriteOnlyState::class.java.name}",
            ) { (it as ListsWriteOnly).items.single().secret },
            row(
                JavaWriteOnlySites.OnCreator("k", "s"),
                "pin, a constructor parameter of ${JavaWriteOnlySites.OnCreator::class.java.name}",
            ) { (it as JavaWriteOnlySites.OnCreator).pin },
            row(HoldsUnwrapped("n"), "secret, a constructor parameter of ${UnwrappedWriteOnly::class.java.name}") {
                (it as HoldsUnwrapped).inner.secret
            },
            row(BuiltState("n", "s"), "secret, a property of its builder ${BuiltState.Builder::class.java.name}") {
                (it as BuiltState).secret
            },
        )

        /** The rows main took, a value its class keeps a default of, or what it does not look into (#9143). */
        private fun defaulted(): List<Arguments> = listOf(
            row(
                Vault().also {
                    it.opened = true
                    it.pin = "1234"
                },
                "pin, a setter of ${Vault::class.java.name}",
            ) { (it as Vault).pin },
            row(
                DefaultedWriteOnly("n", "s"),
                "secret, a constructor parameter of ${DefaultedWriteOnly::class.java.name}",
            ) { (it as DefaultedWriteOnly).secret },
            row(
                NullDefaultedWriteOnly("n", "s"),
                "secret, a constructor parameter of ${NullDefaultedWriteOnly::class.java.name}",
            ) { (it as NullDefaultedWriteOnly).secret },
            row(WriteOnlyVar("n").also { it.secret = "s" }, "secret, a setter of ${WriteOnlyVar::class.java.name}") {
                (it as WriteOnlyVar).secret
            },
            row(
                HoldsUnwrappedDefaulted("n").also { it.inner = UnwrappedDefaulted(secret = "s") },
                "secret, a constructor parameter of ${UnwrappedDefaulted::class.java.name}",
            ) { (it as HoldsUnwrappedDefaulted).inner.secret },
            row(
                PrivateDefaulted("n", "s"),
                "secret, a constructor parameter of ${PrivateDefaulted::class.java.name}",
            ) { (it as PrivateDefaulted).secretOf() },
            row(InternalValue("n", "s"), "region, a constructor parameter of ${InternalValue::class.java.name}") {
                (it as InternalValue).region
            },
            row(SetterOnly("n").also { it.setSecret("s") }, "secret, a setter of ${SetterOnly::class.java.name}") {
                (it as SetterOnly).secretOf()
            },
            row(AllWriteOnly("s"), "pin, a constructor parameter of ${AllWriteOnly::class.java.name}") {
                (it as AllWriteOnly).pin
            },
            row(
                HoldsAllWriteOnly("n", AllWriteOnly("s")),
                "inner.pin, a constructor parameter of ${AllWriteOnly::class.java.name}",
            ) { (it as HoldsAllWriteOnly).inner.pin },
            row(
                HoldsUnwrappedNothingWritten("n").also { it.body.pin = "s" },
                "pin, a setter of ${OnlyWriteOnlyBody::class.java.name}",
            ) { (it as HoldsUnwrappedNothingWritten).body.pin },
            row(
                HoldsNestedUnwrappedNothingWritten("n").also { it.mid.body.pin = "s" },
                "pin, a setter of ${OnlyWriteOnlyBody::class.java.name}",
            ) { (it as HoldsNestedUnwrappedNothingWritten).mid.body.pin },
            row(
                OnlyWriteOnlyField().also { codeOf(it).set(it, "s") },
                "code, a field of ${OnlyWriteOnlyField::class.java.name}",
            ) { codeOf(it).get(it) },
            row(
                AnySetterState("n").also { it.put("k", "v") },
                "the entries the @JsonAnySetter of ${AnySetterState::class.java.name} reads",
            ) { (it as AnySetterState).entriesOf() },
        )

        private fun accepted(
            state: Any,
            overrides: Map<String, String> = emptyMap(),
            secretOf: (Any) -> Any?,
        ): Arguments = Arguments.of(state.javaClass.simpleName, state, secretOf, overrides)

        @JvmStatic
        fun accepted(): List<Arguments> = listOf(
            accepted(Plain("n", "s")) { (it as Plain).secret },
            accepted(ValueClassVar("n").also { it.dept = Dept("x") }) { (it as ValueClassVar).dept },
            accepted(IsBooleanVar("n").also { it.isOpen = true }) { (it as IsBooleanVar).isOpen },
            accepted(InternalVar("n", "r")) { (it as InternalVar).region },
            accepted(JvmNamedVar("n", "p")) { (it as JvmNamedVar).pin },
            accepted(IgnoredComputed("n")) { (it as IgnoredComputed).shout },
            // A managed reference builds only under a declared schema; the back reference is still walked.
            accepted(
                Parent("n").also { parent -> parent.child = Child("c").also { it.parent = parent } },
                overrides = mapOf(Parent::class.java.name to """{"type":"object"}"""),
            ) { state -> (state as Parent).child?.parent === state },
        )
    }
}
