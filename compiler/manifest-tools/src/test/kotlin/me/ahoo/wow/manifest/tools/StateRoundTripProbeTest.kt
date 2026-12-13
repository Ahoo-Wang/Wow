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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.WrittenNode.NullHandling
import me.ahoo.wow.manifest.tools.WrittenNode.Suppressed
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.util.Optional
import java.util.OptionalDouble
import java.util.OptionalInt
import java.util.OptionalLong
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.jvm.javaField

/**
 * Direct behavioral specs for [StateRoundTripProbe]: every absent, empty, and default candidate type, null handling
 * fallback, array and atomic equality, Kotlin/Java instantiation fallbacks, sample generation, and lateinit handling.
 */
class StateRoundTripProbeTest {
    enum class Mode { FAST, SLOW }

    enum class EmptyEnum

    interface Uninstantiable

    abstract class AbstractState {
        var banner: String? = "WELCOME"
    }

    class ChildBean(val label: String)

    class AbsentCandidates {
        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var optInt: OptionalInt = OptionalInt.of(7)

        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var optLong: OptionalLong = OptionalLong.of(7L)

        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var optDouble: OptionalDouble = OptionalDouble.of(2.5)

        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var atomicRef: AtomicReference<String?> = AtomicReference("init")

        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var harmlessAtomic: AtomicReference<String?> = AtomicReference(null)

        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var nullableOpt: Optional<String>? = Optional.of("x")

        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var plainNullable: String? = "x"
    }

    class EmptyCandidates {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var mutList: MutableList<String> = mutableListOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var coll: Collection<String> = listOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var iter: Iterable<String> = listOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var setVal: Set<String> = setOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var mutSet: MutableSet<String> = linkedSetOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var mapVal: Map<String, String> = mapOf("k" to "v")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var mutMap: MutableMap<String, String> = linkedMapOf("k" to "v")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var arr: Array<String> = arrayOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var harmlessArr: Array<String> = emptyArray()

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var intNullable: Int? = 5

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var optNonEmpty: Optional<String> = Optional.of("x")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var nullDefaultString: String? = null
    }

    class DefaultCandidates {
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var flag: Boolean = true

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableFlag: Boolean? = true

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var byteVal: Byte = 2

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableByte: Byte? = 2

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var shortVal: Short = 2

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableShort: Short? = 2

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var longVal: Long = 2L

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableLong: Long? = 2L

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var floatVal: Float = 1.5f

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableFloat: Float? = 1.5f

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var doubleVal: Double = 1.5

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableDouble: Double? = 1.5

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var charVal: Char = 'x'

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableChar: Char? = 'x'

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var strDefault: String = "init"

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var bigInt: BigInteger = BigInteger.TEN

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var bigDec: BigDecimal = BigDecimal.TEN

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var dur: Duration = Duration.ofSeconds(5)

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableInt: Int? = 5

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var uuidVal: UUID = UUID(1L, 2L)
    }

    class RichCtorState(
        val id: String,
        val mode: Mode,
        val tags: List<String>,
        val child: ChildBean,
        val nullableMissing: Uninstantiable?,
        val opt: String = "opt",
    ) {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"
    }

    class UninstantiableRequiredCtor(val missing: Uninstantiable) {
        @JsonSetter(nulls = Nulls.AS_EMPTY)
        var banner: String? = "WELCOME"
    }

    class EmptyEnumRequiredCtor(val empty: EmptyEnum) {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"
    }

    class SelfRequiredCtor(val self: SelfRequiredCtor) {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"
    }

    class GenericRequiredCtor<T>(val item: T) {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"
    }

    class SecondaryOnlyState {
        val id: String

        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"

        constructor(id: String) {
            this.id = id
        }
    }

    class MixedLateinitState {
        lateinit var already: String
        lateinit var uninit: String

        @JsonIgnore
        lateinit var uninitMissing: Uninstantiable

        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"

        init {
            if (true) already = "preset"
        }
    }

    class CreatorNullHandlingState(
        @param:JsonSetter(nulls = Nulls.SKIP)
        var skipped: String? = "WELCOME",
        @param:JsonSetter(nulls = Nulls.AS_EMPTY)
        var emptied: String? = null,
    )

    private inline fun <reified T : Any> slot(property: KMutableProperty1<T, *>): StateRoundTripProbe.Slot =
        StateRoundTripProbe.kotlinSlot(T::class.java, property, property.javaField!!)

    @Test
    fun `absent candidates detect Optional primitives, AtomicReference, nullable Optional, and plain nullable`() {
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::optInt), Suppressed.ABSENT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::optLong), Suppressed.ABSENT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::optDouble), Suppressed.ABSENT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::atomicRef), Suppressed.ABSENT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(
            slot(AbsentCandidates::harmlessAtomic),
            Suppressed.ABSENT
        ).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::nullableOpt), Suppressed.ABSENT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::plainNullable), Suppressed.ABSENT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::plainNullable), Suppressed.NEVER).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::plainNullable), Suppressed.CUSTOM).assert().isFalse()
    }

    @Test
    fun `empty candidates detect lists, collections, iterables, sets, maps, arrays, and nullables`() {
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::mutList), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::coll), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::iter), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::setVal), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::mutSet), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::mapVal), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::mutMap), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::arr), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::harmlessArr), Suppressed.EMPTY).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::intNullable), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::optNonEmpty), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(
            slot(EmptyCandidates::nullDefaultString),
            Suppressed.EMPTY
        ).assert().isTrue()
    }

    @Test
    fun `default candidates detect all primitive, BigInteger, BigDecimal, Duration, and nullable defaults`() {
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::flag), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::nullableFlag), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::byteVal), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::nullableByte), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::shortVal), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(
            slot(DefaultCandidates::nullableShort),
            Suppressed.DEFAULT
        ).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::longVal), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::nullableLong), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::floatVal), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(
            slot(DefaultCandidates::nullableFloat),
            Suppressed.DEFAULT
        ).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::doubleVal), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(
            slot(DefaultCandidates::nullableDouble),
            Suppressed.DEFAULT
        ).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::charVal), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::nullableChar), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::strDefault), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::bigInt), Suppressed.DEFAULT).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::bigDec), Suppressed.DEFAULT).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::dur), Suppressed.DEFAULT).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::nullableInt), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::uuidVal), Suppressed.DEFAULT).assert().isFalse()
    }

    @Test
    fun `instantiation covers rich Kotlin ctors, Java private no-arg fallback, lateinit, and uninstantiable types`() {
        StateRoundTripProbe.losesSuppressed(slot(RichCtorState::banner), Suppressed.NULL).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(MixedLateinitState::banner), Suppressed.NULL).assert().isTrue()

        val javaBanner = JavaPartialIncludeState.PrivateNoArgWithCreator::class.java.getDeclaredField("banner")
        val javaSlot = StateRoundTripProbe.javaSlot(
            JavaPartialIncludeState.PrivateNoArgWithCreator::class.java,
            javaBanner
        )
        StateRoundTripProbe.losesSuppressed(javaSlot, Suppressed.NULL).assert().isTrue()

        StateRoundTripProbe.losesSuppressed(slot(AbstractState::banner), Suppressed.NULL).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(
            StateRoundTripProbe.Slot(Uninstantiable::class.java, String::class.java, true, { null }, { _, _ -> }),
            Suppressed.NULL,
        ).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(
            StateRoundTripProbe.Slot(Mode::class.java, String::class.java, true, { null }, { _, _ -> }),
            Suppressed.NULL,
        ).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(SecondaryOnlyState::banner), Suppressed.NULL).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(EmptyEnumRequiredCtor::banner), Suppressed.NULL).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(SelfRequiredCtor::banner), Suppressed.NULL).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(GenericRequiredCtor<String>::banner), Suppressed.NULL)
            .assert().isFalse()
        StateRoundTripProbe.losesSuppressed(
            slot(UninstantiableRequiredCtor::banner),
            Suppressed.NULL
        ).assert().isFalse()

        val uninstSlot = slot(UninstantiableRequiredCtor::banner)
        StateRoundTripProbe.losesNull(uninstSlot, NullHandling.SET).assert().isFalse()
        StateRoundTripProbe.losesNull(uninstSlot, NullHandling.SKIP).assert().isFalse()
        StateRoundTripProbe.losesNull(uninstSlot, NullHandling.AS_EMPTY).assert().isTrue()
    }

    @Test
    fun `creator parameter null handling is modelled as SKIP or AS_EMPTY`() {
        val model = WrittenModel.of(CreatorNullHandlingState::class.java)
        val obj = model.objectOf(model.root)!!
        obj.property("skipped")!!.nullHandling.assert().isEqualTo(NullHandling.SKIP)
        obj.property("emptied")!!.nullHandling.assert().isEqualTo(NullHandling.AS_EMPTY)
    }
}
