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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.KernelOptions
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
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds

/**
 * Issue #8490: [ReservationTargetResolver] resolves a command addressed by a reserved key even when its owner's
 * pending reservation expired before the `reservation` subscription confirmed it, and refuses uncommitted expired keys
 * without voiding their requests.
 */
class ReservationTargetResolverExpiryTest {
    data class Register(val username: String, val system: Boolean = false)
    data class ChangePassword(val username: String, val password: String)
    data class Registered(val username: String)
    data class PasswordChanged(val password: String)

    class Account {
        var password: String? = null
    }

    private class TestClock : Clock() {
        @Volatile
        var now = 1_700_000_000_000L

        override fun millis(): Long = now

        override fun instant(): Instant = Instant.ofEpochMilli(now)

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    private class CrashBeforeConfirm(private val delegate: ReservationStore) : ReservationStore by delegate {
        var crashing = true

        override suspend fun confirm(
            scope: ReservationScope,
            digest: String,
            owner: AggregateRef,
            version: Int,
        ): ConfirmOutcome =
            if (crashing) throw IOException("crashed") else delegate.confirm(scope, digest, owner, version)
    }

    private class InstrumentedLog(private val delegate: EventLog) : EventLog by delegate {
        var nextUnknownCommits: Boolean? = null
        var lookups = 0
        var voids = 0
        private var failNextRead = false

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            lookups++
            return delegate.findByRequestId(ref, requestId)
        }

        override suspend fun voidRequest(ref: AggregateRef, requestId: String): RequestLookup {
            voids++
            return delegate.voidRequest(ref, requestId)
        }

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            val commits = nextUnknownCommits ?: return delegate.append(stream, transport)
            nextUnknownCommits = null
            if (commits) {
                delegate.append(stream, transport).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }
            failNextRead = true
            return AppendOutcome.Unknown(IOException("The reply was lost."))
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            if (failNextRead) {
                failNextRead = false
                flow { throw IOException("The store did not answer.") }
            } else {
                delegate.readEntries(ref, fromVersion, toVersion)
            }
    }

    private val account: AggregateModel<Account> = aggregate(CONTEXT, "account") {
        initial { Account() }
        decideSuspending<Register>(Creation.REQUIRED) { _, body ->
            val tenancy = if (body.system) ReservationTenancy.SYSTEM else ReservationTenancy.TENANT
            check(reserve(USERNAMES, body.username, tenancy)) { "${body.username} is taken." }
            Decision.events(Registered(body.username))
        }
        decide<ChangePassword> { _, body -> Decision.events(PasswordChanged(body.password)) }
        evolve<Registered> { }
        evolve<PasswordChanged> { password = it.password }
    }

    private val clock = TestClock()
    private val store = InMemoryReservationStore(clock)
    private val crashing = CrashBeforeConfirm(store)
    private val log = InstrumentedLog(InMemoryEventLog(partitions = 2))
    private val waits = WaitRegistry()
    private val origin = Origin("shop", "node-1")
    private val coordinator = WaitCoordinator(
        Executor(Kernel(log, reservations = crashing, options = KernelOptions(reservationTtl = TTL))),
        waits,
        SubscriptionDirectory.NONE,
        LocalSignalSender(origin.node, waits),
        origin,
        WaitOptions(maxTimeout = 30.seconds),
    )

    private val changePassword = account.commandType(ChangePassword::class.java)

    private fun gateway(tenancy: ReservationTenancy = ReservationTenancy.TENANT) = CommandGateway(
        ModelRegistry(listOf(account)),
        mapOf(CONTEXT to coordinator),
        authorizer = CommandAuthorizer.ALLOW_ALL,
        transformers = listOf(
            ReservationTargetResolver(changePassword, TYPE, USERNAMES, store, log, tenancy, TTL) { input ->
                (input.body as ChangePassword).username
            },
        ),
        committed = CommittedRequests.NONE,
        policies = WritePolicies.NONE,
    )

    private fun request(command: String, body: String, caller: Caller = alice) = ServerCommandRequest(
        context = CONTEXT,
        aggregate = "account",
        command = command,
        body = CommandBody.of(body),
        caller = caller,
        wait = WaitPlan.COMMITTED,
    )

    @Test
    fun `a command addressed by a reserved key resolves even after its owner's pending reservation expired`(): Unit =
        runBlocking {
            val gateway = gateway()
            val registered = gateway.execute(request("Register", """{"username":"alice"}"""))
            registered.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            clock.now += TTL.inWholeMilliseconds
            ReservationScope(TYPE, TENANT, USERNAMES).let { store.find(it, it.digestOf("alice")) }.assert().isNull()

            val changed = gateway.execute(request("ChangePassword", """{"username":"alice","password":"s3cret"}"""))
            changed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            changed.ref.assert().isEqualTo(registered.ref)
            // Renewed in the store: a second command pays no log lookup.
            log.lookups = 0
            val again = gateway.execute(request("ChangePassword", """{"username":"alice","password":"s3cret-2"}"""))
            again.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            again.ref.assert().isEqualTo(registered.ref)
            log.lookups.assert().isEqualTo(0)
        }

    @Test
    fun `an expired pending reservation whose append was unknown and committed still resolves`(): Unit = runBlocking {
        val gateway = gateway()
        log.nextUnknownCommits = true
        val registered = gateway.execute(request("Register", """{"username":"bob"}"""))
        registered.status.assert().isEqualTo(CommandResult.Status.FAILED)
        registered.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        clock.now += TTL.inWholeMilliseconds
        ReservationScope(TYPE, TENANT, USERNAMES).let { store.find(it, it.digestOf("bob")) }.assert().isNull()

        val changed = gateway.execute(request("ChangePassword", """{"username":"bob","password":"s3cret"}"""))
        changed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        changed.ref.assert().isEqualTo(registered.ref)
    }

    @Test
    fun `an expired pending reservation whose append did not commit is not found and not voided`(): Unit = runBlocking {
        val gateway = gateway()
        log.nextUnknownCommits = false
        val failed = gateway.execute(request("Register", """{"username":"ghost"}"""))
        failed.status.assert().isEqualTo(CommandResult.Status.FAILED)
        failed.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        clock.now += TTL.inWholeMilliseconds
        log.voids = 0

        val result = gateway.execute(request("ChangePassword", """{"username":"ghost","password":"s3cret"}"""))
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
        log.voids.assert().isEqualTo(0)
    }

    @Test
    fun `a system-scoped expired committed key resolves only in its owner's tenant`(): Unit = runBlocking {
        val gateway = gateway(ReservationTenancy.SYSTEM)
        val registered = gateway.execute(request("Register", """{"username":"root","system":true}"""))
        registered.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        clock.now += TTL.inWholeMilliseconds
        ReservationScope(TYPE, ReservationScope.SYSTEM_TENANT, USERNAMES)
            .let { store.find(it, it.digestOf("root")) }.assert().isNull()

        val otherTenant = Caller("elsewhere", Scope("other"), subject = "other")
        val crossTenant = gateway.execute(
            request("ChangePassword", """{"username":"root","password":"x"}""", caller = otherTenant),
        )
        crossTenant.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        crossTenant.error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)

        val sameTenant = gateway.execute(request("ChangePassword", """{"username":"root","password":"s3cret"}"""))
        sameTenant.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        sameTenant.ref.assert().isEqualTo(registered.ref)
    }

    private companion object {
        const val CONTEXT = "shop"
        const val TENANT = "acme"
        const val USERNAMES = "shop.account.username"
        val TTL = 30.seconds
        val TYPE = AggregateType(CONTEXT, "account")
        val alice = Caller(TENANT, Scope("alice"), subject = "alice")
    }
}
