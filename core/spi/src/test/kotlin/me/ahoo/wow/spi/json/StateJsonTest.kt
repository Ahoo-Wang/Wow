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

import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant

/** The shape of a state's JSON and its fingerprint (finding R5.A-19: the kernel and the Manifest's generator share it). */
class StateJsonTest {
    data class Account(val owner: String, val balance: Long, val tags: Set<Tag>)

    enum class Tag { VIP, FROZEN }

    data class Renamed(val holder: String, val balance: Long, val tags: Set<Tag>)

    data class Money(@get:JsonValue val cents: Long)

    data class Box(val count: Int, val nullableCount: Int?, val label: String)

    data class Recursive(val name: String, val next: Recursive?, val children: List<Recursive>)

    @Test
    fun `a state's shape is its serialized properties, sorted, each described`() {
        StateJson.shape(Account::class.java).assert()
            .isEqualTo("{balance:long,owner:java.lang.String,tags:java.util.Set<enum(FROZEN,VIP)>}")
        // The first 64 bits of the shape's SHA-256, in hex.
        val sha256 = MessageDigest.getInstance("SHA-256").digest(StateJson.shape(Account::class.java).toByteArray())
        StateJson.fingerprint(Account::class.java).assert().hasSize(16)
            .isEqualTo(sha256.joinToString("") { "%02x".format(it) }.take(16))
            .isEqualTo(StateJson.fingerprint(Account::class.java, StateJson.mapper))
        StateJson.fingerprint(Renamed::class.java).assert().isNotEqualTo(StateJson.fingerprint(Account::class.java))
    }

    @Test
    fun `pinned canonical shape of every non-polymorphic node kind`() {
        // Object, primitives vs boxed Int?, platform types.
        StateJson.shape(Box::class.java).assert()
            .isEqualTo("{count:int,label:java.lang.String,nullableCount:java.lang.Integer}")
        // Enum.
        StateJson.shape(Tag::class.java).assert().isEqualTo("enum(FROZEN,VIP)")
        // Container (List, Map).
        data class Holder(val tags: List<Tag>, val scores: Map<String, BigDecimal>, val codes: Array<String>)
        StateJson.shape(Holder::class.java).assert()
            .isEqualTo(
                "{codes:java.lang.String[],scores:java.util.Map<java.lang.String,java.math.BigDecimal>," +
                    "tags:java.util.List<enum(FROZEN,VIP)>}",
            )
        // Platform type without type arguments.
        StateJson.shape(Instant::class.java).assert().isEqualTo("java.time.Instant")
        // Scalar (@JsonValue) keeps its class name.
        StateJson.shape(Money::class.java).assert().isEqualTo(Money::class.java.name)
        // Back-reference (^n).
        StateJson.shape(Recursive::class.java).assert()
            .isEqualTo("{children:java.util.List<^2>,name:java.lang.String,next:^1}")
    }

    @Test
    fun `a state's sets and maps read back in their written order`() {
        val tags = StateJson.mapper.readValue(
            """{"owner":"a","balance":1,"tags":["VIP","FROZEN"]}""",
            Account::class.java
        )
            .tags
        tags.toList().assert().containsExactly(Tag.VIP, Tag.FROZEN)
    }
}
