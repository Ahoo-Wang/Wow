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

import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.http.Cart
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.test.matrix.MatrixKey

/**
 * An operator's request on the cart `c-1` of [TENANT] by [caller], whom the service's authorizer lets do everything an
 * operator does: what is left to decide is whether the cart is theirs to [reads] and to [changes], written by hand from
 * the rule its state reads and its commands follow.
 */
class OperatorCase(
    override val key: String,
    val caller: Caller,
    /** The scope the cart records; null for one that has no state. */
    val cart: Scope?,
    val reads: Boolean,
    val changes: Boolean,
    val ownership: Ownership = Ownership.OWNER,
    /** The access policy that governs the cart; the default rule when null. */
    val access: AccessPolicy<Cart>? = null,
    /** Whether the node the request reaches serves the cart, or only its query API reads it. */
    val served: Boolean = true,
) : MatrixKey {
    override fun toString(): String = key
}

/** The auditors read every cart, and no one changes one. */
val AUDITED_ACCESS: AccessPolicy<Cart> = accessPolicy {
    read { caller -> allowIf(caller.hasRole("auditor")) }
    write { denyAll() }
}

/** Another owner, another space, an access policy, a cart without a state, another context and another tenant. */
object OperatorRows {
    private val BOBS = Scope("bob")

    /** Staff of [TENANT] who act in the space `s1`. */
    private val spaced = Caller.of(TENANT, Scope(spaceId = "s1"), subject = "sam", tenantLevel = true)

    /** The owner `bob` of [TENANT], in the space `s1`. */
    private val bobInSpace = Caller.of(TENANT, Scope("bob", "s1"), subject = "bob")

    /** One who may act across scopes, an auditor. */
    private val auditor =
        Caller.of(OTHER_TENANT, Scope("ada"), subject = "ada", crossScope = true, roles = listOf("auditor"))

    private val OWNER = listOf(
        reached("owner-on-their-own", MatrixCallers.alice, Scope("alice")),
        hidden("owner-on-another-owner's", MatrixCallers.alice, BOBS),
        hidden("owner-on-an-ownerless-one", MatrixCallers.alice, Scope.NONE),
        hidden("no-owner-not-stated-on-an-owner's", MatrixCallers.guest, BOBS),
        reached("no-owner-not-stated-on-an-ownerless-one", MatrixCallers.guest, Scope.NONE),
        reached("tenant-level-on-an-owner's", MatrixCallers.clerk, BOBS),
        reached("cross-scope-on-another-owner's", MatrixCallers.admin, BOBS),
        reached("owner-on-the-tenant's", MatrixCallers.alice, Scope.NONE, Ownership.TENANT),
    )

    private val SPACE = listOf(
        reached("tenant-level-in-the-space", spaced, Scope("bob", "s1")),
        hidden("tenant-level-in-another-space", spaced, Scope("bob", "s2")),
        hidden("tenant-level-in-a-space-on-one-without", spaced, BOBS),
        hidden("owner-on-their-own-in-another-space", bobInSpace, Scope("bob", "s2")),
        reached("space-on-the-tenant's", spaced, Scope(spaceId = "s1"), Ownership.TENANT),
        hidden("another-space-on-the-tenant's", spaced, Scope(spaceId = "s2"), Ownership.TENANT),
        reached("cross-scope-on-another-space", MatrixCallers.admin, Scope("bob", "s2")),
    )

    private val POLICY = listOf(
        reached("policy-open-on-another-owner's", MatrixCallers.alice, BOBS, access = UNRESTRICTED_ACCESS),
        hidden("policy-of-the-owner-on-another-owner's", MatrixCallers.alice, BOBS, access = OWNER_ACCESS),
        // Judged in the cart's own scope, as one who may act across scopes would name it.
        reached("policy-of-the-owner-cross-scope", MatrixCallers.admin, BOBS, access = OWNER_ACCESS),
        OperatorCase(
            "policy-that-hides-what-it-lets-change",
            MatrixCallers.alice,
            BOBS,
            reads = false,
            changes = true,
            access = READ_OWNER_ACCESS,
        ),
        // Reach over the tenant, or over every tenant, is no role: the policy still decides.
        hidden("policy-of-a-role-tenant-level-without-it", MatrixCallers.clerk, BOBS, access = AUDITED_ACCESS),
        hidden("policy-of-a-role-cross-scope-without-it", MatrixCallers.admin, BOBS, access = AUDITED_ACCESS),
        OperatorCase(
            "policy-of-a-role-that-only-reads",
            auditor,
            BOBS,
            reads = true,
            changes = false,
            access = AUDITED_ACCESS,
        ),
    )

    /** A creation that parked, or a state that does not read: nothing says whose the cart is. */
    private val NO_STATE = listOf(
        hidden("no-state-owner", MatrixCallers.alice, null),
        hidden("no-state-no-owner-not-stated", MatrixCallers.guest, null),
        hidden("no-state-tenant-level-in-a-space", spaced, null),
        reached("no-state-tenant-level", MatrixCallers.clerk, null),
        reached("no-state-cross-scope", MatrixCallers.admin, null),
        reached("no-state-owner-on-the-tenant's", MatrixCallers.alice, null, Ownership.TENANT),
        hidden("no-state-in-a-space-on-the-tenant's", spaced, null, Ownership.TENANT),
        hidden("no-state-under-a-policy", MatrixCallers.clerk, null, access = UNRESTRICTED_ACCESS),
        hidden("no-state-under-a-policy-cross-scope", MatrixCallers.admin, null, access = UNRESTRICTED_ACCESS),
    )

    private val ANOTHER_CONTEXT = listOf(
        elsewhere("another-context-tenant-level", MatrixCallers.clerk, BOBS, reads = true),
        elsewhere("another-context-cross-scope", MatrixCallers.admin, BOBS, reads = true),
        elsewhere("another-context-cross-scope-from-another-tenant", MatrixCallers.gadmin, BOBS, reads = true),
        elsewhere("another-context-another-owner's", MatrixCallers.alice, BOBS, reads = false),
        elsewhere("another-context-no-state", MatrixCallers.admin, null, reads = false),
    )

    private val ANOTHER_TENANT = listOf(
        hidden("another-tenant", MatrixCallers.gina, Scope("gina")),
        reached("another-tenant-cross-scope", MatrixCallers.gadmin, BOBS),
    )

    val ALL: List<OperatorCase> = OWNER + SPACE + POLICY + NO_STATE + ANOTHER_CONTEXT + ANOTHER_TENANT

    private fun reached(
        key: String,
        caller: Caller,
        cart: Scope?,
        ownership: Ownership = Ownership.OWNER,
        access: AccessPolicy<Cart>? = null,
    ) = OperatorCase(key, caller, cart, reads = true, changes = true, ownership, access)

    private fun hidden(
        key: String,
        caller: Caller,
        cart: Scope?,
        ownership: Ownership = Ownership.OWNER,
        access: AccessPolicy<Cart>? = null,
    ) = OperatorCase(key, caller, cart, reads = false, changes = false, ownership, access)

    /** A cart of a context the node does not serve: read by what its query API shows, and never changed. */
    private fun elsewhere(key: String, caller: Caller, cart: Scope?, reads: Boolean) =
        OperatorCase(key, caller, cart, reads, changes = false, served = false)
}
