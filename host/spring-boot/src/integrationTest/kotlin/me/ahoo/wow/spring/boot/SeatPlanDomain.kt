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

package me.ahoo.wow.spring.boot

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ExecutionSagaContext
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.Timers
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Books each of [seats] at once, by a timer of its own: the seat `s` under the key `book-s`; or, [bySaga], by the one
 * that handles the plan's commit ([SeatPlanDomain.saga]).
 */
internal data class SetPlan(val seats: List<String>, val bySaga: Boolean = false)
internal data class PlanSet(val seats: List<String>, val bySaga: Boolean)

internal class PlanState

/** Books the seat for [name], a key no two seats hold. */
internal data class BookSeat(val name: String)
internal data class SeatBooked(val name: String)

internal class SeatState {
    var name: String? = null
}

/**
 * A plan whose timers, or whose saga, book seats, for the tests of what a timer's and a saga's command carry to their
 * target: the plans are in [planContext], the seats in [seatContext], the same one or another service's.
 */
internal class SeatPlanDomain(private val planContext: String, private val seatContext: String = planContext) {
    val plan = AggregateType(planContext, "plan")
    val seat = AggregateType(seatContext, "seat")

    val planModel: AggregateModel<PlanState> = aggregate<PlanState>(planContext, "plan") {
        initial { PlanState() }
        decide<SetPlan>(Creation.ALLOWED) { _, body ->
            body.seats.filterNot { body.bySaga }.forEach { id ->
                schedule(keyOf(id), ScheduleRule.After(0), BookSeat(id), seat.ref(command.ref.tenantId, id))
            }
            Decision.events(PlanSet(body.seats, body.bySaga))
        }
        evolve<PlanSet> { }
    }

    /** Books the seats of each plan set for it, its receipts handled by [rejections] and [commits]. */
    fun saga(
        rejections: List<RejectionBinding<*>> = emptyList(),
        commits: List<CommittedBinding<*>> = emptyList(),
    ): ProcessorBinding<*> = ProcessorBinding.saga(
        SAGA_PROCESSOR,
        "onPlanSet",
        PlanState::class.java,
        rejections = rejections,
        commits = commits,
        derives = listOf(BookSeat::class.java),
    ) { event, _ ->
        event.events.filterIsInstance<PlanSet>().filter { it.bySaga }.flatMap { it.seats }.map { id ->
            CommandRequest.to(seat.ref(event.ref.tenantId, id), BookSeat(id))
        }
    }

    /** The request id of the booking of [target] the [saga] derives from the first commit of [plan]. */
    fun sagaRequestOf(plan: AggregateRef, target: AggregateRef): String =
        ExecutionSagaContext.derivedId(ExecutionId(planContext, SAGA, plan, 1), target, BookSeat::class.java)

    /** The seats, as one node decides them: each booking's seat is added to [decided]. With [reserving], its name is kept. */
    fun seatModel(decided: CopyOnWriteArrayList<String>, reserving: Boolean): AggregateModel<SeatState> =
        aggregate<SeatState>(seatContext, "seat") {
            initial { SeatState() }
            decideSuspending<BookSeat>(Creation.ALLOWED) { _, body ->
                decided += command.ref.id
                if (reserving && !reserve(NAMES, body.name)) {
                    Decision.reject(TAKEN, body.name)
                } else {
                    Decision.events(SeatBooked(body.name))
                }
            }
            evolve<SeatBooked> { name = it.name }
        }

    /**
     * The timer a plan [owner] keeps under [key] to book [target] once, due now: set by the request `set-<owner's id>`
     * in the commit [source]. Its request id is the one of the timer the plan's own commit sets.
     */
    fun timer(owner: AggregateRef, key: String, target: AggregateRef, source: String, name: String = target.id) = Timer(
        id = Timers.idOf(owner, key, 1),
        owner = owner,
        key = key,
        version = 1,
        partition = Partitioner.partitionOf(owner, PARTITIONS),
        rule = ScheduleRule.After(0),
        dueAt = System.currentTimeMillis(),
        target = target,
        commandType = "$seat.BookSeat",
        body = """{"name":"$name"}""",
        sourceRequestId = setRequestOf(owner),
        sourceAppendId = source,
    )

    private val plans = aggregateManifest(planContext, "plan", SetPlan::class.java, PlanSet::class.java)
    private val seats = aggregateManifest(seatContext, "seat", BookSeat::class.java, SeatBooked::class.java)

    /** The Manifest of the one service that has both. */
    fun manifest(service: String): Manifest = Manifest(
        service = ServiceInfo(service),
        contexts = listOf(ContextManifest(planContext, aggregates = listOf(plans, seats))),
        defs = planDefs() + seatDefs(),
    )

    /** The Manifest of the service that has the plans alone. */
    fun planManifest(service: String): Manifest = Manifest(
        service = ServiceInfo(service),
        contexts = listOf(ContextManifest(planContext, aggregates = listOf(plans))),
        defs = planDefs(),
    )

    /** The Manifest of the service that has the seats alone. */
    fun seatManifest(service: String): Manifest = Manifest(
        service = ServiceInfo(service),
        contexts = listOf(ContextManifest(seatContext, aggregates = listOf(seats))),
        defs = seatDefs(),
    )

    private fun planDefs() = classDefs(planContext, "plan", SetPlan::class.java, PlanSet::class.java)

    private fun seatDefs() = classDefs(seatContext, "seat", BookSeat::class.java, SeatBooked::class.java)

    private fun aggregateManifest(context: String, name: String, command: Class<*>, event: Class<*>) = AggregateManifest(
        name,
        state = StateManifest(Manifest.schemaRef("$context.$name")),
        commands = listOf(
            CommandManifest(
                command.simpleName,
                schema = Manifest.schemaRef("$context.$name.${command.simpleName}"),
                creation = Creation.ALLOWED,
            ),
        ) + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(context, name, it) },
        events = listOf(
            EventManifest(event.simpleName, schema = Manifest.schemaRef("$context.$name.${event.simpleName}")),
        ),
    )

    private fun classDefs(context: String, aggregate: String, vararg classes: Class<*>): Map<String, Any?> =
        classes.associate {
            "$context.$aggregate.${it.simpleName}" to mapOf("type" to "object", CLASS_KEYWORD to it.name)
        }

    companion object {
        const val PARTITIONS = 4
        const val TENANT = "t"

        /** The namespace of the seats' names. */
        const val NAMES = "seat-name"
        const val TAKEN = "seat.taken"

        /** The name of the [saga]'s processor, and of its subscription. */
        const val SAGA_PROCESSOR = "SeatSaga"
        const val SAGA = "$SAGA_PROCESSOR.onPlanSet"

        /** The key a plan books the seat [id] under. */
        fun keyOf(id: String) = "book-$id"

        /** The request id a test sets the plan [owner] with. */
        fun setRequestOf(owner: AggregateRef) = "set-${owner.id}"
    }
}
