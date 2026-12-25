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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The first append of a stream [holds] names waits at the [gate]: its command is in flight, and not in [log] yet. Every
 * later append goes through. A gate completed with a failure fails that append, which wrote nothing.
 */
internal class HeldLog(
    private val log: EventLog,
    private val holds: (EventStreamRecord) -> Boolean = { true },
) : EventLog by log {
    /** Completes once the append is held. */
    val reached = CompletableDeferred<Unit>()
    val gate = CompletableDeferred<Unit>()

    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
        hold(listOf(stream))
        return log.append(stream, transport)
    }

    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
        hold(streams.map { it.stream })
        return log.appendAll(streams)
    }

    private suspend fun hold(streams: List<EventStreamRecord>) {
        if (streams.any(holds) && reached.complete(Unit)) {
            gate.await()
        }
    }
}

/**
 * Another node, the owner of every partition, as the router of the node that sends it its commands: it runs each on its
 * own [executor], apart from the sender. The answers of the first [lost] never reach the sender, which is told that
 * their outcome is not known, as a forward with no reply is.
 */
internal class RemoteOwner(private val executor: Executor, private val lost: Int = 1) : CommandRouter {
    /** The commands sent here, in order. */
    val received = CopyOnWriteArrayList<Command<*>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val owner = coordinatorOf("owner-1", executor)

    override suspend fun route(
        model: AggregateModel<*>,
        command: Command<*>,
        wait: WaitContext?,
        local: suspend () -> Settlement,
    ): Settlement {
        val losing = synchronized(received) { received.add(command).let { received.size <= lost } }
        // Undispatched: it is in its aggregate's lane before its sender hears anything, so before any retry.
        val running = scope.async(start = CoroutineStart.UNDISPATCHED) { owner.executeHere(model, command, null) }
        return if (losing) unknown(model, command) else running.await()
    }

    private fun unknown(model: AggregateModel<*>, command: Command<*>): Settlement {
        val hop = Hop.committed(command.ref.type.context)
        val reached = reachedResult(command, commandFunction(model, command), hop, System.currentTimeMillis())
        return Settlement(reached.failed(ResultCodes.UNKNOWN, "The owner did not reply in time."))
    }

    companion object {
        /** The coordinator of the node [name], which runs its commands on [executor] unless [router] sends them away. */
        fun coordinatorOf(
            name: String,
            executor: Executor,
            router: CommandRouter = CommandRouter.LOCAL,
        ): WaitCoordinator = WaitCoordinator(
            executor,
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            { _, _, _ -> },
            Origin("a-service", name),
            router = router,
        )
    }
}
