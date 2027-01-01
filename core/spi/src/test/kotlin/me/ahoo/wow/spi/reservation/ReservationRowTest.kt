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
import me.ahoo.wow.spi.reservation.ReservationRow.Conf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The text a key's row is stored as, and each change of it ([ReservationRow]). Its members are a stored format. */
class ReservationRowTest {
    private val type = AggregateType("shop", "user")
    private val scope = ReservationScope(type, "acme", "user.email")
    private val alice = type.ref("acme", "u-1")
    private val bob = type.ref("acme", "u-2")

    private fun hold(id: String, version: Int = 1, owner: String = "u-1", request: String = "r-1") =
        ReservationHold(
            id,
            type.ref("acme", owner),
            request,
            version,
            sourceAppendId = null,
            expiresAt = 100L * version
        )

    private fun row(text: String?) = ReservationRow.of(scope, text!!)

    private fun rowOf(vararg holds: ReservationHold) =
        holds.drop(1).fold(row(ReservationRow.first(holds[0]))) { row, hold -> row(row.reserved(hold)) }

    @Test
    fun `a row names its members as they are stored, and leaves out what it has not`() {
        val held = """{"holds":[{"id":"h-1","tenantId":"acme","aggregateId":"u-1","requestId":"r-1","version":1,""" +
            """"expiresAt":100}]}"""
        ReservationRow.first(hold("h-1")).assert().isEqualTo(held)
        val row = row(held)
        row.conf.assert().isNull()
        row.holds.assert().containsExactly(hold("h-1"))

        val settled = """{"conf":{"tenantId":"acme","id":"u-1","version":1}}"""
        row.confirmed(alice, 1).assert().isEqualTo(settled)
        row(settled).conf.assert().isEqualTo(Conf(alice, 1))
        row(settled).holds.assert().isEmpty()
        ReservationRow.imported(bob).assert().isEqualTo("""{"conf":{"tenantId":"acme","id":"u-2","version":0}}""")

        row(settled).reserved(hold("h-2", version = 2)).assert().isEqualTo(
            """{"conf":{"tenantId":"acme","id":"u-1","version":1},"holds":[{"id":"h-2","tenantId":"acme",""" +
                """"aggregateId":"u-1","requestId":"r-1","version":2,"expiresAt":200}]}""",
        )
    }

    @Test
    fun `a row of a system scope holds aggregates of any tenant`() {
        val system = ReservationScope.of(type, "acme", "login", ReservationTenancy.SYSTEM)
        val other = ReservationHold("h-1", type.ref("other", "u-9"), "r-1", version = 1, sourceAppendId = null)
        ReservationRow.of(system, ReservationRow.first(other)).holds.single().owner.assert()
            .isEqualTo(type.ref("other", "u-9"))
    }

    /** A rolling upgrade: a node of this version must not drop what a later one put into a row. */
    @Test
    fun `what a later version put into a row and its holds stays through every change of them`() {
        val holdLater = """{"id":"h-1","tenantId":"acme","aggregateId":"u-1","requestId":"r-1","version":2,""" +
            """"expiresAt":200,"shard":{"b":1,"a":[2]}}"""
        val confLater = """{"tenantId":"acme","id":"u-1","version":1,"by":"n-1"}"""
        val row = row("""{"since":7,"conf":$confLater,"holds":[$holdLater]}""")
        val other = hold("h-2", version = 3)

        row(row.reserved(other)).let { changed ->
            changed.text.assert().contains(""""since":7""", confLater, holdLater)
            changed.abandoned("h-2").assert().contains(""""since":7""", confLater, holdLater).doesNotContain("h-2")
        }
        row.released(alice, 1).assert().isEqualTo("""{"since":7,"holds":[$holdLater]}""")
        row.confirmed(alice, 2).assert().contains(""""since":7""")
        row.imported(alice).assert().contains(""""since":7""", holdLater)
        // Nothing changed: the very text that was read, however another version lays it out.
        val spaced = row("""{ "since": 7, "conf": $confLater }""")
        spaced.abandoned("h-9").assert().isEqualTo(spaced.text)
        spaced.released(bob, 9).assert().isEqualTo(spaced.text)
        spaced.confirmed(alice, 1).assert().isEqualTo(spaced.text)
        // Once the row has nothing left it is deleted, with what this version does not know.
        spaced.released(alice, 1).assert().isNull()
    }

    /** A rolling upgrade: a node of an earlier version marks the hold of an id admission drew. Nothing reads it now. */
    @Test
    fun `a hold an earlier version marked as drawn is read as any other, and keeps its mark while it stays`() {
        val marked = """{"id":"h-1","tenantId":"acme","aggregateId":"u-1","requestId":"r-1","drawn":true,""" +
            """"version":1,"expiresAt":100}"""
        val row = row("""{"holds":[$marked]}""")
        row.holds.assert().containsExactly(hold("h-1"))

        row(row.reserved(hold("h-2", version = 2))).let { joined ->
            joined.text.assert().contains(marked)
            joined.holds.assert().containsExactly(hold("h-1"), hold("h-2", version = 2))
            joined.abandoned("h-2").assert().isEqualTo(row.text)
        }
        row(row.taken(hold("h-9", owner = "u-2")) { it.id == "h-1" }).let { taken ->
            taken.text.assert().contains(marked)
            taken.holds.assert().containsExactly(hold("h-1"), hold("h-9", owner = "u-2"))
        }
        row.taken(hold("h-9", owner = "u-2")).assert().isEqualTo(ReservationRow.first(hold("h-9", owner = "u-2")))
    }

    @Test
    fun `a commit takes the key from every other hold and from its own up to its version`() {
        val row = rowOf(hold("h-1"), hold("h-2", version = 2), hold("h-3", version = 3), hold("h-4", owner = "u-2"))
        row(row.confirmed(alice, 2)).let {
            it.conf.assert().isEqualTo(Conf(alice, 2))
            it.holds.map(ReservationHold::id).assert().containsExactly("h-3")
        }
        // An entry delivered late never lowers the version a release is compared with.
        row(row(row.confirmed(alice, 2)).confirmed(alice, 1)).conf.assert().isEqualTo(Conf(alice, 2))
        // A new hold that finds an earlier one standing makes that one the commit's, and joins it.
        row(row.reserved(hold("h-5", version = 5), standing = hold("h-2", version = 2))).let {
            it.conf.assert().isEqualTo(Conf(alice, 2))
            it.holds.map(ReservationHold::id).assert().containsExactly("h-3", "h-5")
        }
    }

    @Test
    fun `a release takes what its aggregate held up to its version, and nothing of another's`() {
        val confirmed = row(rowOf(hold("h-1")).confirmed(alice, 4))
        confirmed.released(alice, 3).assert().isEqualTo(confirmed.text)
        confirmed.released(bob, 9).assert().isEqualTo(confirmed.text)
        confirmed.released(alice, 4).assert().isNull()
        val held = rowOf(hold("h-1"), hold("h-2", version = 2), hold("h-3", owner = "u-2"))
        row(held.released(alice, 1)).holds.map(ReservationHold::id).assert().containsExactly("h-2", "h-3")
    }

    @Test
    fun `a takeover keeps the holds it is told to, and none by default`() {
        val row = rowOf(
            hold("h-1", owner = "u-2", request = "r-1"),
            hold("h-2", owner = "u-3", request = "r-2"),
            hold("h-3", owner = "u-4", request = "r-1"),
        )
        val taker = hold("h-9", request = "r-1")
        row(row.taken(taker) { it.requestId == taker.requestId }).holds.map(ReservationHold::id).assert()
            .containsExactly("h-1", "h-3", "h-9")
        // The row knows no request keys: a hold of the taker's request goes as any other unless the caller keeps it.
        row(row.taken(taker)).holds.map(ReservationHold::id).assert().containsExactly("h-9")
    }

    @Test
    fun `an import keeps the aggregate's own attempts, so giving one up never frees the key`() {
        val row = row(rowOf(hold("h-1")).imported(alice))
        row.conf.assert().isEqualTo(Conf(alice, ReservationRow.IMPORTED))
        row(row.abandoned("h-1")).conf.assert().isEqualTo(Conf(alice, ReservationRow.IMPORTED))
        row(row.released(alice, ReservationRow.IMPORTED)).conf.assert().isNull()
    }

    @Test
    fun `a commit never expires, and holds do with the last of them`() {
        val held = rowOf(hold("h-1"), hold("h-2", version = 2))
        held.isLive(199).assert().isTrue()
        held.isLive(200).assert().isFalse()
        row(held.confirmed(alice, 2)).isLive(Long.MAX_VALUE).assert().isTrue()
    }

    @Test
    fun `a row this version cannot read is refused by its scope, never read as a free key`() {
        val digest = scope.digestOf("alice@example.com")
        val hold = """"id":"h-1","tenantId":"acme","aggregateId":"u-1","requestId":"r-1","version":1,"expiresAt":100"""
        listOf(
            "",
            "{",
            "alice@example.com $digest",
            "[]",
            "null",
            "{}",
            """{"holds":[]}""",
            // An unrecognized JSON object with neither conf nor holds.
            """{"owner":"u-1","expiresAt":null,"version":3,"digest":"$digest"}""",
            """{"conf":null,"holds":[{$hold}]}""",
            """{"conf":"u-1"}""",
            """{"conf":{"tenantId":"acme","version":1}}""",
            """{"conf":{"tenantId":"acme","id":"","version":1}}""",
            """{"conf":{"tenantId":"acme","id":7,"version":1}}""",
            """{"conf":{"tenantId":"acme","id":"u-1","version":-1}}""",
            """{"conf":{"tenantId":"acme","id":"u-1","version":"1"}}""",
            """{"conf":{"tenantId":"acme","id":"u-1","version":4294967297}}""",
            """{"holds":{$hold}}""",
            """{"holds":["h-1"]}""",
            """{"holds":[{${hold.replace("\"version\":1", "\"version\":0")}}]}""",
            """{"holds":[{${hold.replace("100", "1.5")}}]}""",
            """{"holds":[{${hold.replace("\"requestId\":\"r-1\",", "")}}]}""",
        ).forEach { text ->
            val refused = assertThrows<IllegalStateException>(text) { ReservationRow.of(scope, text) }
            refused.stackTraceToString().assert().describedAs(text).contains("user.email")
                .doesNotContain("alice").doesNotContain(digest)
        }
    }

    /** A hold written before the field, or of a command no timer sent, has none: it says so by its absence alone. */
    @Test
    fun `a hold's source is written only when it has one, read back, and refused by its name when it is no id`() {
        val sourced = ReservationHold("h-1", type.ref("acme", "u-1"), "r-1", 1, "append-1", expiresAt = 9L)
        val without = ReservationHold("h-1", type.ref("acme", "u-1"), "r-1", 1, sourceAppendId = null, expiresAt = 9L)
        val text = ReservationRow.first(sourced)
        text.assert().endsWith(""""expiresAt":9,"sourceAppendId":"append-1"}]}""")
        ReservationRow.first(without).assert().doesNotContain("sourceAppendId")
        ReservationRow.of(scope, text).holds.assert().containsExactly(sourced)
        ReservationRow.of(scope, ReservationRow.first(without)).holds.assert().containsExactly(without)
        ReservationRow.of(scope, text.replace(""""append-1"""", "null")).holds.assert().containsExactly(without)
        sourced.until(11L).sourceAppendId.assert().isEqualTo("append-1")

        listOf("\"\"", "\" \"", "5", "{}").forEach { stored ->
            assertThrows<IllegalArgumentException> {
                ReservationRow.of(scope, text.replace(""""append-1"""", stored))
            }.message.assert().describedAs(stored).contains("sourceAppendId", "holds[0]")
        }
        assertThrows<IllegalArgumentException> {
            ReservationHold("h-1", type.ref("acme", "u-1"), "r-1", 1, sourceAppendId = " ")
        }.message.assert().contains("sourceAppendId")
    }
}
