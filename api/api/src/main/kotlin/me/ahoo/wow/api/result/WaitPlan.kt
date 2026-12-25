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

package me.ahoo.wow.api.result

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.api.wire.WaitHeader
import me.ahoo.wow.api.wire.WireNames
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration
import java.time.Duration as JavaDuration

/**
 * How far a command has come. There are three stages; which kind of subscription handled a commit
 * (a projection, a reactor, a saga, the snapshot) is the subscription's own business, not a stage of its own.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class Stage {
    /**
     * The command passed admission. Durable only when routed through a Kafka command topic; without one, a running
     * node retries failures within its bound and parks unrecovered ones as `skipOnly` under `wow.commands.accepted`,
     * while a node that stops beforehand loses the command.
     */
    ACCEPTED,

    /** The command's events are appended to the log (or the command was settled without appending). */
    COMMITTED,

    /** A named subscription has handled the commit. */
    HANDLED,

    /**
     * A stage a newer writer sent that this reader does not know. Only a reader produces it:
     * Wow's clients and nodes read an unknown value as this, as an older reader does whenever a newer
     * writer adds a value.
     */
    UNKNOWN,
}

/**
 * One hop of a wait chain: a [stage], in a bounded [context], of a [subscription] when the stage is
 * [Stage.HANDLED]. A stage a newer writer added reads as [Stage.UNKNOWN], with the subscription it names, if any.
 *
 * A null [context] means the context of the command the wait started with. Build one with [accepted], [committed],
 * [handled] or [snapshot]; fields may be added, so the constructor is internal to Wow.
 */
class Hop @InternalWowApi constructor(
    val stage: Stage,
    val context: String? = null,
    val subscription: String? = null
) {
    init {
        require(context == null || WaitHeader.isName(context)) { "Not a hop context name: '$context'." }
        when (stage) {
            Stage.HANDLED -> require(subscription != null && WaitHeader.isName(subscription)) {
                "Not a hop subscription name: '$subscription'."
            }
            // A newer writer's stage, read as UNKNOWN, may name a subscription: it is kept, not refused.
            Stage.UNKNOWN -> require(subscription == null || subscription.isNotBlank()) {
                "A hop's subscription, when present, is not blank."
            }
            else -> require(subscription == null) { "Only a HANDLED hop names a subscription." }
        }
    }

    /**
     * This hop as the `Wow-Wait` header spells it: `accepted`, `committed`, `snapshot`, `queryable` and
     * `handled(subscription)`, each with its context when it has one: `committed(ctx)`, `snapshot(ctx)`,
     * `queryable(ctx)`, `handled(ctx/subscription)`. A subscription may hold dots (`processor.function`), so `/` sets
     * the context apart.
     */
    override fun toString(): String {
        val keyword = when (subscription) {
            SystemSubscriptions.SNAPSHOT -> "snapshot"
            SystemSubscriptions.QUERYABLE -> "queryable"
            else -> WireNames.of(stage)
        }
        val argument = when {
            subscription == null || subscription == SystemSubscriptions.SNAPSHOT ||
                subscription == SystemSubscriptions.QUERYABLE -> context
            context == null -> subscription
            else -> "$context/$subscription"
        }
        return if (argument == null) keyword else "$keyword($argument)"
    }

    /** This Hop with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        stage: Stage = this.stage,
        context: String? = this.context,
        subscription: String? = this.subscription,
    ): Hop = Hop(stage, context, subscription)

    override fun equals(other: Any?): Boolean =
        this === other || other is Hop &&
            stage == other.stage &&
            context == other.context &&
            subscription == other.subscription

    override fun hashCode(): Int {
        var result = stage.hashCode()
        result = 31 * result + (context?.hashCode() ?: 0)
        result = 31 * result + (subscription?.hashCode() ?: 0)
        return result
    }

    companion object {
        /** [Stage.ACCEPTED] in [context]. */
        @JvmStatic
        @JvmOverloads
        fun accepted(context: String? = null): Hop = Hop(Stage.ACCEPTED, context)

        /** [Stage.COMMITTED] in [context]. */
        @JvmStatic
        @JvmOverloads
        fun committed(context: String? = null): Hop = Hop(Stage.COMMITTED, context)

        /** [Stage.HANDLED] by [subscription] of [context]. */
        @JvmStatic
        @JvmOverloads
        fun handled(subscription: String, context: String? = null): Hop = Hop(Stage.HANDLED, context, subscription)

        /** [Stage.HANDLED] by the snapshot subscription: the snapshot holds the commit. */
        @JvmStatic
        @JvmOverloads
        fun snapshot(context: String? = null): Hop = handled(SystemSubscriptions.SNAPSHOT, context)

        /**
         * [Stage.HANDLED] by the snapshot subscription of the store the aggregate type's snapshot queries read: a query
         * sees the commit. The same as [snapshot] for a type whose queries read its own store, later than it for one
         * whose queries read a copy ([SystemSubscriptions.QUERYABLE]).
         */
        @JvmStatic
        @JvmOverloads
        fun queryable(context: String? = null): Hop = handled(SystemSubscriptions.QUERYABLE, context)
    }
}

/**
 * What the caller of a command waits for: the [hops] of a chain, reached in
 * order, within [timeout]. It stays on the node that took the command; what travels with the command's messages is a
 * wait context instead.
 *
 * Within one command the stages come in order (accepted, committed, handled); a HANDLED hop of a saga may be followed
 * by more hops, which then apply to the commands that saga derived from the commit. The runtime checks the rest of
 * the chain's shape at admission.
 *
 * [isDefault] marks [DEFAULT], the plan of a caller that asked for none: it waits for the snapshot, but where the
 * aggregate has no snapshot subscription, its context has none or the aggregate turns its snapshots off
 * (`@AggregateRoot(snapshot = false)`), it waits for COMMITTED instead. Any other plan is
 * taken as asked, so a snapshot hop the aggregate cannot reach is rejected at admission rather than left to time out.
 * [within] keeps the mark.
 *
 * A command to another service, through its command topic or to its internal port (`wow-client`'s service mode), is
 * followed to its COMMITTED and no further: [DEFAULT] and no plan are answered there, and a plan with a later hop, a
 * HANDLED one or one in another context, is rejected before the command is sent.
 *
 * Build a plan with [of] or take one of the constants, and give it a timeout with [within] (it takes
 * a `java.time.Duration` too); read it back with [timeout] or [javaTimeout]. Fields may be added, so the
 * constructor is internal to Wow.
 */
class WaitPlan @InternalWowApi constructor(
    val hops: List<Hop>,
    val timeout: Duration = DEFAULT_TIMEOUT,
    val isDefault: Boolean = false,
) {
    init {
        require(hops.isNotEmpty()) { "A wait plan has at least one hop." }
        require(timeout.isFinite() && timeout >= 1.milliseconds) {
            "A wait timeout is finite and one millisecond or more."
        }
        require(!isDefault || hops == DEFAULT_HOPS) { "Only the snapshot plan is the default." }
    }

    /** [timeout] as a `java.time.Duration`. */
    val javaTimeout: JavaDuration get() = timeout.toJavaDuration()

    /** This plan waiting at most [timeout]. */
    fun within(timeout: Duration): WaitPlan = WaitPlan(hops, timeout, isDefault)

    /** This plan waiting at most [timeout]. */
    fun within(timeout: JavaDuration): WaitPlan = within(timeout.toKotlinDuration())

    override fun equals(other: Any?): Boolean =
        this === other || other is WaitPlan &&
            isDefault == other.isDefault &&
            timeout == other.timeout &&
            hops == other.hops

    override fun hashCode(): Int {
        var result = hops.hashCode()
        result = 31 * result + timeout.hashCode()
        result = 31 * result + isDefault.hashCode()
        return result
    }

    override fun toString(): String = "WaitPlan(hops=$hops, timeout=$timeout, isDefault=$isDefault)"

    companion object {
        private val DEFAULT_HOPS = listOf(Hop.snapshot())

        /** The timeout of a wait whose caller gives none. */
        val DEFAULT_TIMEOUT: Duration = 10.seconds

        /**
         * The plan of a caller that asked for none: until the snapshot holds the commit, so the caller
         * reads its own write; until COMMITTED for an aggregate without a snapshot subscription, and for a command to
         * another service, through its command topic or to its internal port.
         */
        @JvmField
        val DEFAULT: WaitPlan = WaitPlan(DEFAULT_HOPS, isDefault = true)

        /**
         * Until the snapshot holds the commit, asked for explicitly: rejected at admission for an aggregate without a
         * snapshot subscription. Equal to `of(Hop.snapshot())`.
         */
        @JvmField
        val SNAPSHOT: WaitPlan = WaitPlan(DEFAULT_HOPS)

        /** Until the events are appended. */
        @JvmField
        val COMMITTED: WaitPlan = WaitPlan(listOf(Hop.committed()))

        /** Until the command passed admission. */
        @JvmField
        val ACCEPTED: WaitPlan = WaitPlan(listOf(Hop.accepted()))

        /** Until [hops] are reached, in order. */
        @JvmStatic
        fun of(vararg hops: Hop): WaitPlan = WaitPlan(hops.toList())
    }
}
