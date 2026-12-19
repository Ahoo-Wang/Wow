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

package me.ahoo.wow.runtime.wait

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/** Decision D62: the chains a wait may follow, checked at admission. */
class WaitChainTest {
    private companion object {
        val ORDER = AggregateType("shop", "order")
    }

    private val kinds = mapOf(
        "wow.snapshot" to FunctionKind.SYSTEM,
        "wow.queryable" to FunctionKind.SYSTEM,
        "order.saga" to FunctionKind.SAGA,
        "order.projector" to FunctionKind.PROJECT,
    )
    private val directory = object : SubscriptionDirectory {
        override fun kindOf(context: String, subscription: String): FunctionKind? =
            if (context == "shop") kinds[subscription] else null

        override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
    }

    private fun check(vararg hops: Hop, directory: SubscriptionDirectory = this.directory): CheckedPlan =
        WaitChain.of(WaitPlan.of(*hops), ORDER, directory, 4)

    private fun reason(vararg hops: Hop): String = (check(*hops) as WaitChain.Invalid).reason

    @Test
    fun `a hop without a context is in the command's context`() {
        val chain = check(Hop.committed(), Hop.handled("order.saga"), Hop.committed()) as WaitChain
        chain.hops.assert().containsExactly(
            Hop.committed("shop"),
            Hop.handled("order.saga", "shop"),
            Hop.committed("shop"),
        )
    }

    @Test
    fun `the default waits for COMMITTED where there is no snapshot subscription`() {
        (WaitChain.of(WaitPlan.DEFAULT, ORDER, directory, 4) as WaitChain).hops
            .assert().containsExactly(Hop.snapshot("shop"))
        (WaitChain.of(WaitPlan.DEFAULT, ORDER, SubscriptionDirectory.NONE, 4) as WaitChain).hops
            .assert().containsExactly(Hop.committed("shop"))
    }

    @Test
    fun `the default waits for COMMITTED for an aggregate whose snapshots are disabled`() {
        val ordersOnly = object : SubscriptionDirectory by directory {
            override fun covers(subscription: String, type: AggregateType): Boolean = type == ORDER
        }
        (WaitChain.of(WaitPlan.DEFAULT, ORDER, ordersOnly, 4) as WaitChain).hops
            .assert().containsExactly(Hop.snapshot("shop"))
        (WaitChain.of(WaitPlan.DEFAULT, AggregateType("shop", "stock"), ordersOnly, 4) as WaitChain).hops
            .assert().containsExactly(Hop.committed("shop"))
    }

    @Test
    fun `an explicit snapshot hop of the command is rejected where its aggregate has no snapshot`() {
        val ordersOnly = object : SubscriptionDirectory by directory {
            override fun covers(subscription: String, type: AggregateType): Boolean = type == ORDER
        }
        val stock = AggregateType("shop", "stock")
        (WaitChain.of(WaitPlan.SNAPSHOT, ORDER, ordersOnly, 4) as WaitChain).hops
            .assert().containsExactly(Hop.snapshot("shop"))
        (WaitChain.of(WaitPlan.SNAPSHOT, stock, ordersOnly, 4) as WaitChain.Invalid).reason
            .assert().isEqualTo(
                "Hop snapshot(shop) waits for a snapshot, but shop.stock has no snapshot subscription."
            )
        (WaitChain.of(WaitPlan.SNAPSHOT.within(1.seconds), ORDER, SubscriptionDirectory.NONE, 4) as WaitChain.Invalid)
            .reason.assert().contains("shop.order has no snapshot subscription")
        WaitChain.of(WaitPlan.of(Hop.committed(), Hop.snapshot()), stock, ordersOnly, 4)
            .assert().isInstanceOf(WaitChain.Invalid::class.java)
        // So is the store its queries read: there is none either.
        (WaitChain.of(WaitPlan.of(Hop.queryable()), stock, ordersOnly, 4) as WaitChain.Invalid).reason
            .assert().isEqualTo(
                "Hop queryable(shop) waits for a snapshot, but shop.stock has no snapshot subscription."
            )
        (WaitChain.of(WaitPlan.of(Hop.queryable()), ORDER, ordersOnly, 4) as WaitChain).hops
            .assert().containsExactly(Hop.queryable("shop"))
        // The default given a timeout of its own is still the default.
        (WaitChain.of(WaitPlan.DEFAULT.within(1.seconds), stock, ordersOnly, 4) as WaitChain).hops
            .assert().containsExactly(Hop.committed("shop"))
    }

    @Test
    fun `a snapshot hop of derived commands is checked only for its subscription`() {
        // After a saga the derived commands' aggregate type is not known at admission.
        val ordersOnly = object : SubscriptionDirectory by directory {
            override fun covers(subscription: String, type: AggregateType): Boolean =
                if (subscription == SystemSubscriptions.SNAPSHOT || subscription == SystemSubscriptions.QUERYABLE) {
                    type == ORDER
                } else {
                    directory.covers(subscription, type)
                }
        }
        val chain = WaitChain.of(
            WaitPlan.of(Hop.handled("order.saga"), Hop.snapshot()),
            AggregateType("shop", "stock"),
            ordersOnly,
            4,
        )
        (chain as WaitChain).hops.assert().containsExactly(Hop.handled("order.saga", "shop"), Hop.snapshot("shop"))
    }

    @Test
    fun `a root handled hop in the command's context is refused when its subscription does not cover the aggregate`() {
        val stock = AggregateType("shop", "stock")
        val filtered = object : SubscriptionDirectory by directory {
            override fun covers(subscription: String, type: AggregateType): Boolean =
                if (subscription == "order.projector") type == ORDER else directory.covers(subscription, type)
        }
        (WaitChain.of(WaitPlan.of(Hop.handled("order.projector")), stock, filtered, 4) as WaitChain.Invalid)
            .reason.assert().isEqualTo("Hop handled(shop/order.projector) does not handle commits of shop.stock.")
        (
            WaitChain.of(
                WaitPlan.of(Hop.committed(), Hop.handled("order.projector")),
                stock,
                filtered,
                4,
            ) as WaitChain.Invalid
            ).reason.assert().contains("does not handle commits of shop.stock")
        // Covered aggregate and post-saga hops are accepted.
        (WaitChain.of(WaitPlan.of(Hop.handled("order.projector")), ORDER, filtered, 4) as WaitChain)
            .hops.assert().containsExactly(Hop.handled("order.projector", "shop"))
        (
            WaitChain.of(
                WaitPlan.of(Hop.handled("order.saga"), Hop.handled("order.projector")),
                stock,
                filtered,
                4,
            ) as WaitChain
            ).hops.assert().containsExactly(Hop.handled("order.saga", "shop"), Hop.handled("order.projector", "shop"))
    }

    @Test
    fun `only a saga's hop may be followed by more hops`() {
        reason(Hop.handled("order.projector"), Hop.committed()).assert().contains("Only a saga's hop")
        reason(Hop.snapshot(), Hop.snapshot()).assert().contains("Only a saga's hop")
    }

    @Test
    fun `stages of one command come in order, each once`() {
        reason(Hop.committed(), Hop.accepted()).assert().contains("cannot follow")
        reason(Hop.committed(), Hop.committed()).assert().contains("cannot follow")
        (check(Hop.accepted(), Hop.committed(), Hop.snapshot()) is WaitChain).assert().isTrue()
        (check(Hop.handled("order.saga"), Hop.accepted(), Hop.snapshot()) is WaitChain).assert().isTrue()
    }

    @Test
    fun `a context the directory does not know is let through when allowed and its name is legal (D190)`() {
        val known = object : SubscriptionDirectory by directory {
            override fun hasContext(context: String): Boolean = context == "shop"
        }
        fun allowed(vararg hops: Hop): CheckedPlan =
            WaitChain.of(WaitPlan.of(*hops), ORDER, known, 16, UnknownContexts.ALLOW)
        fun rejected(vararg hops: Hop): CheckedPlan = WaitChain.of(WaitPlan.of(*hops), ORDER, known, 16)

        val saga = Hop.handled("order.saga")
        val through = Hop.handled("payment.saga", "payment")
        (allowed(Hop.committed(), saga, Hop.committed("payment"), through, Hop.committed("ordering")) as WaitChain)
            .hops.assert().contains(through)
        (rejected(Hop.committed(), saga, Hop.committed("payment")) as WaitChain.Invalid).reason
            .assert().contains("unknown context")
        (rejected(Hop.committed(), Hop.handled("payment.saga", "payment")) as WaitChain.Invalid).reason
            .assert().contains("unknown context")
        (allowed(Hop.committed(), saga, Hop.committed("Payment")) as WaitChain.Invalid).reason
            .assert().contains("names no context")
        (allowed(Hop.committed(), Hop.handled("x.saga", "pay.ment")) as WaitChain.Invalid).reason
            .assert().contains("names no context")
        // A known context's subscriptions are still checked.
        (allowed(Hop.handled("missing")) as WaitChain.Invalid).reason.assert().contains("unknown subscription")
    }

    @Test
    fun `a chain names known subscriptions and has at most four hops`() {
        reason(Hop.handled("missing")).assert().contains("unknown subscription")
        reason(Hop.handled("order.saga", "payment"), Hop.committed()).assert().contains("unknown subscription")
        reason(
            Hop.committed(),
            Hop.handled("order.saga"),
            Hop.handled("order.saga"),
            Hop.handled("order.saga"),
            Hop.committed(),
        ).assert().contains("at most 4 hops")
    }

    @Test
    fun `explicit COMMITTED hop matches its own context and rejects another context or zero maxHops`() {
        val own = check(Hop.committed("shop")) as WaitChain
        own.isCommittedOnly.assert().isTrue()
        own.hops.assert().containsExactly(Hop.committed("shop"))
        reason(Hop.committed("payment")).assert().contains("is not of the command's context shop")
        (WaitChain.of(WaitPlan.COMMITTED, ORDER, directory, 0) is WaitChain.Invalid).assert().isTrue()
    }
}
