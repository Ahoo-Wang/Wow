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

package me.ahoo.wow.http.problem

import me.ahoo.wow.http.HttpJson
import tools.jackson.core.JacksonException
import tools.jackson.core.exc.StreamConstraintsException

/**
 * What is wrong with [body], the JSON this failure refused and [what] names: where it goes wrong, and neither the JSON
 * library's message, which quotes the client's text (#8115) and names classes of the server's, nor that text.
 */
internal fun JacksonException.describe(what: String, body: ByteArray): String {
    val wrong = when {
        this is StreamConstraintsException -> "nests too deep, or holds a number or a name that is too long"
        HttpJson.failures.duplicateIn(body) != null -> "gives a property twice"
        else -> "is not JSON"
    }
    return "$what $wrong${where()}."
}

/** Where this failure stopped reading: `" (line 1, column 2)"`, or nothing when it does not say. */
internal fun JacksonException.where(): String =
    location?.takeIf { it.lineNr > 0 }?.let { " (line ${it.lineNr}, column ${it.columnNr})" }.orEmpty()
