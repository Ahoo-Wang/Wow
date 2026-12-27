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

package me.ahoo.wow.spi.tenant

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.ScopeAccess
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.spi.config.WowConfigurationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The one rule of a command's tenant ([TenantPolicy.tenantOf], #6556): every path decides it alike. */
class TenantPolicyTest {
    private val cart = AggregateType("shop", "cart")
    private val order = AggregateType("shop", "order")
    private val fixed = TenantPolicy.fixed(mapOf(cart to "shared"))

    @Test
    fun `reserved targets are added to a policy, which keeps its tenants, and give no reach (#7333)`() {
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val system = TargetScope.of("(platform)", Scope("(system)"))
        TenantPolicy.CALLERS.reservedTargets.assert().isEmpty()
        TenantPolicy { null }.reservedTargets.assert().isEmpty()
        TenantPolicy.CALLERS.withReserved(emptyList()).assert().isSameAs(TenantPolicy.CALLERS)
        val fixed = TenantPolicy.fixed(mapOf(cart to "t0"))
        val reserved = fixed.withReserved(listOf(shared)).withReserved(listOf(system))
        reserved.reservedTargets.assert().containsExactlyInAnyOrder(shared, system)
        reserved.fixedTenant(cart).assert().isEqualTo("t0")
        reserved.tenantOf(cart, null, "acme").assert().isEqualTo("t0")
        // Reach is a cross-scope caller's alone: a caller that names a reserved target reaches its own tenant.
        val user = Caller.of(tenantId = "acme", subject = "alice")
        TenantPolicy.reaches(user, "other").assert().isFalse()
        TenantPolicy.reaches(user, "acme").assert().isTrue()
        TenantPolicy.confinedTo(user).assert().isEqualTo("acme")
        TenantPolicy.confinedTo(Caller.of(tenantId = "acme", crossScope = true)).assert().isNull()
    }

    @Test
    fun `a reserved target of another tenant opens a type only as its owner restricts it, asked then alone (#8499)`() {
        val team = TargetScope.of("acme", Scope("(team)"))
        val shared = TargetScope.of(scope = Scope("(shared)"))
        // Its own tenant, or none: opened, the owner not asked.
        TenantPolicy.opens(team, "acme") { error("not asked") }.assert().isTrue()
        TenantPolicy.opens(shared, "globex") { error("not asked") }.assert().isTrue()
        // Another tenant, or one not known: as the owner restricts the type.
        TenantPolicy.opens(team, "globex") { true }.assert().isTrue()
        TenantPolicy.opens(team, "globex") { false }.assert().isFalse()
        TenantPolicy.opens(team, null) { false }.assert().isFalse()
    }

    @Test
    fun `the owner restricts a type of its owner, and a governed one whose predicate requires it (#8499)`() {
        val owner = AccessPredicate.Comparison(AccessAttribute.OWNER, AccessOperator.EQUAL, listOf("(team)"))
        val department = AccessAttribute.single<Any, String>("department", String::class.java)
        val claim = AccessPredicate.Comparison(department, AccessOperator.EQUAL, listOf("sales"))
        // No policy: the default rule compares the owner of an owner's type, and none of a tenant's.
        TenantPolicy.restrictsTo("(team)", Ownership.OWNER, null).assert().isTrue()
        TenantPolicy.restrictsTo("(team)", Ownership.TENANT, null).assert().isFalse()
        // A tenant-owned aggregate records no owner, so no policy predicate can restrict it by owner.
        TenantPolicy.restrictsTo("(team)", Ownership.TENANT, owner).assert().isFalse()
        // A policy: its predicate requires the owner, itself, as a conjunct at any depth, or in every branch.
        val required = listOf(
            owner,
            ScopeAccess.of(Caller.of(scope = Scope("(team)", "s-1")), Ownership.OWNER),
            AccessPredicate.AllOf(listOf(claim, AccessPredicate.AllOf(listOf(AccessPredicate.Allowed, owner)))),
            AccessPredicate.AnyOf(listOf(owner, AccessPredicate.AllOf(listOf(claim, owner)))),
        )
        required.forEach {
            TenantPolicy.restrictsTo(
                "(team)",
                Ownership.OWNER,
                it
            ).assert().describedAs("$it").isTrue()
        }
        // Anything else does not: claims alone, the owner in one branch alone, another owner, a negation, no branch.
        val unproven = listOf(
            claim,
            AccessPredicate.Allowed,
            AccessPredicate.AnyOf(listOf(owner, claim)),
            AccessPredicate.AnyOf(emptyList()),
            AccessPredicate.Comparison(AccessAttribute.OWNER, AccessOperator.EQUAL, listOf("bob")),
            AccessPredicate.Comparison(AccessAttribute.OWNER, AccessOperator.IN, listOf("(team)", "bob")),
            AccessPredicate.Not(owner),
        )
        unproven.forEach {
            TenantPolicy.restrictsTo(
                "(team)",
                Ownership.OWNER,
                it
            ).assert().describedAs("$it").isFalse()
        }
        // The refusal says what to write: the owner in an owner's aggregate's policy, else no such target at all.
        val team = TargetScope.of("acme", Scope("(team)"))
        val cart = AggregateType("shop", "cart")
        TenantPolicy.notRestrictedByOwner(team, cart, Ownership.OWNER).assert()
            .contains("Add ownerAndSpace(caller) to the policy, or do not reserve the target.")
        TenantPolicy.notRestrictedByOwner(team, cart, Ownership.TENANT).assert()
            .contains("belongs to its tenant and checks no owner").doesNotContain("ownerAndSpace")
    }

    @Test
    fun `a reserved target that names a tenant and no owner is refused at start, saying what to write (#8499)`() {
        val ownerless = listOf(
            TargetScope.of("acme", Scope(spaceId = "pub")),
            TargetScope.of("acme"),
            TargetScope.of("acme", Scope.NONE),
        )
        for (target in ownerless) {
            val refused = assertThrows<WowConfigurationException> { TenantPolicy.CALLERS.withReserved(listOf(target)) }
            refused.key.assert().isEqualTo("ReservedTargets")
            refused.value.assert().isEqualTo(target)
            refused.message.assert().contains("names the tenant acme and no owner")
                .contains("Name the owner the target reserves, or name no tenant")
        }
        // A target that names its owner, or no tenant (the caller's own), starts: the view store's two among them.
        val accepted = listOf(
            TargetScope.of("(platform)", Scope("(system)")),
            TargetScope.of("acme", Scope("(team)", "pub")),
            TargetScope.of(scope = Scope("(shared)")),
            TargetScope.of(scope = Scope(spaceId = "pub")),
        )
        TenantPolicy.CALLERS.withReserved(
            accepted
        ).reservedTargets.assert().containsExactlyInAnyOrderElementsOf(accepted)
    }

    @Test
    fun `a reserved target is recognised whether or not its tenant, the caller's own, travelled with it (#7564)`() {
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val system = TargetScope.of("(platform)", Scope("(system)"))
        val policy = TenantPolicy.CALLERS.withReserved(listOf(shared, system))
        val ops = Caller.of(tenantId = "(platform)", subject = "ops")
        val alice = Caller.of(tenantId = "acme", scope = Scope("alice"), subject = "alice")
        // Named as reserved, or without its tenant, the caller's own: kept as the reserved one names it.
        policy.targetOf(ops, system).assert().isEqualTo(system)
        policy.targetOf(ops, TargetScope.of(scope = Scope("(system)"))).assert().isEqualTo(system)
        policy.reserves(ops, TargetScope.of(scope = Scope("(system)"))).assert().isTrue()
        // A reserved target of no tenant, named with the caller's own: recognised, its tenant kept as named.
        val sharedOfAcme = TargetScope.of("acme", Scope("(shared)"))
        policy.reserves(alice, sharedOfAcme).assert().isTrue()
        policy.targetOf(alice, sharedOfAcme).assert().isEqualTo(sharedOfAcme)
        policy.targetOf(alice, shared).assert().isEqualTo(shared)
        // Another caller's tenant does not travel: (system) without a tenant is alice's own (system), not reserved.
        policy.reserves(alice, TargetScope.of(scope = Scope("(system)"))).assert().isFalse()
        policy.targetOf(alice, TargetScope.of(scope = Scope("(system)")))
            .assert().isEqualTo(TargetScope.of(scope = Scope("(system)")))
        // A target of another tenant is the reserved one only as it is named; a tenant alone is never reserved.
        policy.reserves(alice, TargetScope.of("other", Scope("(shared)"))).assert().isFalse()
        policy.reserves(ops, TargetScope.of("(platform)")).assert().isFalse()
        policy.targetOf(alice, TargetScope.of("acme")).assert().isNull()
        policy.targetOf(alice, null).assert().isNull()
    }

    @Test
    fun `the caller's own place written in full names no target, only the one named exactly as reserved stays (#7564)`() {
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val viewer = Caller.of(tenantId = "acme", scope = Scope("(shared)"), subject = "viewer")
        // A policy that declares its reserved targets itself, not through withReserved, asks the same rule.
        val declared = object : TenantPolicy {
            override fun fixedTenant(type: AggregateType): String? = null

            override val reservedTargets: Set<TargetScope> = setOf(shared)
        }
        for (policy in listOf(TenantPolicy.CALLERS.withReserved(listOf(shared)), declared)) {
            policy.targetOf(viewer, shared).assert().isEqualTo(shared)
            policy.targetOf(viewer, TargetScope.of("acme", Scope("(shared)"))).assert().isNull()
            policy.reserves(viewer, TargetScope.of("acme", Scope("(shared)"))).assert().isTrue()
            policy.reserves(viewer, TargetScope.of(scope = Scope("(team)"))).assert().isFalse()
        }
        TenantPolicy.CALLERS.reserves(viewer, shared).assert().isFalse()
    }

    @Test
    fun `targetOf should preserve a spaced caller's own space on same-tenant unspaced reserved targets (#9307)`() {
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val system = TargetScope.of("(platform)", Scope("(system)"))
        val policy = TenantPolicy.CALLERS.withReserved(listOf(shared, system))
        val aliceInA = Caller.of(tenantId = "acme", scope = Scope("alice", "space-a"), subject = "alice")
        val asSharedInA = Caller.of(tenantId = "acme", scope = Scope("(shared)", "space-a"), subject = "alice")
        val adminInA = aliceInA.copyWith(crossScope = true)

        // Naming owner="(shared)" or tenant="acme", owner="(shared)" preserves space-a.
        policy.targetOf(aliceInA, shared).assert().isEqualTo(TargetScope.of(scope = Scope("(shared)", "space-a")))
        policy.targetOf(aliceInA, TargetScope.of("acme", Scope("(shared)")))
            .assert().isEqualTo(TargetScope.of("acme", Scope("(shared)", "space-a")))
        // Naming own space explicitly keeps it (and omits tenant when not fixed to one).
        val ownSpace = TargetScope.of(scope = Scope("(shared)", "space-a"))
        policy.reserves(aliceInA, ownSpace).assert().isTrue()
        policy.targetOf(aliceInA, ownSpace).assert().isEqualTo(ownSpace)
        // Naming another space is not reserved.
        val otherSpace = TargetScope.of(scope = Scope("(shared)", "space-b"))
        policy.reserves(aliceInA, otherSpace).assert().isFalse()
        policy.targetOf(aliceInA, otherSpace).assert().isEqualTo(otherSpace)
        // Caller already in Scope("(shared)", "space-a") keeps reserved exact form with space-a and drops own form.
        policy.targetOf(asSharedInA, shared).assert().isEqualTo(ownSpace)
        policy.targetOf(asSharedInA, TargetScope.of("acme", Scope("(shared)"))).assert().isNull()
        policy.targetOf(asSharedInA, ownSpace).assert().isNull()
        // Cross-tenant (platform)/(system) and cross-scope caller are not restricted to space-a.
        policy.targetOf(aliceInA, system).assert().isEqualTo(system)
        policy.targetOf(adminInA, shared).assert().isEqualTo(shared)
    }

    @Test
    fun `a type of no fixed tenant is in the tenant named, else the acting one`() {
        fixed.tenantOf(order, null, "acme").assert().isEqualTo("acme")
        fixed.tenantOf(order, "globex", "acme").assert().isEqualTo("globex")
        fixed.tenantOf(order, "globex", null).assert().isEqualTo("globex")
        assertThrownBy<IllegalArgumentException> { fixed.tenantOf(order, null, null) }
            .hasMessage("A command of shop.order names no tenant and acts for none.")
    }

    @Test
    fun `a type of a fixed tenant is in it when the command names none, the acting one or the fixed one`() {
        fixed.tenantOf(cart, null, "acme").assert().isEqualTo("shared")
        // The acting tenant is no tenant named: a handler's request to the event's ref, in its own tenant.
        fixed.tenantOf(cart, "acme", "acme").assert().isEqualTo("shared")
        fixed.tenantOf(cart, "shared", "acme").assert().isEqualTo("shared")
        fixed.tenantOf(cart, "shared", null).assert().isEqualTo("shared")
    }

    @Test
    fun `a command naming another tenant than the type's fixed one is refused, not ignored nor rewritten`() {
        assertThrownBy<TenantConflictException> { fixed.tenantOf(cart, "globex", "acme") }
            .hasMessage("The tenant of shop.cart is fixed to shared; the request names globex.")
        // With no acting tenant known, the tenant it names is named, whatever it is.
        assertThrownBy<TenantConflictException> { fixed.tenantOf(cart, "acme", null) }
            .hasMessage("The tenant of shop.cart is fixed to shared; the request names acme.")
    }

    @Test
    fun `a configured fixed tenant is of a type named, and not blank, in the words of whose configuration it is`() {
        val types = listOf(cart, order)
        fun configured(tenants: Map<String, String>) =
            TenantPolicy.configured(tenants, types, "this node serves", { "x.[$it]" }, { "x.[$it].tenant" })
        configured(mapOf("shop.cart" to "shared")).fixedTenant(cart).assert().isEqualTo("shared")
        configured(emptyMap()).assert().isSameAs(TenantPolicy.CALLERS)
        val unknown = assertThrows<WowConfigurationException> { configured(mapOf("shop.carts" to "shared")) }
        unknown.message.assert().isEqualTo(
            "x.[shop.carts].tenant names no aggregate type this node serves. " +
                "Name one of the aggregate types this node serves: [shop.cart, shop.order].",
        )
        unknown.key.assert().isEqualTo("x.[shop.carts]")
        val blank = assertThrows<WowConfigurationException> { configured(mapOf("shop.cart" to " ")) }
        blank.message.assert().isEqualTo("x.[shop.cart].tenant is blank. Name the tenant.")
        blank.key.assert().isEqualTo("x.[shop.cart].tenant")
        blank.value.assert().isEqualTo(" ")
    }
}
