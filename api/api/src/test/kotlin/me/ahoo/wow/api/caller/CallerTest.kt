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
            roles = listOf("admin"),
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
    fun `a caller's roles live on Caller roles alone, defensively copied, and attributes reject roles`() {
        val mutableRoles = mutableListOf("editor", "auditor")
        val mutableClaims = mutableMapOf("departments" to mutableListOf("hr"))
        val editor = Caller.of(subject = "e1", attributes = mutableClaims, roles = mutableRoles)
        mutableRoles += "admin"
        mutableClaims.getValue("departments") += "sales"
        mutableClaims["roles"] = mutableListOf("admin")

        editor.roles.assert().containsExactly("editor", "auditor")
        editor.attributes.keys.assert().containsExactly("departments")
        editor.attributes["departments"].assert().containsExactly("hr")
        editor.hasRole("editor").assert().isTrue()
        editor.hasRole("admin").assert().isFalse()
        Caller.ANONYMOUS.roles.assert().isEmpty()
        Caller.ANONYMOUS.hasRole("admin").assert().isFalse()

        assertThrownBy<IllegalArgumentException> {
            Caller(attributes = mapOf("roles" to listOf("a")))
        }.hasMessageContaining("roles")
        assertThrownBy<IllegalArgumentException> {
            Caller.of(attributes = mapOf("roles" to listOf("a")))
        }.hasMessageContaining("roles")
        assertThrownBy<IllegalArgumentException> {
            editor.copyWith(attributes = mapOf("roles" to emptyList()))
        }.hasMessageContaining("roles")
    }

    @Test
    fun `a caller's roles are three-valued, null when unknown and emptyList when authenticated with none`() {
        val alice = Caller.of(subject = "alice", attributes = mapOf(Caller.APP to listOf("console")))
        alice.roles.assert().isEqualTo(emptyList<String>())
        alice.hasRole("admin").assert().isFalse()
        Caller.ANONYMOUS.roles.assert().isEqualTo(emptyList<String>())
        Caller.ofService("billing").roles.assert().isEqualTo(emptyList<String>())

        val vouched = Caller.of(subject = "alice", attributes = alice.attributes, roles = null)
        vouched.roles.assert().isNull()
        vouched.hasRole("admin").assert().isNull()
        vouched.app.assert().isEqualTo("console")
        PlatformRoles.of("platform-admin").heldBy(vouched).assert().isEmpty()
        PlatformRoles.of("platform-admin").refusalOf(vouched).assert().isNull()
        me.ahoo.wow.api.wire.DevelopmentHeaders.of(vouched).assert()
            .isEqualTo(mapOf("Wow-App" to "console", "Wow-User" to "alice", "Wow-Tenant" to Caller.DEFAULT_TENANT))
        // Two callers that differ in roles (null vs emptyList) are not equal, and copyWith preserves or replaces it.
        vouched.assert().isNotEqualTo(alice)
        vouched.toString().assert().contains("roles=null")
        alice.toString().assert().contains("roles=0")
        vouched.copyWith(tenantId = "t1", scope = Scope("alice")).roles.assert().isNull()
        vouched.copyWith(roles = emptyList()).assert().isEqualTo(alice)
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
    fun `toBuilder derives a caller preserving untouched fields including nullable roles`() {
        val clerk = Caller.of(
            tenantId = "t1",
            subject = "clerk",
            crossScope = true,
            attributes = mapOf("dept" to listOf("sales"), Caller.APP to listOf("console")),
            roles = listOf("auditor"),
            tenantLevel = true,
        )
        val tagged = clerk.toBuilder()
            .attributes(clerk.attributes + ("tag" to listOf("v1")))
            .build()
        tagged.roles.assert().containsExactly("auditor")
        tagged.tenantLevel.assert().isTrue()
        tagged.crossScope.assert().isTrue()
        tagged.app.assert().isEqualTo("console")
        tagged.attributes["tag"].assert().containsExactly("v1")

        // Setting an owned scope clears tenantLevel, while keeping roles and other fields.
        val owned = clerk.toBuilder().scope(Scope("alice")).build()
        owned.tenantLevel.assert().isFalse()
        owned.roles.assert().containsExactly("auditor")
        owned.crossScope.assert().isTrue()

        // Explicitly re-enabling tenantLevel after setting an owned scope still fails validation.
        assertThrownBy<IllegalArgumentException> {
            clerk.toBuilder().scope(Scope("alice")).tenantLevel(true).build()
        }

        // Unknown roles (null) stay null through derivation, and defensive copies hold on builder inputs.
        val mutableRoles = mutableListOf("operator")
        val unknown = clerk.toBuilder().roles(null).build()
        unknown.roles.assert().isNull()
        unknown.toBuilder().subject("clerk-2").build().roles.assert().isNull()
        val copied = unknown.toBuilder().roles(mutableRoles).tenantId("t2").crossScope(false).service(false).build()
        mutableRoles += "admin"
        copied.roles.assert().containsExactly("operator")
        copied.tenantId.assert().isEqualTo("t2")
        copied.crossScope.assert().isFalse()

        // Rejects "roles" inside attributes on toBuilder too.
        assertThrownBy<IllegalArgumentException> {
            clerk.toBuilder().attributes(mapOf("roles" to listOf("admin"))).build()
        }.hasMessageContaining("roles")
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
