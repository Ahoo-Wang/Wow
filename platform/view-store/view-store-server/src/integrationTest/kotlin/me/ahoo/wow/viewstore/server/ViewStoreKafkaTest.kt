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

package me.ahoo.wow.viewstore.server

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kafka.KafkaOptions
import me.ahoo.wow.kafka.KafkaPartitionedSource
import me.ahoo.wow.kafka.KafkaTopicProducer
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.command.CommandSender
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.transport.OffsetGapPolicy
import me.ahoo.wow.spi.transport.ReadPosition
import me.ahoo.wow.spi.transport.SourceMessage
import me.ahoo.wow.tck.containers.WowContainers
import me.ahoo.wow.test.server.eventually
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.api.view.CreateView
import me.ahoo.wow.viewstore.api.view.RenameView
import me.ahoo.wow.viewstore.api.view.ShareView
import me.ahoo.wow.viewstore.api.wording.ClearDatasetWording
import me.ahoo.wow.viewstore.domain.ViewStoreRejections
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * The view store in its `kafka` profile, on a broker in a container, as another context reaches it through
 * `wow.view-store.commands`, which the view store's command intake executes:
 *
 * - a command that context's saga derives from one of its commits runs for the commit's owner and in its application,
 *   and a rejection comes back to the saga as a receipt on the saga context's own `wow.<context>.receipts`;
 * - a caller's request that context's service relays is decided by the view store's authorizer, by the roles the
 *   relaying service vouches for (#7739).
 */
// Writes the commands to the view store's topic, and reads their receipts, as another context's node does.
@OptIn(InternalWowApi::class, WowSpi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ViewStoreKafkaTest {
    private val kafka = WowContainers.kafka

    init {
        // The other context owns its receipts topic, which its own node creates.
        Admin.create(mapOf<String, Any>(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers)).use {
            it.createTopics(listOf(NewTopic(RECEIPTS, 1, 1))).all().get()
        }
    }

    private val store = startViewStore(
        "wow.kafka.bootstrap-servers" to kafka.bootstrapServers,
        "wow.log.partitions" to 2,
        // A development profile beside it, so that the test reads the views back as their owner over HTTP.
        profiles = listOf("kafka", "dev"),
    )

    private val options = KafkaOptions(kafka.bootstrapServers)
    private val producer = KafkaTopicProducer.create(options)
    private val source = KafkaPartitionedSource.create(options, OffsetGapPolicy.FAIL)

    /**
     * The command sender of the other context's node, which names the view store's commands from its contract: the
     * view store's api jar there, the view store's own Manifest here.
     */
    private val sender = CommandSender(
        ContractDirectory.of(store.server.bean<Manifest>()),
        SourceTopics.of(source, producer = producer),
    )

    @AfterAll
    fun close() {
        store.close()
        producer.close()
        source.close()
    }

    @Test
    fun `a command another context's saga sends should be executed for its commit's owner, in its application`() {
        val definition = "orders-${UUID.randomUUID()}"
        val derived = derived(definition, mapOf(RequestFacts.APP_ID to Who.APP))

        derived.send()

        eventually("the view the derived command creates") { views(ALICE, definition).isNotEmpty() }
        val view = views(ALICE, definition).single()
        view["aggregateId"].asString().assert().isEqualTo(derived.command.ref.id)
        view["ownerId"].asString().assert().isEqualTo(ALICE_ID)
        view["state"]["title"].asString().assert().isEqualTo("Late orders")
        views(ALICE.inApp("other-console"), definition).assert().isEmpty()
        views(Who.user("bob"), definition).assert().isEmpty()
    }

    @Test
    fun `a command the view store rejects should come back to the saga as its receipt`() {
        val definition = "orders-${UUID.randomUUID()}"
        // Derived from a commit that carried no application: the view store keeps nothing outside one.
        val derived = derived(definition, headers = emptyMap())

        derived.send()

        val receipt = receiptOf(derived.command.id)
        receipt.kind.assert().isEqualTo(EnvelopeKind.COMMAND_RECEIPT)
        receipt.payload["error"]["code"].asString().assert().isEqualTo(ViewStoreRejections.APP_REQUIRED)
        receipt.payload["executionId"].let { execution ->
            execution["context"].asString().assert().isEqualTo(OTHER_CONTEXT)
            execution["subscription"].asString().assert().isEqualTo(SAGA)
            execution["ref"]["id"].asString().assert().isEqualTo(derived.replyTo.ref.id)
            execution["version"].asInt().assert().isEqualTo(derived.replyTo.version)
        }
        views(ALICE, definition).assert().isEmpty()
    }

    @Test
    fun `a caller's request another service relays should be decided by the view store's authorizer`() {
        val definition = "orders-${UUID.randomUUID()}"
        val id = store.post(
            "/view-store/view/create-view",
            """{"definitionId":"$definition","title":"Bob's","config":$RECORD_JSON}""",
            Who.user(BOB_ID),
        ).assertOk().id
        val view = AggregateType(ViewStoreContext.NAME, "view").ref(Caller.DEFAULT_TENANT, id)

        // Sharing publishes the view to the tenant: it takes the shared writer's role, which the relaying service
        // does not vouch for here.
        val refused = relayed(view, roles = emptyList())
        receiptOf(refused).payload["error"]["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        views(Who.user("carol").shared, definition).assert().isEmpty()

        relayed(view, roles = listOf(ViewStoreRoles.SHARED_WRITER))
        eventually("the view the relayed request shares") { views(Who.user("carol").shared, definition).isNotEmpty() }
    }

    @Test
    fun `a relayed request from another application should come back as one for a missing id`() {
        val definition = "orders-${UUID.randomUUID()}"
        val bob = Who.user(BOB_ID, null, ViewStoreRoles.SHARED_WRITER)
        val viewId = store.post(
            "/view-store/view/create-view",
            """{"definitionId":"$definition","title":"Bob's","config":$RECORD_JSON}""",
            bob,
        ).assertOk().id
        val wordingId = store.post(
            "/view-store/dataset_wording/set-dataset-wording",
            """{"dataset":"$definition","title":"Orders"}""",
            bob,
        ).assertOk().id
        val view = AggregateType(ViewStoreContext.NAME, "view").ref(Caller.DEFAULT_TENANT, viewId)
        val wording = AggregateType(ViewStoreContext.NAME, "dataset_wording").ref(Caller.DEFAULT_TENANT, wordingId)

        for ((ref, body) in listOf(view to RenameView("Taken"), wording to ClearDatasetWording(definition))) {
            val missing = ref.type.ref(ref.tenantId, "missing-${UUID.randomUUID()}")
            val refused = errorOf(relayed(ref, SHARED_WRITER, body, OTHER_APP), ref)
            refused["code"].asString().assert().describedAs("${ref.type}").isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
            refused.assert().describedAs("${ref.type}")
                .isEqualTo(errorOf(relayed(missing, SHARED_WRITER, body, OTHER_APP), missing))
        }
        views(bob, definition).single()["state"]["title"].asString().assert().isEqualTo("Bob's")
    }

    /** A command the saga [SAGA] of [OTHER_CONTEXT] derived, with where its receipt goes. */
    private inner class Derived(val command: Command<CreateView>, val replyTo: ReplyTo) {
        /** Sends it as the saga's node does, for the commit's tenant. */
        fun send() = runBlocking { sender.send(command, replyTo = replyTo, actingTenant = Caller.DEFAULT_TENANT) }
    }

    /**
     * `CreateView` of [definition], as the saga derives it from alice's commit: her scope and operator, the request
     * facts that propagate ([headers]), the commit's causation, and the reply to the saga.
     */
    private fun derived(definition: String, headers: Map<String, String>): Derived {
        val ref = AggregateType(ViewStoreContext.NAME, "view").ref(Caller.DEFAULT_TENANT, UUID.randomUUID().toString())
        val commit = AggregateType(OTHER_CONTEXT, "order").ref(Caller.DEFAULT_TENANT, "o-${UUID.randomUUID()}")
        val id = UUID.randomUUID().toString()
        val command = Command(
            id = id,
            requestId = id,
            ref = ref,
            body = CreateView(definition, "Late orders", RECORD_MAP),
            scope = Scope(ownerId = ALICE_ID),
            headers = headers,
            causation = Causation(correlationId = commit.id, causationId = UUID.randomUUID().toString()),
            operator = Operator.of(ALICE_ID, Caller.DEFAULT_TENANT),
        )
        return Derived(command, ReplyTo(OTHER_CONTEXT, SAGA, commit, 1, partition = 0))
    }

    /**
     * Bob's request in the application [app] to do [body], sharing it unless given, to the aggregate [ref], with the
     * [roles] the relaying service vouches for, written as that service's node relays a caller's request; the id of its
     * command. The relay waits for its outcome over the internal port; a reply to [OTHER_CONTEXT] stands in for that
     * wait here, so the test reads a refusal.
     */
    private fun relayed(
        ref: AggregateRef,
        roles: List<String>,
        body: Any = ShareView,
        app: String = Who.APP,
    ): String {
        val bob = Caller.of(
            scope = Scope(BOB_ID),
            subject = BOB_ID,
            attributes = mapOf(Caller.APP to listOf(app)),
            roles = roles,
        )
        val id = UUID.randomUUID().toString()
        val command = Command(
            id = id,
            requestId = id,
            ref = ref,
            body = body,
            scope = bob.scope,
            headers = mapOf(RequestFacts.APP_ID to app),
            operator = bob.toOperator(),
            caller = bob,
        )
        val wire = ClusterCodec.wire(
            "${ref.type}.${body.javaClass.simpleName}",
            command,
            ReplyTo(OTHER_CONTEXT, "relay", ref, 1, partition = 0),
            actingTenant = Caller.DEFAULT_TENANT,
            relayed = true,
        )
        runBlocking { sender.send(wire) }
        return id
    }

    /** The receipt of the command [id] on the other context's topic, once it is there. */
    private fun receiptOf(id: String): Envelope {
        var receipt: Envelope? = null
        eventually("the receipt of $id") {
            receipt = receipts().firstOrNull { it.id == id }
            receipt != null
        }
        return checkNotNull(receipt)
    }

    /** The error of the receipt of the command [id], sent to [ref], with the id of [ref] taken out. */
    private fun errorOf(id: String, ref: AggregateRef): JsonNode {
        val error = receiptOf(id).payload["error"].deepCopy() as ObjectNode
        return error.put("message", error["message"].asString().replace(ref.id, "<id>"))
    }

    private fun receipts(): List<Envelope> = runBlocking {
        val end = source.offsets(RECEIPTS, 0).end
        source.read(RECEIPTS, 0, ReadPosition.First(0L), end).toList()
            .filterIsInstance<SourceMessage>()
            .map { EnvelopeCodec.decode(it.value) }
    }

    /** The views of [definition] [who] lists. */
    private fun views(who: Who, definition: String) = store.post(
        "/view-store/view/snapshot/query",
        """{"kind":"list","filter":{"op":"eq","field":"state.definitionId","value":"$definition"}}""",
        who,
    ).assertOk().json["list"].values().toList()

    private companion object {
        const val ALICE_ID = "alice"
        const val BOB_ID = "bob"
        const val OTHER_APP = "other-console"
        val ALICE = Who.user(ALICE_ID)
        val SHARED_WRITER = listOf(ViewStoreRoles.SHARED_WRITER)

        /** The context that sends the view store commands, and its saga. */
        const val OTHER_CONTEXT = "orders"
        const val SAGA = "OrderViews.onLate"
        const val RECEIPTS = "wow.$OTHER_CONTEXT.receipts"
        const val RECORD_JSON =
            """{"kind":"record","filter":{"op":"and","children":[]},"sort":[],"table":{"columns":[{"field":"id"}]},"card":{"title":"id","fields":[]}}"""
        val RECORD_MAP: Map<String, Any?> = mapOf(
            "kind" to "record",
            "filter" to mapOf("op" to "and", "children" to emptyList<Any>()),
            "sort" to emptyList<Any>(),
            "table" to mapOf("columns" to listOf(mapOf("field" to "id"))),
            "card" to mapOf("title" to "id", "fields" to emptyList<Any>()),
        )
    }
}
