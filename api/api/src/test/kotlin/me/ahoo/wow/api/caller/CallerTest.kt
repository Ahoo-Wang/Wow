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

package me.ahoo.wow.api.caller

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Scope
import org.junit.jupiter.api.Test

class CallerTest {
    @Test
    fun `an anonymous caller is in the default tenant with no scope and records no operator`() {
        Caller.ANONYMOUS.tenantId.assert().isEqualTo(Caller.DEFAULT_TENANT)
        Caller.ANONYMOUS.scope.assert().isEqualTo(Scope.NONE)
        Caller.ANONYMOUS.subject.assert().isNull()
        Caller.ANONYMOUS.toOperator().assert().isNull()
        Caller.ANONYMOUS.toOperator(actedElsewhere = true).assert().isNull()
    }

    @Test
    fun `the operator is the subject in the caller's own tenant, and nothing else of it`() {
        val caller = Caller(
            tenantId = "t1",
            scope = Scope("alice", "home"),
            subject = "alice",
            crossScope = true,
            attributes = mapOf("roles" to listOf("admin")),
        )
        caller.toOperator().assert().isEqualTo(Operator("alice", "t1"))
        // Allowed to act elsewhere is not acting elsewhere: only a named target marks the operator.
        caller.toOperator(actedElsewhere = true).assert().isEqualTo(Operator("alice", "t1", actedElsewhere = true))
    }

    @Test
    fun `an owner should be its subject and its scope's owner, in the default tenant unless it names one`() {
        Caller.owner("alice").assert().isEqualTo(Caller.of(subject = "alice", scope = Scope(ownerId = "alice")))
        Caller.owner("alice", "t1").assert()
            .isEqualTo(Caller.of(tenantId = "t1", subject = "alice", scope = Scope(ownerId = "alice")))
    }

    @Test
    fun `a caller's roles are its roles attribute, given once`() {
        val editor = Caller.of(subject = "e1", roles = listOf("editor", "auditor"))
        editor.roles.assert().containsExactly("editor", "auditor")
        editor.attributes[Caller.ROLES].assert().containsExactly("editor", "auditor")
        editor.hasRole("editor").assert().isTrue()
        editor.hasRole("admin").assert().isFalse()
        Caller.of(subject = "e1", attributes = mapOf(Caller.ROLES to listOf("editor"))).assert().isEqualTo(
            Caller.of(subject = "e1", roles = listOf("editor")),
        )
        Caller.ANONYMOUS.roles.assert().isEmpty()
        Caller.of(subject = "e1", attributes = mapOf("departments" to listOf("hr")), roles = listOf("editor"))
            .attributes.keys.assert().containsExactlyInAnyOrder("departments", Caller.ROLES)
        assertThrownBy<IllegalArgumentException> {
            Caller.of(attributes = mapOf(Caller.ROLES to listOf("a")), roles = listOf("b"))
        }
    }

    @Test
    fun `a caller's roles are known unless it says otherwise, and unknown ones are none`() {
        val alice = Caller.of(subject = "alice", attributes = mapOf(Caller.APP to listOf("console")))
        alice.rolesKnown.assert().isTrue()
        Caller.ANONYMOUS.rolesKnown.assert().isTrue()
        Caller.ofService("billing").rolesKnown.assert().isTrue()

        val vouched = Caller.of(subject = "alice", attributes = alice.attributes, rolesKnown = false)
        vouched.rolesKnown.assert().isFalse()
        // Outside a policy's closure, asking for a role answers none and never throws.
        vouched.roles.assert().isEmpty()
        vouched.hasRole("admin").assert().isFalse()
        vouched.app.assert().isEqualTo("console")
        // Two callers that differ in it are not one, and a copy keeps it.
        vouched.assert().isNotEqualTo(alice)
        vouched.toString().assert().contains("rolesKnown=false")
        vouched.copyWith(tenantId = "t1", scope = Scope("alice")).rolesKnown.assert().isFalse()
        vouched.copyWith(rolesKnown = true).assert().isEqualTo(alice)

        assertThrownBy<IllegalArgumentException> {
            Caller.of(subject = "alice", roles = listOf("editor"), rolesKnown = false)
        }.hasMessageContaining("roles are unknown")
        assertThrownBy<IllegalArgumentException> {
            Caller.of(subject = "alice", attributes = mapOf(Caller.ROLES to listOf("editor")), rolesKnown = false)
        }.hasMessageContaining("roles are unknown")
    }

    @Test
    fun `a caller's credential kind is its credentialKind attribute, given once and matched exactly`() {
        val person = Caller.of(subject = "alice", credentialKind = CredentialKind.PERSON)
        person.credentialKind.assert().isEqualTo(CredentialKind.PERSON)
        person.attributes[Caller.CREDENTIAL_KIND].assert().containsExactly("person")
        person.assert().isEqualTo(
            Caller.of(subject = "alice", attributes = mapOf(Caller.CREDENTIAL_KIND to listOf("person"))),
        )
        person.toString().assert().contains(Caller.CREDENTIAL_KIND).doesNotContain("person")

        val workload = Caller.of(subject = "ak-1", roles = listOf("reader"), credentialKind = CredentialKind.WORKLOAD)
        workload.credentialKind.assert().isEqualTo(CredentialKind.WORKLOAD)
        workload.roles.assert().containsExactly("reader")
        workload.attributes[Caller.CREDENTIAL_KIND].assert().containsExactly("workload")

        Caller.ANONYMOUS.credentialKind.assert().isNull()
        Caller.ofService("billing").credentialKind.assert().isNull()

        listOf(
            emptyList(),
            listOf(""),
            listOf("PERSON"),
            listOf("WORKLOAD"),
            listOf("user"),
            listOf("person", "workload"),
        ).forEach { raw ->
            Caller.of(subject = "alice", attributes = mapOf(Caller.CREDENTIAL_KIND to raw))
                .credentialKind.assert().describedAs("raw=$raw").isNull()
        }

        assertThrownBy<IllegalArgumentException> {
            Caller.of(
                attributes = mapOf(Caller.CREDENTIAL_KIND to listOf("person")),
                credentialKind = CredentialKind.WORKLOAD,
            )
        }
    }

    @Test
    fun `a system operator names its component`() {
        Operator.system("timers").assert().isEqualTo(Operator("system:timers", Caller.DEFAULT_TENANT))
        Operator.system("ledger", "t1").tenantId.assert().isEqualTo("t1")
        assertThrownBy<IllegalArgumentException> { Operator.system(" ") }
    }

    @Test
    fun `callers and operators check their facts`() {
        assertThrownBy<IllegalArgumentException> { Caller(" ") }
        assertThrownBy<IllegalArgumentException> { Caller(subject = " ") }
        assertThrownBy<IllegalArgumentException> { Operator(" ", "t1") }
        assertThrownBy<IllegalArgumentException> { Operator("alice", "") }
    }

    @Test
    fun `a service identity names its subject, and no other caller is one`() {
        Caller.ANONYMOUS.service.assert().isFalse()
        Caller(subject = "service:basket", service = true).service.assert().isTrue()
        assertThrownBy<IllegalArgumentException> { Caller(service = true) }
        val basket = Caller.ofService("basket", "t1")
        basket.assert().isEqualTo(Caller(tenantId = "t1", subject = "service:basket", service = true))
        Caller.ofService("basket").tenantId.assert().isEqualTo(Caller.DEFAULT_TENANT)
    }

    @Test
    fun `a caller reaches its whole tenant without an owner, and only when that is stated`() {
        val guest = Caller.of("t1", subject = "guest")
        val clerk = Caller.of("t1", subject = "clerk", tenantLevel = true)
        Caller.ANONYMOUS.reachesWholeTenant().assert().isFalse()
        guest.tenantLevel.assert().isFalse()
        guest.reachesWholeTenant().assert().isFalse()
        clerk.reachesWholeTenant().assert().isTrue()
        clerk.reachesWholeTenant(Scope(spaceId = "s1")).assert().isTrue()
        // A service acting as itself and a caller that may act across scopes state it by what they are.
        Caller.ofService("shipping", "t1").reachesWholeTenant().assert().isTrue()
        Caller.of("t1", subject = "admin", crossScope = true).reachesWholeTenant().assert().isTrue()
        // Acting in an owner's scope, none of them does.
        listOf(clerk, Caller.ofService("shipping"), Caller.of(subject = "admin", crossScope = true)).forEach {
            it.reachesWholeTenant(Scope("alice")).assert().describedAs("$it").isFalse()
        }
        // Two callers that differ in it are not one, and no claim of its name grants it.
        clerk.assert().isNotEqualTo(Caller.of("t1", subject = "clerk"))
        clerk.toString().assert().contains("tenantLevel=true")
        Caller.of(attributes = mapOf("tenantLevel" to listOf("true"))).tenantLevel.assert().isFalse()
    }

    @Test
    fun `an owner rules the tenant level out`() {
        assertThrownBy<IllegalArgumentException> { Caller.of(scope = Scope("alice"), tenantLevel = true) }
        val clerk = Caller.of(subject = "clerk", tenantLevel = true)
        clerk.copyWith(scope = Scope("alice")).tenantLevel.assert().isFalse()
        clerk.copyWith(scope = Scope(spaceId = "s1")).tenantLevel.assert().isTrue()
        // What the owner dropped does not come back with the next scope.
        clerk.copyWith(scope = Scope("alice")).copyWith(scope = Scope.NONE).tenantLevel.assert().isFalse()
    }

    @Test
    fun `a subject the framework reserves is refused in any ASCII letter case, wider than what trusts it`() {
        Caller.RESERVED_SUBJECT_PREFIXES.assert().containsExactly("service:", "system:")
        listOf("service:x", "system:x", "SERVICE:x", "System:X", "sYsTeM:").forEach { subject ->
            Caller.reservedSubjectRefusal(Caller.of(subject = subject)).assert().describedAs(subject).isNotNull()
        }
        listOf("services:x", "systemx", "service", "x:service:", "\u017Fervice:x").forEach { subject ->
            Caller.reservedSubjectRefusal(Caller.of(subject = subject)).assert().describedAs(subject).isNull()
        }
        Caller.reservedSubjectRefusal(Caller.ANONYMOUS).assert().isNull()
        Caller.reservedSubjectRefusal(Caller.ofService("billing")).assert().isNull()
    }
}
