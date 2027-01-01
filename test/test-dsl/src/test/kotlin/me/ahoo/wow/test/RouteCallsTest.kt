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

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.kernel.CallerAnswer
import me.ahoo.wow.kernel.route.RouteCallRefusals
import me.ahoo.wow.spi.call.RouteCallRequests
import me.ahoo.wow.spi.call.RouteCommandNames
import me.ahoo.wow.spi.read.TenantQueryApi
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

/** A route handler's test gives it a call Wow builds, and answers the commands it sends. */
class RouteCallsTest {
    data class Reserve(val sku: String)

    private val stock = AggregateType("inventory", "stock")
    private val mary = Caller.of(tenantId = "t1", scope = Scope(ownerId = "mary"), subject = "mary")
    private val billing = Caller.ofService("billing", "ops")

    /** A caller of t1 who may act across scopes, as a node lets name another tenant and scope in `Wow-Scope`. */
    private val ops = Caller.of(tenantId = "t1", scope = Scope(ownerId = "ops"), subject = "ops", crossScope = true)

    /** A query side whose every caller's queries are [answered], keeping each caller and target it was asked as. */
    private val answered: Queries = mockk()
    private val askedAs = mutableListOf<Pair<Caller, TargetScope?>>()
    private val queries = object : QueryApi {
        override fun of(caller: Caller): Queries = answered.also { askedAs += caller to null }
        override fun of(caller: Caller, target: TargetScope): Queries = answered.also { askedAs += caller to target }
    }

    @Test
    fun `a route call acts in its caller's tenant and scope, and names what a handler that uses more lacks`() {
        val call = routeCall(caller = mary, requestId = "r-7")
        call.tenantId.assert().isEqualTo("t1")
        call.scope.assert().isEqualTo(Scope(ownerId = "mary"))
        call.requestId.assert().isEqualTo("r-7")
        assertThrows<IllegalStateException> { call.queries }.message.assert().contains("routeCall(queries = ...)")
        assertThrows<IllegalStateException> { call.commands }.message.assert().contains("answeringCommandClient")
        routeCall().caller.assert().isEqualTo(Caller.ANONYMOUS)
    }

    @Test
    fun `a route call takes the freshness a handler reports, given nothing for it`() {
        val call = routeCall()
        // Unlike its queries and commands, which a test gives: each freshness is taken, as often as it is reported.
        repeat(2) { ReadFreshness.entries.forEach(call.freshness::read) }
        // A handler hands it to its queries as it is.
        val observing: Queries = mockk()
        every { answered.observing(any()) } returns observing
        val reading = routeCall(queries = queries)
        reading.queries.observing(reading.freshness).assert().isSameAs(observing)
        verify(exactly = 1) { answered.observing(reading.freshness) }
    }

    @Test
    fun `an answering client answers each request as its target would, and keeps what it took`(): Unit = runBlocking {
        val client = answeringCommandClient { call ->
            when ((call.request.command as Reserve).sku) {
                "gone" -> call.rejected("inventory.stock.gone")
                "down" -> call.failed("wow.storage.unavailable")
                else -> call.committed(version = 4)
            }
        }
        val asMary = client.of(mary)
        asMary.wait(CommandRequest.to(stock.ref("t1", "mug"), Reserve("mug"))).version.assert().isEqualTo(4)
        assertThrows<CommandRejectedException> {
            runBlocking { asMary.send(CommandRequest.to(stock.ref("t1", "gone"), Reserve("gone"))) }
        }.result.error?.code.assert().isEqualTo("inventory.stock.gone")
        assertThrows<WowProblemException> {
            runBlocking { client.send(CommandRequest.to(stock.ref("t1", "down"), Reserve("down"))) }
        }.code.assert().isEqualTo("wow.storage.unavailable")
        // What it took, through every client of it, in order and as whom.
        client.calls.map { it.caller to (it.request.command as Reserve).sku }.assert()
            .containsExactly(mary to "mug", mary to "gone", null to "down")
        client.calls.first().ref.assert().isEqualTo(stock.ref("t1", "mug"))
        asMary.calls.assert().hasSize(3)
        // A request that names no aggregate gets its result's ref from the test.
        val unnamed = answeringCommandClient { it.committed(ref = stock.ref("t1", "new")) }
        unnamed.wait(CommandRequest.of(Reserve("new"), "new")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `an answering client's stream should emit a rejected result, as a client's stream emits every status`(): Unit =
        runBlocking {
            // As the CommandClient contract says: stream emits every result, whatever its status, where send and wait
            // throw a rejected or failed one. Moved from review/r1-testkit (DslReviewR1Test).
            val client = answeringCommandClient { call ->
                if ((call.request.command as Reserve).sku == "gone") {
                    call.rejected("inventory.stock.gone")
                } else {
                    call.failed("wow.storage.unavailable")
                }
            }
            val gone = client.stream(CommandRequest.to(stock.ref("t1", "gone"), Reserve("gone"))).toList().single()
            gone.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            gone.error?.code.assert().isEqualTo("inventory.stock.gone")
            val down = client.stream(CommandRequest.to(stock.ref("t1", "down"), Reserve("down"))).toList().single()
            down.status.assert().isEqualTo(CommandResult.Status.FAILED)
            client.calls.assert().hasSize(2)
        }

    @Test
    fun `a route call hands over its queries, and sends its commands through the client it was given`(): Unit =
        runBlocking {
            val commands = answeringCommandClient { it.committed() }
            val call = routeCall(queries = queries, commands = commands)
            call.queries.assert().isSameAs(answered)
            askedAs.single().assert().isEqualTo(Caller.ANONYMOUS to null)
            call.commands.wait(CommandRequest.of(Reserve("mug"), "mug", type = stock))
            commands.calls.single().caller.assert().isEqualTo(Caller.ANONYMOUS)
        }

    /** The id a call of mary under `r-1` in its own scope derives for its first [request] to that target. */
    private fun derived(request: CommandRequest<*>) =
        RouteCallRequests.requestIdOf("", "t1", "mary", null, "r-1", request, 0, RouteCommandNames.NONE)

    /** A handler called twice with one request id sends the same request ids, as a node's call does (#8973). */
    @Test
    fun `a route call's commands take ids derived from its request id, none for a caller with no subject`(): Unit =
        runBlocking {
            val commands = answeringCommandClient { it.committed() }
            repeat(2) {
                val call = routeCall(caller = mary, commands = commands, requestId = "r-1")
                call.commands.wait(CommandRequest.of(Reserve("mug"), "mug", type = stock))
                call.commands.of(billing).wait(CommandRequest.of(Reserve("cup"), "cup", type = stock))
                call.commands.wait(CommandRequest.of(Reserve("pen"), "pen", type = stock, requestId = "own"))
            }
            val ids = commands.calls.map { it.requestId }
            ids.take(3).assert().isEqualTo(ids.drop(3))
            ids.take(2).assert().containsExactly(
                derived(CommandRequest.of(Reserve("mug"), "mug", type = stock)),
                derived(CommandRequest.of(Reserve("cup"), "cup", type = stock)),
            )
            ids[2].assert().isEqualTo("own")
            val anonymous = answeringCommandClient { it.committed() }
            routeCall(commands = anonymous, requestId = "r-1").commands
                .wait(CommandRequest.of(Reserve("mug"), "mug", type = stock))
            anonymous.calls.single().requestId.assert().isNull()
        }

    @Test
    fun `a route call resolves stable command alias names from contracts on the thread class path`(
        @TempDir dir: Path
    ): Unit =
        runBlocking {
            val contract = dir.resolve(ClassPathCommandTypes.CONTRACT)
            Files.createDirectories(contract.parent)
            Files.writeString(
                contract,
                """
                {
                  "contexts": [{
                    "name": "inventory",
                    "aggregates": [{
                      "name": "stock",
                      "commands": [{
                        "name": "Reserve",
                        "aliases": ["OldReserve"],
                        "schema": "#/${'$'}defs/Reserve"
                      }]
                    }]
                  }],
                  "${'$'}defs": {
                    "Reserve": {"type": "object", "x-wow-class": "${Reserve::class.java.name}"}
                  }
                }
                """.trimIndent(),
            )
            val thread = Thread.currentThread()
            val previous = thread.contextClassLoader
            URLClassLoader(arrayOf(dir.toUri().toURL()), previous).use { loader ->
                thread.contextClassLoader = loader
                try {
                    val commands = answeringCommandClient { it.committed(ref = stock.ref("t1", "mug")) }
                    val call = routeCall(caller = mary, commands = commands, requestId = "r-1")
                    val untyped = CommandRequest.of(Reserve("mug"), "mug")
                    val typed = CommandRequest.of(Reserve("cup"), "cup", type = stock)
                    call.commands.wait(untyped)
                    call.commands.wait(typed)
                    val aliasNames = RouteCommandNames { _, _ -> "inventory.stock.OldReserve" }
                    commands.calls.map { it.requestId }.assert().containsExactly(
                        RouteCallRequests.requestIdOf("", "t1", "mary", null, "r-1", untyped, 0, aliasNames),
                        RouteCallRequests.requestIdOf("", "t1", "mary", null, "r-1", typed, 0, aliasNames),
                    )
                    commands.calls.first().requestId.assert().isNotEqualTo(derived(untyped))
                } finally {
                    thread.contextClassLoader = previous
                }
            }
        }

    @Test
    fun `a route call may act in another tenant and scope than its caller's, and sends there as the caller`(): Unit =
        runBlocking {
            val commands = answeringCommandClient { it.committed() }
            val call = routeCall(
                caller = ops,
                target = TargetScope.of("t2", Scope(ownerId = "bob")),
                queries = queries,
                commands = commands,
            )
            call.caller.assert().isEqualTo(ops)
            call.tenantId.assert().isEqualTo("t2")
            call.scope.assert().isEqualTo(Scope(ownerId = "bob"))
            // Its reads pass the caller and the target directly to QueryApi.of(caller, target).
            call.queries.assert().isSameAs(answered)
            askedAs.single().assert().isEqualTo(ops to TargetScope.of("t2", Scope(ownerId = "bob")))
            call.commands.wait(CommandRequest.of(Reserve("mug"), "mug", type = stock))
            // A request that names a tenant of its own keeps the call's scope.
            val elsewhere = TargetScope.of("t3")
            call.commands.wait(CommandRequest.of(Reserve("cup"), "cup", type = stock, targetScope = elsewhere))
            // The call's tenant and scope are its caller's to act in, not another caller's.
            call.commands.of(billing).wait(CommandRequest.of(Reserve("pen"), "pen", type = stock))
            // A call in its caller's own tenant and another scope acts in that scope.
            routeCall(caller = ops, target = TargetScope.of("t1", Scope(ownerId = "bob")), commands = commands).commands
                .wait(CommandRequest.of(Reserve("ink"), "ink", type = stock))
            // A call that names its caller's own tenant and scope acts as one that names none.
            routeCall(caller = ops, target = TargetScope.of("t1", Scope(ownerId = "ops")), commands = commands).commands
                .wait(CommandRequest.of(Reserve("pad"), "pad", type = stock))
            commands.calls.map { listOf(it.caller, it.request.targetScope) }.assert().containsExactly(
                listOf(ops, TargetScope.of("t2", Scope(ownerId = "bob"))),
                listOf(ops, TargetScope.of("t3", Scope(ownerId = "bob"))),
                listOf(billing, null),
                listOf(ops, TargetScope.of("t1", Scope(ownerId = "bob"))),
                listOf(ops, null),
            )
            commands.calls.map { it.ref }.assert().containsExactly(
                stock.ref("t2", "mug"),
                stock.ref("t3", "cup"),
                stock.ref("ops", "pen"),
                stock.ref("t1", "ink"),
                stock.ref("t1", "pad"),
            )
        }

    @Test
    fun `a route call in a target reads a node's queries in that target, by its rule of a target (#7641)`() {
        val inTarget: Queries = mockk()
        val node: TenantQueryApi = mockk()
        val bob = Scope(ownerId = "bob")
        // As its caller, and acting in the target: a peer's models read as the caller itself (#7509).
        every { node.of(ops, ops.copyWith(tenantId = "t2", scope = bob), TargetScope.of("t2", bob)) } returns inTarget
        routeCall(caller = ops, target = TargetScope.of("t2", bob), queries = node).queries.assert().isSameAs(inTarget)
    }

    @Test
    fun `a route call with a target and reserved targets follows the node's target rule (#7632)`(): Unit =
        runBlocking {
            val shared = Scope("(shared)")
            val team = Scope("(team)")
            val reserved = ReservedTargets.of(TargetScope.of(scope = shared), TargetScope.of("acme", team))
            val fixed = TenantPolicy.fixed(mapOf(stock to "warehouse")).withReserved(reserved.targets)
            val alice = Caller.of("acme", Scope("alice"), subject = "alice")
            val admin = Caller.of("acme", Scope("admin"), subject = "admin", crossScope = true)
            val viewer = Caller.of("acme", shared, subject = "viewer")
            val teamer = Caller.of("acme", team, subject = "teamer")

            suspend fun sentTarget(caller: Caller, target: TargetScope?): TargetScope? {
                val commands = answeringCommandClient { it.committed() }
                val call = routeCall(caller = caller, target = target, reserved = reserved, commands = commands)
                call.tenantId.assert().isEqualTo(target?.tenantId ?: caller.tenantId)
                call.scope.assert().isEqualTo(target?.scope ?: caller.scope)
                call.commands.wait(CommandRequest.of(Reserve("mug"), "mug", type = stock))
                return commands.calls.single().request.targetScope
            }

            // A scope-only target keeps no tenant, so a fixed-tenant aggregate admits it.
            val ownerOnly = sentTarget(admin, TargetScope.of(scope = Scope("bob")))
            ownerOnly.assert().isEqualTo(TargetScope.of(scope = Scope("bob")))
            (admitStock(admin, ownerOnly, null, fixed) as CallerAdmission).also {
                it.tenantId.assert().isEqualTo("warehouse")
                it.scope.assert().isEqualTo(Scope("bob"))
                it.operator?.actedElsewhere.assert().isEqualTo(true)
            }

            // A tenant-less reserved target stays tenant-less and admits a caller without reach into a fixed tenant.
            val sharedTarget = sentTarget(alice, TargetScope.of(scope = shared))
            sharedTarget.assert().isEqualTo(TargetScope.of(scope = shared))
            (admitStock(alice, sharedTarget, null, fixed) as CallerAdmission).also {
                it.tenantId.assert().isEqualTo("warehouse")
                it.scope.assert().isEqualTo(shared)
                it.operator?.actedElsewhere.assert().isEqualTo(true)
            }

            // Exact reserved target stays a target even when it is the caller's own tenant and scope.
            sentTarget(viewer, TargetScope.of(scope = shared)).assert().isEqualTo(TargetScope.of(scope = shared))
            sentTarget(teamer, TargetScope.of("acme", team)).assert().isEqualTo(TargetScope.of("acme", team))
            val teamTarget = TargetScope.of("acme", team)
            (admitStock(teamer, teamTarget, null, fixed) as CallerAdmission.Refused)
                .code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)

            // The caller's own place written otherwise than as reserved drops to null.
            sentTarget(viewer, TargetScope.of("acme", shared)).assert().isNull()
            sentTarget(teamer, TargetScope.of(scope = team)).assert().isNull()
            sentTarget(alice, null).assert().isNull()

            // A tenant-named reserved target named without tenant resolves with the caller's tenant.
            sentTarget(admin, TargetScope.of(scope = team)).assert().isEqualTo(TargetScope.of("acme", team))

            // Queries read in the kept reserved target too.
            val inTarget: Queries = mockk()
            val node: TenantQueryApi = mockk()
            val reservedTarget = TargetScope.of(scope = shared)
            every { node.of(viewer, viewer, reservedTarget) } returns inTarget
            routeCall(caller = viewer, target = reservedTarget, reserved = reserved, queries = node)
                .queries.assert().isSameAs(inTarget)

            // Defaults: anonymous caller and no reserved targets: another scope is refused, as a node refuses it (#9864).
            val anonCommands = answeringCommandClient { it.committed() }
            assertThrows<WowProblemException> {
                routeCall(target = TargetScope.of(scope = Scope("bob")), commands = anonCommands)
            }.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            val anonCall = routeCall(commands = anonCommands)
            anonCall.caller.assert().isEqualTo(Caller.ANONYMOUS)
            anonCall.tenantId.assert().isEqualTo(Caller.DEFAULT_TENANT)
            anonCall.scope.assert().isEqualTo(Caller.ANONYMOUS.scope)
        }

    @Test
    fun `a route call refuses reads in a target its caller may not name, as a service route does`() {
        val elsewhere = TargetScope.of("other", Scope(ownerId = "bob"))
        val refused = assertThrows<WowProblemException> {
            routeCall(caller = mary, target = elsewhere, queries = queries).queries
        }
        refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        refused.status.assert().isEqualTo(403)
        refused.retry.assert().isEqualTo(RetryAdvice.NONE)
        refused.message.assert().isEqualTo(TenantPolicy.CANNOT_ACT_ELSEWHERE)
        askedAs.assert().isEmpty()

        // Unreserved target is still refused even when another target is reserved.
        val shared = TargetScope.of(scope = Scope("(shared)"))
        val reserved = ReservedTargets.of(shared)
        assertThrows<WowProblemException> {
            routeCall(caller = mary, target = elsewhere, reserved = reserved, queries = queries).queries
        }.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        askedAs.assert().isEmpty()

        // Reserved target and the caller's own tenant/scope are admitted.
        routeCall(caller = mary, target = shared, reserved = reserved, queries = queries)
            .queries.assert().isSameAs(answered)
        routeCall(caller = mary, target = TargetScope.of("t1", Scope(ownerId = "mary")), queries = queries)
            .queries.assert().isSameAs(answered)
        askedAs.assert().containsExactly(mary to shared, mary to null)
    }

    @Test
    fun `a route call is refused when built for a target its caller may not name (#9864)`() {
        val elsewhere = TargetScope.of("other", Scope(ownerId = "bob"))
        val commands = answeringCommandClient { it.committed(version = 1) }
        // Built, the call would report the target's tenant and send there; a node refuses the request first.
        val refused = assertThrows<WowProblemException> {
            routeCall(caller = mary, target = elsewhere, commands = commands)
        }
        refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        refused.status.assert().isEqualTo(403)
        commands.calls.assert().isEmpty()
    }

    @Test
    fun `a route call refuses the callers and request ids a node's service route refuses, in its order (#10042)`() {
        fun refused(build: () -> RouteCall) = assertThrows<WowProblemException> { build() }
        val elsewhere = TargetScope.of("other", Scope(ownerId = "bob"))
        // A service identity: the public port takes none, whatever its request id or target.
        refused { routeCall(caller = Caller.ofService("billing", "t1"), target = elsewhere, requestId = "") }.apply {
            code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            status.assert().isEqualTo(403)
            message.assert().isEqualTo(
                "The caller resolved for this request is a service identity (service:billing), which is taken on " +
                    "the internal port alone: a client of this port is an ordinary caller, with its roles " +
                    "(Caller.of(subject = ..., roles = ...)).",
            )
        }
        // A subject the framework reserves, in any letter case.
        val impostor = Caller.of(tenantId = "t1", subject = "SYSTEM:clock")
        refused { routeCall(caller = impostor, requestId = "") }.apply {
            code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            message.assert().isEqualTo(Caller.reservedSubjectRefusal(impostor))
        }
        // A platform role held outside the platform tenant, by the roles the node counts as such.
        val admin = Caller.of(tenantId = "t1", subject = "ann", roles = setOf("platform-admin"))
        val roles = PlatformRoles.of("platform-admin")
        refused { routeCall(caller = admin, requestId = "", platformRoles = roles) }.apply {
            code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            message.assert().isEqualTo(roles.refusalOf(admin))
        }
        routeCall(caller = admin).caller.assert().isSameAs(admin)
        // Then the target, before the request id: a target the caller may not name is refused first.
        refused { routeCall(caller = mary, target = elsewhere, requestId = "") }.apply {
            code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            message.assert().isEqualTo(TenantPolicy.CANNOT_ACT_ELSEWHERE)
        }
        // Then the request id: blank, the framework's own, or longer than an id may be.
        listOf("", " ", "wow:retry-1", "r".repeat(AggregateIds.MAX_LENGTH + 1)).forEach { id ->
            refused { routeCall(caller = mary, requestId = id) }.apply {
                code.assert().describedAs(id).isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
                status.assert().describedAs(id).isEqualTo(400)
                message.assert().describedAs(id).isEqualTo(RouteCallRefusals.requestIdOf(id))
            }
        }
        routeCall(caller = mary, requestId = "r".repeat(AggregateIds.MAX_LENGTH)).requestId.length.assert()
            .isEqualTo(AggregateIds.MAX_LENGTH)
    }

    @Test
    fun `a caller that may name its target is admitted, its commands, tenant and scope in the target (#9864)`(): Unit =
        runBlocking {
            val elsewhere = TargetScope.of("other", Scope(ownerId = "bob"))
            val shared = TargetScope.of(scope = Scope("(shared)"))
            val admitted = listOf(
                routeCall(
                    caller = ops,
                    target = elsewhere,
                    commands = answeringCommandClient { it.committed(ref = stock.ref("other", "sku")) },
                ),
                routeCall(
                    caller = mary,
                    target = shared,
                    reserved = ReservedTargets.of(shared),
                    commands = answeringCommandClient { it.committed(ref = stock.ref("t1", "sku")) },
                ),
            )
            admitted.zip(listOf(elsewhere, shared)).forEach { (call, target) ->
                call.tenantId.assert().isEqualTo(target.tenantId ?: call.caller.tenantId)
                call.scope.assert().isEqualTo(target.scope)
                call.commands.wait(CommandRequest.of(Reserve("sku"), "sku")).status.assert()
                    .isEqualTo(CommandResult.Status.SUCCEEDED)
            }
        }

    @Test
    fun `a command a handler sends through its call is sent as the call's caller, as a node sends it`(): Unit =
        runBlocking {
            val commands = answeringCommandClient { it.committed() }
            val call = routeCall(caller = mary, commands = commands)
            call.commands.wait(CommandRequest.of(Reserve("mug"), "mug", type = stock))
            val sent = commands.calls.single()
            sent.caller.assert().isEqualTo(mary)
            sent.ref.assert().isEqualTo(stock.ref("t1", "mug"))
        }

    @Test
    fun `a call's result takes its ref from the request, else from the test, else says what to give`(): Unit =
        runBlocking {
            // No type, or no id: the request names no aggregate.
            val untyped = CommandCall(mary, CommandRequest.of(Reserve("mug"), "mug"))
            untyped.ref.assert().isNull()
            assertThrows<IllegalStateException> { untyped.committed() }
                .message.assert().contains("give the result its ref")
            CommandCall(null, CommandRequest.of(Reserve("new"), null, type = stock)).ref.assert().isNull()
            // A target tenant first, then the caller's, then the default tenant.
            CommandCall(null, CommandRequest.of(Reserve("mug"), "mug", type = stock)).ref.assert()
                .isEqualTo(stock.ref(Caller.DEFAULT_TENANT, "mug"))
            CommandCall(
                mary,
                CommandRequest.of(Reserve("mug"), "mug", type = stock, targetScope = TargetScope.of("t2"))
            ).ref.assert()
                .isEqualTo(stock.ref("t2", "mug"))
            // A request id the request gives is the result's; it reads in a failure message.
            val given = CommandCall(mary, CommandRequest.of(Reserve("mug"), "mug", type = stock, requestId = "r-9"))
            given.committed().requestId.assert().isEqualTo("r-9")
            given.toString().assert().contains(
                "caller=",
                "ref=inventory.stock/t1/mug",
                "requestId=r-9",
                "command=Reserve {\"sku\":\"mug\"}"
            )
            // Its caller's attributes by their names, never their values (#8118).
            val claimed = mary.copyWith(attributes = mapOf("email" to listOf("a@b.c")))
            CommandCall(claimed, CommandRequest.of(Reserve("mug"), "mug", type = stock)).toString().assert()
                .contains("attributes=[email]").doesNotContain("a@b.c")
        }

    /** [CallerAdmission.admit] of a command to the stock, an aggregate of its owner that no policy governs. */
    private fun admitStock(caller: Caller, target: TargetScope?, named: String?, tenants: TenantPolicy): CallerAnswer =
        CallerAdmission.admit(stock, Ownership.OWNER, null, caller, target, named, tenants)
}
