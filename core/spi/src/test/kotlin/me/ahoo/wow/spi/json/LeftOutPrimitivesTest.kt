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

package me.ahoo.wow.spi.json

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.json.JsonReadFailure.Reason
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.DatabindException

/**
 * A body that leaves out a primitive a Java creator takes (a record's component, a `@JsonCreator` parameter) is
 * refused by Wow's JSON on every Jackson minor it runs on (#7760): Boot's (3.1, `test`) refuses it, and so does the one
 * springdoc lifts an application to (3.2, `testOnSpringdocJackson`), whose reader of a primitive gives `0` for a
 * creator's property left out. The refusal is the one a `null` gets, at the property's path. The rows below it hold
 * what the rule leaves as it was: a reference left out, a Kotlin parameter with a default or of a nullable type, a
 * setter's primitive, a `null` among a collection's numbers.
 */
class LeftOutPrimitivesTest {
    data class Lines(val first: JavaCountRecord? = null, val lines: List<JavaCountRecord> = emptyList())

    data class Defaulted(val count: Int = 5)

    data class Nullable(val count: Int?)

    data class NullableDefaulted(val count: Int? = 3)

    data class Required(val count: Int)

    class Body {
        var count: Int = 9
    }

    data class Numbers(val values: IntArray? = null, val list: List<Int>? = null, val map: Map<String, Int>? = null)

    /** A body, the class it is read as, and the path of the property its refusal names. */
    data class Refused(val name: String, val json: String, val type: Class<*>, val path: String) {
        override fun toString(): String = name
    }

    /** A body, the class it is read as, and what it reads as on every Jackson minor. */
    data class Read(
        val name: String,
        val json: String,
        val type: Class<*>,
        val expected: (Any) -> Any?,
        val value: Any?
    ) {
        override fun toString(): String = name
    }

    private val failures = JsonReadFailures(WowJson.mapper)

    @ParameterizedTest(name = "{0}")
    @MethodSource("refused")
    fun `a primitive a creator takes, left out, is refused as a null is`(row: Refused) {
        val failure = assertThrows<DatabindException> { WowJson.mapper.readValue(row.json, row.type) }
        val described = failures.of(WowJson.mapper.readTree(row.json), row.type, failure)!!
        described.path.assert().isEqualTo(row.path)
        described.reason.assert().isEqualTo(Reason.WRONG_KIND)
        described.message.assert().isEqualTo("A value is required, given none.")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("read")
    fun `what the rule leaves as it was reads alike on every Jackson minor`(row: Read) {
        row.expected(WowJson.mapper.readValue(row.json, row.type)).assert().isEqualTo(row.value)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nulls")
    fun `a null for a primitive is refused, as it was`(row: Refused) {
        val failure = assertThrows<DatabindException> { WowJson.mapper.readValue(row.json, row.type) }
        val described = failures.of(WowJson.mapper.readTree(row.json), row.type, failure)!!
        described.path.assert().isEqualTo(row.path)
        described.message.assert().isEqualTo("A value is required, given null.")
    }

    companion object {
        private const val ALL_BUT_FLAG = """"tiny":1,"small":1,"large":1,"ratio":1.5,"share":1.5,"mark":"m""""

        @JvmStatic
        fun refused(): List<Refused> = listOf(
            Refused("a record's int component", """{"label":"l"}""", JavaCountRecord::class.java, "count"),
            Refused("a @JsonCreator's int parameter", """{"label":"l"}""", JavaCountCreator::class.java, "count"),
            Refused("a record's boolean", """{$ALL_BUT_FLAG}""", JavaPrimitivesRecord::class.java, "flag"),
            Refused(
                "a record's byte",
                """{"flag":true,"small":1,"large":1,"ratio":1.5,"share":1.5,"mark":"m"}""",
                JavaPrimitivesRecord::class.java,
                "tiny",
            ),
            Refused(
                "a record's short",
                """{"flag":true,"tiny":1,"large":1,"ratio":1.5,"share":1.5,"mark":"m"}""",
                JavaPrimitivesRecord::class.java,
                "small",
            ),
            Refused(
                "a record's long",
                """{"flag":true,"tiny":1,"small":1,"ratio":1.5,"share":1.5,"mark":"m"}""",
                JavaPrimitivesRecord::class.java,
                "large",
            ),
            Refused(
                "a record's float",
                """{"flag":true,"tiny":1,"small":1,"large":1,"share":1.5,"mark":"m"}""",
                JavaPrimitivesRecord::class.java,
                "ratio",
            ),
            Refused(
                "a record's double",
                """{"flag":true,"tiny":1,"small":1,"large":1,"ratio":1.5,"mark":"m"}""",
                JavaPrimitivesRecord::class.java,
                "share",
            ),
            Refused(
                "a record's char",
                """{"flag":true,"tiny":1,"small":1,"large":1,"ratio":1.5,"share":1.5}""",
                JavaPrimitivesRecord::class.java,
                "mark",
            ),
            Refused("a nested value's primitive", """{"first":{"label":"l"}}""", Lines::class.java, "first.count"),
            Refused(
                "a list element's primitive",
                """{"lines":[{"count":1},{"label":"l"}]}""",
                Lines::class.java,
                "lines[1].count",
            ),
            Refused("a Kotlin non-null Int of no default", """{}""", Required::class.java, "count"),
        )

        @JvmStatic
        fun nulls(): List<Refused> = listOf(
            Refused("a record's int component", """{"count":null}""", JavaCountRecord::class.java, "count"),
            Refused("a setter's int", """{"count":null}""", JavaCountBean::class.java, "count"),
            Refused("a Kotlin Int with a default", """{"count":null}""", Defaulted::class.java, "count"),
            Refused("a Kotlin non-null Int of no default", """{"count":null}""", Required::class.java, "count"),
            Refused("a Kotlin var of a class body", """{"count":null}""", Body::class.java, "count"),
            Refused("an int array's element", """{"values":[1,null]}""", Numbers::class.java, "values[1]"),
            Refused("a List<Int>'s element", """{"list":[1,null]}""", Numbers::class.java, "list[1]"),
            Refused("a Map<String, Int>'s value", """{"map":{"a":null}}""", Numbers::class.java, "map.{key}"),
        )

        @JvmStatic
        fun read(): List<Read> = listOf(
            Read(
                "a reference a record's creator takes, left out, is null",
                """{"count":1}""",
                JavaCountRecord::class.java,
                { it },
                JavaCountRecord(1, null),
            ),
            Read(
                "a reference a @JsonCreator takes, left out, is null",
                """{"count":1}""",
                JavaCountCreator::class.java,
                { (it as JavaCountCreator).count to it.label },
                1 to null,
            ),
            Read(
                "every primitive given reads",
                """{"flag":true,$ALL_BUT_FLAG}""",
                JavaPrimitivesRecord::class.java,
                { it },
                JavaPrimitivesRecord(true, 1, 1, 1, 1.5f, 1.5, 'm'),
            ),
            Read(
                "a Kotlin Int with a default, left out, is its default",
                """{}""",
                Defaulted::class.java,
                { it },
                Defaulted(5)
            ),
            Read("a Kotlin Int?, left out, is null", """{}""", Nullable::class.java, { it }, Nullable(null)),
            Read(
                "a Kotlin Int?, given null, is null",
                """{"count":null}""",
                Nullable::class.java,
                { it },
                Nullable(null)
            ),
            Read(
                "a Kotlin Int? with a default, left out, is its default",
                """{}""",
                NullableDefaulted::class.java,
                { it },
                NullableDefaulted(3),
            ),
            Read(
                "a setter's int, left out, keeps the value the class gave it",
                """{}""",
                JavaCountBean::class.java,
                { (it as JavaCountBean).count },
                7,
            ),
            Read(
                "a Kotlin var of a class body, left out, keeps the value the class gave it",
                """{}""",
                Body::class.java,
                { (it as Body).count },
                9,
            ),
        )
    }
}
