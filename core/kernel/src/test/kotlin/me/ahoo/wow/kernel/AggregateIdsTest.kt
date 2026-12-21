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

package me.ahoo.wow.kernel

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.lifecycle.TransferSpace
import org.junit.jupiter.api.Test

/**
 * #6594: the aggregate ids no route by their id reaches behind a gateway's path check (CoSec 8): one holding `/`, `;`
 * or `\`, one longer than 256 characters (UTF-16 units), and one longer than 512 bytes in UTF-8.
 */
class AggregateIdsTest {
    @Test
    fun `an id holding a slash, a semicolon or a backslash should be unaddressable, saying which it holds`() {
        mapOf("a/b" to '/', "a;b" to ';', "a\\b" to '\\', "/" to '/', ";x" to ';').forEach { (id, held) ->
            AggregateIds.unaddressable(id).assert().isEqualTo(
                "The aggregate id '$id' holds '$held', which a gateway's path check refuses in a path, so no route " +
                    "by its id would reach it: an aggregate id holds no '/', ';' or '\\'.",
            )
        }
    }

    @Test
    fun `an id of more than 512 bytes in UTF-8 should be unaddressable, saying its characters and its bytes`() {
        // 171 characters of three bytes: 513, refused; 170 of them, 510, taken.
        AggregateIds.unaddressable("购".repeat(171)).assert().isEqualTo(
            "The aggregate id has 171 characters, 513 bytes in UTF-8, more than the 512 bytes a route by it carries " +
                "behind a gateway: 512 bytes are 256 characters of most scripts and 170 of Chinese, Japanese or Korean.",
        )
        AggregateIds.unaddressable("购".repeat(170)).assert().isNull()
        AggregateIds.unaddressable("购".repeat(170) + "xx").assert().isNull()
        AggregateIds.unaddressable("购".repeat(170) + "xxx").assert().isNotNull()
        // Characters of one or two bytes fit to the length: 256 of them.
        AggregateIds.refused("x".repeat(256)).assert().isNull()
        AggregateIds.refused("é".repeat(256)).assert().isNull()
        // Characters of four bytes, two UTF-16 units each: 128 of them fit.
        AggregateIds.refused("😀".repeat(128)).assert().isNull()
        AggregateIds.unaddressable("😀".repeat(128) + "x").assert().isNotNull()
        // Percent-encoding counts nothing: characters a path escapes take their bytes only.
        AggregateIds.refused("a %?#+*".repeat(36)).assert().isNull()
    }

    @Test
    fun `unpaired UTF-16 surrogates should be refused in every id while valid surrogate pairs are accepted`() {
        val loneSurrogates = listOf(
            "\uD83D",
            "\uDE00",
            "\uD83Da",
            "a\uD83D",
            "a\uDE00b",
            "\uDE00\uD83D",
            "\uD83D\uD83D\uDE00",
            "\uD83D\uDE00\uD83D",
            "\uD83D\uDE00\uDE00",
        )
        loneSurrogates.forEach { bad ->
            AggregateIds.hasLoneSurrogate(bad).assert().describedAs(bad).isTrue()
            AggregateIds.unaddressable(bad).assert().describedAs(bad)
                .isEqualTo("The aggregate id holds an unpaired UTF-16 surrogate, which is not valid UTF-8.")
            AggregateIds.refused(bad).assert().describedAs(bad)
                .isEqualTo("The aggregate id holds an unpaired UTF-16 surrogate, which is not valid UTF-8.")
            AggregateIds.oversized("request id", bad).assert().describedAs(bad)
                .isEqualTo("The request id holds an unpaired UTF-16 surrogate, which is not valid UTF-8.")
            AggregateIds.oversized(bad, "ok", "t", Scope.NONE).assert().describedAs("req $bad")
                .isEqualTo("The request id holds an unpaired UTF-16 surrogate, which is not valid UTF-8.")
            AggregateIds.oversized("r", bad, "t", Scope.NONE).assert().describedAs("agg $bad")
                .isEqualTo("The aggregate id holds an unpaired UTF-16 surrogate, which is not valid UTF-8.")
            AggregateIds.oversized("r", "ok", bad, Scope.NONE).assert().describedAs("tenant $bad")
                .isEqualTo("The tenant id holds an unpaired UTF-16 surrogate, which is not valid UTF-8.")
            AggregateIds.oversized("r", "ok", "t", Scope(ownerId = bad)).assert().describedAs("owner $bad")
                .isEqualTo("The owner id holds an unpaired UTF-16 surrogate, which is not valid UTF-8.")
            AggregateIds.oversized("r", "ok", "t", Scope(spaceId = bad)).assert().describedAs("space $bad")
                .isEqualTo("The space id holds an unpaired UTF-16 surrogate, which is not valid UTF-8.")
            AggregateIds.oversizedBody(TransferOwner(bad)).assert().describedAs("transfer owner $bad")
                .isEqualTo("The owner id holds an unpaired UTF-16 surrogate, which is not valid UTF-8.")
            AggregateIds.oversizedBody(TransferSpace(bad)).assert().describedAs("transfer space $bad")
                .isEqualTo("The space id holds an unpaired UTF-16 surrogate, which is not valid UTF-8.")
        }
        listOf("", "plain", "😀", "a😀b", "😀😀", "租户😀-1").forEach { valid ->
            AggregateIds.hasLoneSurrogate(valid).assert().describedAs(valid).isFalse()
            AggregateIds.oversized("request id", valid).assert().describedAs(valid).isNull()
        }
        listOf("😀", "a😀b", "😀😀", "租户😀-1").forEach { valid ->
            AggregateIds.refused(valid).assert().describedAs(valid).isNull()
        }
    }

    @Test
    fun `refused should take an id's length first, then what makes it unaddressable, and every other id`() {
        AggregateIds.refused("x".repeat(257)).assert()
            .isEqualTo("The aggregate id is at most 256 characters; this one has 257.")
        // 128 characters of two UTF-16 units each, and one more: refused by its length, not its bytes.
        AggregateIds.refused("😀".repeat(128) + "x").assert()
            .isEqualTo("The aggregate id is at most 256 characters; this one has 257.")
        AggregateIds.refused("购".repeat(257)).assert()
            .isEqualTo("The aggregate id is at most 256 characters; this one has 257.")
        AggregateIds.refused("购".repeat(171)).assert().isEqualTo(AggregateIds.unaddressable("购".repeat(171)))
        AggregateIds.refused("a/b").assert().isEqualTo(AggregateIds.unaddressable("a/b"))
        listOf("c-1", "a.b", "...", "a b", "a%b", "q?m", "h#t", "p+s", "é", "购").forEach {
            AggregateIds.refused(it).assert().isNull()
        }
        AggregateIds.refused(null).assert().isNull()
        AggregateIds.unaddressable(" ").assert().isNull()
    }

    @Test
    fun `the reserved unassigned sentinel should be unaddressable across every validation path (#9824)`() {
        val reason = AggregateIds.unaddressable(AggregateRef.UNASSIGNED)
        reason.assert().isNotNull()
        reason!!.assert().contains(AggregateRef.UNASSIGNED)
        AggregateIds.refused(AggregateRef.UNASSIGNED).assert().isEqualTo(reason)
        AggregateIds.oversized("r", AggregateRef.UNASSIGNED, "t", Scope.NONE).assert().isEqualTo(reason)
        AggregateIds.unaddressable("(none)-1").assert().isNull()
    }

    @Test
    fun `the limits should be those of the gateway and of the path a route by id leaves its id`() {
        AggregateIds.MAX_LENGTH.assert().isEqualTo(256)
        AggregateIds.MAX_BYTES.assert().isEqualTo(512)
    }
}
