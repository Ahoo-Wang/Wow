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

package me.ahoo.wow.spi.access

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/** The one form every record stores an aggregate's access attributes in. */
class AccessValuesTest {
    private val access = linkedMapOf(
        "owner" to "alice",
        "space" to null,
        "region" to "east",
        "level" to 3L,
        "public" to true,
        "teams" to listOf("eng", "ops"),
        "grades" to listOf(1L, 2L),
        "none" to emptyList<String>(),
    )

    @Test
    fun `the attributes read back from their JSON as written`() {
        AccessValues.parse(AccessValues.text(access)).assert().isEqualTo(access)
        AccessValues.of(AccessValues.json(access)).assert().isEqualTo(access)
        AccessValues.text(access).assert().isEqualTo(
            """{"owner":"alice","space":null,"region":"east","level":3,"public":true,""" +
                """"teams":["eng","ops"],"grades":[1,2],"none":[]}""",
        )
    }

    @Test
    fun `however they were written, the values read in one form`() {
        AccessValues.parse("""{"teams":["ops","eng","ops",null],"level":3,"flags":[true,false]}""").assert()
            .isEqualTo(mapOf("teams" to listOf("eng", "ops"), "level" to 3L, "flags" to listOf(false, true)))
        val decoded = mapOf("teams" to setOf("ops", "eng"), "level" to 3, "small" to 2.toShort(), "none" to null)
        AccessValues.normalized(decoded).assert()
            .isEqualTo(mapOf("teams" to listOf("eng", "ops"), "level" to 3L, "small" to 2L, "none" to null))
    }

    @Test
    fun `none at all is not stamped, an empty object is stamped with none`() {
        AccessValues.parse(null).assert().isNull()
        AccessValues.of(null).assert().isNull()
        AccessValues.of(WowJson.mapper.nullNode()).assert().isNull()
        AccessValues.of(WowJson.mapper.missingNode()).assert().isNull()
        AccessValues.parse("{}").assert().isEqualTo(emptyMap<String, Any?>())
    }

    @Test
    fun `a value of no attribute type is refused, naming the attribute`() {
        listOf("""{"ratio":0.5}""" to "ratio", """{"nested":{"a":1}}""" to "nested").forEach { (json, name) ->
            assertThrownBy<IllegalArgumentException> { AccessValues.parse(json) }.hasMessageContaining(name)
        }
        assertThrownBy<IllegalArgumentException> { AccessValues.parse("[1]") }
        val ratio = mapOf("ratio" to 0.5)
        assertThrownBy<IllegalArgumentException> { AccessValues.normalized(ratio) }.hasMessageContaining("ratio")
        assertThrownBy<IllegalArgumentException> { AccessValues.json(mapOf("teams" to listOf(0.5))) }
    }

    @Test
    fun `a stream's attributes lead with the built-in owner and space, which a snapshot's leave out`() {
        val stream = AccessValues.ofStream(mapOf("region" to "east"), Scope("alice"))
        stream.assert().isEqualTo(mapOf("owner" to "alice", "space" to null, "region" to "east"))
        stream.keys.toList().assert().containsExactly("owner", "space", "region")
        AccessValues.declared(stream).assert().isEqualTo(mapOf("region" to "east"))
    }

    @Test
    fun `a stream refuses any access string over 2048 UTF-8 bytes, naming the attribute without quoting the value (#7802)`() {
        val exactAscii = "a".repeat(AccessValues.MAX_VALUE_BYTES)
        val exactCjk = "中".repeat(AccessValues.MAX_VALUE_BYTES / 3)
        AccessValues.ofStream(
            mapOf(
                "orgPath" to exactAscii,
                "paths" to listOf(exactCjk, "ok"),
                "grades" to listOf(1L, 2L),
                "level" to 3L,
                "public" to true,
                "absent" to null,
            ),
            Scope("alice"),
        )["orgPath"].assert().isEqualTo(exactAscii)

        val overAscii = "x".repeat(AccessValues.MAX_VALUE_BYTES + 1)
        assertThrownBy<IllegalArgumentException> {
            AccessValues.ofStream(mapOf("orgPath" to overAscii), Scope("alice"))
        }.hasMessageContaining("orgPath").hasMessageContaining("2049").hasMessageContaining("2048")
        runCatching { AccessValues.ofStream(mapOf("orgPath" to overAscii), Scope("alice")) }
            .exceptionOrNull()!!.message!!.assert().doesNotContain(overAscii)

        val overCjk = "中".repeat(AccessValues.MAX_VALUE_BYTES / 3 + 1)
        assertThrownBy<IllegalArgumentException> {
            AccessValues.ofStream(mapOf("orgPath" to overCjk), Scope("alice"))
        }.hasMessageContaining("orgPath").hasMessageContaining("2049")

        assertThrownBy<IllegalArgumentException> {
            AccessValues.ofStream(mapOf("paths" to listOf("ok", overAscii)), Scope("alice"))
        }.hasMessageContaining("paths").hasMessageContaining("2049")

        assertThrownBy<IllegalArgumentException> {
            AccessValues.ofStream(emptyMap(), Scope(overAscii))
        }.hasMessageContaining(AccessValues.OWNER)

        // Reading back an existing record does not reject a legacy over-long value.
        AccessValues.parse("""{"orgPath":"$overAscii"}""").assert().isEqualTo(mapOf("orgPath" to overAscii))
    }

    @Test
    fun `text and parse handle empty, escaped, scalar variants, single-element arrays, and invalid shapes`() {
        AccessValues.text(emptyMap()).assert().isEqualTo("{}")
        AccessValues.parse("null").assert().isNull()
        AccessValues.parse("").assert().isNull()
        AccessValues.parse("   ").assert().isNull()
        AccessValues.parse("  null  ").assert().isNull()

        val special = linkedMapOf<String, Any?>(
            "quote" to """a"b\c""" + "\n中😀",
            "int" to 7,
            "short" to 2.toShort(),
            "byte" to 1.toByte(),
            "flag" to false,
            "single" to listOf("only"),
            "nullOnly" to emptyList<String>(),
            "mixed" to listOf(true, 1L, "z"),
            "big" to java.math.BigInteger.valueOf(99L),
        )
        val encoded = AccessValues.text(special)
        val reparsed = AccessValues.parse(encoded)!!
        reparsed["quote"].assert().isEqualTo("""a"b\c""" + "\n中😀")
        reparsed["int"].assert().isEqualTo(7L)
        reparsed["short"].assert().isEqualTo(2L)
        reparsed["byte"].assert().isEqualTo(1L)
        reparsed["flag"].assert().isEqualTo(false)
        reparsed["single"].assert().isEqualTo(listOf("only"))
        reparsed["nullOnly"].assert().isEqualTo(emptyList<Any>())
        reparsed["mixed"].assert().isEqualTo(listOf(true, 1L, "z"))
        reparsed["big"].assert().isEqualTo(99L)

        // Single-element, null-filtered, and Long-boundary parse branches.
        AccessValues.parse(
            """{"only":[null,"x",null],"empty":[null],"max":${Long.MAX_VALUE},"min":${Long.MIN_VALUE}}""",
        ).assert().isEqualTo(
            mapOf("only" to listOf("x"), "empty" to emptyList<Any>(), "max" to Long.MAX_VALUE, "min" to Long.MIN_VALUE),
        )
        // Out-of-range integers (outside 64-bit signed Long) are refused instead of silently wrapping (#9789).
        listOf("9223372036854775808", "-9223372036854775809", "18446744073709551617").forEach { huge ->
            assertThrownBy<IllegalArgumentException> { AccessValues.parse("""{"big":$huge}""") }
                .hasMessageContaining("big").hasMessageContaining("64-bit Long range")
            assertThrownBy<IllegalArgumentException> { AccessValues.of(WowJson.mapper.readTree("""{"big":$huge}""")) }
                .hasMessageContaining("big").hasMessageContaining("64-bit Long range")
        }
        assertThrownBy<IllegalArgumentException> { AccessValues.parse("""{"list":[1,9223372036854775808]}""") }
            .hasMessageContaining("list").hasMessageContaining("64-bit Long range")
        assertThrownBy<IllegalArgumentException> { AccessValues.text(mapOf("bad" to listOf(0.5))) }
        assertThrownBy<IllegalArgumentException> { AccessValues.parse("""{"arr":[[1]]}""") }.hasMessageContaining("arr")
        assertThrownBy<IllegalArgumentException> { AccessValues.parse(""""not-object"""") }

        // Zero-allocation declared() and hasDeclaredNames() checks.
        AccessValues.declared(emptyMap()).assert().isEmpty()
        AccessValues.declared(mapOf("owner" to "alice", "space" to "s1")).assert().isEmpty()
        AccessValues.hasDeclaredNames(mapOf("owner" to "alice", "space" to null), emptySet()).assert().isTrue()
        AccessValues.hasDeclaredNames(mapOf("owner" to "alice", "region" to "east"), setOf("region")).assert().isTrue()
        AccessValues.hasDeclaredNames(mapOf("owner" to "alice", "region" to "east"), emptySet()).assert().isFalse()
        AccessValues.hasDeclaredNames(mapOf("owner" to "alice"), setOf("region")).assert().isFalse()
    }
}
