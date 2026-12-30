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

package me.ahoo.wow.analytics.catalog.server

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRetired
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.route.RouteRefusal
import me.ahoo.wow.client.NamedCommand
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.test.answeringCommandClient
import me.ahoo.wow.test.routeCall
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger
import java.util.UUID

/** The reference actions' rules apart from a node: what a row offers, and what the relay refuses or passes through. */
class DatasetReferenceActionsTest {
    private val caller = Caller.of(tenantId = "t1", subject = "mary")

    /** A call whose commands answer only the client of its caller: a relay that sends before it refuses fails. */
    private val call = routeCall(
        caller = caller,
        queries = mockk(),
        commands = mockk<CommandClient> { every { of(any()) } returns this },
        requestId = "r-1",
    )
    private val reference = DatasetReference("crm", "member")

    private fun state(
        status: DatasetStatus = DatasetStatus.PUBLISHED,
        current: Int = 1,
        stillServing: Boolean = false,
    ): DatasetState {
        val definition = DatasetDefinition(emptyList(), "i", emptyList())
        val artifact = DatasetArtifact(
            context = "shop",
            name = "invoices",
            version = 1,
            database = "wow_datasets",
            view = "ds_shop_invoices_v1",
            ddl = "",
            scope = DatasetScope(tenant = "tenant"),
            fields = listOf(DatasetField("member", reference = reference), DatasetField("total")),
            sources = emptyList(),
            sourceColumns = emptyList(),
        )
        return DatasetState().apply {
            onSourcing(DatasetDrafted("shop", "invoices", definition, emptyList()))
            if (current == 1) onSourcing(DatasetPublished(artifact, definition))
            when (status) {
                DatasetStatus.DRAFT, DatasetStatus.PUBLISHED -> Unit
                DatasetStatus.RETIRED -> onSourcing(DatasetRetired(1))
                DatasetStatus.NEEDS_REVISION -> onSourcing(
                    DatasetNeedsRevision(
                        problems = listOf(
                            "The source cannot be read: the access policy of crm.member decides its rows.",
                        ),
                        serving = stillServing,
                    ),
                )
            }
        }
    }

    private fun actions(
        dataset: DatasetState? = state(),
        manifest: suspend () -> Manifest = { MANIFEST },
        described: Set<String> = setOf("crm"),
        observer: Observer = Observer.NONE,
        read: DatasetRead = DatasetRead.Readable(),
    ) = DatasetReferenceActions(
        datasets = { dataset },
        reads = DatasetReads { _, _, _ -> read },
        manifests = { _, _ -> manifest() },
        described = { described },
        observer = observer,
    )

    /** The relay of a caller that is told [read] of the dataset: it fails if it reads the dataset or asks a peer. */
    private fun unread(read: suspend (String, Caller) -> DatasetRead) = DatasetReferenceActions(
        datasets = { error("The dataset is read.") },
        reads = DatasetReads { dataset, acting, _ -> read(dataset, acting) },
        manifests = { _, _ -> error("A peer is asked for its Manifest.") },
        described = { error("The peers are asked for.") },
    )

    private suspend fun DatasetReferenceActions.sendTo(field: String): CommandResult =
        sendReferenceAction(call, "shop.invoices", field, "m-1", "Bare", WowJson.mapper.createObjectNode())

    @Test
    fun `a caller that may not read the dataset is told what it is told of one that does not exist`() {
        val asked = mutableListOf<Pair<String, String?>>()
        val refused = unread { dataset, caller ->
            asked += dataset to caller.subject
            DatasetRead.Refused
        }
        runBlocking { refused.actionsOf("shop.invoices", caller) }.assert().isNull()
        val unknown = actions(dataset = null)
        val listed = listOf(refused, unknown).map { relay ->
            assertThrownBy<RouteRefusal> {
                runBlocking { relay.referenceActions(call, "shop.invoices") }
            }.actual()
        }
        val sent = listOf(refused, unknown).map { relay ->
            assertThrownBy<RouteRefusal> { runBlocking { relay.sendTo("member") } }.actual()
        }
        (listed + sent).map { it.code to it.message }.distinct().assert().containsExactly(
            ReferenceActionErrors.DATASET_NOT_SERVED to "No dataset shop.invoices is served.",
        )
        asked.distinct().assert().containsExactly("shop.invoices" to "mary")
    }

    @Test
    fun `a dataset whose queries are refused now answers the reason, and relays nothing`() {
        val unavailable = unread { _, _ -> DatasetRead.Unavailable("Its definition needs revision.") }
        val listed = assertThrownBy<WowProblemException> {
            runBlocking { unavailable.referenceActions(call, "shop.invoices") }
        }.actual()
        val sent = assertThrownBy<WowProblemException> { runBlocking { unavailable.sendTo("member") } }.actual()
        listOf(listed, sent).forEach { problem ->
            problem.code.assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
            problem.status.assert().isEqualTo(409)
            problem.message.assert().isEqualTo("Its definition needs revision.")
        }
    }

    @Test
    fun `a field whose value the caller may not see is no reference field to it`() {
        val denied = actions(read = DatasetRead.Readable(setOf("member")))
        runBlocking { denied.actionsOf("shop.invoices", caller) }!!.fields.assert().isEmpty()
        val hidden = assertThrownBy<RouteRefusal> { runBlocking { denied.sendTo("member") } }.actual()
        hidden.code.assert().isEqualTo(ReferenceActionErrors.NOT_A_REFERENCE)
        hidden.message.assert().isEqualTo("member is no reference field of shop.invoices.")
        // A field that is there for no one is refused in the same words.
        assertThrownBy<RouteRefusal> { runBlocking { denied.sendTo("nothing") } }.actual()
            .message.assert().isEqualTo("nothing is no reference field of shop.invoices.")
        // Another field denied takes nothing from this one.
        runBlocking { actions(read = DatasetRead.Readable(setOf("total"))).actionsOf("shop.invoices", caller) }!!
            .fields.single().commands.assert().isNotEmpty()
    }

    @Test
    fun `a check that fails is no answer - the relay fails with it`() {
        val failing = unread { _, _ -> throw IOException("The policy does not answer.") }
        assertThrownBy<IOException> { runBlocking { failing.referenceActions(call, "shop.invoices") } }
        assertThrownBy<IOException> { runBlocking { failing.sendTo("member") } }
    }

    @Test
    fun `a dataset not served, or retired, offers nothing`(): Unit = runBlocking {
        actions(dataset = null).actionsOf("shop.invoices", caller).assert().isNull()
        actions(dataset = DatasetState()).actionsOf("shop.invoices", caller).assert().isNull()
        actions(dataset = state(DatasetStatus.RETIRED)).actionsOf("shop.invoices", caller).assert().isNull()
        actions(dataset = state(DatasetStatus.DRAFT, current = 0)).actionsOf("shop.invoices", caller).assert().isNull()
        actions(dataset = state(DatasetStatus.NEEDS_REVISION, stillServing = false))
            .actionsOf("shop.invoices", caller).assert().isNull()
    }

    @Test
    fun `an unavailable NEEDS_REVISION dataset refuses reference actions and relays nothing, while a still-serving one serves`(): Unit =
        runBlocking {
            val suspended = state(DatasetStatus.NEEDS_REVISION, stillServing = false)
            suspended.serving().assert().isNull()
            val commands = mockk<CommandClient> {
                every { of(any()) } returns this
                coEvery { wait(any()) } returns mockk(relaxed = true)
            }
            val relayCall = routeCall(caller = caller, queries = mockk(), commands = commands, requestId = "r-1")
            val suspendedActions = actions(dataset = suspended)

            val listRefusal = assertThrownBy<RouteRefusal> {
                runBlocking { suspendedActions.referenceActions(relayCall, "shop.invoices") }
            }.actual()
            listRefusal.code.assert().isEqualTo(ReferenceActionErrors.DATASET_NOT_SERVED)

            val sendRefusal = assertThrownBy<RouteRefusal> {
                runBlocking {
                    suspendedActions.sendReferenceAction(
                        relayCall,
                        "shop.invoices",
                        "member",
                        "m-1",
                        "Bare",
                        WowJson.mapper.createObjectNode(),
                    )
                }
            }.actual()
            sendRefusal.code.assert().isEqualTo(ReferenceActionErrors.DATASET_NOT_SERVED)
            coVerify(exactly = 0) { commands.wait(any()) }

            val stillServing = state(DatasetStatus.NEEDS_REVISION, stillServing = true)
            stillServing.serving().assert().isNotNull()
            val servingActions = actions(dataset = stillServing)
            servingActions.referenceActions(relayCall, "shop.invoices").fields.single().commands.map { it.name }
                .assert().containsExactly("Bare", "Searched")
            servingActions.sendReferenceAction(
                relayCall,
                "shop.invoices",
                "member",
                "m-1",
                "Bare",
                WowJson.mapper.createObjectNode(),
            )
            coVerify(exactly = 1) { commands.wait(any()) }
        }

    @Test
    fun `a context not described, or whose Manifest cannot be read now, offers no commands`(): Unit = runBlocking {
        actions(described = emptySet()).actionsOf("shop.invoices", caller)!!.fields.single().commands.assert().isEmpty()
        actions(manifest = { throw IOException("down") }).actionsOf("shop.invoices", caller)!!
            .fields.single().commands.assert().isEmpty()
        actions(manifest = { manifest() }).actionsOf("shop.invoices", caller)!!
            .fields.single().commands.assert().isEmpty()
    }

    @Test
    fun `a Manifest that cannot be read is warned of without what the peer said`(): Unit = runBlocking {
        val marker = "SECRETTOKEN4711"
        val logger = LoggerFactory.getLogger(DatasetReferenceActions::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            listOf(
                IOException(marker) to "(java.io.IOException)",
                WowProblemException("wow.peer.unavailable", 503, RetryAdvice.NONE, null, marker) to
                    "(wow.peer.unavailable, HTTP 503)",
            ).forEach { (failure, reason) ->
                appender.list.clear()
                actions(manifest = { throw failure }).actionsOf("shop.invoices", caller)!!
                    .fields.single().commands.assert().isEmpty()
                val warning = appender.list.single()
                warning.formattedMessage.assert().contains("crm", reason).doesNotContain(marker)
                warning.throwableProxy.assert().isNull()
            }
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    @OptIn(InternalWowApi::class)
    fun `a Manifest that cannot be read during listing emits NodeStepFailed PEER_MANIFEST without the peer message`(): Unit =
        runBlocking {
            val seen = mutableListOf<NodeStepFailed>()
            val observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    if (event is NodeStepFailed) seen += event
                }
            }
            val problem = WowProblemException("wow.peer.unavailable", 503, RetryAdvice.NONE, null, "SECRET-PEER-BODY")
            actions(manifest = { throw problem }, observer = observer)
                .actionsOf("shop.invoices", caller)!!.fields.single().commands.assert().isEmpty()
            actions(manifest = { throw IOException("SECRET-IO") }, observer = observer)
                .actionsOf("shop.invoices", caller)!!.fields.single().commands.assert().isEmpty()
            seen.assert().containsExactly(
                NodeStepFailed(NodeStepFailed.Step.PEER_MANIFEST, "crm", WowProblemException::class.java.name),
                NodeStepFailed(NodeStepFailed.Step.PEER_MANIFEST, "crm", IOException::class.java.name),
            )
            seen.forEach { it.toString().assert().doesNotContain("SECRET") }
        }

    @Test
    fun `a Manifest read failure on send propagates the peer failure instead of 400 command unhandled`() {
        val commands = mockk<CommandClient> {
            every { of(any()) } returns this
            coEvery { wait(any()) } returns mockk(relaxed = true)
        }
        val peerUnavailable = WowProblemException("wow.peer.unavailable", 503, RetryAdvice.NONE, null, "Peer down.")
        val problem = assertThrownBy<WowProblemException> {
            runBlocking {
                actions(manifest = { throw peerUnavailable }).send(
                    "shop.invoices",
                    "member",
                    "m-1",
                    "Bare",
                    WowJson.mapper.createObjectNode(),
                    caller,
                    commands,
                )
            }
        }.actual()
        problem.assert().isSameAs(peerUnavailable)
        problem.status.assert().isEqualTo(503)
        problem.code.assert().isEqualTo("wow.peer.unavailable")

        assertThrownBy<IOException> {
            runBlocking {
                actions(manifest = { throw IOException("socket closed") }).send(
                    "shop.invoices",
                    "member",
                    "m-1",
                    "Bare",
                    WowJson.mapper.createObjectNode(),
                    caller,
                    commands,
                )
            }
        }
        coVerify(exactly = 0) { commands.wait(any()) }
    }

    @Test
    @OptIn(InternalWowApi::class)
    fun `only a flat body's scalars make a form`() {
        DatasetReferenceActions.inputsOf(MANIFEST, "#/\$defs/missing").assert().isNull()
        DatasetReferenceActions.inputsOf(MANIFEST, "#/\$defs/crm.Text").assert().isNull()
        DatasetReferenceActions.inputsOf(MANIFEST, "#/\$defs/crm.Bare").assert().isEmpty()
        DatasetReferenceActions.inputsOf(MANIFEST, "#/\$defs/crm.Untyped").assert().isNull()
        DatasetReferenceActions.inputsOf(MANIFEST, "#/\$defs/crm.Nested").assert().isNull()
        // Programmatically constructed Manifest holding a non-object property schema still returns null defensively.
        val oddDef = mapOf("type" to "object", "properties" to mapOf("a" to "not a schema"))
        DatasetReferenceActions.inputsOf(Manifest(defs = mapOf("crm.Odd" to oddDef)), "#/\$defs/crm.Odd")
            .assert().isNull()
        DatasetReferenceActions.inputsOf(MANIFEST, "#/\$defs/crm.Two").assert().isNull()
        DatasetReferenceActions.offered(MANIFEST, reference).map { it.first.name }
            .assert().containsExactly("Bare", "Searched")
    }

    /** The member of crm with a command a row offers and an internal one (`@InternalCommand`) of the same shape. */
    private val internalManifest = manifest(
        contexts = listOf(
            context(
                name = "crm",
                aggregates = listOf(
                    aggregate(
                        name = "member",
                        state = "#/\$defs/crm.State",
                        commands = listOf(
                            command(name = "Bare", schema = "#/\$defs/crm.Bare"),
                            command(name = "Confirm", schema = "#/\$defs/crm.Bare") + ("internal" to true),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf("crm.Bare" to mapOf("type" to "object")),
    )

    @Test
    fun `an internal command of the owning service is offered on no row`() {
        // Its public port answers it 404; the relay reaches its internal port, which serves it (#6925).
        internalManifest.contexts.single().aggregates.single().commands.single { it.name == "Confirm" }.internal
            .assert().isTrue()
        DatasetReferenceActions.offered(internalManifest, reference).map { it.first.name }
            .assert().containsExactly("Bare")
    }

    @Test
    fun `an internal command of the owning service is refused at the relay, which sends it nowhere`() {
        val commands = mockk<CommandClient> {
            every { of(any()) } returns this
            coEvery { wait(any()) } returns mockk(relaxed = true)
        }
        val refusal = assertThrownBy<RouteRefusal> {
            runBlocking {
                actions(manifest = { internalManifest }).send(
                    "shop.invoices",
                    "member",
                    "m-1",
                    "Confirm",
                    WowJson.mapper.createObjectNode(),
                    caller,
                    commands,
                )
            }
        }.actual()
        refusal.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
        refusal.message.assert().isEqualTo("Confirm is an internal command of crm.member: no row relays it.")
        // A Manifest that declares no such aggregate relays nothing either, internal or not.
        val undeclared = assertThrownBy<RouteRefusal> {
            runBlocking {
                actions(manifest = { manifest() })
                    .send("shop.invoices", "member", "m-1", "Bare", WowJson.mapper.createObjectNode(), caller, commands)
            }
        }.actual()
        undeclared.message.assert().isEqualTo("Bare is no action the rows offer on crm.member.")
        coVerify(exactly = 0) { commands.wait(any()) }
    }

    @Test
    fun `a read-only property, which the service computes, is no input, whatever its shape`() {
        DatasetReferenceActions.inputsOf(MANIFEST, "#/\$defs/crm.Searched").assert()
            .containsExactly(CommandInput("code", "string", required = true, nullable = false))
    }

    @Test
    fun `each input keeps the JSON Schema format that tells an exact number apart`() {
        val priced = manifest(
            contexts = listOf(
                context(
                    name = "crm",
                    aggregates = listOf(
                        aggregate(
                            name = "member",
                            state = "#/\$defs/crm.State",
                            commands = listOf(command(name = "Reprice", schema = "#/\$defs/crm.Reprice")),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "crm.Reprice" to mapOf(
                    "type" to "object",
                    "required" to listOf("price", "limit"),
                    "properties" to mapOf(
                        "price" to mapOf("type" to "number", "format" to "decimal"),
                        "limit" to mapOf("type" to "integer", "format" to "int64"),
                        "sequence" to mapOf("type" to listOf("integer", "null"), "format" to "bigint"),
                        "days" to mapOf("type" to "integer", "format" to "int32"),
                        "weight" to mapOf("type" to "number"),
                    ),
                ),
            ),
        )
        DatasetReferenceActions.inputsOf(priced, "#/\$defs/crm.Reprice").assert().containsExactly(
            CommandInput("price", "number", required = true, nullable = false, format = "decimal"),
            CommandInput("limit", "integer", required = true, nullable = false, format = "int64"),
            CommandInput("sequence", "integer", required = false, nullable = true, format = "bigint"),
            CommandInput("days", "integer", required = false, nullable = false, format = "int32"),
            CommandInput("weight", "number", required = false, nullable = false, format = null),
        )
    }

    private data class ExactPriceCommand(
        val price: BigDecimal,
        val limit: Long,
        val sequence: BigInteger,
        val ordinary: BigDecimal,
    )

    @Test
    fun `the relay keeps exact decimals and 64-bit integers past double precision in the command body`(): Unit =
        runBlocking {
            var received: ExactPriceCommand? = null
            val member = answeringCommandClient { sent ->
                val node = (sent.request.command as NamedCommand).body as ObjectNode
                received = WowJson.mapper.treeToValue(node, ExactPriceCommand::class.java)
                sent.committed()
            }
            val relayCall = routeCall(caller = caller, queries = mockk(), commands = member, requestId = "r-exact")
            val body = WowJson.mapper.readTree(
                """{"price":9999999999999999.99,"limit":9007199254740993,"sequence":123456789012345678901234567890,"ordinary":10.25}""",
            ) as ObjectNode
            actions().sendReferenceAction(relayCall, "shop.invoices", "member", "m-1", "Bare", body)
            received.assert().isEqualTo(
                ExactPriceCommand(
                    price = BigDecimal("9999999999999999.99"),
                    limit = 9007199254740993L,
                    sequence = BigInteger("123456789012345678901234567890"),
                    ordinary = BigDecimal("10.25"),
                ),
            )
        }

    @Test
    fun `a rejection's status is the peer's, the framework's or a domain rejection's`() {
        val manifest = manifest(
            errors = listOf(error("crm.top", 409)),
            contexts = listOf(context("crm", errors = listOf(error("crm.member.gone", 410)))),
        )
        DatasetReferenceActions.statusOf(manifest, "crm.top").assert().isEqualTo(409)
        DatasetReferenceActions.statusOf(manifest, "crm.member.gone").assert().isEqualTo(410)
        DatasetReferenceActions.statusOf(manifest, FrameworkCodes.AUTH_FORBIDDEN).assert().isEqualTo(403)
        DatasetReferenceActions.statusOf(manifest, "crm.member.suspended")
            .assert().isEqualTo(FrameworkErrors.DOMAIN_REJECTION_STATUS)
    }

    @Test
    fun `a technical failure of the owning service passes through in its code`() {
        val commands = mockk<CommandClient> {
            every { of(any()) } returns this
            coEvery { wait(any()) } throws
                WowProblemException("wow.command.busy", 503, RetryAdvice.NONE, null, "Busy.")
        }
        val refusal = assertThrownBy<WowProblemException> {
            runBlocking {
                actions().send(
                    "shop.invoices",
                    "member",
                    "m-1",
                    "Bare",
                    WowJson.mapper.createObjectNode(),
                    caller,
                    commands
                )
            }
        }.actual()
        refusal.status.assert().isEqualTo(503)
        refusal.code.assert().isEqualTo("wow.command.busy")
    }

    @Test
    fun `a context not described relays nothing`() {
        val refusal = assertThrownBy<RouteRefusal> {
            runBlocking {
                actions(described = emptySet())
                    .send("shop.invoices", "member", "m-1", "Bare", WowJson.mapper.createObjectNode(), caller, mockk())
            }
        }.actual()
        refusal.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
    }

    @Test
    fun `a dataset not served, or a field that refers to nothing, is refused by its code`() {
        val notServed = assertThrownBy<RouteRefusal> {
            runBlocking { actions(dataset = null).referenceActions(call, "shop.invoices") }
        }.actual()
        notServed.code.assert().isEqualTo(ReferenceActionErrors.DATASET_NOT_SERVED)
        val notAReference = assertThrownBy<RouteRefusal> {
            runBlocking {
                actions().sendReferenceAction(
                    call,
                    "shop.invoices",
                    "total",
                    "m-1",
                    "Bare",
                    WowJson.mapper.createObjectNode()
                )
            }
        }.actual()
        notAReference.code.assert().isEqualTo(ReferenceActionErrors.NOT_A_REFERENCE)
    }

    @Test
    fun `a rejection of the owning service passes through in its code, with the status that service answers`() {
        val rejected = mockk<CommandResult>(relaxed = true) {
            every { status } returns CommandResult.Status.REJECTED
            every { error } returns mockk<ErrorInfo> {
                every { code } returns "crm.member.gone"
                every { message } returns "Gone."
            }
        }
        val commands = mockk<CommandClient> {
            every { of(any()) } returns this
            coEvery { wait(any()) } throws CommandRejectedException(rejected)
        }
        val passed = assertThrownBy<WowProblemException> {
            runBlocking {
                actions().send(
                    "shop.invoices",
                    "member",
                    "m-1",
                    "Bare",
                    WowJson.mapper.createObjectNode(),
                    caller,
                    commands
                )
            }
        }.actual()
        passed.status.assert().isEqualTo(FrameworkErrors.DOMAIN_REJECTION_STATUS)
        passed.code.assert().isEqualTo("crm.member.gone")
        passed.message.assert().isEqualTo("Gone.")
        passed.result.assert().isSameAs(rejected)
    }

    /**
     * #8973: a row action whose answer was lost, sent again with its request id after another request set the price,
     * is the repeat it is: the price stays the later request's.
     */
    @Test
    fun `a row action sent again with its request id is not decided again`(): Unit = runBlocking {
        // The owning service's aggregate as the relay reaches it: a price each command sets, each request id answered
        // once (the aggregate's request-id rule), a repeat with the first commit.
        var price: Int? = null
        val taken = mutableMapOf<String, CommandResult>()
        val member = answeringCommandClient { sent ->
            taken.getOrPut(sent.requestId ?: UUID.randomUUID().toString()) {
                price = ((sent.request.command as NamedCommand).body as ObjectNode)["price"].asInt()
                sent.committed()
            }
        }
        val actions = actions()
        fun call(requestId: String) =
            routeCall(caller = caller, queries = mockk(), commands = member, requestId = requestId)
        fun price(value: Int) = WowJson.mapper.createObjectNode().put("price", value)
        val first = actions.sendReferenceAction(call("R"), "shop.invoices", "member", "m-1", "Bare", price(10))
        actions.sendReferenceAction(call("S"), "shop.invoices", "member", "m-1", "Bare", price(20))
        price.assert().isEqualTo(20)
        actions.sendReferenceAction(call("R"), "shop.invoices", "member", "m-1", "Bare", price(10))
            .assert().isSameAs(first)
        price.assert().isEqualTo(20)
        taken.size.assert().isEqualTo(2)
    }

    /**
     * Two commands sent by name to one aggregate share their class, [NamedCommand]: they are told apart by their names,
     * not by their order, so a call retried with them in the other order has each answered with its own first commit.
     */
    @Test
    fun `two named commands to one row, swapped on the retry, are each answered with their own commit`(): Unit =
        runBlocking {
            val taken = mutableMapOf<String, Pair<String, CommandResult>>()
            val member = answeringCommandClient { sent ->
                val name = (sent.request.command as NamedCommand).name
                taken.getOrPut(sent.requestId ?: UUID.randomUUID().toString()) { name to sent.committed() }.second
            }
            val actions = actions()
            val body = WowJson.mapper.createObjectNode().put("code", "c-1")
            suspend fun relay(call: RouteCall, command: String) =
                actions.send("shop.invoices", "member", "m-1", command, body, call.caller, call.commands)
            val first = routeCall(caller = caller, queries = mockk(), commands = member, requestId = "R")
            val bare = relay(first, "Bare")
            val searched = relay(first, "Searched")
            val again = routeCall(caller = caller, queries = mockk(), commands = member, requestId = "R")
            relay(again, "Searched").assert().isSameAs(searched)
            relay(again, "Bare").assert().isSameAs(bare)
            taken.values.map { it.first }.assert().containsExactlyInAnyOrder("Bare", "Searched")
        }

    private companion object {
        val MANIFEST = manifest(
            contexts = listOf(
                context(
                    name = "crm",
                    aggregates = listOf(
                        aggregate(
                            name = "member",
                            state = "#/\$defs/crm.State",
                            commands = listOf(
                                command(name = "Bare", schema = "#/\$defs/crm.Bare"),
                                command(name = "Text", schema = "#/\$defs/crm.Text"),
                                command(name = "Untyped", schema = "#/\$defs/crm.Untyped"),
                                command(name = "Nested", schema = "#/\$defs/crm.Nested"),
                                command(name = "Two", schema = "#/\$defs/crm.Two"),
                                command(name = "Searched", schema = "#/\$defs/crm.Searched"),
                                command(name = "Mounted", schema = "#/\$defs/crm.Bare", mounted = true),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "crm.Bare" to mapOf("type" to "object"),
                "crm.Text" to mapOf("type" to "string"),
                "crm.Untyped" to mapOf("type" to "object", "properties" to mapOf("a" to mapOf("format" to "x"))),
                "crm.Nested" to mapOf("type" to "object", "properties" to mapOf("a" to mapOf("type" to "object"))),
                // A computed scalar and a computed list: neither is an input, nor makes the body other than flat.
                "crm.Searched" to mapOf(
                    "type" to "object",
                    "required" to listOf("code", "searchCode", "keys"),
                    "properties" to mapOf(
                        "code" to mapOf("type" to "string"),
                        "searchCode" to mapOf("type" to "string", "readOnly" to true),
                        "keys" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "readOnly" to true),
                    ),
                ),
                "crm.Two" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("a" to mapOf("type" to listOf("string", "integer"))),
                ),
            ),
        )
    }
}
