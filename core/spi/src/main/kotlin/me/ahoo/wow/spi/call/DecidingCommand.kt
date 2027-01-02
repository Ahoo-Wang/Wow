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

import kotlinx.coroutines.asContextElement
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.id.DerivedIds
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.JsonNames
import me.ahoo.wow.spi.json.JsonReadFailures
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import java.util.Locale
import java.util.ServiceLoader
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The command a decide function is deciding, by its aggregate [ref] and its [requestId], in its coroutine context
 * while it decides: one for each execution of the command, every attempt of it included ([nextAttempt]).
 *
 * A command a Wow client sends from there takes [nextRequestId] as its request id unless its request gives one, as a
 * saga's derived commands take theirs: a call that stands. The request id, not the command id, keys it: the gateway
 * gives every arrival a new command id, while a caller's retry keeps the request id. So a decision decided again,
 * after a version conflict or for a caller's retry of an attempt that called a peer and did not commit, sends the same
 * requests again, which their targets answer as repeats rather than run twice: the n-th command an attempt sends is
 * the n-th request of every attempt, as long as the decision sends them in order.
 *
 * The aggregate's id is not part of it, its type and tenant are: a request id names one request of its aggregate type
 * in its tenant, whichever aggregate it names (the log's request key), and admission gives a creation that names no
 * aggregate a new id each time it handles it. So a caller's retry of such a creation, a copy its command topic
 * delivers again and a saga's derived creation handled again send the same requests too.
 *
 * A repeat is answered with the first call's commit, so a call decided again must be that same call. Within an
 * execution, a call whose target, command type or body differs from the call that first took its index fails the
 * command ([Misuse.State]): it would be answered with another call's commit. A call the decision undoes in
 * `onAppendFailure` takes an id of its attempt's own instead (`DecideScope.attemptKey()`), and a call that may change
 * takes a business request id.
 */
@InternalWowApi
class DecidingCommand(val ref: AggregateRef, val requestId: String) : AbstractCoroutineContextElement(Key) {
    private val lock = Any()

    /** The index the next call of this attempt takes. */
    private var sent = 0

    /** What the call that first took each index in this execution sent: the one its target committed. */
    private val calls = ArrayList<Sent>()

    /** Starts another attempt of the command: its calls take their indices from 0 again. */
    fun nextAttempt() {
        synchronized(lock) { sent = 0 }
    }

    /**
     * The request id of [call], the next command sent while deciding without a request id of its own: [requestIdOf]
     * the command and the call's index. A [Misuse.State] when an earlier attempt of this execution sent another call
     * at that index. What [call] sends is taken here, as it is sent ([Sent]); it is written as JSON and compared
     * outside the lock.
     */
    fun nextRequestId(call: CommandRequest<*>): String {
        val current = sentOf(call)
        val (index, first) = synchronized(lock) {
            val next = sent++
            val taken = calls.getOrNull(next)
            if (taken == null) calls += current
            next to taken
        }
        if (first != null) mismatch(index, first, current)?.let { throw it }
        return requestIdOf(ref.type, ref.tenantId, requestId, index)
    }

    /**
     * The [Misuse.State] when [current] differs from [first] at [index], or null when they are the same call: same
     * target, command class and body, which is the same when both were written as the same JSON ([CommandBodyJson]),
     * whatever the command's `equals` says. Reports differing field paths only, never body values (#8114) nor a name
     * the command's class does not declare, a map's key say ([JsonReadFailures.MAP_KEY]).
     */
    private fun mismatch(index: Int, first: Sent, current: Sent): Misuse.State? {
        if (first.commandClass != current.commandClass || !sameTarget(first, current)) {
            return changed(index, first, current, bodyDetail = "")
        }
        if (first.tree == null || current.tree == null) {
            return changed(index, first, current, bodyDetail = UNWRITABLE_DETAIL)
        }
        if (first.tree == current.tree) return null
        val paths = LinkedHashSet<String>()
        collectDiffPaths(first.commandClass, "", first.tree, current.tree, paths)
        val listed = paths.take(MAX_DIFF_PATHS).joinToString()
        val tail = if (paths.size > MAX_DIFF_PATHS) ", and ${paths.size - MAX_DIFF_PATHS} more" else ""
        return changed(index, first, current, bodyDetail = " (differing at: $listed$tail)")
    }

    private fun changed(index: Int, first: Sent, current: Sent, bodyDetail: String): Misuse.State {
        // Classes of one simple name, which would read alike, are named in full.
        val full = first.commandClass != current.commandClass &&
            first.commandClass.simpleName == current.commandClass.simpleName
        val sent = describe(current, full)
        val earlier = describe(first, full)
        return Misuse.State(
            "$ref, decided again for request $requestId, sent $sent as its call #${index + 1}, where an earlier " +
                "attempt sent $earlier$bodyDetail: a call decided again takes the same request id, and its target " +
                "answers it with the first call's commit. Undo a call that may change in onAppendFailure and send " +
                "it with requestId = attemptKey(), or give it a business request id.",
        )
    }

    /**
     * This command, kept on whichever thread runs the coroutine it is added to, for a decide function that blocks its
     * thread (`@Blocking`): its body calls a suspending client inside `runBlocking { }`, a coroutine whose context does
     * not carry this element, on that same thread ([requestIdOf], #7083). Restored as it was when the coroutine leaves
     * the thread, so nothing else the thread runs finds it.
     */
    fun onThread(): CoroutineContext.Element = ON_THREAD.asContextElement(this)

    override fun toString(): String = "DecidingCommand($ref, $requestId)"

    /**
     * What a call sent, taken when it was sent: its command's class, its target and its body's JSON ([tree], null when
     * it cannot be written). It keeps no reference to the command, whose body may hold a collection that changes after
     * the send, as one of the aggregate's state does when the attempt evolves it in place.
     */
    private class Sent(
        val commandClass: Class<*>,
        val type: AggregateType?,
        val aggregateId: String?,
        val targetScope: TargetScope?,
        val tree: JsonNode?,
    )

    @InternalWowApi
    companion object Key : CoroutineContext.Key<DecidingCommand> {
        private const val CALL = "call"
        private const val MAX_DIFF_PATHS = 10
        private const val ROOT_PATH = "(body)"
        private const val UNWRITABLE_DETAIL = " (the two differ in a body Wow's JSON cannot write, which is not shown)"

        private val ON_THREAD = ThreadLocal<DecidingCommand?>()

        /** The names command classes declare: any other name in a body is the caller's data, and is not shown. */
        private val declaredNames = JsonNames(WowJson.mapper)

        /** The carriers of the modules on the classpath (`ServiceLoader`), once. */
        private val carriers: List<DecidingCarrier> by lazy {
            ServiceLoader.load(DecidingCarrier::class.java, DecidingCarrier::class.java.classLoader)
                .sortedBy { it.javaClass.name }
        }

        /**
         * The command being decided where [context] runs: its element, else the one a `@Blocking` decide function
         * keeps on this thread ([onThread]), else the one a carrier finds in another part of [context]
         * ([DecidingCarrier]), else null.
         */
        fun decidingIn(context: CoroutineContext): DecidingCommand? =
            context[Key] ?: ON_THREAD.get() ?: carriers.firstNotNullOfOrNull { it.decidingIn(context) }

        /**
         * The request id of the [index]-th command (from 0) sent while deciding the request [requestId] of [type] in
         * [tenantId]: a name-based UUID of the aggregate type, the tenant, the request id and the index, in
         * [DerivedIds.encoded]. It leaves out the aggregate's id, which every attempt of a request does not share.
         */
        fun requestIdOf(type: AggregateType, tenantId: String, requestId: String, index: Int): String = DerivedIds.idOf(
            DerivedIds.encoded(CALL, type.context, type.name, tenantId, requestId, index.toString()),
        )

        private fun sentOf(call: CommandRequest<*>): Sent = Sent(
            commandClass = call.command.javaClass,
            type = call.type,
            aggregateId = call.aggregateId,
            targetScope = call.targetScope,
            tree = treeOrNull(call.command),
        )

        private fun sameTarget(first: Sent, current: Sent): Boolean = first.type == current.type &&
            first.aggregateId == current.aggregateId && first.targetScope == current.targetScope

        /** [body] as its target reads it ([CommandBodyJson]), or null when it cannot be written as JSON. */
        @Suppress("TooGenericExceptionCaught") // A custom serializer or getter may throw anything, an Error included.
        private fun treeOrNull(body: Any): JsonNode? = try {
            CommandBodyJson.tree(body)
        } catch (failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            null
        }

        /** Whether [commandClass], or a type its values are made of, declares [name], in any letter case. */
        private fun isDeclaredName(commandClass: Class<*>, name: String): Boolean {
            val key = name.lowercase(Locale.ROOT)
            return key in declaredNames.of(commandClass) || key in declaredNames.writtenOf(commandClass)
        }

        /**
         * Collects every field or index path where [first] and [second], bodies of [commandClass], differ, without
         * recording a value (#8114) or a name the class does not declare: those of one object are one path.
         */
        private fun collectDiffPaths(
            commandClass: Class<*>,
            path: String,
            first: JsonNode,
            second: JsonNode,
            into: MutableSet<String>,
        ) {
            when {
                first.isObject && second.isObject -> {
                    val names = (first.propertyNames() + second.propertyNames()).distinct()
                    names.forEach { name ->
                        val shown = if (isDeclaredName(commandClass, name)) {
                            name.filterNot(Char::isISOControl)
                        } else {
                            JsonReadFailures.MAP_KEY
                        }
                        val at = if (path.isEmpty()) shown else "$path.$shown"
                        if (!first.has(name) || !second.has(name)) {
                            into += at
                        } else {
                            collectDiffPaths(commandClass, at, first.get(name), second.get(name), into)
                        }
                    }
                }
                first.isArray && second.isArray -> {
                    if (first.size() != second.size()) {
                        into += path.ifEmpty { ROOT_PATH }
                    }
                    for (index in 0 until minOf(first.size(), second.size())) {
                        collectDiffPaths(commandClass, "$path[$index]", first.get(index), second.get(index), into)
                    }
                }
                first != second -> into += path.ifEmpty { ROOT_PATH }
            }
        }

        private fun describe(call: Sent, fullName: Boolean): String {
            val name = if (fullName) call.commandClass.name else call.commandClass.simpleName
            val target = call.type?.let { aggregate -> call.aggregateId?.let { "$aggregate/$it" } ?: "$aggregate" }
                ?: call.aggregateId
                ?: "its aggregate"
            val scope = call.targetScope?.let { " in the target scope $it" }.orEmpty()
            return "$name to $target$scope"
        }
    }
}

/**
 * Finds the command being decided in a coroutine whose context does not hold it as an element: one a decide function
 * started on its own, whose context carries the command another way. `wow-reactor` carries it in the Reactor context of
 * the publisher a decide function returns, which the coroutine of a `mono { }` it built reads (#7046). Found with
 * `ServiceLoader`, from a module's `META-INF/services/me.ahoo.wow.spi.call.DecidingCarrier`; asked only for a command
 * sent with no request id of its own where no element is found, quickly and without blocking.
 */
@InternalWowApi
fun interface DecidingCarrier {
    /** The command being decided that [context] carries, or null. */
    fun decidingIn(context: CoroutineContext): DecidingCommand?
}

/**
 * The request id of [request], a command a client sends in this context: its own ([CommandRequest.requestId]), else
 * the next of the command being decided ([DecidingCommand.nextRequestId], found by [DecidingCommand.decidingIn]), else
 * the one a service route's call gives it ([RouteCallRequest], #8973), else null, for the client to choose.
 */
@InternalWowApi
fun CoroutineContext.requestIdOf(request: CommandRequest<*>): String? =
    request.requestId ?: DecidingCommand.decidingIn(this)?.nextRequestId(request) ?: this[RouteCallRequest]?.take()
