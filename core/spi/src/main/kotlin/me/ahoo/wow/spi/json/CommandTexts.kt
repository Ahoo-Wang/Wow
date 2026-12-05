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

import me.ahoo.wow.api.annotation.InternalWowApi
import tools.jackson.core.JacksonException

/**
 * How a text Wow writes shows a command's body, when the text has to show it: a decide function's call that differs
 * from an earlier attempt's, a job instance a node brought in line, a failing check of the test DSL. Everywhere else a
 * text names a command by its type alone, and a `toString` never prints a body.
 */
@InternalWowApi
object CommandTexts {
    /**
     * [body] as a message shows it: its class's simple name (its full name when [fullName]) and the body as Wow's JSON
     * writes it ([WowJson]). So a write-only value, which a client sends and no read answers, is left out, and so is a
     * value the class's own `toString` would print. A `@Sensitive` value is written as Wow's JSON writes it: its masks
     * are applied where a read answers it, not in what Wow writes or logs.
     *
     * A body Wow's JSON cannot write (a cycle, a getter that throws) is named by its class's full name alone: never by
     * its `toString`, and the text is still written, never a failure in its place.
     */
    @JvmStatic
    @JvmOverloads
    fun describe(body: Any, fullName: Boolean = false): String {
        val json = try {
            WowJson.mapper.writeValueAsString(body)
        } catch (_: JacksonException) {
            return body.javaClass.name
        }
        return "${if (fullName) body.javaClass.name else body.javaClass.simpleName} $json"
    }
}
