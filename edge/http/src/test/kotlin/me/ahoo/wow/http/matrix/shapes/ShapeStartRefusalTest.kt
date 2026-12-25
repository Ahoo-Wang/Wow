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

package me.ahoo.wow.http.matrix.shapes

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * What the start says of each fragment the read side refuses (#7725), as it says a dangling reference: one line for
 * each refused payload of the fragment, naming the fragment, the payload, and the place in the words of the payload's
 * first read, which names a state's and an event's body's places alike below `state`. A payload the read side compiles
 * has no line.
 */
class ShapeStartRefusalTest {
    /** Each in-dialect refused row with the places its state's line names, and with [eventToo] its event's body's line too. */
    private class Expected(val row: ShapeCase, val places: List<String>, val eventToo: Boolean = true)

    /** Each out-of-dialect row refused when the node reads its fragment before the read side compiles (#10490). */
    private class DialectExpected(val row: ShapeCase, val needles: List<String>)

    private val expected = listOf(
        Expected(UnreadKeyRows.OTHER_KIND, listOf("below items at [{}.cards]")),
        Expected(DottedNameRows.SENSITIVE, listOf("[{}[\"contact.email\"]]")),
        Expected(DottedNameRows.CLASS_ID, listOf("[{}.payment[\"${ClassIdCard::class.java.name}\"]]")),
        Expected(UnionRows.WRITE_ONLY_BELOW_UNION, listOf("{}.payment: the write-only"), eventToo = false),
    )

    private val dialectExpected = listOf(
        DialectExpected(UnreadKeyRows.KNOWN_KEY, listOf("patternProperties")),
        DialectExpected(UnreadKeyRows.UNKNOWN_KEY, listOf("x-vendor-cards")),
        DialectExpected(UnreadKeyRows.ANOTHER_SHAPE, listOf("allOf")),
        DialectExpected(UnreadKeyRows.DYNAMIC_REFERENCE, listOf("\$dynamicRef")),
        DialectExpected(UnreadKeyRows.FOREIGN_REFERENCE, listOf("\$ref")),
        DialectExpected(UnreadKeyRows.BEHIND_REFERENCE, listOf("patternProperties")),
        DialectExpected(FragmentRows.NON_OBJECT_DEFINITION, listOf("where a schema object belongs")),
    )

    @TestFactory
    fun `the start names the fragment, each refused payload and the place`(): List<DynamicTest> =
        expected.map { case ->
            DynamicTest.dynamicTest(case.row.key) {
                val failure = runCatching { started(case.row) }.exceptionOrNull()
                failure.assert().isInstanceOf(IllegalStateException::class.java)
                val lines = failure?.message.orEmpty().lines().filter { it.startsWith("- ") }
                val state = lines.filter { STATE in it }
                val event = lines.filter { EVENT in it }
                state.assert().describedAs("$lines").hasSize(1)
                event.assert().describedAs("$lines").hasSize(if (case.eventToo) 1 else 0)
                (state + event).forEach { line ->
                    line.assert().startsWith("- fragment ${PROVIDER.fragment}: the read side refuses ")
                    case.places.forEach { line.assert().contains(it.replace("{}", "state")) }
                }
            }
        } + dialectExpected.map { case ->
            DynamicTest.dynamicTest("dialect: ${case.row.key}") {
                val failure = runCatching { started(case.row) }.exceptionOrNull()
                failure.assert().isInstanceOf(IllegalStateException::class.java)
                val message = failure?.message.orEmpty()
                message.assert().contains("- fragment ${PROVIDER.fragment} is not a Manifest: ")
                case.needles.forEach { message.assert().contains(it) }
            }
        }

    private companion object {
        val STATE = "the state of ${Shapes.CONTEXT}.${Shapes.AGGREGATE}, "
        val EVENT = "the body of event ${Shapes.EVENT} of ${Shapes.CONTEXT}.${Shapes.AGGREGATE}, "
    }
}
