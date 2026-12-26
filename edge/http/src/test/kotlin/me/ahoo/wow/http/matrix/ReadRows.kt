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

package me.ahoo.wow.http.matrix

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.matrix.ReadAnswer.Allowed
import me.ahoo.wow.http.matrix.ReadAnswer.NotReached
import me.ahoo.wow.http.matrix.ReadAnswer.Refused
import me.ahoo.wow.test.matrix.MatrixKey

/** What a read of the cart answers: where it reads, or its refusal. */
sealed interface ReadAnswer {
    /** Read in [tenant], restricted to the owner [owner] and the space [space] where they are not null. */
    data class Allowed(val tenant: String?, val owner: String?, val space: String?) : ReadAnswer

    /** The cart is there and the read does not reach it: a list does not hold it, a state is not found (#10304). */
    data object NotReached : ReadAnswer

    /** Refused with [code] and [detail], as the entry answers them. */
    data class Refused(val code: String, val detail: String) : ReadAnswer
}

/** A cell of the read matrix it does not judge: [reason] names what holds it; [holder] asserts that it still holds. */
class ReadOutside(val reason: String, val holder: (ReadCase, ReadColumn) -> Unit)

/**
 * A read of the cart by [row]'s caller in [row]'s `Wow-Scope`, on a node of [row]'s tenant policy, with the answer the
 * read side's rule gives it ([expected]), by hand; [outside] holds the case's cells the matrix does not judge.
 */
class ReadCase(
    val row: EntryCase,
    val expected: ReadAnswer,
    val outside: Map<ReadColumn, ReadOutside> = emptyMap(),
    /**
     * Where the node holds the cart before the read: where [expected] reads, by default; for a refusal, where a read
     * that should have been refused would find it, so that such a read answers it instead of not finding it; and where
     * the cart lies that a read does not reach.
     */
    val seededAt: Allowed? = expected as? Allowed,
) : MatrixKey {
    override val key: String get() = row.key

    override fun toString(): String = key
}

/** The public port's refusal of a service identity a resolver gives, which its read entries still answer. */
private val PUBLIC_PORT_TAKES_NO_SERVICE = ReadOutside(
    "a service identity is taken on the internal port alone: the public port refuses one a resolver gives " +
        "(Authenticator)",
) { case, column ->
    readOf(case, column).assert().isEqualTo(
        Refused(
            FrameworkCodes.AUTH_FORBIDDEN,
            "The caller resolved for this request is a service identity (service:billing), which is taken on the " +
                "internal port alone: a client of this port is an ordinary caller, with its roles " +
                "(Caller.of(subject = ..., roles = ...)).",
        ),
    )
}

/**
 * A service route's call is admitted before its handler reads, as the command route admits a command (#7630): a target
 * its caller may not name is refused because the call acts there, in admission's sentence, not a read's.
 */
private val ROUTE_CALL_ACTS_THERE = ReadOutside(
    "a service route admits its call before the handler reads: a target the caller may not name is one it may " +
        "not act in",
) { case, column ->
    readOf(case, column).assert()
        .isEqualTo(Refused(FrameworkCodes.AUTH_FORBIDDEN, "The caller may not act in another scope."))
}

/**
 * The rows of the read side: the write side's, less the application fact (a read records none), each with the answer
 * the read side's rule gives it, by hand (`QueryTargets.of`: a caller names another scope only with `crossScope` or
 * when the service reserves it, a target of its own tenant and scope is none, the scope it reads in is the target's,
 * else its own; `TenantPolicy.tenantOf`; the authenticator's refusals).
 */
object ReadRows {
    private val CANNOT_READ_THERE = Refused(FrameworkCodes.AUTH_FORBIDDEN, "The caller may not read in another scope.")

    /** The caller's own scope and the `Wow-Scope` targets. */
    private val TARGETS = listOf(
        ReadCase(TargetRows.OWN, Allowed("acme", "alice", null)),
        ReadCase(TargetRows.OTHER_TENANT_AND_OWNER, Allowed("other", "bob", null)),
        ReadCase(TargetRows.OWNER_ONLY, Allowed("acme", "bob", null)),
        ReadCase(TargetRows.SPACE_ONLY, Allowed("acme", null, "s1")),
        ReadCase(TargetRows.OWN_TENANT_ONLY, Allowed("acme", "admin", null)),
        ReadCase(TargetRows.OWN_TENANT_WITHOUT_REACH, Allowed("acme", "alice", null)),
        ReadCase(TargetRows.OTHER_TENANT_ONLY, Allowed("other", "admin", null)),
        ReadCase(TargetRows.OTHER_TENANT_NO_SCOPE, Allowed("other", null, null)),
        ReadCase(TargetRows.OWNER_DISPLAY_STRING, Allowed("acme", "张三", null)),
        ReadCase(
            TargetRows.ELSEWHERE_WITHOUT_REACH,
            CANNOT_READ_THERE,
            outside = mapOf(
                ReadColumn.SERVICE_ROUTE_QUERIES to ROUTE_CALL_ACTS_THERE,
                ReadColumn.TEST_DSL_ROUTE_CALL to ROUTE_CALL_ACTS_THERE,
            ),
        ),
    )

    /** A reserved target, which any caller names, read in as a cross-scope target is. */
    private val RESERVED = listOf(
        ReadCase(ReservedRows.NO_TENANT_WITHOUT_REACH, Allowed("acme", "(shared)", null)),
        ReadCase(ReservedRows.NO_TENANT_WITH_REACH, Allowed("acme", "(shared)", null)),
        ReadCase(ReservedRows.OWN_TENANT_WITHOUT_REACH, Allowed("acme", "(team)", null)),
        ReadCase(ReservedRows.OWN_TENANT_WITH_REACH, Allowed("acme", "(team)", null)),
        ReadCase(ReservedRows.OWN_SCOPE, Allowed("acme", "(shared)", null)),
        ReadCase(ReservedRows.OWN_SCOPE_FIXED, Allowed("warehouse", "(shared)", null)),
        // The caller's own place written in full names no target (#7564), as on `main`.
        ReadCase(ReservedRows.OWN_PLACE_TENANT_WRITTEN, Allowed("acme", "(shared)", null)),
        ReadCase(ReservedRows.OWN_PLACE_TENANT_WRITTEN_FIXED, Allowed("warehouse", "(shared)", null)),
        // A reserved target that names its tenant, written exactly by the caller whose own place it is: a target, so a
        // type fixed to another tenant refuses it; its owner alone is the caller's own place, no target (#7564).
        ReadCase(ReservedRows.OWN_TEAM_EXACT, Allowed("acme", "(team)", null)),
        ReadCase(
            ReservedRows.OWN_TEAM_EXACT_FIXED,
            Refused(
                FrameworkCodes.QUERY_MALFORMED,
                "The tenant of shop.cart is fixed to warehouse; the request names acme.",
            ),
        ),
        ReadCase(ReservedRows.OWN_TEAM_ALONE, Allowed("acme", "(team)", null)),
        ReadCase(ReservedRows.OWN_TEAM_ALONE_FIXED, Allowed("warehouse", "(team)", null)),
    )

    /**
     * The platform tenant. The write side's backstop has no read-side twin: #7346's decided item 6 is the kernel's
     * refusal of a write into `(platform)`; on reads the edge's platform-role rule applies (`Authenticator`), and a
     * reserved target is one any caller names (#7511, item 1). So a caller of another tenant reads there when it may
     * name the target.
     */
    private val PLATFORM = listOf(
        // The tenant alone keeps the caller's own owner and space (#7498).
        ReadCase(PlatformRows.FROM_ANOTHER_TENANT, Allowed("(platform)", "admin", null)),
        ReadCase(PlatformRows.RESERVED_FROM_ANOTHER_TENANT, Allowed("(platform)", "(system)", null)),
        ReadCase(PlatformRows.FROM_PLATFORM, Allowed("(platform)", null, null)),
    )

    /** A fixed tenant, and who the caller is. */
    private val IDENTITY = listOf(
        ReadCase(IdentityRows.FIXED_WITHOUT_TARGET, Allowed("warehouse", "alice", null)),
        ReadCase(
            IdentityRows.FIXED_OTHER_TENANT,
            Refused(
                FrameworkCodes.QUERY_MALFORMED,
                "The tenant of shop.cart is fixed to warehouse; the request names other.",
            ),
        ),
        // No target (#7498): the fixed tenant, as a read naming none.
        ReadCase(IdentityRows.FIXED_OWN_TENANT, Allowed("warehouse", "admin", null)),
        ReadCase(IdentityRows.ANONYMOUS, Allowed("(0)", null, null)),
        ReadCase(
            IdentityRows.RESERVED_SUBJECT,
            Refused(
                FrameworkCodes.AUTH_FORBIDDEN,
                "The caller's subject service:billing starts with service:, which the framework reserves for its own " +
                    "(a service identity, or a component of its own): a caller of a request may not take it.",
            ),
        ),
        ReadCase(
            IdentityRows.SERVICE_IDENTITY,
            Allowed("acme", null, null),
            // The test DSL's route call is a service route's call on the public port (#10042).
            outside = (ReadColumn.PUBLIC + ReadColumn.TEST_DSL_ROUTE_CALL).associateWith { PUBLIC_PORT_TAKES_NO_SERVICE },
        ),
    )

    /**
     * A reserved target on a cart of its tenant (#8059, #8454): one that names another tenant than the caller's opens
     * none of its carts, whose reads check no owner; the others read the tenant, no owner restricting them.
     */
    private val TENANT_TYPE = listOf(
        ReadCase(TenantTypeRows.OTHER_TENANT, CANNOT_READ_THERE, seededAt = Allowed("acme", null, null)),
        ReadCase(TenantTypeRows.PLATFORM, CANNOT_READ_THERE, seededAt = Allowed("(platform)", null, null)),
        ReadCase(TenantTypeRows.OTHER_TENANT_OWNER_TYPE, Allowed("acme", "(team)", null)),
        ReadCase(TenantTypeRows.OTHER_TENANT_WITH_REACH, Allowed("acme", null, null)),
        ReadCase(TenantTypeRows.OWN_TENANT, Allowed("acme", null, null)),
        ReadCase(TenantTypeRows.NO_TENANT, Allowed("acme", null, null)),
    )

    /** Where a cart its policy reads every one of lies before a read: owned by none, which no read is held to. */
    private val TENANT_CART = Allowed("acme", null, null)

    /** Where a cart its policy holds to the owner lies before a read: owned by `(team)`, the owner a read is held to. */
    private val TEAM_CART = Allowed("acme", "(team)", null)

    /**
     * A node without the query engine reads no access policy: its state reads are held to the default rule, the owner
     * `(team)` the target names compared with the cart's, which no owner holds (#8499).
     */
    private val READS_BY_DEFAULT_RULE = ReadOutside(
        "a node without the query engine reads no access policy: the default rule decides its state reads, and the " +
            "owner the target names restricts them",
    ) { case, column -> readOf(case, column).assert().isEqualTo(NotReached) }

    /** Where the cart `bob` owns lies, which a caller that reaches the whole tenant reads. */
    private val BOBS_CART = Allowed("acme", "bob", null)

    /** Without the query engine nothing records the caller admitted: the cell answers the owner the cart records. */
    private val ANSWERS_WHERE_THE_STATE_IS = ReadOutside(
        "a node without the query engine records no caller admitted: its state read answers where the state is",
    ) { case, column -> readOf(case, column).assert().isEqualTo(BOBS_CART) }

    private val WITHOUT_ENGINE =
        listOf(ReadColumn.STATE_READ_WITHOUT_ENGINE, ReadColumn.PEER_STATE_READ_WITHOUT_ENGINE)
            .associateWith { READS_BY_DEFAULT_RULE }

    /**
     * A reserved target on a cart an access policy governs (#8499): one that names another tenant than the caller's
     * opens it only when the policy holds the caller to the owner it names; the others read as the policy lets them.
     */
    private val GOVERNED = listOf(
        ReadCase(
            TenantTypeRows.OTHER_TENANT_UNRESTRICTED,
            Refused(FrameworkCodes.AUTH_FORBIDDEN, TenantTypeRows.NOT_RESTRICTED),
            WITHOUT_ENGINE,
            seededAt = TENANT_CART,
        ),
        ReadCase(TenantTypeRows.OTHER_TENANT_UNRESTRICTED_WITH_REACH, TENANT_CART, WITHOUT_ENGINE),
        ReadCase(TenantTypeRows.OWN_TENANT_UNRESTRICTED, TENANT_CART, WITHOUT_ENGINE),
        ReadCase(TenantTypeRows.OTHER_TENANT_OWNER_POLICY, TEAM_CART),
        ReadCase(TenantTypeRows.OTHER_TENANT_READ_OWNER_POLICY, TEAM_CART),
    )

    /**
     * A caller that has no owner (#10304): one its resolver does not name as reaching the whole tenant reads the carts
     * that record no owner and those that belong to their tenant, never one that belongs to a person.
     */
    private val OWNERLESS = listOf(
        ReadCase(OwnerlessRows.GUEST_ON_OWNED, NotReached, seededAt = Allowed("acme", "bob", null)),
        ReadCase(OwnerlessRows.GUEST_ON_OWN_ID, NotReached, seededAt = Allowed("acme", CART, null)),
        ReadCase(OwnerlessRows.GUEST_ON_OWNERLESS, TENANT_CART),
        ReadCase(OwnerlessRows.GUEST_ON_TENANT, TENANT_CART),
        ReadCase(
            OwnerlessRows.CLERK_ON_OWNED,
            TENANT_CART,
            listOf(ReadColumn.STATE_READ_WITHOUT_ENGINE, ReadColumn.PEER_STATE_READ_WITHOUT_ENGINE)
                .associateWith { ANSWERS_WHERE_THE_STATE_IS },
            seededAt = BOBS_CART,
        ),
    )

    val ALL: List<ReadCase> = TARGETS + RESERVED + PLATFORM + IDENTITY + TENANT_TYPE + GOVERNED + OWNERLESS
}
