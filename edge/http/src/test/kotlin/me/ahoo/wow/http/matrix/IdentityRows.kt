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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.matrix.EntryAnswer.Admitted
import me.ahoo.wow.http.matrix.EntryAnswer.Refused
import org.junit.jupiter.api.assertThrows

/**
 * The rows of a fixed tenant, of who the caller is and of the request facts, with the answer the rule gives each, by
 * hand (`CallerAdmission.admit` and `factsOf`, `Caller.reservedSubjectRefusal`, `Caller.toOperator`).
 */
object IdentityRows {
    /** `alice` sending to the cart fixed to the tenant `warehouse`: it lands there, recorded as hers. */
    val FIXED_WITHOUT_TARGET = EntryCase(
        "fixed-tenant-without-target",
        caller = "alice",
        scope = null,
        fixedTenant = "warehouse",
        expected = Admitted("warehouse", owner = "alice", space = null, "alice", "acme", actedElsewhere = false),
    )

    /** `admin` naming the tenant `other` for the cart fixed to `warehouse`: malformed, as a target names another. */
    val FIXED_OTHER_TENANT = EntryCase(
        "fixed-tenant-other-target",
        caller = "admin",
        scope = "tenant=\"other\"",
        fixedTenant = "warehouse",
        expected = Refused(
            FrameworkCodes.COMMAND_MALFORMED,
            "The tenant of shop.cart is fixed to warehouse; the request names other.",
        ),
        outside = mapOf(
            EntryColumn.TEST_DSL_AGGREGATE_SPEC to Outside(
                "an aggregate specification of a type fixed to a tenant is in that tenant, and refuses another as it " +
                    "starts: it cannot send this case",
            ) { case, _ ->
                val refused = assertThrows<IllegalArgumentException> { aggregateSpecOf(case) }
                refused.message.assert().contains("is fixed to tenant warehouse")
            },
        ),
    )

    /**
     * `admin` naming only its own tenant for the cart fixed to `warehouse`: its own tenant and scope are no target
     * (#7498), so the command lands in the fixed tenant as one naming none, on every path a relayed one included.
     */
    val FIXED_OWN_TENANT = EntryCase(
        "fixed-tenant-own-tenant",
        caller = "admin",
        scope = "tenant=\"acme\"",
        fixedTenant = "warehouse",
        expected = Admitted("warehouse", owner = "admin", space = null, "admin", "acme", actedElsewhere = false),
        outside = mapOf(
            EntryColumn.TEST_DSL_AGGREGATE_SPEC to Outside(
                "an aggregate specification of a type fixed to a tenant is in that tenant, and refuses another as it " +
                    "starts: it cannot send this case",
            ) { case, _ ->
                val refused = assertThrows<IllegalArgumentException> { aggregateSpecOf(case) }
                refused.message.assert().contains("is fixed to tenant warehouse")
            },
        ),
    )

    /**
     * `admin` naming its own tenant beside the owner `bob` for the cart fixed to `warehouse`: beside a scope a tenant
     * is named, the caller's own included, so it is malformed on every path (#7564). A Kotlin client dropped its own
     * tenant there and was admitted into `warehouse`; naming the owner alone (no tenant) still lands there.
     */
    val FIXED_OWN_TENANT_BESIDE_SCOPE = EntryCase(
        "fixed-tenant-own-tenant-beside-scope",
        caller = "admin",
        scope = "tenant=\"acme\", owner=\"bob\"",
        fixedTenant = "warehouse",
        expected = Refused(
            FrameworkCodes.COMMAND_MALFORMED,
            "The tenant of shop.cart is fixed to warehouse; the request names acme.",
        ),
        outside = mapOf(EntryColumn.TEST_DSL_AGGREGATE_SPEC to FIXED_SPEC_CANNOT_SEND),
    )

    /** `admin` naming the owner `bob` alone for the cart fixed to `warehouse`: no tenant named, so it lands there. */
    val FIXED_OWNER_ONLY = EntryCase(
        "fixed-tenant-owner-only",
        caller = "admin",
        scope = "owner=\"bob\"",
        fixedTenant = "warehouse",
        expected = Admitted("warehouse", owner = "bob", space = null, "admin", "acme", actedElsewhere = true),
    )

    /**
     * `admin` naming the reserved owner `(team)` of its own tenant without the tenant, for the cart fixed to
     * `warehouse`: the reserved target names its tenant whether or not it travelled (#7564), so it is malformed, as the
     * same target with its tenant written is.
     */
    val FIXED_RESERVED_TENANT_OMITTED = EntryCase(
        "fixed-tenant-reserved-tenant-omitted",
        caller = "admin",
        scope = "owner=\"(team)\"",
        fixedTenant = "warehouse",
        expected = Refused(
            FrameworkCodes.COMMAND_MALFORMED,
            "The tenant of shop.cart is fixed to warehouse; the request names acme.",
        ),
    )

    /**
     * `alice` naming the reserved owner `(shared)`, which names no tenant, with her own tenant written, for the cart
     * fixed to `warehouse`: the tenant is named beside a scope, so it is malformed (#7564); `(shared)` alone lands in
     * `warehouse`.
     */
    val FIXED_SHARED_OWN_TENANT = EntryCase(
        "fixed-tenant-shared-own-tenant",
        caller = "alice",
        scope = "tenant=\"acme\", owner=\"(shared)\"",
        fixedTenant = "warehouse",
        expected = Refused(
            FrameworkCodes.COMMAND_MALFORMED,
            "The tenant of shop.cart is fixed to warehouse; the request names acme.",
        ),
        outside = mapOf(EntryColumn.TEST_DSL_AGGREGATE_SPEC to FIXED_SPEC_CANNOT_SEND),
    )

    /** `alice` naming the reserved owner `(shared)` alone for the cart fixed to `warehouse`: it lands there. */
    val FIXED_SHARED = EntryCase(
        "fixed-tenant-shared",
        caller = "alice",
        scope = "owner=\"(shared)\"",
        fixedTenant = "warehouse",
        expected = Admitted("warehouse", owner = "(shared)", space = null, "alice", "acme", actedElsewhere = true),
    )

    /** The anonymous caller: the default tenant, no scope, no operator recorded (it has no subject). */
    val ANONYMOUS = EntryCase(
        "anonymous",
        caller = "anonymous",
        scope = null,
        expected = Admitted("(0)", owner = null, space = null, null, null, actedElsewhere = false),
    )

    /** A caller whose subject takes the reserved prefix `service:` without being a service identity: refused. */
    val RESERVED_SUBJECT = EntryCase(
        "reserved-subject",
        caller = "impostor",
        scope = null,
        expected = Refused(
            FrameworkCodes.AUTH_FORBIDDEN,
            "The caller's subject service:billing starts with service:, which the framework reserves for its own " +
                "(a service identity, or a component of its own): a caller of a request may not take it.",
        ),
    )

    /**
     * The service identity `billing` of acme: in its tenant, no scope, recorded as itself. The public port takes no
     * service identity (Authenticator: one is taken on the internal port alone), so its entries refuse it, and the test
     * DSL's route call as they do.
     */
    val SERVICE_IDENTITY = EntryCase(
        "service-identity",
        caller = "billing",
        scope = null,
        expected = Admitted("acme", owner = null, space = null, "service:billing", "acme", actedElsewhere = false),
        outside = listOf(
            EntryColumn.COMMAND_ROUTE,
            EntryColumn.SERVICE_ROUTE,
            EntryColumn.SERVICE_ROUTE_OF_CALLER,
            EntryColumn.KOTLIN_CLIENT_USER,
            // A route call is a service route's call on the public port (#10042).
            EntryColumn.TEST_DSL_ROUTE_CALL,
        ).associateWith { PUBLIC_PORT_TAKES_NO_SERVICE },
    )

    /** `carol` calling from the application `console`: the command records it as the fact `app_id`. */
    val APP_FACT = EntryCase(
        "app-fact",
        caller = "carol",
        scope = null,
        expected = Admitted(
            "acme",
            owner = "carol",
            space = null,
            "carol",
            "acme",
            actedElsewhere = false,
            facts = mapOf("app_id" to "console"),
        ),
    )

    /**
     * `alice` sending to the cart `c-1` that `bob` owns already: the kernel refuses it, a cart her command may not
     * change. The entries that start from no cart cannot send this case.
     */
    val OTHER_OWNER = EntryCase(
        "other-owner-aggregate",
        caller = "alice",
        scope = null,
        seeded = Scope("bob"),
        expected = Refused(
            FrameworkCodes.AGGREGATE_FORBIDDEN,
            "The command's caller may not change shop.cart/acme/c-1."
        ),
        outside = listOf(
            EntryColumn.TEST_DSL_ROUTE_CALL,
            EntryColumn.TEST_DSL_AGGREGATE_SPEC,
            EntryColumn.COMMAND_TOPIC_RELAY,
        ).associateWith { STARTS_WITH_NO_CART },
    )

    val ALL: List<EntryCase> = listOf(
        FIXED_WITHOUT_TARGET,
        FIXED_OTHER_TENANT,
        FIXED_OWN_TENANT,
        FIXED_OWN_TENANT_BESIDE_SCOPE,
        FIXED_OWNER_ONLY,
        FIXED_RESERVED_TENANT_OMITTED,
        FIXED_SHARED_OWN_TENANT,
        FIXED_SHARED,
        ANONYMOUS,
        RESERVED_SUBJECT,
        SERVICE_IDENTITY,
        APP_FACT,
        OTHER_OWNER,
    )
}

/** The aggregate specification of a type fixed to a tenant, which refuses another as it starts. */
internal val FIXED_SPEC_CANNOT_SEND = Outside(
    "an aggregate specification of a type fixed to a tenant is in that tenant, and refuses another as it starts: it " +
        "cannot send this case",
) { case, _ ->
    val refused = assertThrows<IllegalArgumentException> { aggregateSpecOf(case) }
    refused.message.assert().contains("is fixed to tenant warehouse")
}

/** An entry that starts from no cart: it sends the case to a cart of its own, which it admits. */
internal val STARTS_WITH_NO_CART = Outside(
    "the entry starts from no cart (a fake client, the DSL's own aggregate, the relay's own nodes): it cannot hold " +
        "the cart another owner has",
) { case, column ->
    answer(case, column).assert().isInstanceOf(EntryAnswer.Admitted::class.java)
}

/** The public port's refusal of a service identity a resolver gives, which its entries still answer. */
private val PUBLIC_PORT_TAKES_NO_SERVICE = Outside(
    "a service identity is taken on the internal port alone: the public port refuses one a resolver gives " +
        "(Authenticator)",
) { case, column ->
    answer(case, column).assert().isEqualTo(
        Refused(
            FrameworkCodes.AUTH_FORBIDDEN,
            "The caller resolved for this request is a service identity (service:billing), which is taken on the " +
                "internal port alone: a client of this port is an ordinary caller, with its roles " +
                "(Caller.of(subject = ..., roles = ...)).",
        ),
    )
}
