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
import me.ahoo.wow.spi.Fatals

/**
 * How a text Wow writes shows a command's body, when the text has to show it: a job instance a node brought in line,
 * or a failing check of the test DSL. Everywhere else a text names a command by its type (and differing field paths,
 * for a decide function's changed call) alone, and a `toString` never prints a body.
 */
@InternalWowApi
object CommandTexts {
    /**
     * [body] as a message shows it: its class's simple name (its full name when [fullName]) and the body as Wow's JSON
     * writes it ([WowJson]). So a write-only value, which a client sends and no read answers, is left out, and so is a
     * value the class's own `toString` would print. A `@Sensitive` value is written raw, as Wow's JSON writes it and as
     * the text of a changed call wrote it before: `@Sensitive` is declared for what a read answers.
     *
     * A body Wow's JSON cannot write (a cycle, a getter or a serializer that throws, an `Error` such as Kotlin's `NotImplementedError`) is
     * named by its class's full name alone: never by its `toString`, and the text is still written, never a failure in
     * its place. Only fatal JVM errors ([Fatals.isFatal]) are let through.
     */
    @JvmStatic
    @JvmOverloads
    fun describe(body: Any, fullName: Boolean = false): String {
        val json = json(body) ?: return body.javaClass.name
        return "${if (fullName) body.javaClass.name else body.javaClass.simpleName} $json"
    }

    /** [body] as Wow's JSON writes it, or null when it cannot write it. */
    @Suppress("TooGenericExceptionCaught") // A getter or a serializer may throw anything, an Error included.
    private fun json(body: Any): String? = try {
        WowJson.mapper.writeValueAsString(body)
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        null
    }
}
