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

package me.ahoo.wow.spi.timer

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.naming.Escapes.escaped
import me.ahoo.wow.api.naming.Escapes.typeText
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.spi.id.DerivedIds
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner

/**
 * One schedule of an aggregate: send the command of type [commandType], [body] its JSON, to
 * [target] each time [rule] says, the next time [dueAt] (epoch milliseconds), for its [slot], due at [slotDueAt].
 *
 * - [id] is `ref#key@version`, its names escaped, the schedule as the owner's stream at [version] set it
 *   ([Timers.idOf]).
 * - [sourceRequestId] and [sourceAppendId] name the commit that set the schedule: the request it answered, and the one
 *   append that wrote it. The command of each firing is sent with a request id derived from the first ([requestId]), so
 *   sending it again is deduplicated by its target, and carries the second, so a target that holds the request of
 *   another history refuses it instead of answering it as a retry.
 * - [owner] and [key] name the schedule: the aggregate that set it, compared field by field, never
 *   by its joined name, so two aggregates whose tenant and id join alike keep their timers apart;
 *   [version] orders the owner's changes ([TimerStore]). A [key] holding an unpaired UTF-16 surrogate is refused, made or
 *   read: [requestId] is derived from its UTF-8, in which `?` stands for each, so two such keys would send one request.
 * - [slot] is the monotonic slot identity, from 1: firing a slot marks it fired and moves [dueAt] to the next
 *   one in one write; a rule due once has one slot, after which the timer is FIRED. A recurring rule's slot advances
 *   ahead of already-sent slots (including past coalesced outages and timer-store rebuilds), while [skipped] counts how
 *   many slots before this one were not sent ([me.ahoo.wow.api.schedule.Misfire]), stopping at
 *   [ScheduleContext.MAX_SKIPPED] (which means at least that many).
 * - [slotDueAt] is when the current [slot] is due, as its rule said; [dueAt] is when the firing loop next looks at the
 *   timer: the slot's due time at first, then the claim's deadline while it is sent, or the next attempt after a
 *   technical failure. Every send of the slot, retried or claimed anew, carries [slotDueAt] ([context]), so its
 *   target never decides it before then; it moves only with the slot.
 * - [expireFrom] is the due time from which `wow.timers.expires-after` judges the current slot late when it differs
 *   from [dueAt], null otherwise: set when a node cannot read the timer's rule and retries or parks the slot before
 *   sending it (#8201), or when a tick of an undeclared non-sharded job is retried without parking (#10420), so a
 *   reading owner or an operator's retry still expires an overdue slot instead of losing its age to the retry's
 *   [dueAt], while an ordinary send-failure retry leaves it null and judges expiry from [dueAt].
 * - [partition] is the partition of the [owner] among its context's log partitions: the owner of that
 *   partition writes the timer from the owner's events and fires it, and a sharded store may shard the timers by it, so
 *   the due read and every read or write by owner reach only the shards of those partitions. The command reaches a [target] owned elsewhere
 *   through the cluster channel.
 * - [causation] links the command to the commit that set the schedule; [headers] and [operator] are the setting
 *   command's, which the command inherits, and [scope] the setting commit's, the owner and space
 *   the command is sent in.
 * - [status], [attempts] and [outcome] record what the firing loop did: [outcome] is what the target answered
 *   ([TimerOutcomes]), or why a send of the slot failed (the timer pending at that slot again) or why it is parked.
 *   A pending timer with attempts spent, or with an outcome that is not one of [TimerOutcomes], has a send of its slot
 *   that failed or whose outcome is unknown: a manual run of a job's slot waits for it.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class Timer @InternalWowApi constructor(
    val id: String,
    val owner: AggregateRef,
    val key: String,
    val version: Int,
    val partition: Int,
    val rule: ScheduleRule,
    val dueAt: Long,
    val target: AggregateRef,
    val commandType: String,
    val body: String,
    val sourceRequestId: String,
    val sourceAppendId: String,
    val slot: Long = 1,
    val causation: Causation? = null,
    val headers: Map<String, String> = emptyMap(),
    val operator: Operator? = null,
    val status: TimerStatus = TimerStatus.PENDING,
    val attempts: Int = 0,
    val outcome: String? = null,
    val scope: Scope = Scope.NONE,
    val slotDueAt: Long = dueAt,
    val skipped: Long = 0,
    val expireFrom: Long? = null,
) {
    init {
        require(id.isNotBlank()) { "A timer needs an id." }
        require(key.isNotBlank()) { "A timer needs a key." }
        require(!holdsUnpairedSurrogate(key)) {
            "A timer's key holds an unpaired UTF-16 surrogate, which is not valid UTF-8."
        }
        require(partition >= 0) { "A partition is never negative." }
        require(commandType.isNotBlank()) { "A timer names the type of its command." }
        require(sourceRequestId.isNotBlank()) { "A timer's sourceRequestId is not blank." }
        require(sourceAppendId.isNotBlank()) { "A timer's sourceAppendId is not blank." }
        require(slot >= 1) { "A timer's slots count from 1." }
        require(attempts >= 0) { "A timer's attempts are never negative." }
        require(skipped in 0 until slot) { "A slot skips only the slots before it." }
    }

    /**
     * The request id the command of the current firing is sent with ([Timers.requestIdOf]): `wow:<uuid>`, its prefix one
     * no caller's request id may take ([DerivedIds.PREFIX]). Derived once for each timer as it was loaded or claimed.
     */
    val requestId: String by lazy(LazyThreadSafetyMode.PUBLICATION) { Timers.requestIdOf(this) }

    /**
     * Which time of the schedule the command of the current [slot] is sent for, as its target reads it: due at
     * [slotDueAt], however many attempts or claims it took.
     */
    val context: ScheduleContext get() = ScheduleContext(id, key, slot, slotDueAt, skipped)

    /** This Timer with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        id: String = this.id,
        owner: AggregateRef = this.owner,
        key: String = this.key,
        version: Int = this.version,
        partition: Int = this.partition,
        rule: ScheduleRule = this.rule,
        dueAt: Long = this.dueAt,
        target: AggregateRef = this.target,
        commandType: String = this.commandType,
        body: String = this.body,
        sourceRequestId: String = this.sourceRequestId,
        sourceAppendId: String = this.sourceAppendId,
        slot: Long = this.slot,
        causation: Causation? = this.causation,
        headers: Map<String, String> = this.headers,
        operator: Operator? = this.operator,
        status: TimerStatus = this.status,
        attempts: Int = this.attempts,
        outcome: String? = this.outcome,
        scope: Scope = this.scope,
        slotDueAt: Long = this.slotDueAt,
        skipped: Long = this.skipped,
        expireFrom: Long? = this.expireFrom,
    ): Timer =
        Timer(
            id,
            owner,
            key,
            version,
            partition,
            rule,
            dueAt,
            target,
            commandType,
            body,
            sourceRequestId,
            sourceAppendId,
            slot,
            causation,
            headers,
            operator,
            status,
            attempts,
            outcome,
            scope,
            slotDueAt,
            skipped,
            expireFrom,
        )

    // Its command's type alone: the body is the domain's data, which a text in a log or a message does not show.
    override fun toString(): String =
        "Timer(id=$id, owner=$owner, key=$key, version=$version, partition=$partition, rule=$rule, dueAt=$dueAt, " +
            "target=$target, commandType=$commandType, slot=$slot, causation=$causation, " +
            "headers=$headers, operator=$operator, status=$status, attempts=$attempts, outcome=$outcome, " +
            "scope=$scope, slotDueAt=$slotDueAt, skipped=$skipped, expireFrom=$expireFrom)"

    companion object {
        /**
         * A Timer of the given fields; parameters added later come last, with a default. [sourceRequestId] and
         * [sourceAppendId] have none: a timer made of stored facts is given back with what they hold.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            id: String,
            owner: AggregateRef,
            key: String,
            version: Int,
            partition: Int,
            rule: ScheduleRule,
            dueAt: Long,
            target: AggregateRef,
            commandType: String,
            body: String,
            sourceRequestId: String,
            sourceAppendId: String,
            slot: Long = 1,
            causation: Causation? = null,
            headers: Map<String, String> = emptyMap(),
            operator: Operator? = null,
            status: TimerStatus = TimerStatus.PENDING,
            attempts: Int = 0,
            outcome: String? = null,
            scope: Scope = Scope.NONE,
            slotDueAt: Long = dueAt,
            skipped: Long = 0,
            expireFrom: Long? = null,
        ): Timer =
            Timer(
                id,
                owner,
                key,
                version,
                partition,
                rule,
                dueAt,
                target,
                commandType,
                body,
                sourceRequestId,
                sourceAppendId,
                slot,
                causation,
                headers,
                operator,
                status,
                attempts,
                outcome,
                scope,
                slotDueAt,
                skipped,
                expireFrom,
            )
    }
}

/** Whether [text] holds a high surrogate without a low one after it, or a low one without a high one before it. */
private fun holdsUnpairedSurrogate(text: String): Boolean = text.indices.any { index ->
    val char = text[index]
    char.isHighSurrogate() && text.getOrNull(index + 1)?.isLowSurrogate() != true ||
        char.isLowSurrogate() && text.getOrNull(index - 1)?.isHighSurrogate() != true
}

/**
 * Where a [Timer] is.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch. Each new status is read by
 * every node before one writes it.
 */
@WowSpi
enum class TimerStatus {
    /** Waiting to be sent, or being retried after a technical failure. */
    PENDING,

    /**
     * Claimed by the owner of its partition, which is sending its slot: a conditional write from the
     * PENDING row as loaded, so a timer cancelled or rescheduled after it was loaded is never sent. [Timer.dueAt] is
     * then the claim's deadline: a claim left by a node that died is due again once it lapses, and the next owner
     * claims it anew.
     */
    FIRING,

    /**
     * Failed technically past its attempts and claimed to finish parking: a conditional write from FIRING before the
     * target is recorded in the failure ledger and the timer settled to PARKED. [Timer.dueAt] is then the claim's
     * deadline: a node that dies before the ledger or PARKED write finishes leaves the timer in PARKING, and once its
     * deadline lapses [TimerStore.due] returns it again so the partition owner completes ledger publication and moves
     * it to PARKED without re-sending its command. Also returned by [TimerStore.parked] so operator retries and skips
     * see it alongside PARKED timers.
     */
    PARKING,

    /** Its last slot is sent, and settled by its target: committed, already committed, unchanged or rejected. */
    FIRED,

    /** Cancelled or rescheduled by its owner, its owner deleted, expired, or skipped by an operator. */
    CANCELLED,

    /** Failed technically past its attempts; parked under `wow.timers.sends` until an operator retries or skips it. */
    PARKED,
}

/**
 * The [Timer.outcome]s the runtime records. A firing's is the value of its observed outcome
 * ([me.ahoo.wow.spi.observation.ObservedOutcome]), so a timer, its span and its metrics name one outcome alike.
 */
@WowSpi
object TimerOutcomes {
    const val COMMITTED = "committed"

    /** The target had committed the command before: a slot sent again, whose outcome was not recorded. */
    const val DUPLICATE = "duplicate"
    const val UNCHANGED = "unchanged"

    /** The target refused the command: a normal state guard, not retried. */
    const val REJECTED = "rejected"

    /** Sent to another context's command topic: its broker acknowledged it. */
    const val SENT = "sent"
    const val EXPIRED = "expired"
    const val SKIPPED = "skipped"
}

/** How timers are named and derived from the log. */
@InternalWowApi
object Timers {
    /**
     * The id of the schedule [ref] set under [key] in its stream at [version]: `context.aggregate/tenant/id#key@version`,
     * each of its names with `%`, `/`, `#` and `@` (and the context's `.`) percent-escaped, so two schedules never
     * share an id however their names join: `a#b` under `c` and `a` under `b#c` stay apart.
     */
    @JvmStatic
    fun idOf(ref: AggregateRef, key: String, version: Int): String =
        "${typeText(ref.type, RESERVED)}/${escaped(ref.tenantId, RESERVED)}/${escaped(ref.id, RESERVED)}#" +
            "${escaped(key, RESERVED)}@$version"

    private const val RESERVED = "%/#@"

    /** What stands for the time of the only firing of a rule due once, whose due time a rebuild may not tell again. */
    private const val ONCE = "once"

    /**
     * The request id of [timer]'s current firing: a name-based id of what the firing is, always of one length. It names
     * the schedule (its owner, its key and the request that set it), the command and its target, and which firing it
     * is: when a recurring rule's time is due, a fixed word for a rule due once. The slot's number is not part of it,
     * as live stepping and a rebuild may count the same due time differently; nor is the append that set the schedule,
     * which the command carries beside it ([Timer.sourceAppendId]).
     */
    @JvmStatic
    fun requestIdOf(timer: Timer): String = DerivedIds.idOf(
        DerivedIds.encoded(
            "timer",
            timer.owner.type.context,
            timer.owner.type.name,
            timer.owner.tenantId,
            timer.owner.id,
            timer.key,
            timer.sourceRequestId,
            timer.target.type.context,
            timer.target.type.name,
            timer.target.tenantId,
            timer.target.id,
            timer.commandType,
            if (timer.rule is ScheduleRule.Cron) timer.slotDueAt.toString() else ONCE,
        ),
    )

    /**
     * The text [value] a store holds in its [field] of what [timer] names. A timer without it is refused, never sent
     * under another identity: its target could not tell a repeat of the firing from a new command.
     */
    inline fun stored(value: Any?, field: String, timer: () -> String): String {
        require(value is String && value.isNotBlank()) {
            "${timer()} cannot be read: its $field is missing, blank or not a text."
        }
        return value
    }

    /**
     * The timer [set] makes, an event of [stream], in [partitions] log partitions: its first slot due as its rule says
     * counted from when the commit was written ([EventStreamRecord.writtenAt]: an import's creation declares an earlier
     * time it occurred, and its schedule is set when it is written); a rule the runtime evaluates (cron) is [NOT_EVALUATED] here, and the runtime gives it
     * its first slot before it writes it. Its causation is the commit (`ref@version`) in the chain of the command that
     * committed it. Its body is the text of the event's command object, as [WowJson] writes it.
     */
    @JvmStatic
    fun of(stream: EventStreamRecord, set: ScheduleSet, partitions: Int): Timer = Timer(
        id = idOf(stream.ref, set.key, stream.version),
        owner = stream.ref,
        key = set.key,
        version = stream.version,
        partition = Partitioner.partitionOf(stream.ref, partitions),
        rule = set.rule,
        dueAt = set.rule.firstDue(stream.writtenAt) ?: NOT_EVALUATED,
        target = set.target,
        commandType = set.commandType,
        body = WowJson.mapper.writeValueAsString(set.command),
        sourceRequestId = stream.requestId,
        sourceAppendId = stream.appendId,
        causation = Causation(stream.causation?.correlationId ?: stream.commandId, "${stream.ref}@${stream.version}"),
        headers = stream.headers - ScheduleContext.HEADERS,
        operator = stream.operator,
        scope = stream.scope,
    )

    /** The due time of a timer whose rule this module does not evaluate (cron): never, until the runtime does. */
    const val NOT_EVALUATED: Long = Long.MAX_VALUE
}
