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

package me.ahoo.wow.test

import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.EventCodec
import org.junit.jupiter.api.Test

/** The JSON a specification reads back is as PostgreSQL's `jsonb` gives it ([StoredForm]). */
class StoredFormTest {
    private val stored = StoredForm(EventCodec())

    /** The two lists `PostgresJsonbFormTest` holds to a real server. */
    @Test
    fun `an object's keys should come back by their UTF-8 length, then their bytes`() {
        val written = listOf("zeta", "é", "b", "aa", "Z", "", "a", "中", "zz", "😀", "\uFFFD", "10", "9", "a b", "abc")
        written.sortedWith(StoredForm.KEYS).assert().isEqualTo(
            listOf("", "9", "Z", "a", "b", "10", "aa", "zz", "é", "a b", "abc", "中", "\uFFFD", "zeta", "😀"),
        )
    }

    @Test
    fun `every object should be reordered, at any depth, and every value be as written`() {
        val text = """{"zz":[{"b":1,"a":"x\"\n"}],"n":-0.0,"b":{"yy":null,"c":true},"d":2.50,"e":1E-7,"a\"":[],"":{}}"""
        stored.of(text).assert().isEqualTo(
            """{"":{},"b":{"c":true,"yy":null},"d":2.50,"e":1E-7,"n":-0.0,"a\"":[],"zz":[{"a":"x\"\n","b":1}]}""",
        )
        stored.of("7").assert().isEqualTo("7")
    }

    @Test
    fun `an exponent should come back as its digits, unless no store holds them`() {
        stored.of("[1.0E10,1E+3,-2.5e3]").assert().isEqualTo("[10000000000,1000,-2500]")
        stored.of("[1E+1000000000]").assert().isEqualTo("[1E+1000000000]")
    }
}
