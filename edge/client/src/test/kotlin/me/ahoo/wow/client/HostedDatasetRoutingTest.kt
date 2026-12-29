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

package me.ahoo.wow.client

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.DatasetQueries
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.QueryModels
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.read.TrustedQueries
import me.ahoo.wow.api.read.datasets
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.RequestWire
import me.ahoo.wow.api.wire.ScopeHeader
import me.ahoo.wow.api.wire.TargetWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.spi.read.TenantQueryApi
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.milliseconds

/**
 * Where a node of the context `shop` reads a dataset ([RoutedQueryApi]): in process when it serves it, else from the
 * peer listed as its host, else from the peer of its context. `analytics` is a peer that hosts datasets, its public and
 * internal ports apart; `mail` is a peer with a context of its own.
 */
class HostedDatasetRoutingTest {
    private val mail = FakePeer()
    private val analytics = FakePeer()
    private val analyticsPublic = FakePeer()
    private val fakes = listOf(mail, analytics, analyticsPublic).onEach {
        it.reply(Reply.json(mapOf("count" to 3, "exact" to true)))
    }

    @AfterEach
    fun close() {
        fakes.forEach { it.close() }
    }

    /** A dataset of the node's own context, and one of the peer `mail`'s. */
    private val sales = DatasetName.of("shop", "sales")
    private val inbox = DatasetName.of("mail", "inbox")

    private val admin = Caller.of(tenantId = "t1", scope = Scope("admin"), subject = "admin", crossScope = true)
    private val target = TargetScope.of("t2", Scope("bob"))

    /** What the node answers for a dataset it serves, and its refusal of any other. */
    private val localRows = mockk<DatasetQueries<ObjectNode>>()
    private val refusal = IllegalArgumentException("The node serves no such dataset.")

    private val localQueries = mockk<Queries>()
    private val localPinned = mockk<SubscriptionQueries>()
    private val localTrusted = mockk<TrustedQueries>()
    private val local = mockk<TenantQueryApi>()

    init {
        listOf(sales, inbox).forEach { name ->
            every { localQueries.datasets(name, ObjectNode::class.java) } throws refusal
            every { localPinned.datasets(name, ObjectNode::class.java) } throws refusal
            every { localTrusted.datasets(name, ObjectNode::class.java) } returns localRows
        }
        every { localPinned.revealed() } returns localPinned
        every { localPinned.trusted() } returns localTrusted
        every { local.of(admin) } returns localQueries
        every { local.of(admin, target) } returns localQueries
        every { local.tenant("t1") } returns localPinned
        every { local.trusted() } returns localTrusted
    }

    private fun routed(
        vararg listed: Pair<String, List<String>>,
        serves: Set<DatasetName> = emptySet(),
        hostMode: PeerMode = PeerMode.SERVICE,
        defaultMode: PeerMode = PeerMode.SERVICE,
        analyticsHost: FakePeer = analytics,
        listMail: Boolean = true,
    ): RoutedQueryApi {
        val endpoints = EndpointResolver.of(
            mapOf("mail" to mail.base, "analytics" to analyticsPublic.base),
            mapOf("mail" to mail.base, "analytics" to analyticsHost.base),
        )
        val options = WowClientOptions(retry = RetryPolicy.of(backoff = 1.milliseconds))
        val modes = buildMap {
            if (listMail) put("mail", defaultMode)
            put("analytics", hostMode)
        }
        val peers = PeerClients(
            modes = modes,
            local = setOf("shop"),
            contracts = setOf("mail"),
            service = lazy { WowClient.service(SERVICE, endpoints, options) },
            user = lazy { WowClient.user(UserCredential.FORWARDED, endpoints, options) },
            defaultMode = defaultMode,
            serviceName = SERVICE,
            described = setOf("analytics"),
            datasetHosts = DatasetHosts.of(mapOf(*listed)),
        )
        return RoutedQueryApi(local, peers, emptySet()) { it in serves }
    }

    /** Counts the rows of [name], serving the request of an end user signed in with a bearer token. */
    private fun QueryModels.count(name: DatasetName): Long = runBlocking {
        withContext(ForwardedHeaders(mapOf(AUTHORIZATION to "Bearer user"))) {
            datasets<ObjectNode>(name).count(CountQuery(MatchAllFilter)).count
        }
    }

    /** The one request the peers took, all of them together: [peer]'s. */
    private fun only(peer: FakePeer): Taken {
        fakes.sumOf { it.taken.size }.assert().isEqualTo(1)
        return peer.taken.single()
    }

    private fun assertNoCalls() {
        fakes.flatMap { it.taken }.assert().isEmpty()
    }

    @Test
    fun `a dataset of the node's own context it does not serve should be read from the peer that hosts any`() {
        routed("analytics" to listOf("*")).of(admin).count(sales).assert().isEqualTo(3L)
        only(analytics).path.assert().isEqualTo("/wow/dataset/shop/sales/query")
    }

    @Test
    fun `a dataset of a peer's context should be read from the peer that hosts it, not from its context's`() {
        routed("analytics" to listOf("mail.*")).of(admin).count(inbox).assert().isEqualTo(3L)
        only(analytics).path.assert().isEqualTo("/wow/dataset/mail/inbox/query")
    }

    @Test
    fun `a dataset no peer hosts should be read from the peer of its context`() {
        routed("analytics" to listOf("shop.*")).of(admin).count(inbox).assert().isEqualTo(3L)
        only(mail).path.assert().isEqualTo("/wow/dataset/mail/inbox/query")
    }

    @Test
    fun `an unlisted peer contract should still receive its unhosted datasets while yielding to a listed host`() {
        routed("analytics" to listOf("shop.*"), listMail = false).of(admin).count(inbox).assert().isEqualTo(3L)
        only(mail).path.assert().isEqualTo("/wow/dataset/mail/inbox/query")
        mail.taken.clear()

        routed("analytics" to listOf("*"), listMail = false).of(admin).count(inbox).assert().isEqualTo(3L)
        only(analytics).path.assert().isEqualTo("/wow/dataset/mail/inbox/query")
        analytics.taken.clear()

        val ownMarked = routed("shop" to listOf("mail.inbox"), listMail = false).of(admin)
        assertThrows<IllegalArgumentException> { ownMarked.count(inbox) }.message.assert().isEqualTo(refusal.message)
        assertNoCalls()
    }

    @Test
    fun `a peer listed as the host of its own datasets should be asked for them, though another hosts any`() {
        routed("mail" to listOf("mail.*"), "analytics" to listOf("*")).of(admin).count(inbox).assert().isEqualTo(3L)
        only(mail).path.assert().isEqualTo("/wow/dataset/mail/inbox/query")
    }

    @Test
    fun `a dataset neither served nor hosted should be refused by the node`() {
        val queries = routed("mail" to listOf("mail.*")).of(admin)
        assertThrows<IllegalArgumentException> { queries.count(sales) }.message.assert().isEqualTo(refusal.message)
        assertNoCalls()
    }

    @Test
    fun `a dataset listed under the node's own context should stay in the node`() {
        // One file of peers, which the services it lists share: in the service of the entry, the entry names no peer.
        val queries = routed("shop" to listOf("shop.*", "mail.inbox")).of(admin)
        assertThrows<IllegalArgumentException> { queries.count(sales) }.message.assert().isEqualTo(refusal.message)
        assertThrows<IllegalArgumentException> { queries.count(inbox) }.message.assert().isEqualTo(refusal.message)
        assertNoCalls()
    }

    @Test
    fun `a dataset the node serves should be read in process, though its context is a peer's and a peer hosts any`() {
        every { localQueries.datasets(inbox, ObjectNode::class.java) } returns localRows
        routed("analytics" to listOf("*"), serves = setOf(inbox)).of(admin)
            .datasets<ObjectNode>(inbox).assert().isSameAs(localRows)
        assertNoCalls()
    }

    @Test
    fun `a dataset the node hides from the caller should answer lazily with 404 without calling the peer`() {
        val queries = routed("analytics" to listOf("*"), serves = setOf(sales, inbox)).of(admin)
        val hiddenSales = queries.datasets<ObjectNode>(sales)
        val hiddenInbox = queries.datasets<ObjectNode>(inbox)
        // Flow builders must not throw until collected.
        val listFlow = hiddenSales.list(ListQuery(MatchAllFilter))
        val streamFlow = hiddenSales.stream(ListQuery(MatchAllFilter))
        val aggFlow = hiddenSales.aggregate(
            AggregationQuery(MatchAllFilter, metrics = listOf(AggregationMetric.Count("n"))),
            ObjectNode::class.java,
        )
        val dynamic = hiddenSales.dynamic(Map::class.java)

        val failures = listOf(
            assertThrows<WowProblemException> { runBlocking { hiddenSales.single(SingleQuery(MatchAllFilter)) } },
            assertThrows<WowProblemException> { runBlocking { listFlow.toList() } },
            assertThrows<WowProblemException> { runBlocking { streamFlow.toList() } },
            assertThrows<WowProblemException> { runBlocking { hiddenSales.paged(PagedQuery(MatchAllFilter)) } },
            assertThrows<WowProblemException> { runBlocking { hiddenSales.cursor(CursorQuery(MatchAllFilter)) } },
            assertThrows<WowProblemException> { runBlocking { hiddenSales.count(CountQuery(MatchAllFilter)) } },
            assertThrows<WowProblemException> { runBlocking { aggFlow.toList() } },
            assertThrows<WowProblemException> { runBlocking { dynamic.count(CountQuery(MatchAllFilter)) } },
            assertThrows<WowProblemException> { runBlocking { hiddenInbox.count(CountQuery(MatchAllFilter)) } },
        )
        failures.forEach { failure ->
            failure.status.assert().isEqualTo(404)
            failure.code.assert().isEqualTo(FrameworkCodes.QUERY_DATASET_NOT_FOUND)
            failure.retry.assert().isEqualTo(RetryAdvice.NONE)
            failure.relayed.assert().isTrue()
        }
        assertNoCalls()
    }

    @Test
    fun `a hidden local dataset should match an absent dataset on the host in type, status, code, detail and timing`() {
        val absent = DatasetName.of("shop", "absent")
        every { localQueries.datasets(absent, ObjectNode::class.java) } throws refusal
        FakePeer().use { notFoundHost ->
            notFoundHost.reply(
                Reply.problem(
                    404,
                    mapOf(
                        "code" to FrameworkCodes.QUERY_DATASET_NOT_FOUND,
                        "title" to "Dataset not found",
                        "detail" to "No dataset $absent is served.",
                        "retry" to "none",
                    ),
                ),
            )
            val queries = routed("analytics" to listOf("*"), serves = setOf(sales), analyticsHost = notFoundHost)
                .of(admin)
            val hiddenHandle = queries.datasets<ObjectNode>(sales)
            val absentHandle = queries.datasets<ObjectNode>(absent)
            val hiddenFlow = hiddenHandle.list(ListQuery(MatchAllFilter))
            val absentFlow = absentHandle.list(ListQuery(MatchAllFilter))
            notFoundHost.taken.assert().isEmpty()
            assertNoCalls()

            val hiddenError = assertThrows<WowProblemException> { runBlocking { hiddenFlow.toList() } }
            notFoundHost.taken.assert().isEmpty()
            assertNoCalls()
            val absentError = assertThrows<WowProblemException> { runBlocking { absentFlow.toList() } }
            notFoundHost.taken.single().path.assert().isEqualTo("/wow/dataset/shop/absent/query")
            assertNoCalls()

            hiddenError.javaClass.assert().isEqualTo(absentError.javaClass)
            hiddenError.status.assert().isEqualTo(absentError.status)
            hiddenError.code.assert().isEqualTo(absentError.code)
            hiddenError.retry.assert().isEqualTo(absentError.retry)
            hiddenError.relayed.assert().isEqualTo(absentError.relayed)
            hiddenError.message!!.replace("shop.sales", "NAME").replace("shop/sales", "PATH").assert()
                .isEqualTo(absentError.message!!.replace("shop.absent", "NAME").replace("shop/absent", "PATH"))
        }
    }

    @Test
    fun `a hidden local dataset with revealing on a user-mode host should refuse eagerly like an absent one`() {
        val absent = DatasetName.of("shop", "absent")
        every { localPinned.datasets(absent, ObjectNode::class.java) } throws refusal
        val queries = routed("analytics" to listOf("*"), serves = setOf(sales), hostMode = PeerMode.USER)
            .tenant("t1").revealed()
        val hidden = assertThrows<IllegalStateException> { queries.datasets<ObjectNode>(sales) }
        val missing = assertThrows<IllegalStateException> { queries.datasets<ObjectNode>(absent) }
        hidden.message.assert().isEqualTo(missing.message)
        assertNoCalls()
    }

    @Test
    fun `a dataset the node serves but cannot query now should answer 409 in the node, though a peer hosts any`() {
        val unavailable = WowProblemException(
            FrameworkCodes.QUERY_DATASET_UNAVAILABLE,
            409,
            RetryAdvice.NONE,
            null,
            "The dataset cannot be queried now.",
        )
        coEvery { localRows.count(CountQuery(MatchAllFilter)) } throws unavailable
        every { localQueries.datasets(sales, ObjectNode::class.java) } returns localRows
        val queries = routed("analytics" to listOf("*"), serves = setOf(sales)).of(admin)
        val answered = assertThrows<WowProblemException> { queries.count(sales) }
        answered.code.assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
        answered.status.assert().isEqualTo(409)
        assertNoCalls()
    }

    @Test
    fun `a host in user mode should be read on its public port with the user's credential, in a node of service mode`() {
        routed("analytics" to listOf("*"), hostMode = PeerMode.USER).of(admin).count(sales).assert().isEqualTo(3L)
        val headers = only(analyticsPublic).headers
        headers[AUTHORIZATION].assert().isEqualTo("Bearer user")
        headers.containsKey(WowHeaders.SERVICE).assert().isFalse()
        headers.containsKey(WowHeaders.CALL).assert().isFalse()
    }

    @Test
    fun `a host in service mode should be read on its internal port as the service, in a node of user mode`() {
        routed("analytics" to listOf("*"), defaultMode = PeerMode.USER).of(admin).count(sales).assert().isEqualTo(3L)
        val headers = only(analytics).headers
        headers[WowHeaders.SERVICE].assert().isEqualTo(SERVICE)
        CallWires.decode(headers.getValue(WowHeaders.CALL)).operator!!.id.assert().isEqualTo("admin")
        headers.containsKey(AUTHORIZATION).assert().isFalse()
    }

    @Test
    fun `a handler should read a hosted dataset as its service in its commit's tenant`() {
        routed("analytics" to listOf("*")).tenant("t1").count(sales).assert().isEqualTo(3L)
        val headers = only(analytics).headers
        headers[WowHeaders.SERVICE].assert().isEqualTo(SERVICE)
        headers.containsKey(WowHeaders.REVEAL).assert().isFalse()
        val root = CallWires.decode(headers.getValue(WowHeaders.CALL))
        root.tenantId.assert().isEqualTo("t1")
        root.ownerId.assert().isNull()
        root.operator!!.id.assert().isEqualTo("service:$SERVICE")
    }

    @Test
    fun `a read of a hosted dataset in a target should send the target to a host in service mode`() {
        routed("analytics" to listOf("*")).of(admin, target).count(sales).assert().isEqualTo(3L)
        val root = CallWires.decode(only(analytics).headers.getValue(WowHeaders.CALL))
        root.tenantId.assert().isEqualTo("t1")
        root.request.assert().isEqualTo(RequestWire(crossScope = true, target = TargetWire("t2", "bob")))
    }

    @Test
    fun `a read of a hosted dataset in a target should send the target to a host in user mode`() {
        routed("analytics" to listOf("*"), hostMode = PeerMode.USER).of(admin, target).count(sales)
            .assert().isEqualTo(3L)
        ScopeHeader.parse(only(analyticsPublic).headers.getValue(WowHeaders.SCOPE)).assert().isEqualTo(target)
    }

    @Test
    fun `a revealing read of a hosted dataset should ask a host in service mode to reveal`() {
        routed("analytics" to listOf("*")).tenant("t1").revealed().count(sales).assert().isEqualTo(3L)
        only(analytics).headers[WowHeaders.REVEAL].assert().isEqualTo(WowHeaders.REVEAL_DISPLAY)
    }

    @Test
    fun `a revealing read of a hosted dataset should be refused for a host in user mode, before any request`() {
        val queries = routed("analytics" to listOf("*"), hostMode = PeerMode.USER).tenant("t1").revealed()
        assertThrows<IllegalStateException> { queries.count(sales) }.message.assert().contains("user mode")
        assertNoCalls()
    }

    @Test
    fun `trusted code should read datasets in process alone, though a peer hosts any`() {
        val queries = routed("analytics" to listOf("*"))
        queries.trusted().datasets<ObjectNode>(sales).assert().isSameAs(localRows)
        queries.tenant("t1").trusted().datasets<ObjectNode>(inbox).assert().isSameAs(localRows)
        assertNoCalls()
    }

    private companion object {
        const val SERVICE = "shop-service"
        const val AUTHORIZATION = "Authorization"
    }
}
