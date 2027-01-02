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

package me.ahoo.wow.kernel

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.SagaContext
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.api.subscribe.SubscriptionContext
import me.ahoo.wow.spi.subscription.FailureClass
import org.junit.jupiter.api.Test

/** Decision D149: the runtime-agnostic pieces a generated processor binding builds on. */
class ProcessorBindingTest {
    /** A command body with a value a log must not hold. */
    data class Pinned(val locker: String, val pin: String)

    private val order = AggregateType("shop", "order")
    private val cart = AggregateType("shop", "cart")
    private val event = eventWith()

    private fun eventWith(
        causation: Causation? = Causation("root", "shop.order/t/o-0@1"),
        headers: Map<String, String> = emptyMap(),
    ) = StateEvent(
        order.ref("t", "o-1"),
        3,
        "c-3",
        "r-3",
        "shop.order.Place",
        1L,
        listOf("placed"),
        CartState("o-1"),
        scope = Scope("alice", "space-a"),
        causation = causation,
        headers = headers,
        operator = Operator("alice", "t"),
    )

    @Test
    fun `a saga's handler of another context's stream should start where its service joins it unless it declares a start`() {
        // A service that joins later still gets what the other context published before; a handler added later does
        // not act on it again.
        val sourced = ProcessorBinding.saga<Any>("Stock", "onOrder", null, aggregates = ORDERS) { _, _ -> emptyList() }
        sourced.startIn("inventory").assert().isEqualTo(StartFrom.JOIN)
        ProcessorBinding.project<Any>("Board", "onOrder", null, aggregates = ORDERS) { _, _ -> }
            .startIn("inventory").assert().isEqualTo(StartFrom.BEGINNING)
        // Its own context's aggregates, named, are read from the log: a saga starts at its end.
        sourced.startIn("shop").assert().isEqualTo(StartFrom.END)
        val end = StartFrom.END
        val mail = ProcessorBinding.react<Any>("Mail", "on", null, startFrom = end, aggregates = ORDERS) { _, _ -> }
        mail.startIn("inventory").assert().isEqualTo(StartFrom.END)
    }

    @Test
    fun `a binding should be named processor dot function, of its kind, starting where its kind starts`() {
        val project = ProcessorBinding.project("View", "onEvent", CartState::class.java) { _, _ -> }
        project.name.assert().isEqualTo("View.onEvent")
        project.processor.assert().isEqualTo("View")
        project.function.assert().isEqualTo("onEvent")
        project.kind.assert().isEqualTo(FunctionKind.PROJECT)
        project.stateType.assert().isEqualTo(CartState::class.java)
        project.startFrom.assert().isNull()
        project.startIn("shop").assert().isEqualTo(StartFrom.BEGINNING)
        project.blocking.assert().isFalse()
        project.toString().assert().isEqualTo("ProcessorBinding(View.onEvent, PROJECT)")
        val react = ProcessorBinding.react<Any>("Mail", "send", null, blocking = true) { _, _ -> }
        react.kind.assert().isEqualTo(FunctionKind.REACT)
        react.startFrom.assert().isNull()
        react.startIn("shop").assert().isEqualTo(StartFrom.END)
        react.blocking.assert().isTrue()
        react.stateType.assert().isNull()
        val saga = ProcessorBinding.saga<Any>("Saga", "derive", null) { _, _ -> emptyList() }
        saga.kind.assert().isEqualTo(FunctionKind.SAGA)
        saga.startIn("shop").assert().isEqualTo(StartFrom.END)
        ProcessorBinding.saga<Any>("Saga", "replay", null, startFrom = StartFrom.BEGINNING) { _, _ -> emptyList() }
            .startIn("shop").assert().isEqualTo(StartFrom.BEGINNING)
        assertThrownBy<IllegalArgumentException> { ProcessorBinding.project<Any>(" ", "f", null) { _, _ -> } }
        assertThrownBy<IllegalArgumentException> { ProcessorBinding.project<Any>("p", " ", null) { _, _ -> } }
    }

    @Test
    fun `a binding should name the aggregates it reads, of one context, and whether its state is nullable`() {
        val local = ProcessorBinding.project("View", "onEvent", CartState::class.java) { _, _ -> }
        local.aggregates.assert().isEmpty()
        local.sourceContext.assert().isNull()
        local.isSourced("shop").assert().isFalse()
        local.nullableState.assert().isFalse()
        // StateEvent<*> takes any state, null included (decision D140).
        ProcessorBinding.react<Any>("Mail", "send", null) { _, _ -> }.nullableState.assert().isTrue()
        val sourced = ProcessorBinding.saga<CartState?>(
            "Saga",
            "onCart",
            CartState::class.java,
            aggregates = listOf("shop.cart"),
            nullableState = true,
        ) { _, _ -> emptyList() }
        sourced.sourceContext.assert().isEqualTo("shop")
        sourced.isSourced("shop").assert().isFalse()
        sourced.isSourced("ordering").assert().isTrue()
        sourced.nullableState.assert().isTrue()
        assertThrownBy<IllegalArgumentException> {
            ProcessorBinding.project<Any>("p", "f", null, aggregates = listOf("cart")) { _, _ -> }
        }
        assertThrownBy<IllegalArgumentException> {
            ProcessorBinding.project<Any>("p", "f", null, aggregates = listOf("shop.cart", "sales.order")) { _, _ -> }
        }
    }

    @Test
    fun `invoking a binding should call its handler with the context of its kind`(): Unit = runBlocking {
        val seen = mutableListOf<Any>()
        val derived = CommandRequest.to(cart.ref("t", "alice"), "x")
        val bindings = listOf(
            ProcessorBinding.project("View", "onEvent", CartState::class.java) { e, c ->
                seen += c
                seen += e.state.id
            },
            ProcessorBinding.react("Mail", "send", CartState::class.java) { _, c -> seen += c },
            ProcessorBinding.saga("Saga", "derive", CartState::class.java) { _, c ->
                seen += c
                listOf(derived)
            },
        )
        val codec = EventCodec()
        val results =
            bindings.map { it.invoke(event, contextOf(it.kind, event.ref.type.context, it.name, event, codec = codec)) }
        results.take(2).forEach { it.assert().isEmpty() }
        results[2].single().let {
            it.ref.assert().isEqualTo(cart.ref("t", "alice"))
            it.body.assert().isEqualTo("x")
        }
        (seen[0] as SubscriptionContext).executionId.assert().isEqualTo(
            ExecutionId(event.ref.type.context, "View.onEvent", event.ref, 3)
        )
        seen[1].assert().isEqualTo("o-1")
        (seen[2] as SubscriptionContext).executionId.subscription.assert().isEqualTo("Mail.send")
        (seen[3] as SagaContext).executionId.subscription.assert().isEqualTo("Saga.derive")
        assertThrownBy<IllegalArgumentException> {
            contextOf(FunctionKind.SYSTEM, event.ref.type.context, "snapshot", event, codec = codec)
        }
    }

    @Test
    fun `a retry whose reads answer in another order should derive each target's request again`() {
        val execution = ExecutionId(event.ref.type.context, "CartSaga.onOrderPlaced", event.ref, event.version)

        // The handler derives one command per target a read returns: the read answers in another order on the retry.
        fun derive(targets: List<String>) = ExecutionSagaContext(execution, event).let { context ->
            targets.associateWith { context.derive(CommandRequest.to(cart.ref("t", it), "restock")).requestId }
        }
        val first = derive(listOf("alice", "bob", "carol"))
        val retry = derive(listOf("carol", "alice", "bob"))
        // Each target is asked by its own request again, so the kernel answers each as its own duplicate.
        retry.assert().isEqualTo(first)
        first.values.distinct().assert().hasSize(3)
        // A retry that derives one target fewer keeps the others' requests.
        derive(listOf("bob", "carol")).assert().isEqualTo(first - "alice")
    }

    @Test
    fun `several commands of one type to one target should each take a key, two keys being two requests`() {
        val execution = ExecutionId(event.ref.type.context, "CartSaga.onOrderPlaced", event.ref, event.version)
        val alice = cart.ref("t", "alice")
        fun derive(vararg requests: CommandRequest<*>) =
            ExecutionSagaContext(execution, event).commandsOf(requests.toList()).map { it.requestId }
        // Two equal commands under two keys stay two, the same requests every time; one of a type to a target needs none.
        val keyed = arrayOf(
            CommandRequest.builder(alice, "add").requestId("line-1").build(),
            CommandRequest.builder(alice, "add").requestId("line-2").build(),
            CommandRequest.to(alice, 1),
            CommandRequest.builder("new").type(cart).requestId("cart-1").build(),
            CommandRequest.builder("new").type(cart).requestId("cart-2").build(),
        )
        val ids = derive(*keyed)
        ids.distinct().assert().hasSize(5)
        derive(*keyed.reversedArray()).assert().isEqualTo(ids.reversed())
        ids[1].assert().isEqualTo(ExecutionSagaContext.derivedId(execution, alice, String::class.java, "line-2"))
        ids[2].assert().isEqualTo(ExecutionSagaContext.derivedId(execution, alice, Int::class.javaObjectType))
        // Without keys their ids would hang on the order the handler builds them in (#6794): the saga's mistake.
        listOf(
            arrayOf(CommandRequest.to(alice, "add"), CommandRequest.to(alice, "add")),
            arrayOf(CommandRequest.to(alice, "add"), CommandRequest.builder(alice, "add").requestId("line-1").build()),
            arrayOf(CommandRequest.of("new", type = cart), CommandRequest.of("new", type = cart)),
        ).forEach { requests ->
            val failure = runCatching { derive(*requests) }.exceptionOrNull()
            failure.assert().isInstanceOf(Misuse.Argument::class.java)
            failure!!.message.assert().contains("CartSaga.onOrderPlaced", "java.lang.String", "requestId")
        }
    }

    @Test
    fun `a saga context should derive deterministic requests linked to the commit`() {
        val execution = ExecutionId(event.ref.type.context, "CartSaga.onOrderPlaced", event.ref, event.version)
        val first = ExecutionSagaContext(execution, event)
        val again = ExecutionSagaContext(execution, event)
        val commands = listOf(
            first.derive(CommandRequest.to(cart.ref("t", "alice"), "a")),
            first.derive(CommandRequest.to(cart.ref("t", "bob"), "x"))
        )
        val replayed = listOf(
            again.derive(CommandRequest.to(cart.ref("t", "alice"), "a")),
            again.derive(CommandRequest.to(cart.ref("t", "bob"), "x"))
        )
        commands.map { it.requestId }.assert().isEqualTo(replayed.map { it.requestId })
        commands.map { it.id }.distinct().assert().hasSize(2)
        commands.forEach {
            it.id.assert().isEqualTo(it.requestId)
            it.causation.assert().isEqualTo(Causation("root", "shop.order/t/o-1@3"))
            // The root command's operator, not the saga's (decision D163), and the commit's scope (decision D189).
            it.operator.assert().isEqualTo(Operator("alice", "t"))
            it.scope.assert().isEqualTo(Scope("alice", "space-a"))
        }
        val alice = cart.ref("t", "alice")
        commands[0].id.assert().isEqualTo(ExecutionSagaContext.derivedId(execution, alice, String::class.java))
        // A creation that leaves its id to the target's admission (decision D191), in the commit's tenant.
        val creation = first.derive(CommandRequest.of("new", type = cart))
        creation.ref.assert().isEqualTo(cart.unassigned("t"))
        creation.id.assert().isEqualTo(
            ExecutionSagaContext.derivedId(execution, cart.unassigned("t"), String::class.java)
        )
        ExecutionSagaContext.derivedId(
            ExecutionId(execution.context, execution.subscription, execution.ref, 4),
            alice,
            String::class.java
        ).assert().isNotEqualTo(commands[0].id)
        ExecutionSagaContext.derivedId(
            ExecutionId(execution.context, "Other.saga", execution.ref, execution.version),
            alice,
            String::class.java
        ).assert().isNotEqualTo(commands[0].id)
        assertThrownBy<IllegalArgumentException> {
            ExecutionSagaContext.derivedId(execution, alice, String::class.java, eventIndex = -1)
        }
        val another = ExecutionId(execution.context, execution.subscription, execution.ref, 2)
        assertThrownBy<IllegalArgumentException> { ExecutionSagaContext(another, event) }
        // A command a user sends directly is its own root: its derived commands' root is that command.
        val root = eventWith(causation = null)
        ExecutionSagaContext(
            execution,
            root
        ).derive(CommandRequest.to(cart.ref("t", "alice"), "x")).causation!!.correlationId
            .assert().isEqualTo("c-3")
    }

    @Test
    fun `a saga's command should inherit only the commit's request facts that propagate`() {
        val execution = ExecutionId(event.ref.type.context, "CartSaga.onOrderPlaced", event.ref, event.version)
        val requested = eventWith(
            headers = mapOf(
                RequestFacts.APP_ID to "console",
                RequestFacts.REMOTE_IP to "10.0.0.7",
                RequestFacts.USER_AGENT to "shop-app/1.0",
                "X-Trace" to "t-1",
            ),
        )
        ExecutionSagaContext(
            execution,
            requested
        ).derive(CommandRequest.to(cart.ref("t", "alice"), "x")).headers.assert()
            .isEqualTo(mapOf(RequestFacts.APP_ID to "console"))
        ExecutionSagaContext(
            execution,
            eventWith(headers = emptyMap())
        ).derive(CommandRequest.to(cart.ref("t", "alice"), "x"))
            .headers.assert().isEmpty()
    }

    @Test
    fun `what a saga returns should be read as the requests of the commands it derives`(): Unit = runBlocking {
        val request = CommandRequest.to(cart.ref("t", "alice"), "x")
        requestsOf(null).assert().isEmpty()
        requestsOf(Unit).assert().isEmpty()
        requestsOf(request).assert().containsExactly(request)
        requestsOf(listOf(request, request)).assert().containsExactly(request, request)
        requestsOf(setOf<CommandRequest<*>>()).assert().isEmpty()
        requestsOf(sequenceOf(request)).assert().containsExactly(request)
        requestsOf(flowOf(request, request)).assert().containsExactly(request, request)
        assertThrownBy<InvalidDerivedRequestException> { runBlocking { requestsOf("x") } }
            .hasMessageContaining("A saga derives command requests, not a java.lang.String.")
        assertThrownBy<InvalidDerivedRequestException> { runBlocking { requestsOf(listOf(request, 1)) } }
            .hasMessageContaining("A saga derives command requests, not a java.lang.Integer.")
        // A body returned in a request's place is named by its class, never its values (#7658).
        assertThrownBy<InvalidDerivedRequestException> { runBlocking { requestsOf(Pinned("l-1", "1234")) } }
            .hasMessage("A saga derives command requests, not a ${Pinned::class.java.name}.")
        assertThrownBy<InvalidDerivedRequestException> { runBlocking { requestsOf(listOf(request, null)) } }
            .hasMessage("A saga derives command requests, not null.")
        val command = Command("c", "r", cart.ref("t", "alice"), "x")
        val returned = assertThrownBy<InvalidDerivedRequestException> { runBlocking { requestsOf(command) } }
            .hasMessageContaining("return body.toCommandRequest(id)").actual()
        // A defect in the saga, which no retry changes: the aggregate parks at once.
        FailureClassification.DEFAULT.classify(returned, HandlerRetry(maxAttempts = 5))
            .assert().isEqualTo(FailureClass.UNRECOVERABLE)
    }

    @Test
    fun `a model provider should list no processors unless it declares some`() {
        val provider = object : ModelProvider {
            override val context: String = "shop"
            override val binding: Int = ModelProvider.BINDING
            override val fragment: String = "META-INF/wow/manifest/shop.json"

            override fun models(dependencies: Dependencies): List<AggregateModel<*>> = emptyList()
        }
        provider.processors(Dependencies.NONE).assert().isEmpty()
    }
}

private val ORDERS = listOf("shop.order")
