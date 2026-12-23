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

package me.ahoo.wow.spi.reservation

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The digest a reserved key is stored by ([ReservationScope.digestOf]): the log keeps it, so it never changes. */
class ReservationDigestTest {
    private val type = AggregateType("shop", "user")
    private val scope = ReservationScope(type, "acme", "user.email")

    @Test
    fun `the digests are those of the golden file, which another tool computed`() {
        val resource = checkNotNull(javaClass.getResourceAsStream("/protocols/reservation-digest-golden.json"))
        val rows = resource.use { WowJson.mapper.readTree(it) }
        rows.size().assert().isEqualTo(10)
        rows.forEach { row ->
            fun text(name: String) = row[name].stringValue()
            ReservationScope(AggregateType(text("context"), text("aggregate")), text("tenantId"), text("namespace"))
                .digestOf(text("key")).assert().describedAs("$row").isEqualTo(text("digest"))
        }
    }

    @Test
    fun `one key has a digest of its own in each scope`() {
        val scopes = listOf(
            scope,
            scope.copyWith(tenantId = "other"),
            ReservationScope.of(type, "acme", "user.email", ReservationTenancy.SYSTEM),
            scope.copyWith(namespace = "login"),
            scope.copyWith(type = AggregateType("shop", "account")),
            scope.copyWith(type = AggregateType("bank", "user")),
        )
        scopes.map { it.digestOf("alice@example.com") }.assert().doesNotHaveDuplicates()
            .allMatch { it.length == 64 }
        ReservationScope.of(type, "acme", "user.email", ReservationTenancy.TENANT).assert().isEqualTo(scope)
        scopes[2].isSystem.assert().isTrue()
    }

    @Test
    fun `an empty key, or one that is no well-formed text, has no digest, and its refusal does not tell it`() {
        listOf("", "alice\uD83D", "\uDE00alice", "a\uDE00\uD83Db").forEach { key ->
            scope.digestOrNull(key).assert().isNull()
            val refusal = assertThrows<IllegalArgumentException> { scope.digestOf(key) }.message
            refusal.assert().doesNotContain("alice")
        }
        // Two keys that differ in the half they lack would have been written as one text, with a `?` in its place.
        scope.digestOf("alice?").assert().isNotEqualTo(scope.digestOf("alice\uD83D\uDE00"))
    }

    @Test
    fun `a key itself is refused wherever its digest is asked for`() {
        val digest = scope.digestOf("alice@example.com")
        ReservationKey.of("user.email", digest).digest.assert().isEqualTo(digest)
        listOf("alice@example.com", "", digest.uppercase(), digest.dropLast(1), digest + "0").forEach { text ->
            listOf<() -> Any>(
                { ReservationKey.requireDigest(text) },
                { ReservationKey.of("user.email", text) },
                { Reservation.of(scope, text, type.ref("acme", "u-1"), expiresAt = null) },
            ).forEach { make ->
                val refusal = assertThrows<IllegalArgumentException> { make() }.message
                refusal.assert().contains("digestOf").doesNotContain("alice")
            }
        }
    }
}
