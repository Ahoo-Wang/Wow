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

package me.ahoo.wow.api.wire

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration as KotlinDuration

/** The grammars of `Wow-Wait`, `Wow-Wait-Timeout` (decision D99) and `Wow-Scope` (decision D95). */
class HeaderGrammarTest {
    @Test
    fun `every hop form parses`() {
        WaitHeader.parse("accepted").hops.assert().containsExactly(Hop.accepted())
        WaitHeader.parse("committed").hops.assert().containsExactly(Hop.committed())
        WaitHeader.parse("committed(order)").hops.assert().containsExactly(Hop.committed("order"))
        WaitHeader.parse("snapshot").hops.assert().containsExactly(Hop.snapshot())
        WaitHeader.parse("snapshot(order)").hops.assert().containsExactly(Hop.snapshot("order"))
        WaitHeader.parse("handled(audit)").hops.assert().containsExactly(Hop.handled("audit"))
        WaitHeader.parse("handled(payment/order-saga.onPaid)").hops
            .assert().containsExactly(Hop.handled("order-saga.onPaid", "payment"))
        // The snapshot subscription's name is reserved under wow.; a subscription named snapshot is an application's.
        WaitHeader.parse("handled(wow.snapshot)").hops.assert().containsExactly(Hop.snapshot())
        WaitHeader.parse("handled(snapshot)").hops.assert().containsExactly(Hop.handled("snapshot"))
        // The store an aggregate's snapshot queries read: a hop of its own, reserved under wow. as the snapshot's is.
        WaitHeader.parse("queryable").hops.assert().containsExactly(Hop.queryable())
        WaitHeader.parse("QUERYABLE( order )").hops.assert().containsExactly(Hop.queryable("order"))
        WaitHeader.parse("handled(wow.queryable)").hops.assert().containsExactly(Hop.queryable())
        WaitHeader.formatHop(Hop.queryable()).assert().isEqualTo("queryable")
        WaitHeader.formatHop(Hop.queryable("order")).assert().isEqualTo("queryable(order)")
        Hop.queryable("order").toString().assert().isEqualTo("queryable(order)")
    }

    @Test
    fun `a chain parses in order, white space and case aside`() {
        WaitHeader.parse(" Handled( order / payment-saga ) >committed(inventory) ").hops.assert().containsExactly(
            Hop.handled("payment-saga", "order"),
            Hop.committed("inventory"),
        )
        WaitHeader.parse("committed").timeout.assert().isEqualTo(WaitPlan.DEFAULT_TIMEOUT)
    }

    @Test
    fun `format is the inverse of parse`() {
        val plans = listOf(
            WaitPlan.of(Hop.accepted()),
            WaitPlan.of(Hop.committed("order"), Hop.snapshot()),
            WaitPlan.of(Hop.handled("payment-saga", "order"), Hop.handled("audit"), Hop.snapshot("inventory")),
        )
        plans.forEach { plan -> WaitHeader.parse(WaitHeader.format(plan)).assert().isEqualTo(plan) }
        WaitHeader.format(plans[2]).assert()
            .isEqualTo("handled(order/payment-saga) > handled(audit) > snapshot(inventory)")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "soon", "committed(", "handled", "handled()", "handled(a/b/c)", "committed >", "x(y)",
            // Read by hand since #6815: what lies around the parentheses, and white space that is not ASCII's.
            "committed(x)y", "committed(x))", "committed((x)", "committed x", "commit ted", "committed(\u00A0order)",
            // A letter beyond ASCII's, and a control character below the tab, are neither a keyword's nor white space.
            "committé", "committed\u0001", "committed(\u0001order)",
        ],
    )
    fun `what is not a plan does not parse`(value: String) {
        assertThrownBy<IllegalArgumentException> { WaitHeader.parse(value) }
    }

    @Test
    fun `a hop reads ASCII white space around its tokens, and is read in time linear in its length`() {
        WaitHeader.parseHop("committed \t(\u000B order \r\n)").assert().isEqualTo(Hop.committed("order"))
        WaitHeader.parseHop("committed  ").assert().isEqualTo(Hop.committed())
        assertThrownBy<IllegalArgumentException> { WaitHeader.parseHop(" committed") }
        // #6815: the hop's pattern backtracked about n³/6 times over the white space of a hop left open.
        val open = "accepted(" + " ".repeat(WaitHeader.MAX_LENGTH - "accepted(x".length) + "x"
        assertTimeoutPreemptively(Duration.ofSeconds(1)) {
            assertThrownBy<IllegalArgumentException> { WaitHeader.parse(open) }.hasMessageContaining("Not a hop")
        }
    }

    @Test
    fun `a plan longer than its bound, or of more hops, is refused before a hop is read`() {
        WaitHeader.parse(List(WaitHeader.MAX_HOPS) { "committed" }.joinToString(">")).hops.size
            .assert().isEqualTo(WaitHeader.MAX_HOPS)
        assertThrownBy<IllegalArgumentException> {
            WaitHeader.parse(List(WaitHeader.MAX_HOPS + 1) { "committed" }.joinToString(">"))
        }.hasMessage("A wait plan has at most ${WaitHeader.MAX_HOPS} hops; this one has ${WaitHeader.MAX_HOPS + 1}.")
        val long = WaitHeader.MAX_LENGTH + 1
        assertThrownBy<IllegalArgumentException> { WaitHeader.parse("x".repeat(long)) }
            .hasMessage("A wait plan is at most ${WaitHeader.MAX_LENGTH} characters; this one has $long.")
    }

    @Test
    fun `timeouts are milliseconds, seconds, minutes or ISO-8601`() {
        WaitHeader.parseTimeout("500ms").assert().isEqualTo(500.milliseconds)
        WaitHeader.parseTimeout("10s").assert().isEqualTo(10.seconds)
        WaitHeader.parseTimeout("2m").assert().isEqualTo(2.minutes)
        WaitHeader.parseTimeout("PT1.5S").assert().isEqualTo(1500.milliseconds)
        WaitHeader.formatTimeout(10.seconds).assert().isEqualTo("10s")
        WaitHeader.formatTimeout(1500.milliseconds).assert().isEqualTo("1500ms")
        WaitHeader.parseTimeout("1ms").assert().isEqualTo(1.milliseconds)
        // One form for each unit, with no space before it; nothing below a millisecond or non-finite.
        listOf(
            "0s", "0ms", "0m", "PT0S", "-PT1S", "10", "ten seconds", "10h", "10 s", "500 ms", "PT0.0001S",
            "1000000001ms", "1000000000s", "1000000000m", "10000000000", "0000000001s", "PT9223372036854775807S",
            "", "   ", "1", "ms", "s", "m", "10msx", "10mx", "10xs", "10MS", "10S", "10M", "-5s", "+5s",
        ).forEach { value ->
            assertThrownBy<IllegalArgumentException> { WaitHeader.parseTimeout(value) }
        }
        // Whitespace around short and ISO-8601 forms, leading zeros, and 9-digit boundaries.
        WaitHeader.parseTimeout("  500ms  ").assert().isEqualTo(500.milliseconds)
        WaitHeader.parseTimeout("\t10s\n").assert().isEqualTo(10.seconds)
        WaitHeader.parseTimeout(" 2m ").assert().isEqualTo(2.minutes)
        WaitHeader.parseTimeout("  PT1.5S  ").assert().isEqualTo(1500.milliseconds)
        WaitHeader.parseTimeout("0010s").assert().isEqualTo(10.seconds)
        WaitHeader.parseTimeout("000000001s").assert().isEqualTo(1.seconds)
        WaitHeader.parseTimeout("999999999m").assert().isEqualTo(999_999_999.minutes)
        assertThrownBy<IllegalArgumentException> { WaitHeader.parseTimeout("10h") }
            .hasMessage("Not a timeout: '10h'; write 500ms, 10s or an ISO-8601 duration.")
        assertThrownBy<IllegalArgumentException> { WaitHeader.parseTimeout("0ms") }
            .hasMessage("A wait timeout is finite and one millisecond or more: '0ms'.")
    }

    @Test
    fun `formatTimeout writes what parseTimeout reads across the 9-digit boundary and rejects invalid durations (#9183)`() {
        val cases = listOf(
            1.milliseconds to "1ms",
            999_999_999.milliseconds to "999999999ms",
            1_000_000_000.milliseconds to "1000000s",
            999_999_999.seconds to "999999999s",
            30.days to "2592000s",
            1_000_000_001.milliseconds to "PT1000000.001S",
            1_000_000_010.milliseconds to "PT1000000.01S",
            1_000_000_500.milliseconds to "PT1000000.5S",
            (30.days + 500.milliseconds) to "PT2592000.5S",
            1_000_000_000.seconds to "PT1000000000S",
            9_007_199_254_740_991.milliseconds to "PT9007199254740.991S",
            4_611_686_018_427_387_902L.milliseconds to "PT4611686018427387.902S",
            // Sub-millisecond precision is preserved through ISO-8601 fractional seconds (#9401).
            (1.milliseconds + 1.nanoseconds) to "PT0.001000001S",
            (1.milliseconds + 500.microseconds) to "PT0.0015S",
            (1.seconds + 500.nanoseconds) to "PT1.0000005S",
            (10.seconds + 250.microseconds) to "PT10.00025S",
            (1_000_000.seconds + 1.nanoseconds) to "PT1000000.000000001S",
        )
        cases.forEach { (timeout, expected) ->
            val formatted = WaitHeader.formatTimeout(timeout)
            formatted.assert().isEqualTo(expected)
            WaitHeader.parseTimeout(formatted).assert().isEqualTo(timeout)
        }
        // Round-trip ISO-8601 inputs accepted by parseTimeout.
        listOf("P30DT0.5S", "P400D", "16666m", "999999999ms", "1000000s", "PT1.0000005S").forEach { sent ->
            val parsed = WaitHeader.parseTimeout(sent)
            val again = WaitHeader.formatTimeout(parsed)
            WaitHeader.parseTimeout(again).assert().isEqualTo(parsed)
        }
        // ISO-8601 inputs beyond Kotlin or java.time capacity, or negative, are refused as IllegalArgumentException.
        listOf(
            "PT9223372036854775.808S",
            "PT9223372036854776S",
            "PT99999999999999999999S",
            "PT-9223372036854775.808S",
            "PT-500S",
        ).forEach { invalid ->
            assertThrownBy<IllegalArgumentException> { WaitHeader.parseTimeout(invalid) }
        }
        // Sub-millisecond, zero, negative and infinite durations are refused by formatTimeout.
        listOf(
            KotlinDuration.ZERO,
            (-1).seconds,
            500.microseconds,
            KotlinDuration.INFINITE,
        ).forEach { invalid ->
            assertThrownBy<IllegalArgumentException> { WaitHeader.formatTimeout(invalid) }
        }
    }

    @Test
    fun `Wow-Scope members are optional strings or tokens`() {
        ScopeHeader.parse("""tenant="t1", owner="u1", space="s1"""")
            .assert().isEqualTo(TargetScope("t1", Scope("u1", "s1")))
        ScopeHeader.parse("owner=u1").assert().isEqualTo(TargetScope(null, Scope("u1")))
        ScopeHeader.parse("""space="a \"b\" \\ c"""").scope?.spaceId.assert().isEqualTo("""a "b" \ c""")
        val target = TargetScope("t1", Scope("u\"1", "s1"))
        ScopeHeader.parse(ScopeHeader.format(target)).assert().isEqualTo(target)
    }

    @Test
    fun `a Wow-Scope that names neither an owner nor a space keeps the sender's own scope`() {
        // A tenant alone acts there in the sender's own owner and space: no scope of the target's (#7498).
        ScopeHeader.parse("""tenant="t1"""").assert().isEqualTo(TargetScope("t1"))
        ScopeHeader.format(TargetScope("t1")).assert().isEqualTo("""tenant="t1"""")
        // Naming an owner or a space names the scope as a whole: a member it leaves out is none.
        ScopeHeader.parse("""tenant="t1", owner="u1"""").assert().isEqualTo(TargetScope("t1", Scope("u1")))
        ScopeHeader.parse("""space="s1"""").assert().isEqualTo(TargetScope(null, Scope(spaceId = "s1")))
    }

    @Test
    fun `?0 names no owner or no space, and both are written for none`() {
        ScopeHeader.parse("""tenant="t1", owner=?0, space=?0""").assert().isEqualTo(TargetScope("t1", Scope.NONE))
        ScopeHeader.format(TargetScope("t1", Scope.NONE)).assert().isEqualTo("""tenant="t1", owner=?0, space=?0""")
        ScopeHeader.format(TargetScope(scope = Scope.NONE)).assert().isEqualTo("owner=?0, space=?0")
        // One member of none names the scope, the member it leaves out being none as well.
        ScopeHeader.parse("owner=?0").assert().isEqualTo(TargetScope(scope = Scope.NONE))
        ScopeHeader.parse("""owner=?0, space="s1"""").assert().isEqualTo(TargetScope(scope = Scope(spaceId = "s1")))
        ScopeHeader.parse("""space=?0,owner="u1"""").assert().isEqualTo(TargetScope(scope = Scope("u1")))
        ScopeHeader.parseQuery("tenant=*, owner=?0, space=?0").assert()
            .isEqualTo(ScopeHeader.QueryTarget(TargetScope(scope = Scope.NONE), CrossTenant.ALL))
    }

    @Test
    fun `an id outside printable ASCII is a Display String, read as the id it spells (#7700)`() {
        ScopeHeader.parse("""owner=%"%e5%bc%a0%e4%b8%89"""").assert().isEqualTo(TargetScope(scope = Scope("张三")))
        // A Display String and a string that spell one id mean the same; a backslash is itself in a Display String.
        ScopeHeader.parse("""tenant=%"t1", space=%"a\b"""").assert()
            .isEqualTo(ScopeHeader.parse("""tenant="t1", space="a\\b""""))
        ScopeHeader.parse("""space=%"a b %25%22"""").scope?.spaceId.assert().isEqualTo("a b %\"")
        // A tenant in a list, on a query route.
        ScopeHeader.parseQuery("""tenant=("t1" %"%e5%bc%a0"), owner=?0""").assert().isEqualTo(
            ScopeHeader.QueryTarget(TargetScope(scope = Scope.NONE), CrossTenant(setOf("t1", "张"))),
        )
    }

    @Test
    fun `each id is written as a string when a string holds it, else as a Display String (#7700)`() {
        // Every id written before is written as before.
        ScopeHeader.format(TargetScope("acme corp", Scope("o\"neil"))).assert()
            .isEqualTo("""tenant="acme corp", owner="o\"neil"""")
        ScopeHeader.format(TargetScope("张", Scope(spaceId = "é"))).assert()
            .isEqualTo("""tenant=%"%e5%bc%a0", space=%"%c3%a9"""")
        // A quote and a percent sign are escaped, and nothing else that is printable.
        ScopeHeader.format(TargetScope(scope = Scope("é\"%\\ x"))).assert().isEqualTo("""owner=%"%c3%a9%22%25\ x"""")
        // UTF-16 that no UTF-8 encodes is no id a header can name.
        assertThrownBy<IllegalArgumentException> { ScopeHeader.format(TargetScope("t\uD800")) }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // An escape is % and two lowercase hex digits; the bytes are UTF-8; the id is not blank.
            "owner=%\"%E5%BC%A0\"", "owner=%\"%e\"", "owner=%\"%zz\"", "owner=%\"%ff\"", "owner=%\"%c3\"",
            "owner=%\"%20\"", "owner=%\"\"", "owner=%\"%", "owner=%\"%a",
            // A byte outside printable ASCII is escaped, never raw; the Display String opens and closes.
            "owner=%\"ü\"", "owner=%\"a\tb\"", "owner=%\"u1", "owner=%u1", "owner=%", "owner=%\"u1\";x=1",
            "tenant=(t1 %\"%E5\")",
        ],
    )
    fun `a Display String that does not decode does not parse (#7700)`(value: String) {
        assertThrownBy<IllegalArgumentException> { ScopeHeader.parseQuery(value) }
    }

    @Test
    fun `no id holds a control character or a line separator, read or written`() {
        // C0, DEL and C1: a line of the audit log or a NUL a store keeps no more than it reads (#7498 review), and the
        // line and paragraph separators, which break a line in most viewers as a line feed does.
        listOf("a\tb", "a\u0000", "a\u007f", "a\u0085", "\n", "a\u2028b", "b\u2029").forEach { id ->
            assertThrownBy<IllegalArgumentException> { ScopeHeader.format(TargetScope(scope = Scope(id))) }
            assertThrownBy<IllegalArgumentException> { ScopeHeader.format(TargetScope(id)) }
        }
        // A format character is kept: an id in some scripts holds a zero-width joiner or a direction mark.
        listOf("a\u200db", "\u200f\u05d0").forEach { id ->
            ScopeHeader.parse(ScopeHeader.format(TargetScope(scope = Scope(id)))).assert()
                .isEqualTo(TargetScope(scope = Scope(id)))
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "owner=%\"a%09b\"", "owner=%\"%00\"", "owner=%\"a%0ab\"", "space=%\"%7f\"", "owner=%\"%c2%80\"",
            "owner=%\"%c2%85x\"", "tenant=%\"t%0d\"", "tenant=(t1 %\"t%0a\")", "owner=%\"a%e2%80%a8b\"",
            "space=%\"s%e2%80%a9\"",
        ],
    )
    fun `a Display String decoding to a control character or a line separator does not parse`(value: String) {
        assertThrownBy<IllegalArgumentException> { ScopeHeader.parseQuery(value) }
    }

    @Test
    fun `only the bare token * is every tenant, and no writer writes an id *`() {
        ScopeHeader.parseQuery("tenant=*").crossTenant.assert().isEqualTo(CrossTenant.ALL)
        assertThrownBy<IllegalArgumentException> { ScopeHeader.format(TargetScope("*")) }
        // A tenant id that only starts with one is an id, a token's included.
        ScopeHeader.format(TargetScope("*t1")).assert().isEqualTo("tenant=\"*t1\"")
        ScopeHeader.parse("tenant=*abc").assert().isEqualTo(TargetScope("*abc"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "tenant=\"*\"", "tenant=%\"*\"", "tenant=%\"%2a\"", "tenant=(\"*\")", "tenant=(* t1)", "tenant=(t1 %\"*\")",
            "tenant=(*)",
        ],
    )
    fun `a string, a Display String or a list that spells * names no tenant`(value: String) {
        assertThrownBy<IllegalArgumentException> { ScopeHeader.parseQuery(value) }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // True is no scope a member can name, nor is a bare key (RFC 8941's true).
            "owner=?1", "space=?1", "owner", "owner=?", "owner=?0;x=1", "owner=?00", "owner=?0 space=?0",
            // A target names a tenant or leaves it out: no tenant is no target's.
            "tenant=?0", "tenant=?1", "tenant=(?0)", "tenant=(t1 ?0)", "owner=(?0)",
        ],
    )
    fun `a Boolean other than ?0 on owner or space does not parse`(value: String) {
        assertThrownBy<IllegalArgumentException> { ScopeHeader.parseQuery(value) }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "owner", "owner=", "region=eu", "owner=u1;x=1", "owner=\"u1", "owner=u1,", "Owner=u1",
            "owner=\"\"", "owner=1", "owner=u1 space=s1",
            // A member given twice: no proxy that appends one chooses the scope.
            "owner=\"u1\",owner=\"u2\"", "tenant=a, tenant=b", "owner=?0, owner=u1",
        ],
    )
    fun `what is not such a dictionary does not parse`(value: String) {
        assertThrownBy<IllegalArgumentException> { ScopeHeader.parse(value) }
    }

    @Test
    fun `on a query route Wow-Scope tenant may name every tenant or a list of them`() {
        ScopeHeader.parseQuery("tenant=*, owner=u1").assert().isEqualTo(
            ScopeHeader.QueryTarget(TargetScope(scope = Scope("u1")), CrossTenant.ALL),
        )
        ScopeHeader.parseQuery("""tenant=( "t1"  t2 "t1" )""").crossTenant
            .assert().isEqualTo(CrossTenant(setOf("t1", "t2")))
        ScopeHeader.parseQuery("""tenant="t1"""").assert()
            .isEqualTo(ScopeHeader.QueryTarget(TargetScope("t1"), null))
        // Every tenant, in the sender's own owner and space.
        ScopeHeader.parseQuery("tenant=*").assert().isEqualTo(ScopeHeader.QueryTarget(TargetScope(), CrossTenant.ALL))
        ScopeHeader.parseQuery("tenant=*t1").targetScope.tenantId.assert().isEqualTo("*t1")
        CrossTenant(setOf("t1")).covers("t2").assert().isFalse()
        CrossTenant.ALL.covers("t2").assert().isTrue()
    }

    @ParameterizedTest
    @ValueSource(strings = ["tenant=*", "tenant=(t1 t2)", "tenant=(t1)"])
    fun `a command or a state read never names several tenants`(value: String) {
        assertThrownBy<IllegalArgumentException> { ScopeHeader.parse(value) }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "tenant=()", "tenant=(t1", "tenant=(\"t1\"\"t2\")", "tenant=(t1;x=1)", "tenant=(t1);x=1",
            "owner=(u1)", "tenant=(\"\")", "tenant=(t1 ü)",
        ],
    )
    fun `a malformed tenant list does not parse`(value: String) {
        assertThrownBy<IllegalArgumentException> { ScopeHeader.parseQuery(value) }
    }

    @Test
    fun `an accepted hop may name its context`() {
        WaitHeader.parse("accepted(order)").hops.assert().containsExactly(Hop.accepted("order"))
        WaitHeader.formatHop(Hop.accepted("order")).assert().isEqualTo("accepted(order)")
        WaitHeader.formatHop(Hop.committed()).assert().isEqualTo("committed")
    }

    @Test
    fun `Wow-Scope reads tokens, keys with symbols, tabs and escapes`() {
        ScopeHeader.parse("owner=*u1/a:b,\tspace=s_1").assert().isEqualTo(TargetScope(null, Scope("*u1/a:b", "s_1")))
        ScopeHeader.parse("owner=u1 ,space=s1").scope.assert().isEqualTo(Scope("u1", "s1"))
        // A token's letters are ASCII, either case.
        ScopeHeader.parse("owner=Ab1Z").scope?.ownerId.assert().isEqualTo("Ab1Z")
        // A key RFC 8941 allows but Wow-Scope does not take.
        assertThrownBy<IllegalArgumentException> { ScopeHeader.parse("*x.y-z_1=a") }
        ScopeHeader.format(TargetScope(scope = Scope(spaceId = "s1"))).assert().isEqualTo("space=\"s1\"")
        ScopeHeader.format(TargetScope(scope = Scope(ownerId = "a\\b"))).assert().isEqualTo("owner=\"a\\\\b\"")
        // A target of neither a tenant nor a scope is no target: nothing to write.
        assertThrownBy<IllegalArgumentException> { ScopeHeader.format(TargetScope()) }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "owner u1", "owner=u1 space=s1", "owner=\"a\\nb\"", "owner=\"a\u0001\"", "owner=\"ü\"", "owner=@x",
            "1owner=u1", "owner=\"a\\", " ",
            // A token is ASCII (RFC 8941): a letter or * first, then token characters, as a string is printable ASCII.
            "owner=ü", "owner=uü", "owner=u\u0661", "tenant=Ω1",
        ],
    )
    fun `what breaks the dictionary grammar does not parse`(value: String) {
        assertThrownBy<IllegalArgumentException> { ScopeHeader.parse(value) }
    }
}
