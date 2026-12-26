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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.StateSnapshotProbe
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaField

/** A level whose setter keeps no value the probe gives it. */
class PvIgnoringSetter(val id: String = "") {
    var level: Int = 0
        set(value) {
            if (value < 0) field = value
        }
}

/** A state whose snapshot cannot be written: a getter that fails. */
class PvUnwritable(val id: String = "") {
    var level: Int = 0
    val broken: Int get() = error("never written")
}

/** A level whose getter fails until it is set, as a state loaded from a snapshot that lost it holds it. */
class PvUnsetLevel(val id: String = "") {
    private var level: Int = 0
        get() = if (field == 0) error("read before it is set") else field

    fun level(): Int = level
}

/** A level whose getter fails until it is set, beside a count its setter writes, which a snapshot carries. */
class PvShownLevel(val id: String = "") {
    var shown: Int = 0
    private var level: Int = 0
        get() = if (field == 0) error("read before it is set") else field
        set(value) {
            field = value
            shown = value
        }

    fun level(): Int = level
}

sealed class PvShape {
    class Dot : PvShape()
}

/** A shape of a sealed type whose one subtype the probe builds by Jackson, which Jackson does not see. */
class PvCanvas(val id: String = "") {
    private var shape: PvShape = PvShape.Dot()

    fun shape(): PvShape = shape
}

sealed class PvMark {
    data class At(val at: Long) : PvMark()
}

/** A mark of a sealed type whose one subtype the probe builds from its constructor, which Jackson does not see. */
class PvMarked(val id: String = "") {
    private var mark: PvMark = PvMark.At(0)

    fun mark(): PvMark = mark
}

sealed class PvCoded {
    class Coded(val code: UpCode) : PvCoded()
}

/** A value of a sealed type whose one subtype the probe cannot build. */
class PvCodedHolder(val id: String = "") {
    private var coded: PvCoded? = null

    fun coded(): PvCoded? = coded
}

/** A note whose setter stores "x" for an empty one, left out of a snapshot when empty, in a state the probe builds. */
class PvNote(val zone: java.time.ZoneOffset) {
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    var note: String = "x"
        set(value) {
            field = value.ifEmpty { "x" }
        }
}

/** A value written and not read back, beside a getter that fails while it is null, as the instance is built. */
@JsonIgnoreProperties(value = ["x"], allowGetters = true)
class PvTwice {
    var x: Int? = null
    val twice: Int get() = requireNotNull(x) * 2
}

/**
 * The snapshot probe's verdicts at its edges: what it cannot decide (a write that changes nothing, a state whose
 * snapshot cannot be written, a value read back that fails, a sealed type none of whose subtypes it can build), and a
 * value of a sealed type's subtype it builds, as Jackson reads it or from its constructor.
 */
class SnapshotProbeVerdictsTest {
    @Test
    fun `a write that changes nothing decides nothing`() {
        StateSnapshotProbe.roundTrips(slotOf(PvIgnoringSetter::class.java, "level")).assert().isNull()
    }

    @Test
    fun `a state whose snapshot cannot be written decides nothing`() {
        StateSnapshotProbe.roundTrips(slotOf(PvUnwritable::class.java, "level")).assert().isNull()
    }

    @Test
    fun `a snapshot identical to the unchanged instance's decides the member lost, before what it reads back`() {
        // The level is not written: the snapshot is the same whatever it holds, though its getter fails read back.
        StateSnapshotProbe.roundTrips(slotOf(PvUnsetLevel::class.java, "level")).assert().isEqualTo(false)
    }

    @Test
    fun `a state whose snapshot holds a member through its superclass's accessors of its name is accepted`() {
        val state = JavaHiddenCountState(UpCode("ABC")).apply { count = 5 }
        snapshotOf(state).count.assert().isEqualTo(5)

        UnheldStateMembers.problems("s", JavaHiddenCountState::class.java, WrittenModels()).assert().isEmpty()
    }

    @Test
    fun `a state read through its builder, which sets a field of another name, is accepted`() {
        val state = JavaBuiltSecretState.Builder().withSecret(UpCode("ABC")).build().apply { rekey(UpCode("XYZ")) }
        snapshotOf(state).secret.value.assert().isEqualTo("XYZ")

        UnheldStateMembers.problems("s", JavaBuiltSecretState::class.java, WrittenModels()).assert().isEmpty()
    }

    @Test
    fun `a member whose setter stores another value than it is given is held to what it stores`() {
        val state = PvNote(java.time.ZoneOffset.UTC).apply { note = "" }
        snapshotOf(state).note.assert().isEqualTo(state.note)

        UnheldStateMembers.problems("s", PvNote::class.java, WrittenModels()).assert().isEmpty()
    }

    @Test
    fun `a member read back as nothing, in a state whose built instance has no snapshot, is lost`() {
        val state = PvTwice().apply { x = 3 }
        snapshotOf(state).x.assert().isNull()

        UnheldStateMembers.problems("s", PvTwice::class.java, WrittenModels()).map { it.name to it.why.name }
            .assert().containsExactly("x" to "UNREAD")
    }

    @Test
    fun `a snapshot that changed, whose value read back fails other than as an unset lateinit, decides nothing`() {
        StateSnapshotProbe.roundTrips(slotOf(PvShownLevel::class.java, "level")).assert().isNull()
    }

    @Test
    fun `a URL or a calendar is equal to no value of another class`() {
        val url = java.net.URI.create("https://example.com/a").toURL()
        val calendar = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"))

        StateSnapshotProbe.valuesEqual(url, "https://example.com/a").assert().isFalse()
        StateSnapshotProbe.valuesEqual(calendar, calendar.timeInMillis).assert().isFalse()
    }

    @Test
    fun `a calendar is equal to one of its instant, whatever its week's first day`() {
        val first = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC")).apply { timeInMillis = 1000L }
        val other = (first.clone() as java.util.Calendar).apply { firstDayOfWeek = java.util.Calendar.MONDAY + 1 }

        StateSnapshotProbe.valuesEqual(other, first).assert().isTrue()
    }

    @Test
    fun `a sealed type's subtype is built as Jackson reads it, and its loss is decided`() {
        StateSnapshotProbe.roundTrips(slotOf(PvCanvas::class.java, "shape")).assert().isEqualTo(false)
    }

    @Test
    fun `a sealed type's subtype is built from its constructor, and its loss is decided`() {
        StateSnapshotProbe.roundTrips(slotOf(PvMarked::class.java, "mark")).assert().isEqualTo(false)
    }

    @Test
    fun `a sealed type none of whose subtypes the probe builds decides nothing`() {
        StateSnapshotProbe.roundTrips(slotOf(PvCodedHolder::class.java, "coded")).assert().isNull()
    }

    private inline fun <reified T : Any> snapshotOf(state: T): T =
        StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(state), T::class.java)

    private fun slotOf(owner: Class<*>, name: String): StateSnapshotProbe.Slot {
        val property = owner.kotlin.declaredMemberProperties.filterIsInstance<KMutableProperty1<*, *>>()
            .first { it.name == name }
        return StateSnapshotProbe.kotlinSlot(
            StateJson.mapper.constructType(owner),
            owner,
            property,
            requireNotNull(property.javaField),
        )
    }
}
