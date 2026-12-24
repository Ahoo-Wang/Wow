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

package me.ahoo.wow.runtime.admission

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.api.decide.reject
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.TransformedFrom
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.id.AggregateIdGenerator
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/** Command transformation at admission (decision D182): the order of its steps, its checks and its provenance. */
class CommandTransformerTest {
    data class Register(val username: String)
    data class ChangePassword(val username: String, val password: String)
    data class Import(val username: String, val legacyId: String)
    data class Callback(val user: String, val event: String)
    data class Note(val text: String = "")
    data class Registered(val username: String)
    data class PasswordChanged(val password: String)
    data class OpenLedger(val owner: String)
    data class LedgerOpened(val owner: String)

    class Ledger

    class Account {
        var password: String? = null
    }

    /** The commands the decide functions ran. */
    private val decided = CopyOnWriteArrayList<Command<*>>()

    private val account: AggregateModel<Account> = aggregate(CONTEXT, "account") {
        initial { Account() }
        decideSuspending<Register>(Creation.REQUIRED) { _, body ->
            decided += command
            check(reserve(USERNAMES, body.username)) { "${body.username} is taken." }
            Decision.events(Registered(body.username))
        }
        decide<ChangePassword> { _, body ->
            decided += command
            Decision.events(PasswordChanged(body.password))
        }
        mount<Import>()
        mount<Callback>(name = "$type.ProviderCallback")
        mount<Note>()
        evolve<Registered> { }
        evolve<PasswordChanged> { password = it.password }
    }

    /** A ledger, an aggregate type whose tenant a test fixes, which a registration may become. */
    private val ledger: AggregateModel<Ledger> = aggregate(CONTEXT, "ledger") {
        initial { Ledger() }
        decide<OpenLedger>(Creation.REQUIRED) { _, body ->
            decided += command
            Decision.events(LedgerOpened(body.owner))
        }
        evolve<LedgerOpened> { }
    }

    private val log = InMemoryEventLog(partitions = 2)
    private val reservations = InMemoryReservationStore()
    private val waits = WaitRegistry()
    private val origin = Origin("shop", "node-1")
    private val coordinator = WaitCoordinator(
        Executor(Kernel(log, reservations = reservations)),
        waits,
        SubscriptionDirectory.NONE,
        LocalSignalSender(origin.node, waits),
        origin,
        WaitOptions(maxTimeout = 30.seconds),
    )

    private val register = account.commandType(Register::class.java)
    private val changePassword = account.commandType(ChangePassword::class.java)
    private val import = account.findMountedCommandType("$TYPE.Import")!!
    private val callback = account.findMountedCommandType("$TYPE.ProviderCallback")!!
    private val note = account.findMountedCommandType("$TYPE.Note")!!

    /** Changes a password by user name: the type stays, the aggregate is the user name's holder. */
    private val byUsername = ReservationTargetResolver(changePassword, TYPE, USERNAMES, reservations, log) { input ->
        (input.body as ChangePassword).username
    }

    /** Imports an account: a mounted command that becomes the creation command, the id generated. */
    private val importer = transformer(import) { input ->
        CommandTarget(register, Register((input.body as Import).username), null, input.headers + ("Source" to "v9"))
    }

    /** Adapts a provider's callback: a mounted command that becomes a command of the account its body names. */
    private val callbacks = transformer(callback) { input ->
        val body = input.body as Callback
        CommandTarget(changePassword, ChangePassword(body.user, body.event), body.user, input.headers)
    }

    /** Mounted, and becomes another mounted command, which no aggregate decides. */
    private val notes = transformer(note) { CommandTarget(import, Import("u", "1"), "x") }

    private val actions = CopyOnWriteArrayList<CommandAction>()

    private fun gateway(
        transformers: List<CommandTransformer> = listOf(byUsername, importer, callbacks, notes),
        authorizer: CommandAuthorizer = CommandAuthorizer.ALLOW_ALL,
        models: List<AggregateModel<*>> = listOf(account),
        ids: IdGenerators = IdGenerators.DEFAULT,
        tenants: TenantPolicy = TenantPolicy.CALLERS,
    ) = CommandGateway(
        ModelRegistry(models),
        mapOf(CONTEXT to coordinator),
        ids = ids,
        tenants = tenants,
        authorizer = CommandAuthorizer { caller, action ->
            actions += action
            authorizer.authorize(caller, action)
        },
        transformers = transformers,
        committed = CommittedRequests.NONE,
        policies = WritePolicies.NONE,
    )

    private fun request(command: String, body: String, aggregateId: String? = null, requestId: String? = null) =
        ServerCommandRequest(
            context = CONTEXT,
            aggregate = "account",
            command = command,
            body = CommandBody.of(body),
            caller = alice,
            aggregateId = aggregateId,
            requestId = requestId,
            wait = WaitPlan.COMMITTED,
        )

    private suspend fun CommandGateway.registered(username: String): CommandResult =
        execute(request("Register", """{"username":"$username"}"""))
            .also { it.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED) }

    @Test
    fun `a password is changed by user name, only the aggregate found, and the input is recorded`(): Unit =
        runBlocking {
            val gateway = gateway()
            val registered = gateway.registered("alice")
            actions.clear()
            decided.clear()
            val changed = gateway.execute(
                request("ChangePassword", """{"username":"alice","password":"s3cret"}""", requestId = "req-1"),
            )
            changed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            changed.ref.assert().isEqualTo(registered.ref)
            changed.requestId.assert().isEqualTo("req-1")
            changed.transformedFrom.assert().isEqualTo(TransformedFrom("$TYPE.ChangePassword"))
            decided.single().headers.assert()
                .isEqualTo(mapOf(CommandTransformer.TRANSFORMED_FROM to "$TYPE.ChangePassword"))
            // Authorized as it arrived, without an aggregate, then again on the aggregate found.
            actions.map { it.ref.id }.assert().containsExactly(CommandGateway.UNADDRESSED, registered.ref.id)
            actions.map { it.type }.assert().containsExactly(changePassword, changePassword)
        }

    @Test
    fun `a user name no one holds is not found, and nothing runs`(): Unit = runBlocking {
        val result = gateway().execute(request("ChangePassword", """{"username":"nobody","password":"x"}"""))
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        result.ref.id.assert().isEqualTo(CommandGateway.UNADDRESSED)
        result.transformedFrom.assert().isEqualTo(TransformedFrom("$TYPE.ChangePassword"))
        decided.assert().isEmpty()
    }

    @Test
    fun `a request that names its aggregate keeps it, and is authorized once`(): Unit = runBlocking {
        val gateway = gateway()
        val registered = gateway.registered("bob")
        actions.clear()
        val result = gateway.execute(
            request("ChangePassword", """{"username":"someone-else","password":"x"}""", registered.ref.id),
        )
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        result.ref.assert().isEqualTo(registered.ref)
        result.transformedFrom.assert().isEqualTo(TransformedFrom("$TYPE.ChangePassword", registered.ref.id))
        actions.size.assert().isEqualTo(1)
    }

    @Test
    fun `a transformed creation without an aggregate should take its id from the target type's generator`(): Unit =
        runBlocking {
            val ids = IdGenerators(aggregates = AggregateIdGenerator { type -> "${type.name}-generated" })
            val result = gateway(ids = ids).execute(request("Import", """{"username":"dora","legacyId":"7"}"""))
            result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            result.ref.assert().isEqualTo(TYPE.ref(result.ref.tenantId, "account-generated"))
            result.transformedFrom.assert().isEqualTo(TransformedFrom("$TYPE.Import"))
        }

    @Test
    fun `a mounted import becomes the creation command, with a generated id`(): Unit = runBlocking {
        val result = gateway().execute(request("Import", """{"username":"carol","legacyId":"9"}"""))
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        result.function.name.assert().isEqualTo("Register")
        result.ref.id.assert().isNotEqualTo(CommandGateway.UNADDRESSED)
        result.transformedFrom.assert().isEqualTo(TransformedFrom("$TYPE.Import"))
        val command = decided.single()
        command.body.assert().isEqualTo(Register("carol"))
        command.headers.assert().isEqualTo(
            mapOf(
                "Source" to "v9",
                CommandTransformer.TRANSFORMED_FROM to "$TYPE.Import",
                "wow.transformed-assigned" to "true",
            )
        )
        // The mounted input is authorized as no creation; the creation command it becomes as one.
        actions.map { it.type to it.creation }.assert().containsExactly(
            import to Creation.NONE,
            register to Creation.REQUIRED,
        )
    }

    @Test
    fun `a service's call of a transformed command should name its input`(): Unit = runBlocking {
        val call = CallContext(
            commandId = "call-1",
            tenantId = TENANT,
            scope = Scope("carol"),
            causation = Causation("root-1", "root-1"),
        )
        val result = gateway().execute(
            ServerCommandRequest(
                context = CONTEXT,
                aggregate = "account",
                command = "Import",
                body = CommandBody.of("""{"username":"erin","legacyId":"3"}"""),
                caller = Caller(subject = "service:legacy", service = true),
                requestId = "call-request-1",
                call = call,
            ),
        )
        result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        result.commandId.assert().isEqualTo("call-1")
        result.transformedFrom.assert().isEqualTo(TransformedFrom("$TYPE.Import"))
    }

    @Test
    fun `a callback adapter sends the provider's call to the aggregate it names`(): Unit = runBlocking {
        val gateway = gateway()
        val registered = gateway.registered("dave")
        val result = gateway.execute(
            request("ProviderCallback", """{"user":"${registered.ref.id}","event":"rotated"}""", aggregateId = null),
        )
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        result.ref.assert().isEqualTo(registered.ref)
        result.transformedFrom.assert().isEqualTo(TransformedFrom("$TYPE.ProviderCallback"))
    }

    @Test
    fun `the result is authorized again when its type or aggregate changed`(): Unit = runBlocking {
        val noCreation = CommandAuthorizer { _, action ->
            if (action.creation == Creation.NONE) Authorization.Allowed else Authorization.Denied("No creation.")
        }
        val result = gateway(authorizer = noCreation)
            .execute(request("Import", """{"username":"erin","legacyId":"1"}"""))
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        result.function.name.assert().isEqualTo("Register")
        result.transformedFrom.assert().isEqualTo(TransformedFrom("$TYPE.Import"))
        decided.assert().isEmpty()
    }

    @Test
    fun `the input is authorized before it is decoded or transformed`(): Unit = runBlocking {
        val noImports = CommandAuthorizer { _, action ->
            if (action.type == import) Authorization.Denied("No imports.") else Authorization.Allowed
        }
        val result = gateway(authorizer = noImports).execute(request("Import", "not json"))
        result.error!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        result.transformedFrom.assert().isNull()
    }

    @Test
    fun `a result whose aggregate type fixes another tenant than the request's target is malformed`(): Unit =
        runBlocking {
            val toLedger = transformer(register) { input ->
                CommandTarget(
                    ledger.commandType(OpenLedger::class.java),
                    OpenLedger((input.body as Register).username),
                    "l-1"
                )
            }
            val gateway = gateway(
                transformers = listOf(byUsername, importer, callbacks, notes, toLedger),
                models = listOf(account, ledger),
                tenants = TenantPolicy { if (it == ledger.type) "ledgers" else null },
            )
            val elsewhere = request("Register", """{"username":"gina"}""")
                .copyWith(
                    caller = alice.copyWith(crossScope = true),
                    targetScope = TargetScope("other", Scope("alice"))
                )
            val result = gateway.execute(elsewhere)
            result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            result.error!!.message.assert().isEqualTo(
                "The tenant of shop.ledger is fixed to ledgers; the request names other."
            )
            result.transformedFrom.assert().isEqualTo(TransformedFrom("$TYPE.Register"))
            decided.assert().isEmpty()
        }

    /** Registration as a ledger's opening, a type a test fixes to `ledgers`, recording what the transformer took. */
    private fun toLedger(inputs: MutableList<CommandInput>) = transformer(register) { input ->
        inputs += input
        CommandTarget(ledger.commandType(OpenLedger::class.java), OpenLedger((input.body as Register).username), "l-1")
    }

    /** A service's call of Register, for the root [operator] in [TENANT] and alice's scope. */
    private fun called(operator: String, actingTenant: String?, request: CallRequest?) =
        request("Register", """{"username":"ivy"}""").copyWith(
            caller = Caller(subject = "service:basket", service = true),
            call = CallContext(
                "call-1",
                TENANT,
                Scope("alice"),
                // A saga's call names its causation; a caller's request none (#7692).
                Causation("root-1", "root-1").takeIf { request == null },
                Operator(operator, TENANT),
                actingTenant = actingTenant,
                request = request,
            ),
        )

    @Test
    fun `a saga's call transformed into a type of a fixed tenant should land in it, acting for its tenant`(): Unit =
        runBlocking {
            val gateway = gateway(
                transformers = listOf(byUsername, importer, callbacks, notes, toLedger(mutableListOf())),
                models = listOf(account, ledger),
                tenants = TenantPolicy { if (it == ledger.type) "ledgers" else null },
            )
            // The root's tenant is the one the saga acts for: it names none, as the admission reads it (#7509).
            val result = gateway.execute(called("alice", actingTenant = TENANT, request = null))
            result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            decided.single().ref.tenantId.assert().isEqualTo("ledgers")
        }

    @Test
    fun `a request naming its caller's own tenant alone should be transformed as one naming none (#7498)`(): Unit =
        runBlocking {
            val gateway = gateway(
                transformers = listOf(byUsername, importer, callbacks, notes, toLedger(mutableListOf())),
                models = listOf(account, ledger),
                tenants = TenantPolicy { if (it == ledger.type) "ledgers" else null },
            )
            // No target, so admission and the transformation decide the result's tenant alike: the fixed one.
            val own = request("Register", """{"username":"hal"}""").copyWith(targetScope = TargetScope(TENANT))
            val result = gateway.execute(own)
            result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            decided.single().ref.tenantId.assert().isEqualTo("ledgers")
            decided.single().operator!!.actedElsewhere.assert().isFalse()
        }

    @Test
    fun `a call made for a caller's request should be transformed as that caller's, in its tenant`(): Unit =
        runBlocking {
            val inputs = mutableListOf<CommandInput>()
            val gateway = gateway(
                transformers = listOf(byUsername, importer, callbacks, notes, toLedger(inputs)),
                models = listOf(account, ledger),
                tenants = TenantPolicy { if (it == ledger.type) "ledgers" else null },
            )
            val result = gateway.execute(called("alice", actingTenant = null, request = CallRequest()))
            result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            // The transformer sees the caller the request was made for, not the calling service (#7509).
            inputs.single().caller.assert().isEqualTo(Caller(TENANT, Scope("alice"), subject = "alice"))
            decided.single().ref.tenantId.assert().isEqualTo("ledgers")
        }

    /**
     * #7692: a transformed command of a call made for a caller's request is authorized again as that caller, vouched
     * for by the calling service, as it was as it arrived; a saga's call, the service's own, as the service.
     */
    @Test
    fun `a call made for a caller's request should be authorized again as that caller once transformed`(): Unit =
        runBlocking {
            val asked = CopyOnWriteArrayList<Pair<Caller, CommandAction>>()
            val gateway = gateway(
                transformers = listOf(byUsername, importer, callbacks, notes, toLedger(mutableListOf())),
                models = listOf(account, ledger),
                tenants = TenantPolicy { if (it == ledger.type) "ledgers" else null },
                authorizer = CommandAuthorizer { caller, action ->
                    asked += caller to action
                    Authorization.Allowed
                },
            )
            val result = gateway.execute(called("alice", actingTenant = null, request = CallRequest()))
            result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            asked.map { it.second.type.type }.assert().containsExactly(Register::class.java, OpenLedger::class.java)
            asked.forEach { (caller, action) ->
                caller.assert().isEqualTo(Caller(TENANT, Scope("alice"), subject = "alice"))
                action.vouched.assert().isTrue()
            }
            asked.clear()
            gateway.execute(called("alice", actingTenant = TENANT, request = null))
            asked.map { it.second.type.type }.assert().containsExactly(Register::class.java, OpenLedger::class.java)
            asked.forEach { (caller, action) ->
                caller.service.assert().isTrue()
                action.vouched.assert().isFalse()
            }
        }

    @Test
    fun `a result no aggregate decides is unhandled`(): Unit = runBlocking {
        val result = gateway().execute(request("Note", "{}"))
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
    }

    @Test
    fun `a transformer's rejection refuses the command with its code, a local name qualified, and nothing runs`(): Unit =
        runBlocking {
            val unknown = transformer(import) { input ->
                val legacyId = (input.body as Import).legacyId
                reject("unknown-legacy", "No 9.x account $legacyId.", extensions = mapOf("legacyId" to legacyId))
            }
            val suspended = transformer(callback) { reject("shop.suspended", "Callbacks are suspended.") }
            val gateway = gateway(transformers = listOf(byUsername, unknown, suspended, notes))
            val result = gateway.execute(request("Import", """{"username":"erin","legacyId":"7"}"""))
            result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            result.error!!.code.assert().isEqualTo("$TYPE.unknown-legacy")
            result.error!!.message.assert().isEqualTo("No 9.x account 7.")
            result.error!!.extensions.assert().isEqualTo(mapOf("legacyId" to "7"))
            result.transformedFrom.assert().isNull()
            // A full code stays as it is.
            gateway.execute(request("ProviderCallback", """{"user":"u-1","event":"rotated"}""")).error!!.code.assert()
                .isEqualTo("shop.suspended")
            decided.assert().isEmpty()
        }

    @Test
    fun `a transformer's rejection with events appends none of them`(): Unit = runBlocking {
        val unknown = transformer(import) { reject("unknown-legacy", "No such account.", listOf(Registered("erin"))) }
        val gateway = gateway(transformers = listOf(byUsername, unknown, callbacks, notes))
        // Warned about once: the second is answered alike.
        repeat(2) { index ->
            val result = gateway.execute(request("Import", """{"username":"erin","legacyId":"$index"}"""))
            result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            result.error!!.code.assert().isEqualTo("$TYPE.unknown-legacy")
            result.version.assert().isNull()
        }
        decided.assert().isEmpty()
    }

    @Test
    fun `without a transformer, a command that creates nothing still needs an aggregate id`(): Unit = runBlocking {
        val result = gateway(transformers = listOf(importer, callbacks, notes))
            .execute(request("ChangePassword", """{"username":"alice","password":"x"}"""))
        result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
    }

    @Test
    fun `an ambiguous or unclaimed setup fails when the gateway is built`() {
        fun fails(transformers: List<CommandTransformer>) {
            runCatching { gateway(transformers = transformers) }.exceptionOrNull()
                .assert().isInstanceOf(IllegalArgumentException::class.java)
        }
        // Two transformers of one input type.
        fails(listOf(byUsername, importer, callbacks, notes, transformer(import) { error("unused") }))
        // A mounted command no transformer claims.
        fails(listOf(byUsername, importer, callbacks))
        // An input no aggregate served here decides or mounts, in a context served here.
        fails(
            listOf(
                importer,
                callbacks,
                notes,
                transformer(CommandType("$CONTEXT.other.Thing", Note::class.java)) {
                    error("unused")
                }
            )
        )
        // An input of a served name but another class.
        fails(
            listOf(
                importer,
                callbacks,
                notes,
                transformer(CommandType(register.name, Note::class.java)) {
                    error("unused")
                }
            )
        )
        // An input of a context this node does not serve is left to the nodes that serve it.
        gateway(
            transformers = listOf(
                importer,
                callbacks,
                notes,
                transformer(CommandType("billing.invoice.Pay", Note::class.java)) { error("unused") },
            ),
        )
    }

    @Test
    fun `a target checks its body, its id and its headers`() {
        listOf(
            { CommandTarget(register, Note(), null) },
            { CommandTarget(register, Register("x"), " ") },
            { CommandTarget(register, Register("x"), null, mapOf("Wow-Scope" to "owner=\"bob\"")) },
            { CommandTarget(register, Register("x"), null, mapOf("wow.transformed-from" to "forged")) },
            { ReservationTargetResolver(register, TYPE, " ", reservations, log) { null } },
            { TransformedFrom(" ") },
            { TransformedFrom("a.b.C", " ") },
        ).forEach { make ->
            runCatching { make() }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `the resolver finds only an aggregate of its type in the command's tenant`(): Unit = runBlocking {
        val scope = ReservationScope(TYPE, TENANT, USERNAMES)
        // Another aggregate type's key of the same namespace is its own (decision D307): not found.
        val other = AggregateType(CONTEXT, "other")
        val ofOther = scope.copyWith(type = other)
        reservations.reserve(ofOther, ofOther.digestOf("frank"), other.ref(TENANT, "x"), HOLD, 10.seconds)
        val input = CommandInput(changePassword, ChangePassword("frank", "x"), null, emptyMap(), "r", alice)
        input.tenantId.assert().isEqualTo(TENANT)
        byUsername.transform(input).aggregateId.assert().isNull()
        // Another tenant's key is not found (finding A1-3); an id with a slash is read as it is (finding A1-10).
        val elsewhere = scope.copyWith(tenantId = "elsewhere")
        reservations.reserve(
            elsewhere,
            elsewhere.digestOf("grace"),
            TYPE.ref("elsewhere", "acc-9"),
            HOLD,
            10.seconds
        )
        byUsername.transform(input.copyWith(body = ChangePassword("grace", "x"))).aggregateId.assert().isNull()
        reservations.reserve(
            scope,
            scope.digestOf("heidi"),
            TYPE.ref(TENANT, "acc/1"),
            HOLD,
            10.seconds
        ).assert().isNotNull()
        byUsername.transform(
            input.copyWith(body = ChangePassword("heidi", "x"))
        ).aggregateId.assert().isEqualTo("acc/1")
        // The tenant the command runs in, not the caller's.
        // A name no user can hold, empty or half a character long, finds nobody, as an unknown one does.
        listOf("", "erin\uD83D").forEach { name ->
            byUsername.transform(input.copyWith(body = ChangePassword(name, "x"))).aggregateId.assert().isNull()
        }
        byUsername.transform(input.copyWith(body = ChangePassword("grace", "x"), tenantId = "elsewhere"))
            .aggregateId.assert().isEqualTo("acc-9")
    }

    @Test
    fun `a system key resolves only to an aggregate of the command's tenant`(): Unit = runBlocking {
        val system = ReservationScope(TYPE, ReservationScope.SYSTEM_TENANT, USERNAMES)
        val bySystemName = ReservationTargetResolver(
            changePassword,
            TYPE,
            USERNAMES,
            reservations,
            log,
            ReservationTenancy.SYSTEM
        ) {
            (it.body as ChangePassword).username
        }
        reservations.reserve(system, system.digestOf("ivan"), TYPE.ref(TENANT, "acc-2"), HOLD, 10.seconds)
        reservations.reserve(system, system.digestOf("judy"), TYPE.ref("elsewhere", "acc-3"), HOLD, 10.seconds)
        val input = CommandInput(changePassword, ChangePassword("ivan", "x"), null, emptyMap(), "r", alice)
        bySystemName.transform(input).aggregateId.assert().isEqualTo("acc-2")
        bySystemName.transform(input.copyWith(body = ChangePassword("judy", "x"))).aggregateId.assert().isNull()
        byUsername.transform(input).aggregateId.assert().isNull()
    }

    private fun transformer(input: CommandType, transform: suspend (CommandInput) -> CommandTarget) =
        object : CommandTransformer {
            override val input: CommandType = input

            override suspend fun transform(input: CommandInput): CommandTarget = transform(input)
        }

    private companion object {
        const val CONTEXT = "shop"
        const val TENANT = "acme"
        const val USERNAMES = "shop.account.username"
        val TYPE = AggregateType(CONTEXT, "account")
        val alice = Caller(TENANT, Scope("alice"), subject = "alice")

        /** An attempt that holds a key: the transformer reads only who holds it. */
        val HOLD = ReservationAttempt.of("h", "r-h", 1)
    }
}
