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

package me.ahoo.wow.http.command

import io.mockk.every
import io.mockk.mockk
import io.netty.handler.codec.http.DefaultHttpHeaders
import io.netty.handler.codec.http.HttpHeaderNames
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.CONTEXT
import me.ahoo.wow.http.SecurityHeaders
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.mock.web.reactive.function.server.MockServerRequest
import java.net.InetSocketAddress
import kotlin.time.Duration.Companion.seconds

class PublicCommandAdmissionTest {
    private val manifest = cartManifest()

    private fun newAdmission(
        options: WowHttpOptions = WowHttpOptions(),
        gateway: CommandGateway = mockk(relaxed = true) {
            every { defaultWaitTimeout(any()) } returns 10.seconds
            every { jobScopeOf(any(), any()) } returns JobScope.SYSTEM
        },
    ): PublicCommandAdmission {
        val statuses = ErrorStatuses(manifest, options.errorStatuses)
        val requestHeaders = RequestHeaders(statuses, publicPort = true, clientFacts = options.clientFacts)
        return PublicCommandAdmission(gateway, statuses, requestHeaders, options)
    }

    @Test
    fun `NettyHeaderView and SpringHeaderView behave identically for single, multi-line, and absent headers`() {
        val netty = DefaultHttpHeaders()
            .add(WowHeaders.SCOPE, "owner=\"alice\"")
            .add(WowHeaders.SCOPE, "space=\"s1\"")
            .set(CommandHandler.TRACEPARENT, "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
            .set("tracestate", "wow=1")
            .set("baggage", "env=test")
        val spring = MockServerRequest.builder()
            .header(WowHeaders.SCOPE, "owner=\"alice\"")
            .header(WowHeaders.SCOPE, "space=\"s1\"")
            .header(CommandHandler.TRACEPARENT, "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
            .header("tracestate", "wow=1")
            .header("baggage", "env=test")
            .build()

        val nettyView = NettyHeaderView(netty)
        val springView = SpringHeaderView(spring.headers())

        nettyView.joined(PublicCommandAdmission.WOW_SCOPE).assert()
            .isEqualTo(springView.joined(PublicCommandAdmission.WOW_SCOPE))
        nettyView.joined(PublicCommandAdmission.IF_MATCH).assert().isNull()
        springView.joined(PublicCommandAdmission.IF_MATCH).assert().isNull()
        nettyView.all(PublicCommandAdmission.WOW_SCOPE).assert()
            .isEqualTo(springView.all(PublicCommandAdmission.WOW_SCOPE))
        PublicCommandAdmission.traceOf(nettyView).assert()
            .isEqualTo(PublicCommandAdmission.traceOf(springView))
        PublicCommandAdmission.traceOf(nettyView).assert().isEqualTo(
            mapOf(
                CommandHandler.TRACEPARENT to "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                "tracestate" to "wow=1",
                "baggage" to "env=test",
            ),
        )
    }

    @Test
    fun `admitDirect enforces auth before Wow-Scope syntax, caller restrictions, and confined jobs`() {
        val options = WowHttpOptions(platformRoles = PlatformRoles.of(setOf("platform-admin")))
        val admission = newAdmission(options)
        val cartTarget = CommandTarget(CONTEXT, "cart", "AddItem", idVariable = CommandHandler.ID)
        val alice = Caller.of(tenantId = TENANT, scope = Scope(ownerId = "alice", spaceId = "s1"), subject = "alice")

        // Unauthenticated request with malformed Wow-Scope must fail 401 before 400
        val badScopeHeaders = NettyHeaderView(DefaultHttpHeaders().set(WowHeaders.SCOPE, "bad!!!"))
        assertThrows<ProblemException> {
            admission.admitDirect(null, badScopeHeaders, cartTarget, "c-1", 1024)
        }.problem.status.assert().isEqualTo(401)

        // Authenticated caller with malformed Wow-Scope fails 400
        assertThrows<ProblemException> {
            admission.admitDirect(alice, badScopeHeaders, cartTarget, "c-1", 1024)
        }.problem.let { problem ->
            problem.status.assert().isEqualTo(400)
            problem.code.assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        }

        // Service identity, reserved subject, platform role outside platform tenant, and wrong space fail 403
        val emptyView = NettyHeaderView(DefaultHttpHeaders())
        listOf(
            Caller(subject = "service:orders", service = true) to emptyView,
            Caller.of(tenantId = TENANT, subject = "service:spoof") to emptyView,
            Caller.of(tenantId = TENANT, subject = "bob", roles = listOf("platform-admin")) to emptyView,
            alice to NettyHeaderView(DefaultHttpHeaders().set(WowHeaders.SPACE, "s2")),
        ).forEach { (caller, view) ->
            assertThrows<ProblemException> {
                admission.admitDirect(caller, view, cartTarget, "c-1", 1024)
            }.problem.status.assert().isEqualTo(403)
        }

        // Confined caller on SYSTEM job command fails 403
        val jobTarget = CommandTarget.system(CONTEXT, null, ScheduleJobs.DISABLE_JOB, CommandHandler.ID)
        val defaultTenantCaller = Caller.of(tenantId = Caller.DEFAULT_TENANT, subject = "emp")
        assertThrows<ProblemException> {
            admission.admitDirect(defaultTenantCaller, emptyView, jobTarget, "nightly", 1024)
        }.problem.status.assert().isEqualTo(403)
    }

    @Test
    fun `admitDirect and buildDirectCommand enforce Content-Length and assemble If-Match, scope, and requestId`() {
        val admission = newAdmission()
        val cartTarget = CommandTarget(CONTEXT, "cart", "AddItem", idVariable = CommandHandler.ID)
        val alice = Caller.of(tenantId = TENANT, scope = Scope(ownerId = "alice", spaceId = "s1"), subject = "alice")

        // Content-Length above maxInMemorySize fails with DataBufferLimitException
        val hugeView = NettyHeaderView(DefaultHttpHeaders().set(HttpHeaderNames.CONTENT_LENGTH, "4096"))
        assertThrows<DataBufferLimitException> {
            admission.admitDirect(alice, hugeView, cartTarget, "c-1", 1024)
        }

        // Valid admission extracts version, scope, and builds command
        val okHeaders = DefaultHttpHeaders()
            .set(WowHeaders.IF_MATCH, "\"3\"")
            .set(WowHeaders.SCOPE, "owner=\"alice\"")
            .set(WowHeaders.REQUEST_ID, "req-1")
        val okView = NettyHeaderView(okHeaders)
        val admitted = admission.admitDirect(alice, okView, cartTarget, "c-1", 1024)
        admitted.expectedVersion.assert().isEqualTo(3)
        admitted.hasIfMatch.assert().isTrue()

        val command = admission.buildDirectCommand(
            target = cartTarget,
            aggregateId = "c-1",
            admitted = admitted,
            headers = okView,
            remoteAddress = InetSocketAddress.createUnresolved("127.0.0.1", 8080),
            bodyBytes = ByteArray(0),
        )
        command.aggregateId.assert().isEqualTo("c-1")
        command.requestId.assert().isEqualTo("req-1")
        command.expectedVersion.assert().isEqualTo(3)
        command.targetScope!!.scope!!.ownerId.assert().isEqualTo("alice")
    }

    @Test
    fun `screenFastPath enforces Wow headers, media types, DELETE body, and operational If-Match`() {
        val admission = newAdmission(WowHttpOptions())

        val postJson = DefaultHttpHeaders()
            .set(HttpHeaderNames.CONTENT_TYPE, "application/json")
            .add(WowHeaders.SCOPE, "owner=\"alice\"")
            .add(WowHeaders.SCOPE, "space=\"s1\"")
        admission.screenFastPath(postJson, isPost = true, operational = false).assert().isTrue()

        // Unknown or duplicate single-valued Wow-* header falls back to WebFlux
        val unknownWow = DefaultHttpHeaders()
            .set(HttpHeaderNames.CONTENT_TYPE, "application/json")
            .set("Wow-Unknown", "x")
        admission.screenFastPath(unknownWow, isPost = true, operational = false).assert().isFalse()
        val dupRequestId = DefaultHttpHeaders()
            .set(HttpHeaderNames.CONTENT_TYPE, "application/json")
            .add(WowHeaders.REQUEST_ID, "a")
            .add(WowHeaders.REQUEST_ID, "b")
        admission.screenFastPath(dupRequestId, isPost = true, operational = false).assert().isFalse()

        // DELETE without body or Content-Type passes; DELETE with Transfer-Encoding without Content-Type falls back
        admission.screenFastPath(DefaultHttpHeaders(), isPost = false, operational = false).assert().isTrue()
        val deleteChunked = DefaultHttpHeaders().set(HttpHeaderNames.TRANSFER_ENCODING, "chunked")
        admission.screenFastPath(deleteChunked, isPost = false, operational = false).assert().isFalse()

        // Operational command with If-Match falls back to WebFlux
        val opIfMatch = DefaultHttpHeaders()
            .set(HttpHeaderNames.CONTENT_TYPE, "application/json")
            .set(WowHeaders.IF_MATCH, "\"1\"")
        admission.screenFastPath(opIfMatch, isPost = true, operational = true).assert().isFalse()
    }

    @Test
    fun `SecurityHeaders setDefaults populates all four default headers on Netty headers`() {
        val headers = DefaultHttpHeaders()
        SecurityHeaders.setDefaults(headers)
        SecurityHeaders.DEFAULTS.forEach { (name, value) ->
            headers.get(name).assert().isEqualTo(value)
        }
    }

    @Test
    fun `CompiledCommandRoutes and CommandTarget system map rebuild, job, and aggregate commands consistently`() {
        val compiled = CompiledCommandRoutes.compile(manifest)
        compiled.match("/$CONTEXT/cart/open-cart", isPost = true)!!.target.command.assert().isEqualTo("OpenCart")
        compiled.match("/$CONTEXT/cart/c-1/add-item", isPost = true)!!.let { match ->
            match.target.command.assert().isEqualTo("AddItem")
            match.aggregateId.assert().isEqualTo("c-1")
        }
        compiled.match("/$CONTEXT/cart/c-1/add-item?extra=1", isPost = true).assert().isNull()

        val rebuild = CommandTarget.system(CONTEXT, "cart", SnapshotRebuilds.REBUILD_SNAPSHOT, null)
        rebuild.aggregate.assert().isEqualTo(SnapshotRebuilds.AGGREGATE)
        rebuild.id.assert().isEqualTo("cart")
        rebuild.operational.assert().isTrue()
    }
}
