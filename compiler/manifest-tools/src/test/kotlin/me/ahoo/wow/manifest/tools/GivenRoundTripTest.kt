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

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.probe.StateSnapshotProbe
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** A total written and read back, beside a tag set before the class is written. */
class GrHeld(val total: Long = 0) {
    lateinit var tag: String
}

/** A total written and not read back. */
class GrLost(@JsonProperty(access = READ_ONLY) val total: Long = 0)

/** A total its class takes no other value of. */
class GrFixed(@JsonProperty(access = READ_ONLY) val total: Long = 0) {
    init {
        require(total == 0L) { "no total but none: $total" }
    }
}

/** A code the probe has no value of. */
class GrCoded(val code: UpCode? = null)

/** A class whose getter fails once its total is given. */
class GrUnwritable(val total: Long = 0) {
    val rest: Long get() = if (total == 0L) 0 else error("never written")
}

/** A class the probe cannot build. */
class GrUnbuilt(val code: UpCode, val total: Long = 0)

/** A round trip of two instances built alike but for one value the constructor is given (#10024). */
class GivenRoundTripTest {
    class Row(val type: Class<*>, val name: String, val held: Boolean?, val read: (Any) -> Any?) {
        override fun toString(): String = "${type.simpleName}($name) -> $held"
    }

    @ParameterizedTest
    @MethodSource("rows")
    fun `a value given at construction is held, lost or not decided`(row: Row) {
        val type = StateJson.mapper.constructType(row.type)

        StateSnapshotProbe.roundTripsGiven(type, row.name, row.read).assert().isEqualTo(row.held)
    }

    companion object {
        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(GrHeld::class.java, "total", true) { (it as GrHeld).total },
            Row(GrLost::class.java, "total", false) { (it as GrLost).total },
            Row(GrLost::class.java, "sum", null) { (it as GrLost).total },
            Row(GrFixed::class.java, "total", null) { (it as GrFixed).total },
            Row(GrCoded::class.java, "code", null) { (it as GrCoded).code },
            Row(GrUnwritable::class.java, "total", null) { (it as GrUnwritable).total },
            Row(GrUnbuilt::class.java, "total", null) { (it as GrUnbuilt).total },
            Row(WnSecondary::class.java, "id", null) { (it as WnSecondary).id },
        )
    }
}
