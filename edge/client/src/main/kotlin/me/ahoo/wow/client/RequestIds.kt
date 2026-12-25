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

package me.ahoo.wow.client

import java.util.Locale

/**
 * Which request ids the HTTP client's `Wow-Request-Id` header carries as they were given (#11023): printable ASCII
 * (`0x20..0x7E`) with no space at either end. The JDK's HTTP client writes a character outside ASCII as `?` (turning
 * `café-1` and `cafè-1` into one `caf?-1` on the wire), refuses characters outside Latin-1 with a raw header error,
 * and trims spaces at either end (turning ` r-1` and `r-1 ` into `r-1`).
 *
 * Checked by the HTTP client alone: in-process sends and the command topic also take text outside ASCII within
 * admission's limits (at most 256 characters, no unpaired UTF-16 surrogate, never starting with `wow:`), while a
 * saga's business keys (`CommandRequest.requestId`, which the saga hashes into a `wow:` id) accept any non-blank text.
 */
internal object RequestIds {
    /** Printable ASCII: space (`0x20`) through tilde (`0x7E`). */
    private val PRINTABLE = 0x20..0x7E

    /**
     * Why [id] (non-blank, as `CommandRequest` requires) cannot go out as `Wow-Request-Id`, or null when the header
     * carries it unchanged.
     *
     * An id that holds a control character, a line or paragraph separator (`U+2028`, `U+2029`), or an unpaired UTF-16
     * surrogate is not quoted in the message; the caller still receives the exact id on the result and exception.
     */
    fun uncarried(id: String): String? {
        val at = id.indexOfFirst { it.code !in PRINTABLE }
        val why = when {
            at >= 0 -> "holds U+%04X".format(Locale.ROOT, id.codePointAt(at))
            id.first() == ' ' || id.last() == ' ' -> "begins or ends with a space"
            else -> return null
        }
        val quotable = id.none(::breaksLine) && Charsets.UTF_8.newEncoder().canEncode(id)
        val named = if (quotable) "The request id '$id'" else "The request id"
        return "$named $why, which the Wow-Request-Id header does not carry: over HTTP a request id is " +
            "printable ASCII with no space at either end. Nothing was sent."
    }

    private fun breaksLine(char: Char): Boolean = char.isISOControl() || char == '\u2028' || char == '\u2029'
}
