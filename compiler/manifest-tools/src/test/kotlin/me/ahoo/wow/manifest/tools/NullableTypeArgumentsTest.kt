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

import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.ValueClassPayloads.ANY_OBJECT
import me.ahoo.wow.manifest.tools.ValueClassPayloads.outcomeOf
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.WrittenModelRefusals
import org.junit.jupiter.api.Test
import java.util.Optional

class NtHome(val street: String, val zip: String)

/** An unwrapped member of a type parameter, which each use of the class gives its type. */
open class NtBase<T>(val sku: String, @get:JsonUnwrapped val value: T)

/** One a subclass gives a type that may be null, itself or through a class between. */
class NtSub(sku: String, value: NtHome?) : NtBase<NtHome?>(sku, value)

open class NtMiddle<U>(sku: String, value: U) : NtBase<U>(sku, value)

class NtSubDeep(sku: String, value: NtHome?) : NtMiddle<NtHome?>(sku, value)

/** One the class that holds it gives such a type, at each place a type argument stands. */
class NtShown(val held: NtBase<NtHome?>)

class NtListed(val all: List<NtBase<NtHome?>>)

class NtMapped(val all: Map<String, NtBase<NtHome?>>)

class NtOptional(val held: Optional<NtBase<NtHome?>>)

class NtBox<T>(val content: T)

class NtNested(val box: NtBox<NtBase<NtHome?>>)

/** One that hands on its own type parameter. */
class NtPassing<U>(val held: NtBase<U>)

class NtPassed(val passing: NtPassing<NtHome?>)

@JvmInline
value class NtWrapped(val held: NtBase<NtHome?>)

class NtInValueClass(val wrapped: NtWrapped)

class NtEntries(val id: String) : WvEntries<NtBase<NtHome?>>()

/** The same uses, given a type that is never null. */
class NtSubOk(sku: String, value: NtHome) : NtBase<NtHome>(sku, value)

class NtSubDeepOk(sku: String, value: NtHome) : NtMiddle<NtHome>(sku, value)

class NtShownOk(val held: NtBase<NtHome>)

class NtListedOk(val all: List<NtBase<NtHome>>)

class NtMappedOk(val all: Map<String, NtBase<NtHome>>)

class NtNestedOk(val box: NtBox<NtBase<NtHome>>)

class NtPassedOk(val passing: NtPassing<NtHome>)

@JvmInline
value class NtWrappedOk(val held: NtBase<NtHome>)

class NtInValueClassOk(val wrapped: NtWrappedOk)

/** A value that may be null, of a class whose own member may not. */
class NtHeldNullableOk(val held: NtBase<NtHome>?)

/** Both uses of the one JVM type, in either order. */
class NtBoth(val maybe: NtBase<NtHome?>, val sure: NtBase<NtHome>)

class NtBothTurned(val first: NtBase<NtHome>, val second: NtBase<NtHome?>)

/** A member that is never null, whatever its type parameter is given. */
open class NtDefinite<T>(val sku: String, @get:JsonUnwrapped val value: T & Any)

class NtDefiniteSub(sku: String, value: NtHome) : NtDefinite<NtHome?>(sku, value)

class NtDefiniteHeld(val held: NtDefinite<NtHome?>)

/**
 * An unwrapped member of a type parameter may be null where the type argument it is given may be (#10549): refused in a
 * state, an event and a command as one declared so is (#10409), whatever schema is declared, and let through where the
 * argument is never null. The JVM has one type for both, so the walk keeps the two apart.
 */
class NullableTypeArgumentsTest {
    private val stored = listOf(ValueClassPayload.STATE, ValueClassPayload.EVENT, ValueClassPayload.COMMAND)

    private fun assertRefused(type: Class<*>, path: String) {
        listOf(emptyMap<String, String>(), mapOf(type.name to ANY_OBJECT), mapOf(NtBase::class.java.name to ANY_OBJECT))
            .forEach { overrides ->
                stored.forEach { payload ->
                    outcomeOf(type, payload, overrides).assert()
                        .describedAs("${type.simpleName} as $payload, ${overrides.keys} declared").isNotNull()
                        .contains("Unwrapped members that may be null")
                        .contains("${type.name}$path.value (${NtBase::class.java.name}#value)")
                }
            }
    }

    @Test
    fun `a superclass's type argument that may be null is refused`() {
        assertRefused(NtSub::class.java, "")
        assertRefused(NtSubDeep::class.java, "")
        assertRefused(JavaNtSub::class.java, "")
    }

    @Test
    fun `a holder's type argument that may be null is refused at each place it stands`() {
        assertRefused(NtShown::class.java, ".held")
        assertRefused(NtListed::class.java, ".all[]")
        assertRefused(NtMapped::class.java, ".all{}")
        assertRefused(NtOptional::class.java, ".held")
        assertRefused(NtNested::class.java, ".box.content")
        assertRefused(NtPassed::class.java, ".passing.held")
        assertRefused(NtInValueClass::class.java, ".wrapped")
        assertRefused(NtEntries::class.java, "{}")
    }

    @Test
    fun `a type argument that is never null builds in each payload`() {
        listOf(
            NtSubOk::class.java,
            NtSubDeepOk::class.java,
            NtShownOk::class.java,
            NtListedOk::class.java,
            NtMappedOk::class.java,
            NtNestedOk::class.java,
            NtPassedOk::class.java,
            NtInValueClassOk::class.java,
            NtHeldNullableOk::class.java,
        ).forEach { type ->
            (stored + ValueClassPayload.RESPONSE).forEach { payload ->
                outcomeOf(type, payload).assert().describedAs("${type.simpleName} as $payload").isNull()
            }
        }
    }

    @Test
    fun `a member that is never null whatever its type parameter is given is not refused`() {
        stored.forEach { payload ->
            outcomeOf(NtDefiniteSub::class.java, payload).assert().describedAs("NtDefiniteSub as $payload").isNull()
        }
        val unwrapped = WrittenModel.of(NtDefiniteHeld::class.java).objects
            .single { it.type.rawClass == NtDefinite::class.java }
            .property("value")?.unwrapped
        checkNotNull(unwrapped).mayHoldNull.assert().isFalse()
        WrittenModelRefusals.requireSupported(
            all = listOf(NtDefiniteHeld::class.java),
            statesAndEvents = listOf(NtDefiniteHeld::class.java),
            commands = listOf(NtDefiniteHeld::class.java),
            declared = emptySet(),
            models = WrittenModels(),
        )
    }

    @Test
    fun `a service route's response, which nothing reads back, is not refused for nullable unwrapped arguments`() {
        outcomeOf(NtSub::class.java, ValueClassPayload.RESPONSE).assert().describedAs("NtSub response").isNull()
        // Victools' UnwrappedMembers still rejects generic NtBase<NtHome?> schemas until P5 replaces it; verify the
        // round-trip refusal itself exempts responses (#10549).
        listOf(NtSub::class.java, NtShown::class.java, NtBoth::class.java).forEach { type ->
            WrittenModelRefusals.requireSupported(
                all = listOf(type),
                statesAndEvents = emptyList(),
                commands = emptyList(),
                declared = emptySet(),
                models = WrittenModels(),
                responses = listOf(type),
            )
        }
    }

    @Test
    fun `two uses of one JVM type in one payload are told apart, whichever is walked first`() {
        assertRefused(NtBoth::class.java, ".maybe")
        assertRefused(NtBothTurned::class.java, ".second")
        stored.forEach { payload ->
            outcomeOf(NtBoth::class.java, payload).assert().isNotNull().doesNotContain(".sure.")
            outcomeOf(NtBothTurned::class.java, payload).assert().isNotNull().doesNotContain(".first.")
        }
    }

    @Test
    fun `the model keeps an object of each use, and what the class itself says of its member (#10549)`() {
        listOf(NtBoth::class.java, NtBothTurned::class.java).forEach { type ->
            WrittenModel.of(type).objects.filter { it.type.rawClass == NtBase::class.java }
                .map { checkNotNull(it.property("value")?.unwrapped) }
                .map { it.takesNull to it.mayHoldNull }.assert().describedAs(type.simpleName)
                .containsExactlyInAnyOrder(false to false, false to true)
        }
    }
}
