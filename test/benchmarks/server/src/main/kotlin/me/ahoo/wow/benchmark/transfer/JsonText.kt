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

package me.ahoo.wow.benchmark.transfer

import java.util.Locale

/**
 * [value] as JSON text on one line, as the benches write their results: maps, iterables, numbers (one that is not
 * finite is null, which JSON has no text for), booleans and null; anything else as the string it prints.
 */
fun jsonOf(value: Any?): String = when (value) {
    null -> "null"
    is Double -> if (value.isFinite()) value.toString() else "null"
    is Float -> if (value.isFinite()) value.toString() else "null"
    is Number, is Boolean -> value.toString()
    is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (k, v) -> "${quoted(k.toString())}:${jsonOf(v)}" }
    is Iterable<*> -> value.joinToString(",", "[", "]") { jsonOf(it) }
    else -> quoted(value.toString())
}

/** [text] as a JSON string: the quote, the backslash and the control characters escaped. */
private fun quoted(text: String): String = buildString {
    append('"')
    text.forEach { char ->
        when {
            char == '"' || char == '\\' -> append('\\').append(char)
            char == '\n' -> append("\\n")
            char == '\r' -> append("\\r")
            char == '\t' -> append("\\t")
            char < ' ' -> append("\\u%04x".format(Locale.ROOT, char.code))
            else -> append(char)
        }
    }
    append('"')
}
