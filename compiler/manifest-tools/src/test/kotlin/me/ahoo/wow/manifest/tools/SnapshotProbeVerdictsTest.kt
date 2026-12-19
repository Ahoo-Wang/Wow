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

import me.ahoo.test.asserts.assert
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
    fun `a value read back that fails other than as an unset lateinit decides nothing`() {
        StateSnapshotProbe.roundTrips(slotOf(PvUnsetLevel::class.java, "level")).assert().isNull()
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
