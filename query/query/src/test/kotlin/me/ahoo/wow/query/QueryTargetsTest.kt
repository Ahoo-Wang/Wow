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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.query.admission.QueryTargetException
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test

/** The read side's scope authorization, decided once in `:query` for every edge (review R5.C-1). */
class QueryTargetsTest {
    private val cartType = AggregateType("shop", "cart")
    private val cart = QueryModelRef.Snapshot(cartType)
    private val operator = Caller(
        tenantId = TENANT,
        scope = Scope("alice", "s-1"),
        subject = "alice",
        crossScope = true,
        attributes = mapOf("region" to listOf("eu")),
    )
    private val user = operator.copyWith(crossScope = false)
    private val fixed = TenantPolicy.fixed(mapOf(cartType to "platform"))
    private val defaults = QueryTargets.DEFAULT
    private val none = OwnerRestrictions.BY_OWNERSHIP
    private val acrossTenants = QueryTargets(TenantPolicy.CALLERS, QueryOwnership.OWNERS, none, crossTenant = true)
    private val fixedReads = QueryTargets(fixed, QueryOwnership.OWNERS, none)
    private val fixedAcrossTenants = QueryTargets(fixed, QueryOwnership.OWNERS, none, crossTenant = true)

    @Test
    fun `a caller naming nothing reads in its own tenant and scope, on the given entry`() {
        val mapped = defaults.of(cart, user)
        mapped.entry.assert().isEqualTo(QueryEntry.HTTP)
        mapped.tenantId.assert().isEqualTo(TENANT)
        mapped.principal.assert().isEqualTo(user.scope)
        mapped.subject.assert().isEqualTo("alice")
        mapped.attributes.assert().isEqualTo(user.attributes)
        mapped.targetScope.assert().isNull()
        defaults.of(cart, user, entry = QueryEntry.IN_PROCESS).entry.assert().isEqualTo(QueryEntry.IN_PROCESS)
    }

    @Test
    fun `a cross-scope caller reads in the scope it names`() {
        val target = TargetScope.of("other", Scope("bob"))
        val across = defaults.of(cart, operator, target)
        across.tenantId.assert().isEqualTo("other")
        across.principal.assert().isEqualTo(Scope("bob"))
        across.targetScope.assert().isEqualTo(target)
        across.caller!!.crossScope.assert().isTrue()
    }

    @Test
    fun `a caller that may not act across scopes names no other scope and no tenants`() {
        refusal { defaults.of(cart, user, TargetScope.of("other")) }
            .errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
        refusal { acrossTenants.of(cart, user, reads = CrossTenant.ALL) }
            .errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
        refusal { defaults.admit(user, TargetScope.of(scope = Scope("bob"))) }
            .errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
        defaults.admit(user)
        defaults.admit(operator, TargetScope.of("other"))
    }

    @Test
    fun `a read refused another scope may not read there, and a route's call may not act there (#7630)`() {
        val elsewhere = TargetScope.of("other", Scope("bob"))
        val nobody = QueryCaller(null, QueryEntry.HTTP, targetScope = elsewhere)
        listOf(
            refusal { defaults.of(cart, user, elsewhere) },
            refusal { acrossTenants.of(cart, user, reads = CrossTenant.ALL) },
            refusal { defaults.admit(user, elsewhere) },
            refusal { defaults.recheck(cart, QueryCaller(user, QueryEntry.HTTP, targetScope = elsewhere)) },
            refusal { defaults.recheck(cart, nobody) },
        ).forEach {
            (it.errorCode to it.message).assert()
                .isEqualTo(QueryErrors.FORBIDDEN to "The caller may not read in another scope.")
        }
        // The service route's call reads and sends: refused as admission refuses a command's caller.
        refusal { defaults.acting(user, elsewhere) }.let { it.errorCode to it.message }.assert()
            .isEqualTo(QueryErrors.FORBIDDEN to "The caller may not act in another scope.")
    }

    @Test
    fun `a target the service reserves is named by any caller, and grants nothing else (#7333)`() {
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val reserved =
            QueryTargets(TenantPolicy.CALLERS.withReserved(listOf(shared)), QueryOwnership.OWNERS, none, true)
        val read = reserved.of(cart, user, shared)
        listOf(read.tenantId, read.principal).assert().isEqualTo(listOf(user.tenantId, Scope("(shared)", "s-1")))
        read.caller!!.crossScope.assert().isFalse()
        reserved.admit(Caller.ANONYMOUS, shared)
        // Another target, and the tenants a read crosses, still take a cross-scope caller.
        refusal { reserved.of(cart, user, TargetScope.of(scope = Scope("bob"))) }
            .errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
        refusal { reserved.of(cart, user, shared, CrossTenant.ALL) }.errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
        refusal { defaults.of(cart, user, shared) }.errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
        // Whatever the caller's own scope, a reserved target stays one (#7498): its read carries it.
        val asShared = user.copyWith(scope = Scope("(shared)"))
        reserved.of(cart, asShared, shared).targetScope.assert().isSameAs(shared)
        reserved.targetOf(asShared, shared).assert().isSameAs(shared)
        reserved.acting(asShared, shared).scope.assert().isEqualTo(Scope("(shared)"))
    }

    @Test
    fun `a spaced caller naming a same-tenant unspaced reserved target keeps its space across reads and acting (#9307)`() {
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val system = TargetScope.of(Caller.PLATFORM_TENANT, Scope("(system)"))
        val reserved = QueryTargets(
            TenantPolicy.CALLERS.withReserved(listOf(shared, system)),
            QueryOwnership.OWNERS,
            none,
        )
        // Non-cross-scope caller in space s-1 keeps s-1 when naming owner="(shared)", with or without own tenant or own space.
        listOf(
            shared,
            TargetScope.of(TENANT, Scope("(shared)")),
            TargetScope.of(scope = Scope("(shared)", "s-1")),
            TargetScope.of(TENANT, Scope("(shared)", "s-1")),
        ).forEach { target ->
            val read = reserved.of(cart, user, target)
            listOf(read.tenantId, read.principal).assert().describedAs(target.toString())
                .isEqualTo(listOf(TENANT, Scope("(shared)", "s-1")))
            reserved.recheck(cart, read)
            reserved.acting(user, target).scope.assert().describedAs(target.toString())
                .isEqualTo(Scope("(shared)", "s-1"))
            reserved.admit(user, target)
        }
        // Naming another space is refused.
        refusal { reserved.of(cart, user, TargetScope.of(scope = Scope("(shared)", "s-2"))) }
            .errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
        refusal { reserved.acting(user, TargetScope.of(scope = Scope("(shared)", "s-2"))) }
            .errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
        // Unspaced caller and cross-scope caller keep spaceId = null; cross-tenant (platform)/(system) stays unspaced.
        val unspaced = user.copyWith(scope = Scope("alice"))
        reserved.of(cart, unspaced, shared).principal.assert().isEqualTo(Scope("(shared)"))
        reserved.of(cart, operator, shared).principal.assert().isEqualTo(Scope("(shared)"))
        reserved.of(cart, user, system).let { sys ->
            listOf(sys.tenantId, sys.principal).assert().isEqualTo(listOf(Caller.PLATFORM_TENANT, Scope("(system)")))
            reserved.recheck(cart, sys)
        }
    }

    @Test
    fun `a reserved target is read whether or not its tenant, the caller's own, travelled with it (#7564)`() {
        val team = TargetScope.of(TENANT, Scope("(team)"))
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val policy = TenantPolicy.CALLERS.withReserved(listOf(team, shared))
        val reads = QueryTargets(policy, QueryOwnership.OWNERS, none)
        // (team) of the caller's tenant, named with it (as before) and without it (refused before): the same read.
        val omitted = TargetScope.of(scope = Scope("(team)"))
        for (named in listOf(team, omitted)) {
            val read = reads.of(cart, user, named)
            listOf(read.tenantId, read.principal, read.targetScope).assert()
                .isEqualTo(listOf(TENANT, Scope("(team)"), team))
            reads.admit(user, named)
            reads.acting(user, named).scope.assert().isEqualTo(Scope("(team)"))
            reads.recheck(cart, read)
        }
        // (shared), which names no tenant, named with the caller's own: read there, the tenant kept as named,
        // and the caller's own space preserved (#9307).
        val sharedOfTenant = TargetScope.of(TENANT, Scope("(shared)"))
        val read = reads.of(cart, user, sharedOfTenant)
        listOf(read.tenantId, read.principal, read.targetScope).assert()
            .isEqualTo(listOf(TENANT, Scope("(shared)", "s-1"), TargetScope.of(TENANT, Scope("(shared)", "s-1"))))
        reads.recheck(cart, read)
        // Another tenant's caller does not reach (team) of t-1 by leaving the tenant out: it names its own (team).
        val stranger = user.copyWith(tenantId = "t-2")
        refusal { reads.of(cart, stranger, omitted) }.errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
    }

    @Test
    fun `a reserved target names its tenant for a type fixed to another, whether or not it travelled (#7564)`() {
        val team = TargetScope.of(TENANT, Scope("(team)"))
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val reads = QueryTargets(fixed.withReserved(listOf(team, shared)), QueryOwnership.OWNERS, none)
        // Before #7564 the reserved target without its tenant was another scope of no tenant: in the fixed tenant for a
        // cross-scope caller. It names its tenant now, which the fixed type refuses, as the target written out.
        for (named in listOf(team, TargetScope.of(scope = Scope("(team)")))) {
            refusal { reads.of(cart, operator, named) }.errorCode.assert().isEqualTo(QueryErrors.MALFORMED)
            refusal { reads.of(cart, user, named) }.errorCode.assert().isEqualTo(QueryErrors.MALFORMED)
        }
        refusal { reads.of(cart, user, TargetScope.of(TENANT, Scope("(shared)"))) }
            .errorCode.assert().isEqualTo(QueryErrors.MALFORMED)
        // (shared) alone names no tenant: read in the fixed tenant, as before.
        reads.of(cart, user, shared).tenantId.assert().isEqualTo("platform")
    }

    @Test
    fun `a cross-tenant read is refused while cross-tenant queries are off`() {
        refusal { defaults.of(cart, operator, reads = CrossTenant.ALL) }
            .message.assert().contains("wow.query.allow-cross-tenant")
    }

    @Test
    fun `a cross-tenant read reads its tenants, in the scope it names`() {
        // As `Wow-Scope: tenant=*, owner=?0, space=?0` reads: no owner and no space.
        val header = TargetScope.of(scope = Scope.NONE)
        val all = acrossTenants.of(cart, operator, header, CrossTenant.ALL)
        all.crossTenant.assert().isEqualTo(CrossTenant.ALL)
        all.tenantId.assert().isNull()
        all.principal.assert().isEqualTo(Scope.NONE)
        // As `Wow-Scope: tenant=*` reads (#7498): the caller's own owner and space, which is no target.
        val own = acrossTenants.of(cart, operator, TargetScope.of(), CrossTenant.ALL)
        own.crossTenant.assert().isEqualTo(CrossTenant.ALL)
        own.principal.assert().isEqualTo(operator.scope)
        own.targetScope.assert().isNull()
    }

    @Test
    fun `a target equal to the caller's own tenant and scope is no target, which any caller names (#7498)`() {
        listOf(TargetScope.of(TENANT), TargetScope.of(TENANT, user.scope), TargetScope.of(scope = user.scope)).forEach {
            val read = defaults.of(cart, user, it)
            read.targetScope.assert().describedAs(it.toString()).isNull()
            listOf(read.tenantId, read.principal).assert().isEqualTo(listOf(TENANT, user.scope))
            defaults.acting(user, it).assert().isEqualTo(user)
            defaults.admit(user, it)
        }
        // The caller's own tenant alone, for a type fixed to another: no target, so the fixed tenant holds.
        fixedReads.of(cart, operator, TargetScope.of(TENANT)).tenantId.assert().isEqualTo("platform")
        // Only a whole equal target: the caller's own tenant beside another scope is still named.
        refusal { defaults.of(cart, user, TargetScope.of(TENANT, Scope.NONE)) }
            .errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
    }

    @Test
    fun `a read built otherwise is rechecked on the target it carries, not on its identity's own`() {
        // Its identity already acts in the target's tenant and scope: that is no reason to drop the target.
        val target = TargetScope.of("other", Scope("bob"))
        val identity = user.copyWith(tenantId = "other", scope = Scope("bob"))
        val built = QueryCaller(identity, QueryEntry.HTTP, targetScope = target)
        refusal { defaults.recheck(cart, built) }.errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
    }

    @Test
    fun `a fixed tenant narrows a cross-tenant read, and refuses one that leaves it out`() {
        fixedAcrossTenants.of(cart, operator, reads = CrossTenant.ALL)
            .crossTenant.assert().isEqualTo(CrossTenant(setOf("platform")))
        fixedAcrossTenants.of(cart, operator, reads = CrossTenant(setOf("platform", "t2")))
            .crossTenant.assert().isEqualTo(CrossTenant(setOf("platform")))
        refusal {
            fixedAcrossTenants.of(cart, operator, reads = CrossTenant(setOf("t2")))
        }.errorCode.assert().isEqualTo(QueryErrors.MALFORMED)
    }

    @Test
    fun `a fixed tenant holds whoever reads, and refuses a target naming another`() {
        fixedReads.of(cart, user).tenantId.assert().isEqualTo("platform")
        fixedReads.of(cart, operator, TargetScope.of("platform")).tenantId.assert().isEqualTo("platform")
        fixedReads.of(QueryModelRef.Snapshot(AggregateType("shop", "order")), user).tenantId.assert().isEqualTo(TENANT)
        refusal { fixedReads.of(cart, operator, TargetScope.of("other")) }
            .errorCode.assert().isEqualTo(QueryErrors.MALFORMED)
    }

    @Test
    fun `a reserved target naming another tenant does not open a tenant-owned type (#8059)`() {
        val wordingType = AggregateType("view-store", "dataset-wording")
        val wording = QueryModelRef.Snapshot(wordingType)
        val view = QueryModelRef.Snapshot(AggregateType("view-store", "view"))
        val system = TargetScope.of(Caller.PLATFORM_TENANT, Scope("(system)"))
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val ownTeam = TargetScope.of(TENANT, Scope("(team)"))
        val policy = TenantPolicy.CALLERS.withReserved(listOf(system, shared, ownTeam))
        val ownerships = QueryOwnership { if (it == wordingType) Ownership.TENANT else Ownership.OWNER }
        val targets = QueryTargets(policy, ownerships, none)

        // Caller of another tenant without crossScope is refused for TENANT-owned type at both of() and recheck().
        val direct = refusal { targets.of(wording, user, system) }
        (direct.errorCode to direct.message).assert()
            .isEqualTo(QueryErrors.FORBIDDEN to "The caller may not read in another scope.")
        // Even when an edge built the QueryCaller without ownerships, recheck() refuses it (including after copy()).
        val fromEdge = QueryTargets(policy, QueryOwnership.OWNERS, none).of(wording, user, system).copy(vouched = true)
        val rechecked = refusal { targets.recheck(wording, fromEdge) }
        (rechecked.errorCode to rechecked.message).assert()
            .isEqualTo(QueryErrors.FORBIDDEN to "The caller may not read in another scope.")

        // An OWNER-owned type stays open under the same reserved target.
        val viewRead = targets.of(view, user, system)
        viewRead.tenantId.assert().isEqualTo(Caller.PLATFORM_TENANT)
        targets.recheck(view, viewRead)

        // A caller already in (platform) reads (platform)'s tenant-owned type under the reserved target.
        val platformUser = user.copyWith(tenantId = Caller.PLATFORM_TENANT)
        val sameTenant = targets.of(wording, platformUser, system)
        sameTenant.tenantId.assert().isEqualTo(Caller.PLATFORM_TENANT)
        targets.recheck(wording, sameTenant)

        // A cross-scope caller of another tenant still reaches the tenant-owned type.
        val crossScopeRead = targets.of(wording, operator, system)
        crossScopeRead.tenantId.assert().isEqualTo(Caller.PLATFORM_TENANT)
        targets.recheck(wording, crossScopeRead)

        // A reserved target naming no tenant or the caller's own tenant still opens the tenant-owned type in its tenant.
        for (same in listOf(shared, ownTeam)) {
            val read = targets.of(wording, user, same)
            read.tenantId.assert().isEqualTo(TENANT)
            targets.recheck(wording, read)
        }
    }

    @Test
    fun `a call acting in a reserved target of another tenant reads no tenant-owned type there (#8454)`() {
        val wordingType = AggregateType("view-store", "dataset-wording")
        val wording = QueryModelRef.Snapshot(wordingType)
        val view = QueryModelRef.Snapshot(AggregateType("view-store", "view"))
        val system = TargetScope.of(Caller.PLATFORM_TENANT, Scope("(system)"))
        val policy = TenantPolicy.CALLERS.withReserved(listOf(system))
        val ownerships = QueryOwnership { if (it == wordingType) Ownership.TENANT else Ownership.OWNER }
        val targets = QueryTargets(policy, ownerships, none)

        // A service route's admission asks no type: it lets the call act there, and opens no type by itself.
        val acting = targets.acting(user, system)
        acting.tenantId.assert().isEqualTo(Caller.PLATFORM_TENANT)
        // The call's reads run in process as that acting copy, carrying the caller's own tenant: each read of a type is
        // held to the rule there, a tenant-owned one refused, an owner-owned one read.
        val call = QueryCaller(acting, QueryEntry.IN_PROCESS, targetScope = system, originTenantId = user.tenantId)
        val refused = refusal { targets.recheck(wording, call) }
        (refused.errorCode to refused.message).assert()
            .isEqualTo(QueryErrors.FORBIDDEN to "The caller may not read in another scope.")
        targets.recheck(view, call)

        // A caller that carries a target and not the tenant it came from is refused the tenant-owned type on every
        // entry: a missing origin opens nothing.
        for (entry in listOf(QueryEntry.IN_PROCESS, QueryEntry.HTTP)) {
            val unknown = QueryCaller(acting, entry, targetScope = system)
            refusal { targets.recheck(wording, unknown) }.errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
        }
        // Nor does one with a target and no identity at all, in process as over HTTP.
        refusal { targets.recheck(wording, QueryCaller(null, QueryEntry.IN_PROCESS, targetScope = system)) }
            .errorCode.assert().isEqualTo(QueryErrors.FORBIDDEN)
    }

    @Test
    fun `a governed type's refusal says what to write, and its policy is asked of no other request (#8499)`() {
        val team = TargetScope.of("acme", Scope("(team)"))
        val policy = TenantPolicy.CALLERS.withReserved(listOf(team))
        val gina = user.copyWith(tenantId = "globex")
        fun governedBy(ownership: Ownership) = object : OwnerRestrictions {
            override fun refusalOf(ref: QueryModelRef, target: TargetScope): String =
                TenantPolicy.notRestrictedByOwner(target, checkNotNull(ref.aggregate), ownership)

            override fun restricts(ref: QueryModelRef, ownership: Ownership, acting: Caller, ownerId: String) = false
        }

        // A policy that does not hold the caller to the target's owner: what to write, by the aggregate's ownership.
        fun read(ownership: Ownership) = QueryTargets(policy, QueryOwnership.OWNERS, governedBy(ownership))
        refusal { read(Ownership.OWNER).of(cart, gina, team) }.message.assert()
            .contains("Add ownerAndSpace(caller) to the policy, or do not reserve the target.")
        refusal { read(Ownership.TENANT).of(cart, gina, team) }.message.assert()
            .contains("belongs to its tenant and checks no owner")
        // Asked of no read whose target names the caller's own tenant, nor of a caller with reach.
        val unasked = object : OwnerRestrictions {
            override fun refusalOf(ref: QueryModelRef, target: TargetScope): String = error("asked")

            override fun restricts(ref: QueryModelRef, ownership: Ownership, acting: Caller, ownerId: String) =
                error("asked")
        }
        val targets = QueryTargets(policy, QueryOwnership.OWNERS, unasked)
        targets.of(cart, user.copyWith(tenantId = "acme"), team).tenantId.assert().isEqualTo("acme")
        targets.of(cart, operator.copyWith(tenantId = "globex"), team).tenantId.assert().isEqualTo("acme")
    }

    @Test
    fun `a caller reaches its own tenant, and every one when it may act across scopes`() {
        TenantPolicy.reaches(user, TENANT).assert().isTrue()
        TenantPolicy.reaches(user, "other").assert().isFalse()
        TenantPolicy.reaches(operator, "other").assert().isTrue()
    }

    private fun refusal(read: () -> Any?): QueryTargetException =
        runCatching(read).exceptionOrNull() as QueryTargetException

    private companion object {
        const val TENANT = "t-1"
    }
}
