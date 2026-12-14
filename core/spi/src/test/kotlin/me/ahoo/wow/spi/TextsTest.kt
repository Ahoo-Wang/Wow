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

package me.ahoo.wow.spi

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

class TextsTest {
    @Test
    fun `truncateUtf16 should return empty string when limit is not positive`() {
        "hello".truncateUtf16(0).assert().isEqualTo("")
        "hello".truncateUtf16(-1).assert().isEqualTo("")
        "hello".truncateUtf16(Int.MIN_VALUE).assert().isEqualTo("")
        "".truncateUtf16(0).assert().isEqualTo("")
    }

    @Test
    fun `truncateUtf16 should return receiver unchanged when within limit`() {
        val short = "abc"
        (short.truncateUtf16(3) === short).assert().isTrue()
        (short.truncateUtf16(10) === short).assert().isTrue()
        val withPair = "a\uD83D\uDE00"
        (withPair.truncateUtf16(3) === withPair).assert().isTrue()
        (withPair.truncateUtf16(4) === withPair).assert().isTrue()
    }

    @Test
    fun `truncateUtf16 should step back by one char when limit splits a surrogate pair`() {
        // Emoji U+1F600 (D83D DE00) and CJK Extension B U+20BB7 (D842 DFB7)
        "ab\uD83D\uDE00cd".truncateUtf16(3).assert().isEqualTo("ab")
        "ab\uD842\uDFB7cd".truncateUtf16(3).assert().isEqualTo("ab")
        "\uD83D\uDE00".truncateUtf16(1).assert().isEqualTo("")
        "\uD83D\uDE00\uD83D\uDE00".truncateUtf16(3).assert().isEqualTo("\uD83D\uDE00")
    }

    @Test
    fun `truncateUtf16 should keep full surrogate pair when boundary falls before or after it`() {
        "ab\uD83D\uDE00cd".truncateUtf16(2).assert().isEqualTo("ab")
        "ab\uD83D\uDE00cd".truncateUtf16(4).assert().isEqualTo("ab\uD83D\uDE00")
        "abcdef".truncateUtf16(4).assert().isEqualTo("abcd")
    }

    @Test
    fun `truncateUtf16 should not step back when high surrogate is not paired with a low surrogate`() {
        "ab\uD83Dx".truncateUtf16(3).assert().isEqualTo("ab\uD83D")
    }

    @Test
    fun `truncateUtf16 should produce valid UTF-8 at every cutoff for valid supplementary Unicode text`() {
        val sample = "a\uD83D\uDE00b\uD842\uDFB7\uD83D\uDE80c"
        for (limit in 0..sample.length + 1) {
            val cut = sample.truncateUtf16(limit)
            (cut.length <= limit).assert().describedAs("limit=$limit").isTrue()
            runCatching { cut.encodeToByteArray(throwOnInvalidSequence = true) }.isSuccess
                .assert().describedAs("limit=$limit cut length=${cut.length}").isTrue()
        }
    }
}
