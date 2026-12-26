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

package me.ahoo.wow.test

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.StateCache
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.id.DerivedIds
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.tenant.TenantPolicy
import tools.jackson.core.JacksonException
import java.time.Instant
import kotlin.time.Duration

@WowTestDsl
class AggregateSpec<S : Any> private constructor(
    private val model: AggregateModel<S>,
    val ref: AggregateRef,
    private val start: Instant,
    origin: Snapshot?,
    /** Where the steps report when the specification is a tree of tests ([aggregateSpecTests]); null otherwise. */
    private val tree: TestTree?,
) {
    /**
     * A specification of [model]'s aggregate [ref], its clock at [start], without a fork origin or a test tree; a
     * test builds one with `aggregateSpec`.
     */
    internal constructor(model: AggregateModel<S>, ref: AggregateRef, start: Instant) :
        this(model, ref, start, null, null)

    /**
     * A specification that reports to [tree] ([aggregateSpecTests]). It differs from the primary constructor in taking
     * no fork origin, a private type an internal constructor cannot take: only a fork starts from one.
     */
    internal constructor(model: AggregateModel<S>, ref: AggregateRef, start: Instant, tree: TestTree) :
        this(model, ref, start, null, tree)

    private val codec = EventCodec()
    private val stored = StoredForm(codec)
    private val log = GivenStateLog(InMemoryEventLog(partitions = 1), stored)
    private var millis = origin?.millis ?: start.toEpochMilli()
    private var given: GivenState? = origin?.given
    private val reservations = InMemoryReservationStore(origin?.reservations.orEmpty())
    private val ids = origin?.ids?.copy() ?: SequentialIds()
    private val tracker = ExecutionTracker()

    /** The kernel's view of [policy]: resolved through [WritePolicies.of] when [governedBy] runs. */
    private var writePolicies: WritePolicies = WritePolicies.NONE
    private val kernel = Kernel(
        log,
        codec,
        clock = { millis },
        reservations = reservations,
        states = StatesReadBack(),
        // As a node's context names a schedule's command: its own model's by the model, a peer's by its contract.
        commandTypes = ClassPathCommandTypes.of().withModels { listOf(model) },
        ids = ids,
        observer = tracker,
        // A state read back has no recent requests: every request id is looked up, so a duplicate is never decided.
        options = KernelOptions(verifyDecidePurity = true, recentRequests = 0),
        policies = WritePolicies { writePolicies.of(it) },
    )
    private val timers = AggregateTimers(model, ref, codec, origin?.timers.orEmpty())
    private val replays = ReplayCheck(codec, stored, ::currentState)
    internal var schemas: ClassPathSchemas = ClassPathSchemas.of()
        set(value) {
            field = value
            schemaCheck = SchemaConsistencyCheck(model, codec, value.forAggregate(model.type))
        }
    private var schemaCheck = SchemaConsistencyCheck(model, codec, schemas.forAggregate(model.type))
    private var sequence = origin?.sequence ?: 0
    private var forks = 0

    /**
     * The caller that sends the commands that name none: [aggregateSpec]'s, or [asCaller]'s within its block; a fork
     * starts with the caller of the point it forks at.
     */
    internal var caller: Caller? = null

    /**
     * The tenant of the specification's aggregate type, as the host fixes it ([aggregateSpec]'s `fixedTenant`): the
     * callers' tenants by default.
     */
    internal var tenants: TenantPolicy = TenantPolicy.CALLERS

    /**
     * Reserves [targets] for the specification, as the service declares them ([ReservedTargets], #7333): a command
     * sent in one is admitted from a caller that does not act across scopes, named through `target`.
     */
    @ExperimentalWowApi
    fun reserve(targets: ReservedTargets) {
        tenants = tenants.withReserved(targets.targets)
    }

    /**
     * The access policy the service registers for the aggregate ([aggregateSpec]'s `policy`), which the kernel decides
     * the commands under, on their callers' claims, as a node's does: null for a model that declares no access
     * attributes, where the default scope rule decides; a model that declares access attributes requires one. A fork
     * keeps it.
     */
    private var policy: AccessPolicy<S>? = null

    /**
     * Decides the commands under [policy] from now on, resolved as a node resolves it ([WritePolicies.of]), with its
     * refusals: a model that declares access attributes without a policy fails with the node's own refusal.
     */
    internal fun governedBy(policy: AccessPolicy<S>?) {
        writePolicies = WritePolicies.of(listOfNotNull(policy), listOf(model))
        this.policy = policy
    }

    /** The points marked with [ref]: a fork from one starts on a copy of it. */
    private val marks = LinkedHashMap<String, Snapshot>(origin?.marks.orEmpty())
    private var forkName: String? = null

    init {
        if (origin != null) {
            log.offset = origin.offset
            runBlocking { log.restore(origin.log) }
        }
    }

    /** The time the specification is at. */
    val now: Instant get() = Instant.ofEpochMilli(millis)

    /** The timer the aggregate keeps under [key], in whatever status, or null. */
    fun timer(key: String): ScheduledTimer? = timers.find(key)?.toScheduledTimer()

    /**
     * Whether the aggregate holds [key] in [namespace], reserved with [tenancy]: reserved by a command
     * that committed and not released since ([me.ahoo.wow.api.decide.DecideScope.release]), as a rename releases its
     * old key.
     */
    fun holds(namespace: String, key: String, tenancy: ReservationTenancy = ReservationTenancy.TENANT): Boolean =
        runBlocking {
            val scope = ReservationScope.of(ref.type, ref.tenantId, namespace, tenancy)
            val target = ReservationKey(namespace, scope.digestOf(key), scope.isSystem)
            var held = false
            log.read(ref).collect { stream ->
                val changes = stream.keyChanges ?: return@collect
                if (target in changes.released) held = false
                if (target in changes.reserved) held = true
            }
            held
        }

    /**
     * Gives [key] in [namespace], reserved with [tenancy], to [owner], another aggregate of this type
     * (`another-aggregate` by default: a key is unique within its aggregate type), as a command of it
     * that committed would: a command reserving it is then refused, and [holds] says the aggregate
     * does not hold it. A key an aggregate of the specification already holds is not given away.
     */
    fun givenReservation(
        namespace: String,
        key: String,
        owner: AggregateRef = model.type.ref(ref.tenantId, ANOTHER_AGGREGATE),
        tenancy: ReservationTenancy = ReservationTenancy.TENANT,
    ) {
        require(owner != ref) { "$owner is the aggregate under test: a command of it reserves the key." }
        require(owner.type == ref.type) { "$owner holds keys of its own type only: they do not block ${ref.type}'s." }
        runBlocking {
            val scope = ReservationScope.of(owner.type, owner.tenantId, namespace, tenancy)
            val holder = ReservationRows(reservations).import(scope, scope.digestOf(key), owner)
            check(holder == owner) {
                "$holder already holds that key in the namespace $namespace: $owner cannot have it."
            }
        }
    }

    /**
     * Moves the time on by [duration], then sends each command the aggregate scheduled that is due by then, earliest
     * first, and settles its timer, as a node does with its default retry: a send whose decision throws leaves the
     * timer PENDING, due again after the backoff, and PARKED at its last attempt. A command for another context's
     * aggregate is sent there, deciding nothing here; one for another aggregate of the context fails the specification,
     * which cannot decide it. Without [expect] it fails on none of the sends, whether or not a command was due. [expect]
     * checks the outcome of the last one the aggregate decided, and fails when none was due: use [expectNothingDue] to
     * show that none is, after a schedule was cancelled, say.
     */
    fun advanceTime(duration: Duration, expect: (Expectations<S>.() -> Unit)? = null) = step("advanceTime($duration)") {
        val sent = ArrayList<String>()
        val fired = tick(duration) { sent += it.id }
        if (expect != null) {
            val last = fired.lastOrNull() ?: throw AssertionError(
                "No command the aggregate scheduled was due by $now: expectNothingDue checks that none is.",
            )
            // The check names the command it judges, the last one fired, by its id: its timer's request id.
            verify(last, "advanceTime($duration)", sent.last(), expect)
        }
    }

    /**
     * Moves the time on by [within], and fails when a command the aggregate scheduled for itself is due by then: a
     * cancelled schedule, say, does not fire. Nothing is sent.
     */
    fun expectNothingDue(within: Duration) = step("expectNothingDue($within)") {
        require(!within.isNegative()) { "Time only moves on." }
        val due = runBlocking { timers.dueTimers(millis + within.inWholeMilliseconds) }
        if (due.isNotEmpty()) {
            throw AssertionError(
                "Expected nothing due by ${Instant.ofEpochMilli(millis + within.inWholeMilliseconds)} but " +
                    due.joinToString { "${it.key} (${it.commandType}, due at ${Instant.ofEpochMilli(it.dueAt)})" } +
                    " is.",
            )
        }
        tick(within)
    }

    /** Moves the time on by [duration] and sends the due commands, each handed to [sending] first: their outcomes. */
    private fun tick(duration: Duration, sending: (Command<*>) -> Unit = {}): List<Result<CommandOutcome>> {
        require(!duration.isNegative()) { "Time only moves on." }
        millis += duration.inWholeMilliseconds
        return runBlocking {
            timers.fire(millis) {
                sending(it)
                execute(it)
            }
        }.also { schemaCheck.verify(::located) }.also { replays.verify(::located) }
    }

    /** Executes [command], recording the schedules it commits; a decide function's exception is the failure. */
    private suspend fun execute(command: Command<*>): Result<CommandOutcome> {
        tracker.reset()
        return try {
            Result.success(
                kernel.execute(model, command)
                    .also { timers.record(it) }
                    .also { replays.record(command, it) }
                    .also { schemaCheck.record(command, it) },
            )
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever the decide function throws, expectError checks it.
            failure: Exception,
        ) {
            Result.failure(failure)
        }
    }

    /**
     * Starts the aggregate in [state] at [version], as if its first [version] streams had left it there (9.x's
     * `givenState`), in [scope]: the commands after it are decided on that state, and their streams continue from
     * [version]; an aggregate whose id is its owner's is given in that owner's scope by default. It is the first step
     * of a specification, before any event or command. The state is copied through
     * its JSON, as a snapshot would be, so changing [state] afterwards changes nothing.
     */
    fun givenState(state: S, version: Int = 1, scope: Scope = unscoped) {
        require(version >= 1) { "A given state is at a version from 1." }
        check(given == null && currentVersion() == 0) { "givenState is the first step of a specification." }
        given = GivenState(codec.stateText(state), version, scope)
        log.offset = version
    }

    /** Starts the aggregate in its initial state changed by [build], at [version], as [givenState] does. */
    fun givenState(version: Int = 1, scope: Scope = unscoped, build: S.() -> Unit) {
        givenState(model.initialState(ref).apply(build), version, scope)
    }

    /**
     * Commits [events] as one stream, as if an earlier command had produced them, leaving the aggregate in [scope]
     * (by default the scope it already has, at first none, or the owner its id is of an aggregate whose id is its
     * owner's). The stream is committed at [commitTime], the specification's time by default, in the name of
     * [operator], none by default: the commit a sourcing function reads ([me.ahoo.wow.api.read.EventStream]).
     */
    fun given(vararg events: Any, scope: Scope? = null, operator: Operator? = null, commitTime: Instant = now) {
        require(events.isNotEmpty()) { "given needs at least one event." }
        commitGiven(events.map { codec.encode(model, it) }, scope, operator, commitTime)
    }

    /**
     * Commits [records] as one stream, as the log holds them, leaving the aggregate in [scope], in the name of
     * [operator] at [commitTime] as [given] does: a history the model's classes can no longer write, such as an
     * event the aggregate retired, whose record the kernel skips, or a record of an older revision, read through
     * its upgrades.
     */
    fun givenRecords(
        vararg records: PublishedEvent,
        scope: Scope? = null,
        operator: Operator? = null,
        commitTime: Instant = now,
    ) {
        require(records.isNotEmpty()) { "givenRecords needs at least one record." }
        commitGiven(records.map { EventRecord(it.name, it.revision, it.body) }, scope, operator, commitTime)
    }

    /**
     * Expects the upgrades of [record]'s event, a record of an earlier revision as the log holds it, to read it the
     * same way whether they run on it as stored or as it is published, its `@Sensitive` values masked and its
     * write-only values left out by the event's schema (#7644). An upgrade written on the event's class travels with it
     * to the consumers of its stream, which upgrade the published record, while the producer publishes the record it
     * upgraded; an upgrade that derives a value from what a publication masks would answer them otherwise.
     */
    fun expectUpgradesReadPublishedRecords(record: PublishedEvent) {
        UpgradeMaskCheck.check(model, schemas.forAggregate(model.type), record)
    }

    /**
     * The scope of a history given without one: none, but the owner its id is of an aggregate whose id is its owner's,
     * as the kernel records it.
     */
    private val unscoped: Scope
        get() = if (model.idSource == AggregateIdSource.OWNER) Scope(ownerId = ref.id) else Scope.NONE

    private fun commitGiven(records: List<EventRecord>, scope: Scope?, operator: Operator?, commitTime: Instant) {
        runBlocking {
            val last = log.read(ref).toList().lastOrNull()
            val version = currentVersion() + 1
            val stream = EventStreamRecord(
                ref = ref,
                version = version,
                commandId = "given-$version",
                requestId = "given-$version",
                commandType = "${model.type}.Given",
                commitTime = commitTime.toEpochMilli(),
                events = records,
                scope = scope ?: last?.scope ?: given?.scope ?: unscoped,
                operator = operator,
            )
            check(log.append(stream) is AppendOutcome.Committed) { "Could not commit the given events." }
            // As a node's timers subscription keeps the schedules of every stream, a given one included.
            timers.record(stream)
        }
    }

    /**
     * Runs [block] with [caller] sending the commands that name no caller of their own, as [aggregateSpec]'s
     * `caller` does for the whole specification: a scenario of several callers, the owner then another user, say.
     */
    fun asCaller(caller: Caller, block: AggregateSpec<S>.() -> Unit) {
        val previous = this.caller
        this.caller = caller
        try {
            block()
        } finally {
            this.caller = previous
        }
    }

    /**
     * Sends [command] through the kernel and checks its outcome in [expect]. An exception the decide function throws
     * fails the specification, unless [expect] checks it with [Expectations.expectError].
     *
     * [caller] sends it, the specification's by default ([aggregateSpec], [asCaller]), as the gateway admits a
     * caller's command: in its scope, by its operator, with its application as the request fact `app_id`. [target]
     * names a tenant, a scope, or both as `Wow-Scope` does (a target without a tenant names none, as a reserved target
     * without a tenant or a command to a fixed-tenant aggregate does). A caller the gateway refuses fails the
     * specification with the gateway's answer: one of another tenant than the specification's that names no target, or
     * one naming a target without [Caller.crossScope];
     * [headers] adds request facts (a scheduled command's [me.ahoo.wow.api.schedule.ScheduleContext.headers], say)
     * and [operator] replaces the caller's. Without a caller, the command is an anonymous one, which admission refuses
     * a [target] on unless reserved. [headers] never name a fact admission takes from the caller
     * ([CallerAdmission.FACTS], `app_id`): such a header fails the specification, with or without a caller, since the
     * gateway never records it; give the application with [caller] instead.
     *
     * A command whose body names its aggregate ([me.ahoo.wow.api.annotation.AggregateId]) names the specification's,
     * or none: one that names another fails the specification, as admission refuses it.
     */
    fun whenCommand(
        command: Any,
        target: TargetScope? = null,
        requestId: String = "request-${++sequence}",
        expectedVersion: Int? = null,
        headers: Map<String, String> = emptyMap(),
        operator: Operator? = null,
        caller: Caller? = null,
        expect: Expectations<S>.() -> Unit,
    ) = step("whenCommand(${command.javaClass.simpleName})") {
        val commandId = "command-${++sequence}"
        val sent = commandOf(commandId, requestId, command, expectedVersion, target, headers, operator, caller)
        verify(send(sent), "whenCommand(${command.javaClass.simpleName})", commandId, expect)
    }

    /**
     * Sends [command] through the kernel while simulating [conflicts] optimistic-concurrency version conflict(s) on
     * append, exercising the aggregate's [me.ahoo.wow.api.decide.DecideScope.onAppendFailure] compensations and
     * re-decide path (with a fresh [me.ahoo.wow.api.decide.DecideScope.attemptKey]) against the real kernel.
     *
     * When [competing] is non-empty, its events are committed as a competing stream right before the first append
     * attempt, causing the log to return a real version conflict; the kernel compensates the first attempt, reloads
     * the state evolved with [competing], and re-decides [command]. When [competing] is empty, the log returns a
     * version conflict for the first [conflicts] append attempt(s) without advancing the version.
     *
     * Fails when [command] never reaches append (no version conflict occurred). When [conflicts] reaches the kernel's
     * retry limit (3), every attempt conflicts and the outcome is [CommandOutcome.Contended], checked with
     * [Expectations.expectContended] and [Expectations.expectCompensated].
     */
    fun whenConflicted(
        command: Any,
        competing: List<Any> = emptyList(),
        conflicts: Int = 1,
        target: TargetScope? = null,
        requestId: String = "request-${++sequence}",
        expectedVersion: Int? = null,
        headers: Map<String, String> = emptyMap(),
        operator: Operator? = null,
        caller: Caller? = null,
        expect: Expectations<S>.() -> Unit,
    ) = step("whenConflicted(${command.javaClass.simpleName})") {
        require(conflicts >= 1) { "whenConflicted needs at least one conflict, not $conflicts." }
        val records = competing.map { codec.encode(model, it) }
        val commandId = "command-${++sequence}"
        val sent = commandOf(commandId, requestId, command, expectedVersion, target, headers, operator, caller)
        val inject: (suspend () -> Unit)? = if (records.isEmpty()) null else ({ commitCompeting(records) })
        log.conflict = ConflictPlan(conflicts, inject)
        val result = try {
            send(sent)
        } finally {
            log.conflict = null
        }
        val where = "whenConflicted(${command.javaClass.simpleName})"
        verify(result, where, commandId, expect)
        if (tracker.conflicts == 0) {
            val summary = result.fold(
                onSuccess = { describe(it, model, codec) },
                onFailure = { "threw $it" },
            )
            throw located(
                AssertionError(
                    "$where expected a version conflict on append, but the command never appended ($summary).",
                ),
                "$where ($commandId)",
            )
        }
    }

    /** Commits [records] as a competing writer's stream right before a conflicted append attempt. */
    private suspend fun commitCompeting(records: List<EventRecord>) {
        val last = log.read(ref).toList().lastOrNull()
        val version = (last?.version ?: given?.version ?: 0) + 1
        val stream = EventStreamRecord(
            ref = ref,
            version = version,
            commandId = "conflict-$version",
            requestId = "conflict-$version",
            commandType = "${model.type}.Conflict",
            commitTime = millis,
            events = records,
            scope = last?.scope ?: given?.scope ?: unscoped,
            operator = null,
        )
        check(log.appendDirect(stream) is AppendOutcome.Committed) { "Could not commit the competing events." }
        timers.record(stream)
    }

    /**
     * The command [commandId] of [body], sent by [caller] or the specification's, as [whenCommand] describes: its scope,
     * operator and request facts are the caller's admission ([CallerAdmission]), [target] and [operator]
     * overriding them, and [headers] adding to them, refused when they name one of the caller's ([callerFactIn]).
     */
    private fun commandOf(
        commandId: String,
        requestId: String,
        body: Any,
        expectedVersion: Int?,
        target: TargetScope?,
        headers: Map<String, String>,
        operator: Operator?,
        caller: Caller?,
    ): Command<Any> {
        val inBody = model.aggregateIdOf(body)
        require(inBody == null || inBody == ref.id) {
            "${body.javaClass.simpleName} names the aggregate $inBody in its body, but the specification is of " +
                "${ref.id}: admission refuses it as malformed."
        }
        callerFactIn(headers)?.let { name ->
            throw IllegalArgumentException(
                "A specification's headers do not name $name: it is the caller's application, which admission takes " +
                    "from the caller alone, never from a request. Give it with caller(…), a Caller whose " +
                    "'${Caller.APP}' attribute names the application."
            )
        }
        val sender = caller ?: this.caller
        // A request without a caller is the anonymous caller's (Caller.ANONYMOUS), which the gateway refuses a target
        // it names unless the service reserves it.
        val origin = (sender ?: Caller.ANONYMOUS.takeIf { target != null })?.let { admitted(body, it, target) }
        val commandScope = origin?.scope ?: Scope.NONE
        // As the gateway refuses it: a request id the framework gives its own commands, which no caller may claim.
        require(!DerivedIds.isFrameworkRequestId(requestId)) {
            "The gateway refuses ${body.javaClass.simpleName} as ${FrameworkCodes.COMMAND_MALFORMED}: a request id " +
                "never starts with ${DerivedIds.PREFIX}, which the framework gives its own commands. A specification " +
                "sends only what admission takes."
        }
        // As the gateway refuses them before any store is read, the creation lookup by the request id included; the
        // aggregate's id was checked when the specification started.
        AggregateIds.oversized(requestId, null, ref.tenantId, commandScope, body)?.let { problem ->
            throw IllegalArgumentException(
                "The gateway refuses ${body.javaClass.simpleName} as ${FrameworkCodes.COMMAND_MALFORMED}: $problem " +
                    "A specification sends only what admission takes."
            )
        }
        return Command(
            commandId,
            requestId,
            ref,
            body,
            expectedVersion,
            commandScope,
            headers = origin?.headersOf(headers) ?: headers,
            operator = operator ?: origin?.operator,
            // As the gateway's acting caller: the caller (anonymous for none) acting in the admitted tenant and scope.
            caller = (sender ?: Caller.ANONYMOUS).copyWith(tenantId = ref.tenantId, scope = commandScope),
        )
    }

    /**
     * The admission of [body] that [sender] sends to the specification's aggregate, acting in [target], as the gateway
     * decides it ([CallerAdmission.admit]), with the type's fixed tenant when the specification gives one ([tenants]); a
     * sender the gateway refuses fails the specification with its answer.
     */
    private fun admitted(body: Any, sender: Caller, target: TargetScope?): CallerAdmission {
        // The specification's policy of the aggregate, as the node's write policies give it (#8499).
        val policy = writePolicies.of(ref.type)
        val answer = CallerAdmission.admit(ref.type, model.ownership, policy, sender, target, ref.tenantId, tenants)
        return when (answer) {
            is CallerAdmission -> answer
            is CallerAdmission.Refused -> throw IllegalArgumentException(
                "The gateway refuses ${body.javaClass.simpleName} from ${describe(sender)}, ${answer.code}: " +
                    "${answer.message} A specification sends only what admission takes: give a caller of the " +
                    "specification's tenant, or one that acts across scopes (crossScope) for another tenant or scope."
            )
        }
    }

    /** The caller [sender] as a refusal names it: no caller given is the anonymous caller. */
    private fun describe(sender: Caller): String =
        if (sender === Caller.ANONYMOUS) "an anonymous caller, as a request without one is" else "this caller"

    /** The name in [headers] of a fact admission takes from the caller ([CallerAdmission.FACTS]); null when none. */
    private fun callerFactIn(headers: Map<String, String>): String? =
        headers.keys.firstOrNull { it in CallerAdmission.FACTS }

    /**
     * Sends [commands] in order, as [whenCommand] sends one (by [caller], acting in [target], with [headers], in the
     * name of [operator]), as the setup of a scenario: each commits, or changes nothing. A command that is rejected,
     * or whose decide function throws, fails the specification, naming the command and what it was.
     */
    fun givenCommands(
        vararg commands: Any,
        target: TargetScope? = null,
        headers: Map<String, String> = emptyMap(),
        operator: Operator? = null,
        caller: Caller? = null,
    ) {
        require(commands.isNotEmpty()) { "givenCommands needs at least one command." }
        commands.forEach { body ->
            val commandId = "command-${++sequence}"
            val where = "givenCommands(${body.javaClass.simpleName}) ($commandId)"
            val command = commandOf(commandId, "request-$sequence", body, null, target, headers, operator, caller)
            val outcome = send(command).getOrElse { throw located(AssertionError("It threw $it.", it), where) }
            // A rejection with events commits them, but the setup expected the command to be taken.
            val taken = outcome is CommandOutcome.Committed && outcome.rejection == null ||
                outcome is CommandOutcome.Unchanged
            if (!taken) {
                throw located(
                    AssertionError("Expected it to commit but it was ${describe(outcome, model, codec)}."),
                    where
                )
            }
        }
    }

    /**
     * Sends [body] as a command of [operator], and gives back its outcome unchecked: for the specifications built on
     * this one, such as [ScheduleSpec].
     */
    internal fun sendCommand(body: Any, operator: Operator? = null): Result<CommandOutcome> =
        send(Command("command-${++sequence}", "request-$sequence", ref, body, operator = operator))

    /** Moves the time on by [duration] as [advanceTime] does, and gives back the outcome of each command sent. */
    internal fun advanceAndSend(duration: Duration): List<Result<CommandOutcome>> = tick(duration)

    /** The aggregate's committed state now. */
    internal fun stateOf(): S = currentState(currentVersion())

    /** The events of [stream], one of this aggregate's, decoded, without those the model retired. */
    internal fun decoded(stream: EventStreamRecord): List<Any> = codec.decodeEvents(model, stream.events)

    private fun send(command: Command<*>): Result<CommandOutcome> =
        runBlocking { execute(command) }.also { schemaCheck.verify(::located) }.also { replays.verify(::located) }

    /**
     * Checks [result] of the command [commandId], sent by the step [step], with [expect]: a failing check names the
     * step, the command and the fork it is in, in a single run as in a tree of tests.
     */
    private fun verify(
        result: Result<CommandOutcome>,
        step: String,
        commandId: String,
        expect: Expectations<S>.() -> Unit,
    ) {
        val forker: (String, AggregateModel<S>?, AggregateSpec<S>.() -> Unit) -> Unit =
            { name, model, block -> fork(name, null, model ?: this.model, block) }
        val expectations = Expectations(
            model,
            codec,
            result,
            currentVersion(),
            ::currentState,
            forker,
            schemaCheck::verifyEvent,
            tracker.attempts,
            tracker.conflicts,
            tracker.compensatedAttempts,
        )
        try {
            expectations.refuseDroppedEvents()
            expectations.expect()
            expectations.verify()
        } catch (failure: AssertionError) {
            throw located(failure, "$step ($commandId)")
        }
    }

    /** Runs [action], one step of the specification: a test of its own in a [tree], which reports its failure. */
    private fun step(name: String, action: () -> Unit) = step(tree, name, action)

    /**
     * Marks the current point as [name]: a later [fork] from it starts the aggregate where it is now, whatever the
     * specification does in between. The mark is a copy of the aggregate, its log, timers, reservations, ids and
     * time.
     */
    fun ref(name: String) {
        require(name.isNotBlank()) { "A ref needs a name." }
        require(name !in marks) { "The ref $name is marked already." }
        marks[name] = snapshot()
    }

    /**
     * Runs [block] on a copy of the aggregate as it is at the ref [from] ([ref]), or now when [from] is null, so that
     * several scenarios share a prefix: what [block] does stays in the fork, and the specification goes on from where
     * it was. A failure in the fork names it ([name], or [from]).
     *
     * The fork starts on a copy of everything the specification holds: the aggregate's log, its given
     * state, its timers, the reservations, the ids counted so far and the time. Nothing before the fork runs again,
     * so a domain service the decide functions called before it is not called again, however many forks there are.
     * In a tree of tests ([aggregateSpecTests]) the fork is a container named by it.
     *
     * ```kotlin
     * aggregateSpec(orderModel) {
     *     whenCommand(PlaceOrder(...)) { expectEventTypes(OrderPlaced::class) }
     *     fork("paid") { whenCommand(PayOrder(...)) { expectEventTypes(OrderPaid::class) } }
     *     fork("cancelled") { whenCommand(CancelOrder(...)) { expectEventTypes(OrderCancelled::class) } }
     * }
     * ```
     */
    fun fork(name: String = "", from: String? = null, block: AggregateSpec<S>.() -> Unit) =
        fork(name, from, model, block)

    /**
     * Runs [block] on a copy of the aggregate as [fork] does, with [model] deciding from there on:
     * the same aggregate built with other services, as a domain module's generated factory builds it
     * (`orderModel(name, OutOfStockInventory)`), so that one branch of a scenario sees a service answer otherwise.
     * The copy keeps the log, which [model] reads as its own, so [model] is of the same aggregate type; the services
     * the commands before the fork called are not called again.
     */
    fun fork(name: String = "", from: String? = null, model: AggregateModel<S>, block: AggregateSpec<S>.() -> Unit) {
        require(model.type == this.model.type) {
            "A fork's model decides ${this.model.type}, the aggregate of the specification, not ${model.type}."
        }
        val origin = if (from == null) {
            snapshot()
        } else {
            marks[from] ?: throw IllegalArgumentException("No ref $from: the refs are ${marks.keys}.")
        }
        val label = name.ifBlank { from ?: "fork ${++forks}" }
        val path = forkName?.let { "$it > $label" } ?: label
        val fork = { branch: TestTree? ->
            AggregateSpec(model, ref, start, origin, branch).also {
                it.forkName = path
                it.caller = caller
                it.tenants = tenants
                it.schemas = schemas
                it.governedBy(policy)
            }
        }
        runFork(tree, label, path, fork, block)
    }

    /** [failure] of the step [where], naming it and the fork it is in; a fork's own failure as it is. */
    private fun located(failure: AssertionError, where: String): AssertionError {
        if (failure is ForkAssertionError) return failure
        val message = "$where: ${failure.message}"
        val fork = forkName ?: return AssertionError(message, failure)
        return ForkAssertionError("In fork \"$fork\", $message", failure)
    }

    /** A copy of everything the specification holds now, which a fork starts from. */
    private fun snapshot(): Snapshot = Snapshot(
        log = runBlocking { log.entries() },
        offset = log.offset,
        given = given,
        millis = millis,
        sequence = sequence,
        ids = ids.copy(),
        timers = timers.writes,
        reservations = runBlocking { reservations.rows() },
        marks = LinkedHashMap(marks),
    )

    /** The version of the aggregate's last stream: its given state's when nothing followed it, 0 before anything. */
    private fun currentVersion(): Int =
        runBlocking { log.read(ref).toList().lastOrNull()?.version } ?: given?.version ?: 0

    /**
     * The aggregate's committed state: its initial state before the first commit. It is evolved from the events alone,
     * never through its JSON, which is what tells [ReplayCheck] of a state [StatesReadBack] gave back otherwise.
     */
    private fun currentState(version: Int): S {
        @Suppress("UNCHECKED_CAST")
        return (committedAt(version)?.state ?: model.initialState(ref)) as S
    }

    /** The aggregate's committed state and metadata at [version]; null before the first commit. */
    private fun committedAt(version: Int): CachedState? {
        val base = given
        if (base == null && version == 0) {
            return null
        }
        return runBlocking {
            if (base == null) kernel.stateAt(model, ref, version) else kernel.stateAt(model, ref, version, base.fresh())
        } ?: throw AssertionError("The log does not hold version $version of $ref.")
    }

    /** The state [givenState] started the aggregate in: its JSON, read anew for each use, as states are mutable. */
    private data class GivenState(val text: String, val version: Int, val scope: Scope)

    private fun GivenState.fresh(): CachedState = CachedState(codec.decodeState(model, text), version, scope)

    /**
     * The states the kernel decides on: the aggregate's committed state read back from its JSON, anew for each command,
     * as a node reads it from a snapshot its store gave back ([StoredForm]). A command function that goes by the order
     * a map was filled in decides on another one here. A state its JSON does not hold whole is the one its events
     * evolve, which a node replays then. Before the first commit, the kernel makes the initial state.
     */
    private inner class StatesReadBack : StateCache {
        override fun take(ref: AggregateRef): CachedState? {
            if (ref != this@AggregateSpec.ref) return null
            return committedAt(currentVersion())?.let(::readBack)
        }

        override fun put(ref: AggregateRef, state: CachedState) = Unit
    }

    private fun readBack(committed: CachedState): CachedState {
        val state = try {
            @Suppress("UNCHECKED_CAST") // The state is this model's.
            codec.decodeState(model, stored.of(codec.stateText(committed.state as S)))
        } catch (_: JacksonException) {
            return committed
        } catch (_: IllegalArgumentException) {
            return committed
        }
        return CachedState(
            state,
            committed.version,
            committed.scope,
            committed.deleted,
            committed.schedules,
            committed.leftOut,
        )
    }

    /**
     * Everything a specification holds at a point, which a fork copies: the entries of its log, as
     * appended, and the given state under them, the writes its timers took, the rows of its reservations, the ids and the time,
     * the commands sent so far ([sequence]) and the refs marked before it. It is not changed after it is taken.
     */
    private class Snapshot(
        val log: List<LogEntry>,
        val offset: Int,
        val given: GivenState?,
        val millis: Long,
        val sequence: Int,
        val ids: SequentialIds,
        val timers: List<TimerWrite>,
        val reservations: Map<Pair<ReservationScope, String>, String>,
        val marks: Map<String, Snapshot>,
    )
}
