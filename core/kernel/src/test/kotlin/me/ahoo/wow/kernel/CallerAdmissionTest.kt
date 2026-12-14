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
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test

class CallerAdmissionTest {
    private val alice = Caller.of(
        tenantId = "acme",
        scope = Scope("alice"),
        subject = "alice",
        attributes = mapOf(Caller.APP to listOf(" console ")),
    )

    @Test
    fun `a caller's command is in its scope, by its operator, from its application`() {
        val own = CallerAdmission.of(alice)
        own.scope.assert().isEqualTo(Scope("alice"))
        own.operator.assert().isEqualTo(Operator.of("alice", "acme"))
        own.facts.assert().isEqualTo(mapOf(RequestFacts.APP_ID to "console"))
        CallerAdmission.factsOf(alice).assert().isEqualTo(own.facts)
    }

    @Test
    fun `a caller acting in a target is in the target's scope, its operator acting elsewhere`() {
        val elsewhere = CallerAdmission.of(alice, TargetScope.of("acme", Scope("bob")))
        elsewhere.scope.assert().isEqualTo(Scope("bob"))
        elsewhere.operator.assert().isEqualTo(Operator.of("alice", "acme", true))
        elsewhere.assert().isEqualTo(CallerAdmission.of(alice, TargetScope.of("acme", Scope("bob"))))
        elsewhere.hashCode().assert().isEqualTo(
            CallerAdmission.of(alice, TargetScope.of("acme", Scope("bob"))).hashCode()
        )
        elsewhere.toString().assert().contains("bob")
        elsewhere.assert().isNotEqualTo(CallerAdmission.of(alice)).isNotEqualTo("alice")
    }

    @Test
    fun `an anonymous caller records no operator and no fact`() {
        val anonymous = CallerAdmission.of(Caller.ANONYMOUS)
        anonymous.scope.assert().isEqualTo(Scope.NONE)
        anonymous.operator.assert().isNull()
        anonymous.facts.assert().isEmpty()
    }

    @Test
    fun `a caller with a blank application records none`() {
        val blank = Caller.of(subject = "alice", attributes = mapOf(Caller.APP to listOf(" ")))
        CallerAdmission.factsOf(blank).assert().isEmpty()
    }

    @Test
    fun `an application longer than a fact may be is cut to the most a command records`() {
        val long = "a".repeat(CallerAdmission.MAX_FACT_LENGTH + 1)
        val caller = Caller.of(subject = "alice", attributes = mapOf(Caller.APP to listOf(long)))
        CallerAdmission.factsOf(caller).assert()
            .isEqualTo(mapOf(RequestFacts.APP_ID to long.take(CallerAdmission.MAX_FACT_LENGTH)))
    }

    @Test
    fun `the facts admission derives from the caller are its application's alone`() {
        CallerAdmission.FACTS.assert().containsExactly(RequestFacts.APP_ID)
    }

    @Test
    fun `a request's facts should take the caller's application in place of any it names itself`() {
        val inApp = CallerAdmission.of(alice)
        val anonymous = CallerAdmission.of(Caller.ANONYMOUS)
        val forged = mapOf(RequestFacts.APP_ID to "forged", "X-Trace" to "t-1")
        inApp.headersOf(emptyMap()).assert().isEqualTo(mapOf(RequestFacts.APP_ID to "console"))
        inApp.headersOf(mapOf("X-Trace" to "t-1")).assert()
            .isEqualTo(mapOf("X-Trace" to "t-1", RequestFacts.APP_ID to "console"))
        inApp.headersOf(forged).assert().isEqualTo(mapOf("X-Trace" to "t-1", RequestFacts.APP_ID to "console"))
        anonymous.headersOf(forged).assert().isEqualTo(mapOf("X-Trace" to "t-1"))
    }

    @Test
    fun `a request's facts should be kept as they are when the caller has nothing to add or drop`() {
        val facts = mapOf("X-Trace" to "t-1")
        CallerAdmission.of(Caller.ANONYMOUS).headersOf(facts).assert().isSameAs(facts)
    }

    private val cart = AggregateType("shop", "cart")

    /** [CallerAdmission.admit] of a command to the cart, an aggregate of [ownership]. */
    @Suppress("LongParameterList")
    private fun admitCart(
        caller: Caller,
        target: TargetScope?,
        named: String?,
        tenants: TenantPolicy,
        called: Boolean = false,
        acting: String? = null,
        ownership: Ownership = Ownership.OWNER,
        policy: AccessPolicy<*>? = null,
    ): CallerAnswer = CallerAdmission.admit(cart, ownership, policy, caller, target, named, tenants, called, acting)

    private fun refused(answer: CallerAnswer): Pair<String, String> =
        (answer as CallerAdmission.Refused).let { it.code to it.message }

    @Test
    fun `a caller is admitted in its own tenant and scope, or a cross-scope caller in its target's`() {
        val own = admitCart(alice, null, "acme", TenantPolicy.CALLERS) as CallerAdmission
        own.assert().isEqualTo(CallerAdmission.of(alice))
        own.tenantId.assert().isEqualTo("acme")
        own.equals(own).assert().isTrue()
        admitCart(alice, null, null, TenantPolicy.CALLERS).assert().isEqualTo(own)
        val admin = Caller.of(tenantId = "ops", subject = "admin", crossScope = true)
        val target = TargetScope.of("acme", Scope("bob"))
        val elsewhere = admitCart(admin, target, "acme", TenantPolicy.CALLERS) as CallerAdmission
        listOf(elsewhere.tenantId, elsewhere.scope).assert().isEqualTo(listOf("acme", Scope("bob")))
        elsewhere.assert().isNotEqualTo(CallerAdmission.of(admin, target, tenantId = "ops"))
        // A type of a fixed tenant is in it, whoever sends the command.
        val fixed = TenantPolicy.fixed(mapOf(cart to "shared"))
        (admitCart(alice, null, null, fixed) as CallerAdmission).tenantId.assert().isEqualTo("shared")
        // A cross-scope caller's target names its tenant, its own included: one of a fixed type is malformed.
        refused(admitCart(admin, TargetScope.of(admin.tenantId, Scope("bob")), null, fixed)).first
            .assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
    }

    @Test
    fun `a caller naming a target without crossing scopes is forbidden, unless it is a service's call`() {
        val target = TargetScope.of("acme", Scope("bob"))
        refused(admitCart(alice, target, null, TenantPolicy.CALLERS)).assert()
            .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN to "The caller may not act in another scope.")
        (admitCart(alice, target, null, TenantPolicy.CALLERS, called = true) as CallerAdmission)
            .scope.assert().isEqualTo(Scope("bob"))
    }

    @Test
    fun `a target equal to the caller's own tenant and scope is no target, which any caller sends (#7498)`() {
        listOf(TargetScope.of("acme"), TargetScope.of(scope = alice.scope), TargetScope.of("acme", alice.scope))
            .forEach { own ->
                val admitted = admitCart(alice, own, null, TenantPolicy.CALLERS) as CallerAdmission
                admitted.assert().describedAs(own.toString()).isEqualTo(CallerAdmission.of(alice))
                admitted.target.assert().isNull()
                admitted.operator!!.actedElsewhere.assert().isFalse()
            }
        // No target, so a type fixed to another tenant is in its fixed tenant, as a request naming none.
        val fixed = TenantPolicy.fixed(mapOf(cart to "shared"))
        (admitCart(alice, TargetScope.of("acme"), null, fixed) as CallerAdmission)
            .tenantId.assert().isEqualTo("shared")
        // Only a whole equal target: the caller's own tenant beside another scope is a target still.
        refused(admitCart(alice, TargetScope.of("acme", Scope.NONE), null, TenantPolicy.CALLERS))
            .first.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        val admin = Caller.of(tenantId = "acme", scope = Scope("admin"), subject = "admin", crossScope = true)
        val named = TargetScope.of("acme", Scope.NONE)
        (admitCart(admin, named, null, TenantPolicy.CALLERS) as CallerAdmission).run {
            target.assert().isSameAs(named)
            operator!!.actedElsewhere.assert().isTrue()
        }
    }

    @Test
    fun `a call's root is its target as it stands, even the caller's own tenant and scope`() {
        // A service's call names the root's scope, checked apart: the rule is a request's, not a call's.
        val root = TargetScope.of("acme", alice.scope)
        (admitCart(alice, root, null, TenantPolicy.CALLERS, called = true) as CallerAdmission)
            .target.assert().isSameAs(root)
    }

    @Test
    fun `a call's root tenant that is the one its saga acts for names none, so a fixed type is in its tenant`() {
        val fixed = TenantPolicy.fixed(mapOf(cart to "shared"))
        val root = TargetScope.of("acme", Scope("bob"))
        (admitCart(alice, root, null, fixed, called = true, acting = "acme") as CallerAdmission)
            .tenantId.assert().isEqualTo("shared")
        // A root tenant another than the one its saga acts for is named, and one without an acting tenant too.
        refused(admitCart(alice, root, null, fixed, called = true, acting = "globex")).first
            .assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        refused(admitCart(alice, root, null, fixed, called = true)).first
            .assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
    }

    @Test
    fun `a request into the platform tenant is refused to a caller of another tenant, whatever it holds`() {
        val platform = TenantPolicy.fixed(mapOf(cart to Caller.PLATFORM_TENANT))
        val refusal = FrameworkCodes.AUTH_FORBIDDEN to "A caller of tenant acme may not send a command into tenant " +
            "(platform), which takes commands only from callers of that tenant and from the service's own code."
        refused(admitCart(alice, null, null, platform)).assert().isEqualTo(refusal)
        // Its roles and a cross-scope target change nothing: the backstop no resolver goes around (#7346).
        val admin = Caller.of(tenantId = "acme", subject = "admin", crossScope = true, roles = listOf("platform-admin"))
        refused(admitCart(admin, null, null, platform)).first.assert()
            .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        val target = TargetScope.of(Caller.PLATFORM_TENANT, Scope("(system)"))
        refused(admitCart(admin, target, null, TenantPolicy.CALLERS)).first.assert()
            .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        // A caller of the platform tenant is admitted there.
        val operator = Caller.of(tenantId = Caller.PLATFORM_TENANT, subject = "operator")
        (admitCart(operator, null, null, platform) as CallerAdmission).tenantId.assert()
            .isEqualTo(Caller.PLATFORM_TENANT)
        // A service's own code is not asked: a saga's call into a type fixed to it stays as its derived command would.
        val root = TargetScope.of("acme", Scope("bob"))
        (admitCart(alice, root, null, platform, called = true, acting = "acme") as CallerAdmission)
            .tenantId.assert().isEqualTo(Caller.PLATFORM_TENANT)
    }

    @Test
    fun `a target the service reserves is named by any caller, and the platform tenant stays refused (#7333)`() {
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val system = TargetScope.of(Caller.PLATFORM_TENANT, Scope("(system)"))
        val reserved = TenantPolicy.CALLERS.withReserved(listOf(shared, system))
        (admitCart(alice, shared, null, reserved) as CallerAdmission).let {
            listOf(it.tenantId, it.scope).assert().isEqualTo(listOf("acme", Scope("(shared)")))
        }
        (admitCart(Caller.ANONYMOUS, shared, null, reserved) as CallerAdmission).scope.assert()
            .isEqualTo(Scope("(shared)"))
        // A reserved target that resolves to the caller's own tenant and scope keeps the target for fixed-tenant checks
        // while unifying actedElsewhere = false across both written forms (#8167).
        val asShared = Caller.of(tenantId = "acme", scope = Scope("(shared)"), subject = "alice")
        (admitCart(asShared, shared, null, reserved) as CallerAdmission).run {
            target.assert().isSameAs(shared)
            operator!!.actedElsewhere.assert().isFalse()
        }
        val sharedWithTenant = TargetScope.of("acme", Scope("(shared)"))
        (admitCart(asShared, sharedWithTenant, null, reserved) as CallerAdmission).run {
            target.assert().isNull()
            operator!!.actedElsewhere.assert().isFalse()
        }
        // No other target: a reserved one grants that one alone.
        refused(admitCart(alice, TargetScope.of(scope = Scope("bob")), null, reserved)).assert()
            .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN to "The caller may not act in another scope.")
        // Naming the system views lands in the platform tenant, which a caller of another tenant may not write (#7346).
        refused(admitCart(alice, system, null, reserved)).second.assert()
            .startsWith("A caller of tenant acme may not send a command into tenant (platform)")
        val operator = Caller.of(tenantId = Caller.PLATFORM_TENANT, subject = "operator")
        (admitCart(operator, system, null, reserved) as CallerAdmission).tenantId.assert()
            .isEqualTo(Caller.PLATFORM_TENANT)
    }

    @Test
    fun `a reserved target of another tenant opens no aggregate of its tenant, which checks no owner (#8454)`() {
        val team = TargetScope.of("acme", Scope("(team)"))
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val reserved = TenantPolicy.CALLERS.withReserved(listOf(team, shared))
        val gina = Caller.of(tenantId = "globex", scope = Scope("gina"), subject = "gina")
        // The owner the target names would restrict nothing on an aggregate of its tenant: refused, as a read is.
        refused(admitCart(gina, team, null, reserved, ownership = Ownership.TENANT)).assert()
            .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN to "The caller may not act in another scope.")
        // The same target on an aggregate of its owner, which the owner it names restricts.
        (admitCart(gina, team, null, reserved) as CallerAdmission).run {
            listOf(tenantId, scope).assert().isEqualTo(listOf("acme", Scope("(team)")))
        }
        // A caller that may act across scopes, one of the target's own tenant, and a target that names no tenant.
        val gadmin = gina.copyWith(crossScope = true)
        (admitCart(gadmin, team, null, reserved, ownership = Ownership.TENANT) as CallerAdmission).tenantId.assert()
            .isEqualTo("acme")
        (admitCart(alice, team, null, reserved, ownership = Ownership.TENANT) as CallerAdmission).tenantId.assert()
            .isEqualTo("acme")
        (admitCart(gina, shared, null, reserved, ownership = Ownership.TENANT) as CallerAdmission).tenantId.assert()
            .isEqualTo("globex")
    }

    @Test
    fun `a reserved target of another tenant opens a governed aggregate only as its write policy holds the owner`() {
        val team = TargetScope.of("acme", Scope("(team)"))
        val reserved = TenantPolicy.CALLERS.withReserved(listOf(team))
        val gina = Caller.of(tenantId = "globex", scope = Scope("gina"), subject = "gina")
        val unrestricted = accessPolicy<Any> { readWrite { allowAll() } }
        val owned = accessPolicy<Any> { readWrite { caller -> ownerAndSpace(caller) } }
        val readOwned = accessPolicy<Any> {
            read { caller -> ownerAndSpace(caller) }
            write { allowAll() }
        }
        // A policy that does not hold the caller to the target's owner on a write: refused, saying what to write (#8499).
        for (policy in listOf(unrestricted, readOwned)) {
            refused(admitCart(gina, team, null, reserved, policy = policy)).assert().isEqualTo(
                FrameworkCodes.AUTH_FORBIDDEN to
                    TenantPolicy.notRestrictedByOwner(team, AggregateType("shop", "cart"), Ownership.OWNER),
            )
        }
        // A policy of an aggregate of its tenant cannot hold the owner: refused, saying not to reserve the target.
        refused(admitCart(gina, team, null, reserved, ownership = Ownership.TENANT, policy = owned)).second.assert()
            .contains("belongs to its tenant and checks no owner").doesNotContain("ownerAndSpace")
        // Its write policy is not built for a target of the caller's own tenant, nor for a caller with reach.
        val unbuilt = accessPolicy<Any> { readWrite { error("built for no request that needs it") } }
        val own = admitCart(alice, team, null, reserved, policy = unbuilt) as CallerAdmission
        own.tenantId.assert().isEqualTo("acme")
        (admitCart(gina.copyWith(crossScope = true), team, null, reserved, policy = unbuilt) as CallerAdmission)
            .tenantId.assert().isEqualTo("acme")
        // One that does: admitted in the target, as the owner it names restricts it.
        (admitCart(gina, team, null, reserved, policy = owned) as CallerAdmission).run {
            listOf(tenantId, scope).assert().isEqualTo(listOf("acme", Scope("(team)")))
        }
        // A caller that may act across scopes, and one of the target's own tenant, under any policy.
        (admitCart(gina.copyWith(crossScope = true), team, null, reserved, policy = unrestricted) as CallerAdmission)
            .tenantId.assert().isEqualTo("acme")
        (admitCart(alice, team, null, reserved, policy = unrestricted) as CallerAdmission).tenantId.assert()
            .isEqualTo("acme")
    }

    @Test
    fun `a reserved target is a target, its tenant named though it is the caller's own (#7498)`() {
        val team = TargetScope.of("acme", Scope("(team)"))
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val fixed = TenantPolicy.fixed(mapOf(cart to "shared")).withReserved(listOf(team, shared))
        val asTeam = Caller.of(tenantId = "acme", scope = Scope("(team)"), subject = "alice")
        // Its tenant is named, so a type fixed to another tenant refuses it, as it refuses any target naming another.
        refused(admitCart(asTeam, team, null, fixed)).assert().isEqualTo(
            FrameworkCodes.COMMAND_MALFORMED to "The tenant of shop.cart is fixed to shared; the request names acme.",
        )
        // One that names no tenant is in the fixed one, and records actedElsewhere = false in both forms (#8167).
        val asShared = Caller.of(tenantId = "acme", scope = Scope("(shared)"), subject = "alice")
        (admitCart(asShared, shared, null, fixed) as CallerAdmission).run {
            tenantId.assert().isEqualTo("shared")
            operator!!.actedElsewhere.assert().isFalse()
        }
    }

    @Test
    fun `a spaced caller naming a same-tenant unspaced reserved target keeps its space and cannot cross spaces (#9307)`() {
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val reserved = TenantPolicy.CALLERS.withReserved(listOf(shared))
        val aliceInA = Caller.of(tenantId = "acme", scope = Scope("alice", "space-a"), subject = "alice")
        val asSharedInA = Caller.of(tenantId = "acme", scope = Scope("(shared)", "space-a"), subject = "alice")
        val adminInA = aliceInA.copyWith(crossScope = true)

        // Naming owner="(shared)", with or without own tenant, or with own space explicitly, keeps space-a.
        listOf(
            shared,
            TargetScope.of("acme", Scope("(shared)")),
            TargetScope.of(scope = Scope("(shared)", "space-a")),
            TargetScope.of("acme", Scope("(shared)", "space-a")),
        ).forEach { target ->
            (admitCart(aliceInA, target, null, reserved) as CallerAdmission).run {
                tenantId.assert().isEqualTo("acme")
                scope.assert().describedAs(target.toString()).isEqualTo(Scope("(shared)", "space-a"))
                operator!!.actedElsewhere.assert().isTrue()
            }
            (admitCart(asSharedInA, target, null, reserved) as CallerAdmission).run {
                tenantId.assert().isEqualTo("acme")
                scope.assert().describedAs(target.toString()).isEqualTo(Scope("(shared)", "space-a"))
                operator!!.actedElsewhere.assert().isFalse()
            }
        }
        // Naming another space is refused for non-cross-scope caller.
        refused(admitCart(aliceInA, TargetScope.of(scope = Scope("(shared)", "space-b")), null, reserved)).assert()
            .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN to "The caller may not act in another scope.")
        // Cross-scope caller may still clear space to null on the same reserved target.
        (admitCart(adminInA, shared, null, reserved) as CallerAdmission).scope.assert().isEqualTo(Scope("(shared)"))
        // Fixed-tenant conflict check still holds when own tenant is explicitly named alongside space preservation.
        val fixed = TenantPolicy.fixed(mapOf(cart to "shared")).withReserved(listOf(shared))
        refused(admitCart(aliceInA, TargetScope.of("acme", Scope("(shared)")), null, fixed)).assert().isEqualTo(
            FrameworkCodes.COMMAND_MALFORMED to "The tenant of shop.cart is fixed to shared; the request names acme.",
        )
    }

    @Test
    fun `a caller whose subject the framework reserves is refused in any letter case, a service identity not`() {
        listOf("service:billing", "system:importer", "Service:billing", "SYSTEM:importer").forEach { subject ->
            val caller = Caller.of(tenantId = "acme", subject = subject)
            refused(admitCart(caller, null, null, TenantPolicy.CALLERS)).assert().describedAs(subject)
                .isEqualTo(
                    FrameworkCodes.AUTH_FORBIDDEN to (
                        "The caller's subject $subject starts with ${subject.substringBefore(':').lowercase()}:, which " +
                            "the framework reserves for its own (a service identity, or a component of its own): a " +
                            "caller of a request may not take it."
                        ),
                )
        }
        val service = Caller.ofService("billing", "acme")
        val root = TargetScope.of("acme", Scope("bob"))
        (admitCart(service, root, null, TenantPolicy.CALLERS, called = true, acting = "acme"))
            .assert().isInstanceOf(CallerAdmission::class.java)
    }

    @Test
    fun `the recorded caller of a command no end user sent is admitted as the subject-less caller of its scope`() {
        // A decide function that sends as its timer-fired or service-mode command's recorded caller sends as the
        // anonymous caller in the command's tenant and scope (#7642): admitted as one, never with a reserved subject,
        // which is refused (the row above).
        listOf(Operator.system("timer", "acme"), Operator.of("service:billing", "acme")).forEach { operator ->
            val ref = cart.ref("acme", "c-1")
            val command = Command("c-1", "r-1", ref, "body", scope = Scope("bob"), operator = operator)
            (admitCart(command.recordedCaller, null, null, TenantPolicy.CALLERS) as CallerAdmission)
                .let { listOf(it.tenantId, it.scope, it.operator) }.assert().describedAs(operator.id)
                .isEqualTo(listOf("acme", Scope("bob"), null))
        }
    }

    @Test
    fun `a ref or a target naming another tenant than the one decided is malformed`() {
        refused(admitCart(alice, null, "globex", TenantPolicy.CALLERS)).assert().isEqualTo(
            FrameworkCodes.COMMAND_MALFORMED to
                "The command's ref names tenant globex, but it is sent in tenant acme: a ref's tenant is the " +
                "caller's, a cross-scope target's or the one fixed for its type.",
        )
        val admin = Caller.of(tenantId = "ops", subject = "admin", crossScope = true)
        refused(
            admitCart(
                admin,
                TargetScope.of("acme", Scope.NONE),
                null,
                TenantPolicy.fixed(mapOf(cart to "shared")),
            ),
        ).assert().isEqualTo(
            FrameworkCodes.COMMAND_MALFORMED to "The tenant of shop.cart is fixed to shared; the request names acme.",
        )
    }

    @Test
    fun `factsOf should not split a UTF-16 surrogate pair across MAX_FACT_LENGTH (#9313)`() {
        val app = "a".repeat(CallerAdmission.MAX_FACT_LENGTH - 1) + "\uD83D\uDE00"
        val facts = CallerAdmission.factsOf(Caller.of(tenantId = "t1", attributes = mapOf(Caller.APP to listOf(app))))
        val value = facts.getValue(RequestFacts.APP_ID)
        value.assert().isEqualTo("a".repeat(CallerAdmission.MAX_FACT_LENGTH - 1))
        runCatching { value.encodeToByteArray(throwOnInvalidSequence = true) }.isSuccess.assert().isTrue()
        WowJson.mapper.writeValueAsBytes(facts).decodeToString().assert().doesNotContain("\\uD83D")
    }
}
