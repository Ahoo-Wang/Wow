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

package me.ahoo.wow.spi.call

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.id.DerivedIds
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The request ids of the commands a call of a service route sends through its commands with no request id of their own
 * (#8973): each takes [requestIdOf] the route, the call's [caller], the [target] it acts in (`Wow-Scope`), its
 * [requestId] (`Wow-Request-Id`), the command's own target (its aggregate type and id, its stable command name
 * resolved from [CommandNamer], [SystemCommandGroups.ALL] or [names] — falling back to `class:<binary name>` only
 * when no single aggregate knows it, #11094 — and the target scope it names) and its index among the call's commands
 * to that target. So a route called again with the request id of a call whose answer was lost sends the same commands
 * under the same request ids, even after a command class is moved or renamed with `@Name` or `@Alias` (first alias),
 * and their aggregates answer them as the repeats they are, with the first call's commits, rather than deciding them
 * again: as a decide function's calls ([DecidingCommand]). Commands to different targets are told apart whatever their
 * order, so a handler may send requests that name different aggregates concurrently. Commands of one type to one
 * aggregate, and of one type naming no aggregate in their request (one whose body names it, one a `CommandTransformer`
 * finds it for, or a creation), are told apart by their order alone, so the handler sends those in a fixed order. Two
 * peer commands whose derived names collide across independent peers (one's dotted `@Alias` matching another's current
 * name) share an index sequence when sent untyped with the same or no aggregate id.
 *
 * A retry is the same only while each request names the aggregate it named in the first call, or again names none, and
 * sends the same command type (#10899). The aggregate a request names, or that it names none, is part of its id, as
 * nothing else tells commands of one type to several aggregates apart in any order. Otherwise the retry takes another
 * id and commits on two aggregates, such as when a query finds another one by then, or on one aggregate twice, such as
 * when a first call that named none created an aggregate and a query finds that one at the retry. There are two ways to
 * keep the id:
 *
 * - The handler finds a target by something that is the same at the retry, whoever may change it, such as an id the
 *   caller gives. A query another request can move before the retry is not that.
 * - It names no aggregate and leaves the target to a `CommandTransformer`, for a command this service admits or sends
 *   to a peer over HTTP in service mode: the request keeps its id wherever its transformer now leads, and admission
 *   answers it with its first commit, within the transformer's rules (#10876). A command sent over a peer's command
 *   topic runs no transformer: with no aggregate id, one that creates no aggregate is refused as malformed, and a
 *   creation gets a new aggregate.
 *
 * The ids are the call's, whichever caller a command is sent as, so another route, another caller, another target or
 * another request id derives others. A caller with no subject (the anonymous caller) has no ids derived: two such
 * callers are not told apart, and one would be answered with the other's commit, so each command takes a new id, and
 * the call is not deduplicated.
 */
@InternalWowApi
class RouteCallRequests(
    private val route: String,
    private val caller: Caller,
    private val target: TargetScope?,
    private val requestId: String,
    private val names: RouteCommandNames,
) {
    /** The index the next command of the call takes, by its target ([sendKeyOf]). */
    private val sent = ConcurrentHashMap<String, AtomicInteger>()

    /** The request id of the call's next [request] with no id of its own, or null when its caller has no subject. */
    fun next(request: CommandRequest<*>): String? {
        val subject = caller.subject ?: return null
        val index = sent.computeIfAbsent(sendKeyOf(request, names)) { AtomicInteger() }.getAndIncrement()
        return requestIdOf(route, caller.tenantId, subject, target, requestId, request, index, names)
    }

    override fun toString(): String = "RouteCallRequests($route, $requestId)"

    @InternalWowApi
    companion object {
        private const val ROUTE = "route"

        /**
         * The request id of [request], the [index]-th command (from 0) to its target that a call of [route]
         * (`context.name`) by the caller [subject] of [tenantId], acting in [target], sends under the call's
         * [requestId]: a name-based UUID of them all, in [DerivedIds.encoded], resolving the command's stable name
         * through [CommandNamer], [SystemCommandGroups.ALL] and [names].
         */
        @Suppress("LongParameterList") // Each part of the call that tells one derived request from another.
        fun requestIdOf(
            route: String,
            tenantId: String,
            subject: String,
            target: TargetScope?,
            requestId: String,
            request: CommandRequest<*>,
            index: Int,
            names: RouteCommandNames,
        ): String = DerivedIds.idOf(
            DerivedIds.encoded(
                ROUTE,
                route,
                tenantId,
                subject,
                targetOf(target),
                requestId,
                sendKeyOf(request, names),
                index.toString(),
            ),
        )

        /**
         * Where [request] goes: its aggregate type and id, its command's stable name ([commandKeyOf]) and the target
         * scope it names.
         */
        private fun sendKeyOf(request: CommandRequest<*>, names: RouteCommandNames): String = DerivedIds.encoded(
            present(request.type?.toString()),
            present(request.aggregateId),
            commandKeyOf(request, names),
            targetOf(request.targetScope),
        )

        /**
         * The stable key of [request]'s command: its wire name when sent by name ([CommandNamer]), else its system
         * name ([SystemCommandGroups.ALL]), else its canonical derived name from [names] (first `@Alias`, or current
         * wire name), falling back to `class:<binary name>` only when no single aggregate knows it. Wire names are
         * written bare (they never contain `:`), so the `class:` fallback cannot collide with any resolved name.
         */
        private fun commandKeyOf(request: CommandRequest<*>, names: RouteCommandNames): String {
            val command = request.command
            val type = command.javaClass
            return CommandNamer.nameOf(command)
                ?: SystemCommandGroups.ALL.nameOf(type)
                ?: names.nameOf(request.type, type)
                ?: "class:${type.name}"
        }

        private fun targetOf(target: TargetScope?): String = DerivedIds.encoded(
            present(target?.tenantId),
            present(target?.scope?.ownerId),
            present(target?.scope?.spaceId),
        )

        /** [value] told apart from its absence: an absent value is empty, a present one starts with `=`. */
        private fun present(value: String?): String = value?.let { "=$it" }.orEmpty()
    }
}

/**
 * The request id a route call gives the one command a client sends in this context ([RouteCallRequests]), taken once:
 * a command the sending itself leads to in the same coroutine (an action that runs before the client answers) takes
 * an id of its own, never this one.
 */
@InternalWowApi
class RouteCallRequest(private val requestId: String) : AbstractCoroutineContextElement(Key) {
    private val taken = AtomicBoolean()

    /** The request id, the first time it is asked for; null after. */
    fun take(): String? = requestId.takeIf { taken.compareAndSet(false, true) }

    override fun toString(): String = "RouteCallRequest($requestId)"

    @InternalWowApi
    companion object Key : CoroutineContext.Key<RouteCallRequest>
}
