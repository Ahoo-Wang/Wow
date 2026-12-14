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

package me.ahoo.wow.mongo

import me.ahoo.test.asserts.assert
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** How a log stream stores its access attributes on MongoDB (D420). */
class MongoAccessTest {
    @Test
    fun `a tenant-scoped key tells every tenant and value apart, whatever characters they hold`() {
        // A tenant id and a value are any non-blank text: no separator character could tell where the tenant ends.
        val pairs = listOf(
            "a" to "b:c",
            "a:b" to "c",
            "a\u0000" to "b",
            "a" to "\u0000b",
            "1:a" to "b",
            "1" to ":ab",
            "ab" to "c",
            "a" to "bc",
        )
        pairs.map { (tenant, value) -> MongoAccess.key(tenant, value) }.distinct().size.assert().isEqualTo(pairs.size)
        MongoAccess.key("t3", "u-7").assert().isEqualTo("2:t3u-7")
    }

    @Test
    fun `a stream leaves a built-in attribute without a value out, keys all non-empty attributes by tenant, and reads them back (#8919)`() {
        val access = linkedMapOf<String, Any?>(
            "owner" to "alice",
            "space" to null,
            "region" to null,
            "tier" to 3L,
            "active" to true,
            "teams" to listOf("a", "b", "a"),
            "emptyTeams" to emptyList<String>(),
        )
        val stored = MongoAccess.log(access)
        stored.keys.assert().containsExactly("owner", "region", "tier", "active", "teams", "emptyTeams")
        MongoAccess.keys("acme", access).assert().isEqualTo(
            Document("owner", MongoAccess.key("acme", "alice"))
                .append("tier", MongoAccess.keyOrNull("acme", 3L))
                .append("active", MongoAccess.keyOrNull("acme", true))
                .append("teams", listOf(MongoAccess.key("acme", "a"), MongoAccess.key("acme", "b"))),
        )
        MongoAccess.keys(
            "acme",
            mapOf("owner" to null, "space" to null, "region" to null, "emptyTeams" to emptyList<String>()),
        ).isEmpty().assert().isTrue()
        // All integral types encode identically to Long, and typed tags prevent cross-type collisions with strings.
        MongoAccess.keyOrNull("acme", 3).assert().isEqualTo("L4:acme3")
        MongoAccess.keyOrNull("acme", 3.toShort()).assert().isEqualTo("L4:acme3")
        MongoAccess.keyOrNull("acme", 3.toByte()).assert().isEqualTo("L4:acme3")
        MongoAccess.keyOrNull("acme", 3L).assert().isEqualTo("L4:acme3")
        MongoAccess.keyOrNull("acme", true).assert().isEqualTo("B4:acmetrue")
        MongoAccess.keyOrNull("acme", "3").assert().isEqualTo("4:acme3")
        MongoAccess.keyOrNull("acme", "true").assert().isEqualTo("4:acmetrue")
        MongoAccess.keyOrNull("acme", null).assert().isNull()
        MongoAccess.keyOrNull("acme", 0.5).assert().isNull()
        MongoAccess.keys("acme", mapOf("unsupported" to 0.5, "listWithUnsupported" to listOf(null, 0.5)))
            .isEmpty().assert().isTrue()

        val expectedNormalized = linkedMapOf<String, Any?>(
            "owner" to "alice",
            "space" to null,
            "region" to null,
            "tier" to 3L,
            "active" to true,
            "teams" to listOf("a", "b"),
            "emptyTeams" to emptyList<String>(),
        )
        MongoAccess.ofLog(stored).assert().isEqualTo(expectedNormalized)
        MongoAccess.ofLog(stored)!!.keys.assert().startsWith("owner", "space")
        // A stream with both built-ins non-null keeps both keys and takes the fast path without copying.
        val both = linkedMapOf<String, Any?>("owner" to "alice", "space" to "team-1", "region" to "eu")
        val storedBoth = MongoAccess.log(both)
        (MongoAccess.restored(storedBoth) === storedBoth).assert().isTrue()
        MongoAccess.ofLog(storedBoth).assert().isEqualTo(both)
    }

    @Test
    fun `a value of no attribute type is refused by its type, never quoted (#8117)`() {
        listOf(mapOf("ratio" to 0.125), mapOf("ratios" to listOf(0.125))).forEach { access ->
            assertThrows<IllegalArgumentException> { MongoAccess.bson(access) }.message.assert()
                .isEqualTo("An access value is a String, a Long or a Boolean, not java.lang.Double.")
        }
    }
}
