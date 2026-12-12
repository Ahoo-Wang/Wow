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

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder

/**
 * A state's class reads only what Wow's JSON writes of it, the writer of its snapshot, of the state a node shares and of
 * a state event's state (#9078): a value it reads with no default of its own, which Wow's JSON leaves out, fails the
 * generation, as on an event; one its class gives a default of is kept by the class and builds (see #9143). Each row
 * holds the build's answer to the snapshot's own round trip: a refused state's value does not come back, an accepted
 * state reads back.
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

    /** A write-only creator parameter with a default: the class gives it back (see #9143). */
    data class DefaultedWriteOnly(
        val note: String,
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String = "default",
    )

    data class NullDefaultedWriteOnly(
        val note: String,
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String? = null,
    )

    class WriteOnlyVar(val note: String) {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var secret: String = "default"
    }

    data class Plain(val note: String, val secret: String)

    data class UnwrappedWriteOnly(
        val shown: String = "",
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String,
    )

    /** A value written in its owner's place (`@JsonUnwrapped`) whose class reads a write-only value of no default. */
    class HoldsUnwrapped(val note: String) {
        @JsonUnwrapped
        var inner: UnwrappedWriteOnly = UnwrappedWriteOnly(secret = "s")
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
    }

    /**
     * A dash-named Kotlin property: Wow's JSON writes it as `card`, by its getter's name cut at the dash, and reads
     * `card-id`, so its snapshot does not read back. Refused by the check of its own cause, the getter's name, which
     * runs before this one ([DashNamedProperties]).
     */
    @Suppress("ConstructorParameterNaming")
    data class DashState(val `card-id`: String)

    private fun fragment(state: Class<*>) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(AggregateManifest("plan", state = StateManifest(schemaRef(state.name)))),
            ),
        ),
    )

    private fun complete(state: Class<*>): Result<Manifest> =
        runCatching { SchemaIntrospector(javaClass.classLoader, models = WrittenModels()).complete(fragment(state)) }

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
            "the snapshot is never used and every load replays the log, and a handler of the state event fails",
        ).doesNotContain("@JsonAnySetter")
        val back = roundTrip(state)
        (back.isFailure || secretOf(back.getOrThrow()) != secretOf(state)).assert()
            .describedAs("$name: the snapshot of $state reads back as $back")
            .isTrue()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("accepted")
    fun `a state whose snapshot reads back should build`(name: String, state: Any) {
        complete(state.javaClass).exceptionOrNull().assert().describedAs(name).isNull()
        roundTrip(state).exceptionOrNull().assert().describedAs("$name: its snapshot reads back").isNull()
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

    companion object {
        private val writeOnly = WriteOnlyState("n", "s")

        private fun row(state: Any, site: String, secretOf: (Any) -> Any?): Arguments =
            Arguments.of(state.javaClass.simpleName, state, secretOf, site)

        @JvmStatic
        fun refused(): List<Arguments> = listOf(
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

        @JvmStatic
        fun accepted(): List<Arguments> = listOf(
            DefaultedWriteOnly("n", "s"),
            NullDefaultedWriteOnly("n", "s"),
            WriteOnlyVar("n").also { it.secret = "s" },
            Plain("n", "s"),
            HoldsUnwrappedDefaulted("n"),
            AnySetterState("n").also { it.put("k", "v") },
        ).map { Arguments.of(it.javaClass.simpleName, it) }
    }
}
