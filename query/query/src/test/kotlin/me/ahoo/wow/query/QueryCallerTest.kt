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

package me.ahoo.wow.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class QueryCallerTest {
    @Test
    fun `scope accumulates with AND and never changes the original caller`() {
        val original = QueryCaller(Caller(subject = "alice"))
        val tenant = TenantIdFilter("tenant")
        val owner = OwnerIdFilter("owner")
        val scoped = original.withScope(QueryScope(declared = tenant))
            .withScope(QueryScope(declared = owner))
            .withScope(QueryScope.NONE)

        original.scope.filter.assert().isSameAs(MatchAllFilter)
        scoped.scope.filter.assert().isEqualTo(AndFilter(listOf(tenant, owner)))
        scoped.subject.assert().isEqualTo("alice")
    }

    @Test
    fun `the scope keeps its authenticated and declared halves apart`() {
        val tenant = TenantIdFilter("tenant")
        val owner = OwnerIdFilter("owner")
        val space = SpaceIdFilter("space")
        val scope = QueryScope(authenticated = tenant).append(QueryScope(declared = owner))
            .append(QueryScope(authenticated = space))

        scope.authenticated.assert().isEqualTo(AndFilter(listOf(tenant, space)))
        scope.declared.assert().isEqualTo(owner)
        scope.filter.assert().isEqualTo(AndFilter(listOf(AndFilter(listOf(tenant, space)), owner)))
        // A match-all half adds no node.
        QueryScope(authenticated = tenant).filter.assert().isSameAs(tenant)
        QueryScope(declared = owner).filter.assert().isSameAs(owner)
        QueryScope.NONE.filter.assert().isSameAs(MatchAllFilter)
        QueryScope.NONE.append(QueryScope.NONE).assert().isEqualTo(QueryScope.NONE)
        QueryScopeProvenance.entries.assert().containsExactly(
            QueryScopeProvenance.AUTHENTICATED,
            QueryScopeProvenance.DECLARED,
        )
    }

    @Test
    fun `entry is in process until stated and in-process queries drop the caller, scope and entry`() {
        val http = QueryCaller(
            Caller(subject = "alice", attributes = mapOf("dept" to listOf("eng"))),
            entry = QueryEntry.HTTP,
        ).withScope(QueryScope(declared = TenantIdFilter("tenant"))).withSelection(IdFilter("a1"))
        QueryCaller().entry.assert().isEqualTo(QueryEntry.IN_PROCESS)
        QueryCaller.IN_PROCESS.entry.assert().isEqualTo(QueryEntry.IN_PROCESS)
        QueryCaller.IN_PROCESS.scope.assert().isEqualTo(QueryScope.NONE)
        http.entry.assert().isEqualTo(QueryEntry.HTTP)

        val nested = http.inProcess()
        nested.entry.assert().isEqualTo(QueryEntry.IN_PROCESS)
        nested.scope.filter.assert().isSameAs(MatchAllFilter)
        nested.selection.assert().isSameAs(MatchAllFilter)
        nested.caller.assert().isNull()
        nested.subject.assert().isNull()
        nested.attributes.assert().isEmpty()
        http.subject.assert().isEqualTo("alice")
        http.tenantId.assert().isEqualTo(Caller.DEFAULT_TENANT)
    }

    @Test
    fun `a route selection accumulates apart from the scope`() {
        val caller = QueryCaller.IN_PROCESS.withSelection(IdFilter("a1"))
        caller.selection.assert().isEqualTo(IdFilter("a1"))
        caller.scope.filter.assert().isSameAs(MatchAllFilter)
        caller.withSelection(MatchAllFilter).assert().isSameAs(caller)
        caller.withSelection(OwnerIdFilter("o1")).selection
            .assert().isEqualTo(AndFilter(listOf(IdFilter("a1"), OwnerIdFilter("o1"))))
    }

    @Test
    fun `a plain caller names no other scope and compares by value`() {
        val alice = Caller(tenantId = "t1", subject = "alice")
        val plain = QueryCaller.of(alice, QueryEntry.HTTP)
        plain.caller.assert().isSameAs(alice)
        plain.entry.assert().isEqualTo(QueryEntry.HTTP)
        plain.crossTenant.assert().isNull()
        plain.targetScope.assert().isNull()
        QueryCaller.of(alice).entry.assert().isEqualTo(QueryEntry.IN_PROCESS)
        plain.assert().isEqualTo(QueryCaller.of(alice, QueryEntry.HTTP))
        plain.hashCode().assert().isEqualTo(QueryCaller.of(alice, QueryEntry.HTTP).hashCode())
        plain.assert().isNotEqualTo(plain.copy(crossTenant = CrossTenant.ALL))
        plain.assert().isNotEqualTo(alice)
        plain.copy(entry = QueryEntry.IN_PROCESS).entry.assert().isEqualTo(QueryEntry.IN_PROCESS)
        plain.toString().assert().contains("alice").contains("HTTP")
    }

    @Test
    fun `a caller that reveals DISPLAY values should be trusted code or a service, never an end caller`() {
        assertThrows<IllegalArgumentException> {
            QueryCaller(Caller(tenantId = "t1", subject = "alice"), QueryEntry.HTTP, revealsDisplay = true)
        }.message.assert().contains("end caller")
        // The refusal names the caller's attributes, never their values (#8118); so does the caller's text.
        val claimed = Caller(tenantId = "t1", subject = "alice", attributes = mapOf("email" to listOf("a@b.c")))
        assertThrows<IllegalArgumentException> { QueryCaller(claimed, QueryEntry.HTTP, revealsDisplay = true) }
            .message.assert().contains("attributes=[email]").doesNotContain("a@b.c")
        QueryCaller.of(claimed).toString().assert().contains("attributes=[email]").doesNotContain("a@b.c")
        assertThrows<IllegalArgumentException> {
            QueryCaller.of(Caller(tenantId = "t1", subject = "alice")).copy(revealsDisplay = true)
        }
        QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = true).revealsDisplay.assert().isTrue()
        QueryCaller(Caller.ofService("billing", "t1"), QueryEntry.HTTP, revealsDisplay = true).revealsDisplay
            .assert().isTrue()
        QueryCaller.IN_PROCESS.revealsDisplay.assert().isFalse()
        QueryCaller.of(Caller.ofService("billing", "t1")).revealsDisplay.assert().isFalse()
    }

    @Test
    fun `a caller a calling service vouches for should keep it through its scope and selection, and compare by it`() {
        // #7729: a peer's read for a caller's request; trusted code, with no caller, is vouched for by nobody.
        val alice = QueryCaller.of(Caller(tenantId = "t1", subject = "alice"), QueryEntry.HTTP)
        val vouched = alice.copy(vouched = true)
        alice.vouched.assert().isFalse()
        vouched.withScope(QueryScope(authenticated = TenantIdFilter("t1"))).vouched.assert().isTrue()
        vouched.withSelection(IdFilter("a1")).vouched.assert().isTrue()
        vouched.inProcess().assert().isSameAs(QueryCaller.IN_PROCESS)
        vouched.assert().isNotEqualTo(alice)
        vouched.hashCode().assert().isNotEqualTo(alice.hashCode())
        vouched.toString().assert().contains("vouched=true")
        assertThrows<IllegalArgumentException> { QueryCaller(entry = QueryEntry.HTTP, vouched = true) }
            .message.assert().contains("has a caller")
    }

    @Test
    fun `a revealing caller should keep it through its scope, selection and entry, and a nested lookup drop it`() {
        val revealing = QueryCaller.IN_PROCESS.copy(revealsDisplay = true)
        revealing.withScope(QueryScope(authenticated = TenantIdFilter("t1"))).revealsDisplay.assert().isTrue()
        revealing.withSelection(IdFilter("a1")).revealsDisplay.assert().isTrue()
        revealing.copy(entry = QueryEntry.UNBOUNDED).revealsDisplay.assert().isTrue()
        revealing.inProcess().assert().isSameAs(QueryCaller.IN_PROCESS)
        revealing.inProcess().revealsDisplay.assert().isFalse()
        revealing.assert().isNotEqualTo(QueryCaller.IN_PROCESS)
        revealing.hashCode().assert().isNotEqualTo(QueryCaller.IN_PROCESS.hashCode())
        revealing.toString().assert().contains("revealsDisplay=true")
    }
}
