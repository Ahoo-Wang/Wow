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
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.matrix.EntryAnswer.Admitted
import me.ahoo.wow.http.matrix.EntryAnswer.Refused

/**
 * The rows of a caller that has no owner, with the answer the rule gives each, by hand (#10304): it reaches a cart that
 * belongs to a person only when its resolver states that it reaches the whole tenant. One that is not named so reaches
 * the carts that record no owner, and those that belong to their tenant.
 */
object OwnerlessRows {
    /** The entries that start from no cart. */
    private val WITHOUT_CART = listOf(
        EntryColumn.TEST_DSL_ROUTE_CALL,
        EntryColumn.TEST_DSL_AGGREGATE_SPEC,
        EntryColumn.COMMAND_TOPIC_RELAY,
    ).associateWith { STARTS_WITH_NO_CART }

    private val FORBIDDEN = Refused(
        FrameworkCodes.AGGREGATE_FORBIDDEN,
        "The command's caller may not change shop.cart/acme/c-1.",
    )

    private val GUEST_ADMITTED =
        Admitted("acme", owner = null, space = null, "guest", "acme", actedElsewhere = false)

    /** `guest` sending to the cart `c-1` that `bob` owns: refused, as any caller that does not reach it. */
    val GUEST_ON_OWNED = EntryCase(
        "no-owner-not-stated-owned-aggregate",
        caller = "guest",
        scope = null,
        seeded = Scope("bob"),
        expected = FORBIDDEN,
        outside = WITHOUT_CART,
    )

    /** `guest` sending to the cart whose id is its owner's: refused, and it creates none for that owner either. */
    val GUEST_ON_OWN_ID = EntryCase(
        "no-owner-not-stated-owner-id-aggregate",
        caller = "guest",
        scope = null,
        seeded = Scope(CART),
        idSource = AggregateIdSource.OWNER,
        expected = FORBIDDEN,
        outside = mapOf(
            EntryColumn.TEST_DSL_ROUTE_CALL to STARTS_WITH_NO_CART,
            EntryColumn.TEST_DSL_AGGREGATE_SPEC to CREATES_NONE_FOR_AN_OWNER,
            EntryColumn.COMMAND_TOPIC_RELAY to CREATES_NONE_FOR_AN_OWNER,
        ),
    )

    /** `guest` sending to a cart that records no owner: admitted. */
    val GUEST_ON_OWNERLESS = EntryCase(
        "no-owner-not-stated-ownerless-aggregate",
        caller = "guest",
        scope = null,
        seeded = Scope.NONE,
        expected = GUEST_ADMITTED,
    )

    /** `guest` sending to a cart that belongs to its tenant, which checks no owner: admitted. */
    val GUEST_ON_TENANT = EntryCase(
        "no-owner-not-stated-tenant-type",
        caller = "guest",
        scope = null,
        seeded = Scope.NONE,
        ownership = Ownership.TENANT,
        expected = GUEST_ADMITTED,
    )

    /** `clerk`, whom their resolver names as reaching the whole tenant, sending to the cart `bob` owns: admitted. */
    val CLERK_ON_OWNED = EntryCase(
        "no-owner-stated-owned-aggregate",
        caller = "clerk",
        scope = null,
        seeded = Scope("bob"),
        expected = Admitted("acme", owner = null, space = null, "clerk", "acme", actedElsewhere = false),
    )

    val ALL: List<EntryCase> =
        listOf(GUEST_ON_OWNED, GUEST_ON_OWN_ID, GUEST_ON_OWNERLESS, GUEST_ON_TENANT, CLERK_ON_OWNED)
}

/** An entry that starts from no cart, on a cart whose id is its owner's: the creation is refused, not the change. */
private val CREATES_NONE_FOR_AN_OWNER = Outside(
    "the entry starts from no cart: the command would create the cart of the owner its id names, which is refused as " +
        "a creation out of its caller's reach",
) { case, column ->
    answer(case, column).assert().isEqualTo(
        Refused(
            FrameworkCodes.AGGREGATE_FORBIDDEN,
            "shop.cart/acme/c-1 would be out of the reach of the command's caller.",
        ),
    )
}
