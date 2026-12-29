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

package me.ahoo.wow.runtime.health

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import java.time.Clock
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The fatal errors of one [node]'s own work ([isFatal]): an [OutOfMemoryError], an [InternalError] or an [UnknownError]
 * of the virtual machine that one of its loops met. After one, the JVM's state is not to be trusted (the heap is the
 * whole process's), and a retry could loop on the same error, so nothing retries that work in the process: the first
 * fatal error makes the node fatal for good ([first]). [NodeHealth] then reports its liveness and readiness `DOWN`
 * until the process ends, so its orchestrator restarts it, and the node hands off what it holds ([listen]), so the
 * other nodes take the work over from its checkpoints even where nothing restarts it.
 *
 * A [StackOverflowError] is not fatal: it happens on one thread alone, whose stack unwinds as for any exception, so the
 * JVM is unharmed, and it happens again on the same input. A handler that overflows its stack fails as one that throws
 * [NotImplementedError] does, retried and then parked in the failure ledger: were it fatal, one poison entry would make
 * every node that takes the partition over step out in turn, until the whole cluster stood still.
 *
 * Each error is recorded once ([record]), by whoever meets it first: the loop that met it, which knows what it was
 * doing, [asyncRecorded] for deferred work whose result may never be awaited, or the handler of the uncaught failures
 * ([handler]) of the node's coroutine scopes, each of which carries the part of the node it runs ([contextOf]). The
 * first is logged at ERROR with its trace, a later one at WARN without it; each is observed ([ObservedEvent.Fatal]),
 * which the observability module counts as `wow.node.fatal.errors`.
 *
 * [NONE], the default of a part built outside a node, records nothing: it logs each error at ERROR, and gives its scopes
 * no handler of their own.
 */
@InternalWowApi
class NodeFatals(
    val node: String,
    private val observer: Observer = Observer.NONE,
    private val clock: Clock = Clock.systemUTC(),
    /** The monotonic time (nanoseconds) the failures of the node's loops are measured on ([LoopReport]). */
    internal val nanos: () -> Long = System::nanoTime,
) {
    /** Whether it keeps what it records: false for [NONE] alone. */
    private val keeps: Boolean get() = this !== NONE

    /** The errors recorded, each once: a [Throwable] is compared by identity. */
    private val seen: MutableMap<Throwable, Boolean> = Collections.synchronizedMap(WeakHashMap())
    private val recorded = AtomicInteger()
    private val listeners = CopyOnWriteArrayList<(NodeFatal) -> Unit>()

    /** The first fatal error the node met; null while it has met none. */
    @Volatile
    var first: NodeFatal? = null
        private set

    /** Whether the node met a fatal error. */
    val isFatal: Boolean get() = first != null

    /** How many fatal errors the node met. */
    val count: Int get() = recorded.get()

    /** The first of the node's loops that ended ([ended]); null while none has. */
    @Volatile
    internal var endedLoop: EndedLoop? = null
        private set

    private val endedLoops = AtomicInteger()

    /** How many of the node's loops ended. */
    internal val endedCount: Int get() = endedLoops.get()

    private val failing: MutableSet<LoopReport> = ConcurrentHashMap.newKeySet()

    /** The reports of the node's loops whose last round failed; a loop that works holds none. */
    internal val failingLoops: List<LoopReport> get() = ArrayList(failing)

    /** Keeps [report], whose loop's last round failed, until one works or the loop stops ([loopWorks]). */
    internal fun loopFailing(report: LoopReport) {
        if (keeps) failing += report
    }

    /** Drops [report]: its loop's last round worked, or the loop stopped. */
    internal fun loopWorks(report: LoopReport) {
        failing -= report
    }

    /** Calls [listener], once, with the node's first fatal error, at once when it met one already. */
    fun listen(listener: (NodeFatal) -> Unit) {
        listeners += listener
        first?.let { fatal -> if (listeners.remove(listener)) tell(listener, fatal) }
    }

    /** Removes a previously registered fatal [listener] once its owner stops. */
    internal fun unlisten(listener: (NodeFatal) -> Unit) {
        listeners.remove(listener)
    }

    /** Number of registered fatal listeners; used in tests to verify cleanup on stop. */
    internal val listenerCount: Int get() = listeners.size

    /**
     * Records [error], which [component]'s work on [name] (in [partition], when it runs one) met: the node is fatal from
     * now on. An error recorded already is not recorded again, and one that is not fatal ([isFatal]) not at all.
     */
    fun record(
        component: ObservedEvent.Fatal.Component,
        name: String,
        error: VirtualMachineError,
        partition: Int? = null,
    ) {
        if (!isFatal(error)) {
            return
        }
        if (!keeps) {
            logger.error(error) { "${where(component, name, partition)} met a fatal error; its work stops." }
            return
        }
        if (seen.put(error, true) != null) {
            return
        }
        val fatal = NodeFatal(component, name, partition, error.javaClass.name, clock.millis())
        val isFirst = synchronized(this) {
            (first == null).also { if (it) first = fatal }
        }
        recorded.incrementAndGet()
        quietly {
            if (isFirst) {
                logger.error(error) {
                    "Node $node met a fatal error in ${where(component, name, partition)}: its liveness is DOWN until " +
                        "the process ends, and it hands off what it holds. Run the JVM with " +
                        "-XX:+ExitOnOutOfMemoryError, so an OutOfMemoryError ends the process at once."
                }
            } else {
                logger.warn { "Node $node met another fatal error in ${where(component, name, partition)}: $error" }
            }
        }
        quietly { observer.observed(ObservedEvent.Fatal(component, name, fatal.error)) }
        if (isFirst) {
            ArrayList(listeners).forEach { listener -> if (listeners.remove(listener)) tell(listener, fatal) }
        }
    }

    /**
     * The handler of the failures that escape a coroutine of the node's scopes: a fatal error ([isFatal]) is
     * [record]ed as the scope's part of the node ([contextOf]) met it; any other failure ended a coroutine nothing
     * restarts, and is logged at ERROR.
     */
    val handler: CoroutineExceptionHandler = CoroutineExceptionHandler { context, failure ->
        val loop = context[NodeLoop]
        val fatal = Fatals.fatalIn(failure) as? VirtualMachineError
        if (fatal != null) {
            record(loop?.component ?: ObservedEvent.Fatal.Component.NODE, loop?.name ?: node, fatal)
        } else {
            logger.error(FailureReasons.DEFAULT.forLog(failure)) {
                "A coroutine of ${loop?.let { where(it.component, it.name, null) } ?: "node $node"} failed " +
                    "(${FailureReasons.DEFAULT.reasonOf(failure)}); nothing restarts it."
            }
        }
    }

    /**
     * What a coroutine scope of [component]'s work on [name] adds to its context: the [handler], told which part of the
     * node the scope runs. Nothing for [NONE].
     */
    fun contextOf(component: ObservedEvent.Fatal.Component, name: String): CoroutineContext =
        if (keeps) handler + NodeLoop(this, component, name) else EmptyCoroutineContext

    /** Records that [loop], [component]'s work on [name], ended with [error] (see `NodeLoops.kt`): logged at ERROR. */
    private fun loopEnded(component: ObservedEvent.Fatal.Component, name: String, loop: String, error: Throwable) {
        val ended = EndedLoop(component, name, loop, error.javaClass.name, clock.millis())
        synchronized(this) {
            if (endedLoop == null) {
                endedLoop = ended
            }
        }
        endedLoops.incrementAndGet()
        quietly {
            logger.error(error) {
                "The loop $loop of ${where(component, name, null)} on node $node ended, and nothing restarts it: the " +
                    "node's liveness is DOWN until the process ends."
            }
        }
    }

    private fun tell(listener: (NodeFatal) -> Unit, fatal: NodeFatal) = quietly { listener(fatal) }

    /** Runs [block], whatever it fails with: the error is recorded already, and its record goes no further. */
    @Suppress("TooGenericExceptionCaught")
    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (ignored: Throwable) {
            // Out of memory again, say: the node is fatal already.
        }
    }

    private fun where(component: ObservedEvent.Fatal.Component, name: String, partition: Int?): String =
        "${component.value} $name" + (partition?.let { " partition $it" } ?: "")

    /** The part of the node a coroutine scope runs, which [handler] records a fatal error as, and [fatals] its own. */
    internal class NodeLoop(
        val fatals: NodeFatals,
        val component: ObservedEvent.Fatal.Component,
        val name: String,
    ) : AbstractCoroutineContextElement(NodeLoop) {
        companion object Key : CoroutineContext.Key<NodeLoop>
    }

    @InternalWowApi
    companion object {
        /** Records nothing: each error is logged, and the scopes get no handler. */
        val NONE: NodeFatals = NodeFatals("")

        /**
         * Whether [error] is fatal to a node ([Fatals.isFatal]): a [VirtualMachineError] but a [StackOverflowError],
         * which fails the work that met it like any other error (see the class description).
         */
        @JvmStatic
        fun isFatal(error: Throwable): Boolean = Fatals.isFatal(error)

        /**
         * Records any fatal [VirtualMachineError] reachable from [error] ([Fatals.fatalIn]) on the [NodeFatals]
         * carried by [context] ([contextOf]); does nothing when [context] carries no node loop or [error] contains no
         * fatal error.
         */
        fun recordIfFatal(context: CoroutineContext, error: Throwable) {
            val part = context[NodeLoop] ?: return
            val fatal = Fatals.fatalIn(error) as? VirtualMachineError ?: return
            part.fatals.record(part.component, part.name, fatal)
        }

        /**
         * Records that [loop], run in a coroutine of [context], ended with [error], which escaped its round while its
         * scope ran: as a fatal error when it is one, else as the loop's end (see `NodeLoops.kt`), by the [NodeFatals]
         * of the scope ([contextOf]); logged at ERROR where the scope has none.
         */
        internal fun ended(context: CoroutineContext, loop: String, error: Throwable) {
            val part = context[NodeLoop]
            val fatal = Fatals.fatalIn(error) as? VirtualMachineError
            when {
                part == null -> logger.error(error) { "The loop $loop ended, and nothing restarts it." }
                fatal != null -> part.fatals.record(part.component, part.name, fatal)
                else -> part.fatals.loopEnded(part.component, part.name, loop, error)
            }
        }
        private val logger = KotlinLogging.logger {}
    }
}

/**
 * A fatal error a node met ([NodeFatals]): in its [component]'s work on [name], in [partition] when that work runs one,
 * an [error] of that class (its full name), at [at] (epoch milliseconds).
 */
@InternalWowApi
data class NodeFatal(
    val component: ObservedEvent.Fatal.Component,
    val name: String,
    val partition: Int?,
    val error: String,
    val at: Long,
)

/**
 * Starts a deferred computation in this scope like [async], recording any fatal [VirtualMachineError] (whether thrown
 * directly by [block], while dispatching, or by a child coroutine launched on its scope) on the scope's [NodeFatals]
 * ([NodeFatals.recordIfFatal]) before rethrowing: unlike `launch`, `async` stores uncaught failures on its [Deferred]
 * and never delivers them to the scope's [CoroutineExceptionHandler] (#11135, #11179, #11247).
 */
@InternalWowApi
@Suppress("TooGenericExceptionCaught") // Every failure is inspected for transitive fatals and immediately rethrown.
fun <T> CoroutineScope.asyncRecorded(
    context: CoroutineContext = EmptyCoroutineContext,
    block: suspend CoroutineScope.() -> T,
): Deferred<T> {
    val effectiveContext = coroutineContext + context
    return try {
        async(context) {
            try {
                block()
            } catch (failure: Throwable) {
                NodeFatals.recordIfFatal(coroutineContext, failure)
                throw failure
            }
        }.also { deferred ->
            deferred.invokeOnCompletion { cause ->
                if (cause != null) {
                    NodeFatals.recordIfFatal(effectiveContext, cause)
                }
            }
        }
    } catch (failure: Throwable) {
        NodeFatals.recordIfFatal(effectiveContext, failure)
        throw failure
    }
}
