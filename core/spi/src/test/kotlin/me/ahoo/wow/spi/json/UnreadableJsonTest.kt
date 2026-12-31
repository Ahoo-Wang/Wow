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
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import org.junit.jupiter.api.Test
import tools.jackson.core.JacksonException
import tools.jackson.databind.exc.InvalidFormatException

/** A stored rule a later version wrote is named in a WARN by its field and value, and never quoted. */
class UnreadableJsonTest {
    private val secret = "stored-secret-881"

    /** The failure of reading [text] as the stores read a rule. */
    private fun failureOf(text: String): JacksonException = try {
        WowJson.readerBuilder().build().readValue(text, ScheduleRule::class.java)
        throw AssertionError("$text decodes.")
    } catch (failure: JacksonException) {
        failure
    }

    @Test
    fun `a later version's type should be named by its type`() {
        UnreadableJson.forWarning(failureOf("""{"type":"later","secret":"$secret"}"""), "rule").assert()
            .isEqualTo("rule.type" to "later")
    }

    @Test
    fun `an unknown value of an enumeration should be named by its field`() {
        val text = """{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"later"}"""
        UnreadableJson.forWarning(failureOf(text), "schedules").assert().isEqualTo("schedules.misfire" to "later")
    }

    @Test
    fun `any other stored text should be left out`() {
        listOf(
            """{"type":"at","epochMillis":"$secret"}""",
            """{"type":"at","secret":"$secret"}""",
            """{"type":"at","$secret":""",
        ).forEach { text ->
            val (field, value) = UnreadableJson.forWarning(failureOf(text), "rule")
            field.assert().startsWith("rule")
            value.assert().isNotBlank().doesNotContain(secret)
        }
        UnreadableJson.forWarning(failureOf("""{"type":"at","$secret":"""), "rule").first.assert().isEqualTo("rule")
    }

    @Test
    fun `an empty, a named and an indexed path should each name the field`() {
        val noPath = InvalidFormatException.from(null, "bad enum", "FUTURE_POLICY", Misfire::class.java)
        UnreadableJson.forWarning(noPath, "rule").assert().isEqualTo("rule" to "FUTURE_POLICY")

        val named = InvalidFormatException.from(null, "bad long", secret, Long::class.java).apply {
            prependPath(Any(), "epochMillis")
        }
        UnreadableJson.forWarning(named, "rule").assert().isEqualTo("rule.epochMillis" to "InvalidFormatException")

        val indexed = InvalidFormatException.from(null, "bad item", secret, null).apply {
            prependPath(listOf<Any>(), 0)
        }
        UnreadableJson.forWarning(indexed, "rule").assert().isEqualTo("rule.0" to "InvalidFormatException")
    }
}
