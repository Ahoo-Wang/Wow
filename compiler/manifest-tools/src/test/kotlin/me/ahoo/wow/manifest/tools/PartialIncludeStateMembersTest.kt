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

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers.Why
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.Optional

/**
 * A state's `var` omitted for some values by `@JsonInclude(NON_NULL / NON_ABSENT / NON_EMPTY / NON_DEFAULT)` or
 * skipped/replaced on `null` by `@JsonSetter(nulls = SKIP / AS_EMPTY)` (#9212): refused when a snapshot round trip
 * replaces an assignable value with the class's construction default or empty value, and accepted when every
 * assignable value survives the snapshot round trip.
 */
class PartialIncludeStateMembersTest {
    /** The issue's state: `NON_NULL` omits `null`, and snapshot load restores `"WELCOME"`. */
    class Greeting {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"
    }

    /** Constructor `var` with `NON_NULL` and a non-null default. */
    class CtorGreeting(
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME",
    )

    /** Class-level `NON_NULL` on a state with a non-null default and a harmless null default. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    class ClassLevelNonNull(val id: String) {
        var banner: String? = "WELCOME"
        var note: String? = null
    }

    /** `NON_EMPTY` with non-empty default string, list, or nullable empty string. */
    class NonEmptyString {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var banner: String = "WELCOME"
    }

    class NonEmptyList {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var tags: List<String> = listOf("default")
    }

    class NonEmptyNullableEmpty {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var banner: String? = ""
    }

    /** `NON_DEFAULT` on a property whose construction value is non-zero. */
    class NonDefaultInt {
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var retries: Int = 3
    }

    /** `NON_ABSENT` on an `Optional` whose construction value is present. */
    class NonAbsentOptional {
        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var nickname: Optional<String> = Optional.of("guest")
    }

    /** `@JsonSetter(nulls = SKIP)` skips `null`, keeping `"WELCOME"`. */
    class SkipNullDefault {
        @JsonSetter(nulls = Nulls.SKIP)
        var banner: String? = "WELCOME"
    }

    /** `@JsonSetter(nulls = AS_EMPTY)` turns `null` into `""`, losing `null`. */
    class AsEmptyNullable {
        @JsonSetter(nulls = Nulls.AS_EMPTY)
        var banner: String? = null
    }

    /** Nested object inside a state holding a `NON_NULL` var with non-null default. */
    class HoldsGreeting(val id: String) {
        var greeting: Greeting = Greeting()
    }

    /** Sibling `lateinit var` does not break probing of the `NON_NULL` var. */
    class LateinitSibling {
        lateinit var label: String

        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"
    }

    /** Harmless: `NON_NULL` with `null` construction default. */
    class HarmlessNonNull {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = null
    }

    /** Harmless: `NON_NULL` on a non-nullable Kotlin `String` (cannot hold `null`). */
    class HarmlessNonNullOnNonNullable {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String = "WELCOME"
    }

    /** Harmless: `NON_EMPTY` with non-nullable `""` and `emptyList()` defaults. */
    class HarmlessNonEmpty(val id: String) {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var banner: String = ""

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var tags: List<String> = emptyList()
    }

    /** Harmless: `NON_DEFAULT` with `0` default. */
    class HarmlessNonDefault {
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var retries: Int = 0
    }

    /** Harmless: `NON_ABSENT` with `Optional.empty()` default. */
    class HarmlessNonAbsent {
        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var nickname: Optional<String> = Optional.empty()
    }

    /** Harmless: `Nulls.SKIP` with `null` default, and `Nulls.SKIP`/`AS_EMPTY` on non-nullable Kotlin `String`. */
    class HarmlessNulls {
        @JsonSetter(nulls = Nulls.SKIP)
        var maybe: String? = null

        @JsonSetter(nulls = Nulls.SKIP)
        var requiredSkip: String = "WELCOME"

        @JsonSetter(nulls = Nulls.AS_EMPTY)
        var requiredEmpty: String = "WELCOME"
    }

    private fun fragment(state: Class<*>) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(AggregateManifest("plan", state = StateManifest(schemaRef(state.name)))),
            ),
        ),
    )

    private fun complete(state: Class<*>): Result<Manifest> = runCatching {
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels()).complete(fragment(state))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refused")
    fun `a state var whose omitted or skipped value does not survive a snapshot round trip should be refused`(
        name: String,
        state: Any,
        valueOf: (Any) -> Any?,
        expectedSite: String,
    ) {
        val written = StateJson.mapper.writeValueAsString(state)
        val back = StateJson.mapper.readValue(written, state.javaClass)
        valueOf(back).assert().describedAs("$name: snapshot loses assigned value ($written)")
            .isNotEqualTo(valueOf(state))

        val refusal = complete(state.javaClass).exceptionOrNull()
        refusal.assert().describedAs(name).isInstanceOf(IllegalStateException::class.java)
        refusal!!.message.assert().contains(
            "States whose classes hold a value a sourcing function can assign that Wow's JSON does not write and " +
                "read back: shop.plan state (${state.javaClass.name}): $expectedSite",
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("accepted")
    fun `a state var whose omitted or skipped values all survive a snapshot round trip should build`(
        name: String,
        state: Any,
        valueOf: (Any) -> Any?,
    ) {
        val written = StateJson.mapper.writeValueAsString(state)
        val back = StateJson.mapper.readValue(written, state.javaClass)
        valueOf(back).assert().describedAs("$name: snapshot preserves assigned value ($written)")
            .isEqualTo(valueOf(state))

        complete(state.javaClass).exceptionOrNull().assert().describedAs(name).isNull()
    }

    companion object {
        private fun refusedRow(
            state: Any,
            member: String,
            why: Why,
            owner: Class<*> = state.javaClass,
            valueOf: (Any) -> Any?,
        ) = Arguments.of(state.javaClass.simpleName, state, valueOf, "${owner.name}#$member (${why.text})")

        private fun acceptedRow(state: Any, valueOf: (Any) -> Any?) =
            Arguments.of(state.javaClass.simpleName, state, valueOf)

        @JvmStatic
        fun refused(): List<Arguments> = listOf(
            refusedRow(Greeting().also { it.banner = null }, "banner", Why.PARTIAL_INCLUDE) {
                (it as Greeting).banner
            },
            refusedRow(CtorGreeting(null), "banner", Why.PARTIAL_INCLUDE) {
                (it as CtorGreeting).banner
            },
            refusedRow(ClassLevelNonNull("i").also { it.banner = null }, "banner", Why.PARTIAL_INCLUDE) {
                (it as ClassLevelNonNull).banner
            },
            refusedRow(NonEmptyString().also { it.banner = "" }, "banner", Why.PARTIAL_INCLUDE) {
                (it as NonEmptyString).banner
            },
            refusedRow(NonEmptyList().also { it.tags = emptyList() }, "tags", Why.PARTIAL_INCLUDE) {
                (it as NonEmptyList).tags
            },
            refusedRow(NonEmptyNullableEmpty().also { it.banner = null }, "banner", Why.PARTIAL_INCLUDE) {
                (it as NonEmptyNullableEmpty).banner
            },
            refusedRow(NonDefaultInt().also { it.retries = 0 }, "retries", Why.PARTIAL_INCLUDE) {
                (it as NonDefaultInt).retries
            },
            refusedRow(NonAbsentOptional().also { it.nickname = Optional.empty() }, "nickname", Why.PARTIAL_INCLUDE) {
                (it as NonAbsentOptional).nickname
            },
            refusedRow(SkipNullDefault().also { it.banner = null }, "banner", Why.NULLS_HANDLING) {
                (it as SkipNullDefault).banner
            },
            refusedRow(AsEmptyNullable().also { it.banner = null }, "banner", Why.NULLS_HANDLING) {
                (it as AsEmptyNullable).banner
            },
            refusedRow(
                HoldsGreeting("i").also { it.greeting.banner = null },
                "banner",
                Why.PARTIAL_INCLUDE,
                Greeting::class.java,
            ) { (it as HoldsGreeting).greeting.banner },
            refusedRow(
                LateinitSibling().also {
                    it.label = "ok"
                    it.banner = null
                },
                "banner",
                Why.PARTIAL_INCLUDE,
            ) { (it as LateinitSibling).banner },
            refusedRow(
                JavaPartialIncludeState.NonNullWithDefault().also { it.banner = null },
                "banner",
                Why.PARTIAL_INCLUDE,
            ) { (it as JavaPartialIncludeState.NonNullWithDefault).banner },
            refusedRow(
                JavaPartialIncludeState.SkipNullWithDefault().also { it.banner = null },
                "banner",
                Why.NULLS_HANDLING,
            ) { (it as JavaPartialIncludeState.SkipNullWithDefault).banner },
        )

        @JvmStatic
        fun accepted(): List<Arguments> = listOf(
            acceptedRow(HarmlessNonNull().also { it.banner = null }) { (it as HarmlessNonNull).banner },
            acceptedRow(HarmlessNonNullOnNonNullable().also { it.banner = "HI" }) {
                (it as HarmlessNonNullOnNonNullable).banner
            },
            acceptedRow(
                HarmlessNonEmpty("i").also {
                    it.banner = ""
                    it.tags = emptyList()
                },
            ) { (it as HarmlessNonEmpty).let { s -> s.banner to s.tags } },
            acceptedRow(HarmlessNonDefault().also { it.retries = 0 }) { (it as HarmlessNonDefault).retries },
            acceptedRow(HarmlessNonAbsent().also { it.nickname = Optional.empty() }) {
                (it as HarmlessNonAbsent).nickname
            },
            acceptedRow(
                HarmlessNulls().also {
                    it.maybe = null
                    it.requiredSkip = "HI"
                    it.requiredEmpty = "HI"
                },
            ) { (it as HarmlessNulls).let { s -> Triple(s.maybe, s.requiredSkip, s.requiredEmpty) } },
            acceptedRow(JavaPartialIncludeState.NonNullWithNullDefault().also { it.banner = null }) {
                (it as JavaPartialIncludeState.NonNullWithNullDefault).banner
            },
        )
    }
}
