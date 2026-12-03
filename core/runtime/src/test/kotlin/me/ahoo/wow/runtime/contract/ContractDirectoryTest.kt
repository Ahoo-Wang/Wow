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

package me.ahoo.wow.runtime.contract

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ContractException
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.ServiceBuild
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.contract.ContractDirectory.Reading
import me.ahoo.wow.runtime.contract.ContractFixtures.shop
import me.ahoo.wow.runtime.contract.ContractFixtures.subscription
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitChain
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ContractDirectoryTest {
    private val directory = ContractDirectory(shop(), ContractFixtures.peers)

    @Test
    fun `of should be the directory of the service's own Manifest alone`() {
        val local = Manifest(service = ServiceInfo("shop-service"), contexts = listOf(ContextManifest("shop")))
        val alone = ContractDirectory.of(local)
        alone.local.assert().isSameAs(local)
        alone.peers.assert().isEmpty()
        alone.contextOf("shop").assert().isNotNull()
        alone.contextOf("payment").assert().isNull()
    }

    private fun problems(manifest: Manifest): List<String> =
        assertThrows<ContractException> { ContractDirectory(manifest, ContractFixtures.peers) }.problems

    @Test
    fun `the contract of a context the service serves should name this service when it names one`() {
        val local = Manifest(service = ServiceInfo("shop-service"), contexts = listOf(ContextManifest("shop")))
        fun contract(service: String?, vararg contexts: String) = ManifestFragment(
            "shop-api.jar",
            Manifest(service = service?.let { ServiceInfo(it) }, contexts = contexts.map { ContextManifest(it) }),
        )
        ContractDirectory.requireHosted(local, listOf(contract("shop-service", "shop"), contract(null, "shop")))
        // Another service's contract, or a contract of no served context, is not this service's to match.
        ContractDirectory.requireHosted(local, listOf(contract("sales-service", "sales")))
        val failure = assertThrows<WowConfigurationException> {
            ContractDirectory.requireHosted(local, listOf(contract("eshop-shop-service", "shop", "sales")))
        }
        failure.key.assert().isEqualTo("wow.service")
        failure.message.assert().contains(
            "The contract of [shop] (shop-api.jar) says the service eshop-shop-service hosts them",
            "this service is shop-service (wow.service)",
            "Set wow.service: eshop-shop-service",
        )
        // The property that gave the name is the one the failure names.
        val named = assertThrows<WowConfigurationException> {
            ContractDirectory.requireHosted(
                local,
                listOf(contract("eshop-shop-service", "shop")),
                "spring.application.name",
            )
        }
        named.key.assert().isEqualTo("spring.application.name")
        named.fix.assert().startsWith("Set spring.application.name: eshop-shop-service,")
    }

    @Test
    fun `a build of a context the service serves should name this service`() {
        val local = Manifest(service = ServiceInfo("bank"), contexts = listOf(ContextManifest("bank")))
        fun build(service: String, vararg contexts: String) = ServiceBuild(service, contexts.toList(), "$service.jar")
        ContractDirectory.requireBuilt(local, listOf(build("bank", "bank"), build("ledger-service", "ledger")), KEY)
        ContractDirectory.requireBuilt(local, emptyList(), KEY)
        // No service, nothing to compare: a Manifest the node did not assemble.
        ContractDirectory.requireBuilt(Manifest(contexts = local.contexts), listOf(build("bank-service", "bank")), KEY)
        val failure = assertThrows<WowConfigurationException> {
            ContractDirectory.requireBuilt(local, listOf(build("bank-service", "bank", "audit")), KEY)
        }
        failure.key.assert().isEqualTo(KEY)
        failure.value.assert().isEqualTo("bank")
        failure.reason.assert().isEqualTo(
            "The service runs as bank (spring.application.name), but its build names it bank-service " +
                "(bank-service.jar): peers, its chart and its baseline know it by the name its build gives it.",
        )
        failure.fix.assert()
            .isEqualTo(
                "Set spring.application.name: bank-service, or name the service bank in its build (wow { service }).",
            )
    }

    @Test
    fun `contexts should resolve to their contracts`() {
        directory.isLocal("shop").assert().isTrue()
        directory.isLocal("inventory").assert().isFalse()
        directory.isLocal("unknown").assert().isFalse()
        directory.contextOf("inventory")!!.aggregates.map { it.name }.assert().containsExactly("stock", "bin", "ledger")
        directory.aggregateOf(AggregateType("inventory", "stock"))!!.commands.size.assert().isEqualTo(2)
        directory.aggregateOf(AggregateType("inventory", "missing")).assert().isNull()
        directory.aggregateOf(AggregateType("missing", "stock")).assert().isNull()
    }

    @Test
    fun `an aggregate's published stream should give its topic and whether it carries the state`() {
        directory.publishedOf(AggregateType("inventory", "stock"))
            .assert().isEqualTo(PublishedManifest("stock", "wow.inventory.stock.state", true))
        directory.publishedOf(AggregateType("inventory", "bin"))
            .assert().isEqualTo(PublishedManifest("bin", "inventory-bins", false))
        directory.publishedOf(AggregateType("inventory", "ledger")).assert().isNull()
        directory.publishedOf(AggregateType("shop", "cart"))?.topic.assert().isEqualTo("wow.shop.cart.state")
    }

    @Test
    fun `a command's schema reference should resolve to its type name and back`() {
        directory.commandTypeOf(Manifest.schemaRef("sample.inventory.ReserveStock"))
            .assert().isEqualTo("inventory.stock.ReserveStock")
        directory.commandTypeOf(Manifest.schemaRef("sample.shop.AddItem")).assert().isEqualTo("shop.cart.AddItem")
        directory.commandTypeOf("payment.payment.Pay").assert().isEqualTo("payment.payment.Pay")
        directory.commandTypeOf("payment.payment.Refund").assert().isNull()
        directory.commandTypeOf(Manifest.schemaRef("sample.Unknown")).assert().isNull()
        directory.schemaOf("inventory.stock.ReserveStock")
            .assert().isEqualTo(Manifest.schemaRef("sample.inventory.ReserveStock"))
        directory.schemaOf("inventory.stock.Unknown").assert().isNull()
    }

    @Test
    fun `a command's schema should give the aggregate types that decide it, mounted ones left out`() {
        // Decision D234 ⑤: where a saga sends a command whose ref it leaves out.
        directory.aggregatesOf(Manifest.schemaRef("sample.inventory.ReserveStock"))
            .assert().containsExactly(AggregateType("inventory", "stock"))
        directory.aggregatesOf(
            Manifest.schemaRef("sample.shop.AddItem")
        ).assert().containsExactly(AggregateType("shop", "cart"))
        directory.aggregatesOf(Manifest.schemaRef("sample.Unknown")).assert().isEmpty()
        val note = Manifest.schemaRef("sample.Note")
        val shared = ContractDirectory(
            shop(
                contexts = listOf(
                    ContextManifest(
                        "billing",
                        aggregates = listOf("ledger", "invoice", "archive").map { name ->
                            AggregateManifest(
                                name,
                                state = StateManifest(Manifest.schemaRef("sample.billing.State")),
                                commands = listOf(CommandManifest("Note", schema = note, mounted = name == "archive")),
                            )
                        },
                    ),
                ),
            ),
            ContractFixtures.peers,
        )
        shared.aggregatesOf(
            note
        ).assert().containsExactly(AggregateType("billing", "ledger"), AggregateType("billing", "invoice"))
    }

    @Test
    fun `subscriptions should resolve by context and name with their kinds`() {
        directory.subscriptionOf(
            "inventory",
            "StockProjector.onStock"
        )!!.kind.assert().isEqualTo(SubscriptionKind.PROJECTION)
        directory.subscriptionOf("shop", "OrderSaga.onStock")!!.kind.assert().isEqualTo(SubscriptionKind.SAGA)
        directory.subscriptionOf("inventory", "OrderSaga.onStock").assert().isNull()
        directory.kindOf("inventory", "StockProjector.onStock").assert().isEqualTo(FunctionKind.PROJECT)
        directory.kindOf("inventory", "RestockSaga.onReserved").assert().isEqualTo(FunctionKind.SAGA)
        directory.kindOf("inventory", "BinWatcher.onBin").assert().isEqualTo(FunctionKind.REACT)
        // An @OnRejected handler handles rejections, not commits: no hop names it.
        directory.kindOf("inventory", "RestockSaga.onRejected").assert().isNull()
        directory.kindOf("inventory", "Unknown.onEvent").assert().isNull()
        directory.kindOf("unknown", "StockProjector.onStock").assert().isNull()
    }

    @Test
    fun `the snapshot subscription should be known where an aggregate keeps snapshots`() {
        directory.kindOf("inventory", SystemSubscriptions.SNAPSHOT).assert().isEqualTo(FunctionKind.SYSTEM)
        directory.kindOf("payment", SystemSubscriptions.SNAPSHOT).assert().isNull()
        directory.covers(SystemSubscriptions.SNAPSHOT, AggregateType("inventory", "stock")).assert().isTrue()
        directory.covers(SystemSubscriptions.SNAPSHOT, AggregateType("inventory", "bin")).assert().isFalse()
        directory.covers(SystemSubscriptions.SNAPSHOT, AggregateType("inventory", "missing")).assert().isFalse()
        // The store a peer's queries read is known wherever its snapshot is: the hop is answered over there.
        directory.kindOf("inventory", SystemSubscriptions.QUERYABLE).assert().isEqualTo(FunctionKind.SYSTEM)
        directory.kindOf("payment", SystemSubscriptions.QUERYABLE).assert().isNull()
        directory.covers(SystemSubscriptions.QUERYABLE, AggregateType("inventory", "stock")).assert().isTrue()
        directory.covers(SystemSubscriptions.QUERYABLE, AggregateType("inventory", "bin")).assert().isFalse()
    }

    @Test
    fun `a subscription should cover the aggregates of its own context it reads`() {
        directory.covers("StockProjector.onStock", AggregateType("inventory", "stock")).assert().isTrue()
        directory.covers("StockProjector.onStock", AggregateType("inventory", "bin")).assert().isFalse()
        directory.covers("RestockSaga.onReserved", AggregateType("inventory", "bin")).assert().isTrue()
        directory.covers("Unknown.onEvent", AggregateType("inventory", "stock")).assert().isFalse()
        // It reads another context's published stream, not its own context's commits.
        directory.covers("OrderSaga.onStock", AggregateType("shop", "cart")).assert().isFalse()
        directory.covers("CartProjector.onCart", AggregateType("shop", "cart")).assert().isTrue()
    }

    @Test
    fun `a Manifest should say nothing of a subscription's progress`(): Unit = runBlocking {
        directory.hasHandled("StockProjector.onStock", mockk<EventStreamRecord>()).assert().isFalse()
    }

    @Test
    fun `over the runtime it should answer the own context from the runtime and others from the Manifests`(): Unit =
        runBlocking {
            val stream = mockk<EventStreamRecord>()
            val runtime = mockk<SubscriptionDirectory> {
                every { kindOf("shop", "Live.onCart") } returns FunctionKind.REACT
                every { kindOf("shop", "CartProjector.onCart") } returns null
                every { covers("Live.onCart", AggregateType("shop", "cart")) } returns true
                coEvery { hasHandled("Live.onCart", stream) } returns true
            }
            val over = directory.over(runtime, "shop")
            over.kindOf("shop", "Live.onCart").assert().isEqualTo(FunctionKind.REACT)
            over.kindOf("shop", "CartProjector.onCart").assert().isNull()
            over.kindOf("inventory", "StockProjector.onStock").assert().isEqualTo(FunctionKind.PROJECT)
            over.covers("Live.onCart", AggregateType("shop", "cart")).assert().isTrue()
            over.covers("StockProjector.onStock", AggregateType("inventory", "stock")).assert().isTrue()
            over.hasHandled("Live.onCart", stream).assert().isTrue()
        }

    @Test
    fun `a saga's derives should resolve to the contexts of its commands`() {
        directory.hasContext("payment").assert().isTrue()
        directory.hasContext("nowhere").assert().isFalse()
        directory.derivedContextsOf("shop", "OrderSaga.onStock").assert().containsExactly("inventory", "shop")
        directory.derivedContextsOf("inventory", "RestockSaga.onReserved").assert().containsExactly("inventory")
        // Not declared, an @OnRejected handler, or not known: unchecked.
        directory.derivedContextsOf("shop", "CartProjector.onCart").assert().isNull()
        directory.derivedContextsOf("inventory", "RestockSaga.onRejected").assert().isNull()
        directory.derivedContextsOf("shop", "Unknown.onCart").assert().isNull()
        // A schema reference no Manifest declares cannot be placed in a context: unchecked too.
        val unresolved = ContractDirectory(
            shop(
                subscriptions = listOf(subscription("Lost.onCart", derives = listOf(Manifest.schemaRef("sample.Lost"))))
            ),
            ContractFixtures.peers,
        )
        unresolved.derivedContextsOf("shop", "Lost.onCart").assert().isNull()
        val over = directory.over(SubscriptionDirectory.NONE, "own")
        over.hasContext("own").assert().isTrue()
        over.hasContext("inventory").assert().isTrue()
        over.hasContext("nowhere").assert().isFalse()
        over.derivedContextsOf("shop", "OrderSaga.onStock").assert().containsExactly("inventory", "shop")
    }

    @Test
    fun `a chain should follow a saga's hop only into a known context it derives commands of`() {
        val cart = AggregateType("shop", "cart")
        fun check(vararg hops: Hop): Any = WaitChain.of(WaitPlan.of(*hops), cart, directory, 4).let {
            (it as? WaitChain.Invalid)?.reason ?: it
        }
        val saga = Hop.handled("OrderSaga.onStock")
        check(Hop.committed(), saga, Hop.committed("inventory")).assert().isInstanceOf(WaitChain::class.java)
        check(Hop.committed(), saga, Hop.accepted("shop"), Hop.committed("shop"))
            .assert().isInstanceOf(WaitChain::class.java)
        check(Hop.committed(), saga, Hop.committed("payment")).toString().assert()
            .contains("derives commands of [inventory, shop] only")
        check(Hop.committed(), saga, Hop.committed("nowhere")).toString().assert().contains("unknown context")
        // A hop of another context's saga, then into what it derives.
        val restock = Hop.handled("RestockSaga.onReserved", "inventory")
        check(Hop.committed(), restock, Hop.committed("inventory")).assert().isInstanceOf(WaitChain::class.java)
        check(Hop.committed(), restock, Hop.committed("shop")).toString().assert().contains("[inventory] only")
        // The root command's own hops are of its context.
        check(Hop.committed("inventory")).toString().assert().contains("not of the command's context shop")
        check(Hop.accepted("payment"), Hop.committed()).toString().assert().contains("not of the command's context")
    }

    @Test
    fun `a saga's calls should be hops a chain may follow, needing no command topic`() {
        val calling = subscription(
            "CheckoutSaga.onCart",
            derives = emptyList(),
            calls = listOf(Manifest.schemaRef("sample.payment.Pay"), Manifest.schemaRef("sample.Lost")),
        )
        val declared = subscription(
            "CheckoutSaga.onPaid",
            derives = listOf("shop.cart.AddItem"),
            calls = listOf("payment.payment.Pay")
        )
        val directory = ContractDirectory(shop(subscriptions = listOf(calling, declared)), ContractFixtures.peers)
        // Decision D259: a wait chain follows derives and calls; a call no Manifest places leaves it unchecked.
        directory.derivedContextsOf("shop", "CheckoutSaga.onPaid").assert().containsExactly("shop", "payment")
        directory.derivedContextsOf("shop", "CheckoutSaga.onCart").assert().isNull()
        // The G9 check of the command topics ignores calls.
        directory.commandsOutside(setOf("shop")).assert().isEmpty()
        directory.contextsCalled().assert().isEqualTo(
            mapOf(
                "shop/CheckoutSaga.onCart" to sortedSetOf(ContractDirectory.UNKNOWN_CONTEXT, "payment"),
                "shop/CheckoutSaga.onPaid" to sortedSetOf("payment"),
            ),
        )
    }

    @Test
    fun `a directory without peers should know the service's own contexts only`() {
        val alone = ContractDirectory(shop(subscriptions = listOf(subscription("CartProjector.onCart"))))
        alone.peers.assert().isEmpty()
        alone.isLocal("shop").assert().isTrue()
        alone.hasContext("inventory").assert().isFalse()
    }

    @Test
    fun `a subscription should read a published stream only as its context's contract declares it (#7808)`() {
        val subscriptions = listOf(
            subscription("OrderSaga.onStock", source = SubscriptionSource("inventory", listOf("stock"))),
            // Every stream of inventory, one of which is published without its state.
            subscription(
                "Audit.onInventory",
                SubscriptionKind.PROJECTION,
                SubscriptionSource("inventory", nullableState = true),
            ),
            // Another stream of inventory, published without its state.
            subscription(
                "Bins.onBin",
                SubscriptionKind.PROJECTION,
                SubscriptionSource("inventory", listOf("bin"), nullableState = true),
            ),
            subscription("CartProjector.onCart", SubscriptionKind.PROJECTION),
            subscription(
                "OrderSaga.onReserved",
                source = SubscriptionSource("inventory", listOf("stock")),
                committed = listOf("inventory.stock.ReserveStock"),
            ),
        )
        val directory = ContractDirectory(shop(subscriptions = subscriptions), ContractFixtures.peers)
        val stock = AggregateType("inventory", "stock")
        // Of the stream, by its aggregate or of every stream of its context.
        directory.readsPublished("shop", "OrderSaga.onStock", stock).assert().isEqualTo(Reading.READS)
        directory.readsPublished("shop", "Audit.onInventory", stock).assert().isEqualTo(Reading.READS)
        // What a newer contract would not turn into a yes: of another context's streams; a receipt handler, which the
        // receipts topic signals; and one of the stream's own context, which reads the log.
        listOf(
            directory.readsPublished("shop", "CartProjector.onCart", stock),
            directory.readsPublished("shop", "OrderSaga.onReserved", stock),
            directory.readsPublished("inventory", "Ledger.onStock", stock),
        ).assert().containsOnly(Reading.DOES_NOT_READ)
        // What the node cannot tell, its copy of a contract perhaps older than the context: a context no Manifest
        // declares, a subscription the contract does not declare, and one of another stream of the context, which a
        // newer version may extend to this one.
        listOf(
            directory.readsPublished("billing", "Ledger.onStock", stock),
            directory.readsPublished("shop", "Unknown.onStock", stock),
            directory.readsPublished("shop", "Bins.onBin", stock),
        ).assert().containsOnly(Reading.CANNOT_TELL)
    }

    @Test
    fun `an @OnCommitted handler should be a saga's hop, and the commands it takes should count as sent outside`() {
        val committed = subscription(
            "OrderSaga.onReserved",
            source = SubscriptionSource(),
            derives = listOf("shop.cart.AddItem"),
            committed = listOf("inventory.stock.ReserveStock"),
        )
        val directory = ContractDirectory(shop(subscriptions = listOf(committed)), ContractFixtures.peers)
        // Decision D192: the receipts of the commands it answers signal its hop, and its commands go on with the chain.
        directory.kindOf("shop", "OrderSaga.onReserved").assert().isEqualTo(FunctionKind.SAGA)
        directory.derivedContextsOf("shop", "OrderSaga.onReserved").assert().containsExactly("shop")
        directory.commandsOutside(setOf("shop"))
            .assert().isEqualTo(mapOf("shop/OrderSaga.onReserved" to sortedSetOf("inventory")))
    }

    @Test
    fun `events by type the peer's contract does not declare should fail`() {
        // DX-1c: a handler of each Paid reads the payment's stream; the api on its class path knows a Refunded too.
        val typed = SubscriptionSource("payment", listOf("payment"), events = listOf("Paid", "Refunded"))
        problems(shop(subscriptions = listOf(subscription("Ledger.onPaid", source = typed)))).assert().containsExactly(
            "subscription shop.Ledger.onPaid reads the event Refunded, which the contract of payment does not " +
                "declare for payment: depend on the api module its service publishes",
        )
        val known = SubscriptionSource("payment", listOf("payment"), events = listOf("Paid"))
        ContractDirectory(
            shop(subscriptions = listOf(subscription("Ledger.onPaid", source = known))),
            ContractFixtures.peers
        )
            .contextOf("payment").assert().isNotNull()
    }

    @Test
    fun `a source of an unknown context or aggregate, or of an unpublished one, should fail`() {
        problems(
            shop(
                subscriptions = listOf(
                    subscription("A.onUnknown", source = SubscriptionSource("warehouse", listOf("bin"))),
                    subscription("B.onMissing", source = SubscriptionSource("inventory", listOf("missing"))),
                    subscription("C.onLedger", source = SubscriptionSource("inventory", listOf("ledger"))),
                    // Its own context and a rejection handler are not cross-context sources.
                    subscription("D.onCart"),
                    subscription("E.onRejected", source = SubscriptionSource("warehouse"), rejected = emptyList()),
                    subscription("F.onCommitted", source = SubscriptionSource("warehouse"), committed = emptyList()),
                ),
            ),
        ).assert().containsExactly(
            "subscription shop.A.onUnknown reads context warehouse, which no Manifest declares",
            "subscription shop.B.onMissing reads aggregate inventory.missing, which context inventory does not have",
            "subscription shop.C.onLedger reads aggregate inventory.ledger, which context inventory does not publish",
        )
    }

    @Test
    fun `a source published without its state should fail unless its handler takes a nullable state`() {
        val manifest = shop(
            subscriptions = listOf(
                subscription("Bins.onBin", SubscriptionKind.PROJECTION, SubscriptionSource("inventory", listOf("bin"))),
                // No aggregates named: every aggregate the context publishes.
                subscription("All.onInventory", SubscriptionKind.REACTOR, SubscriptionSource("inventory")),
            ),
        )
        problems(manifest).assert().containsExactly(
            "subscription shop.Bins.onBin reads inventory.bin, published without its state (inventory-bins), so " +
                "its handler takes a nullable state: StateEvent<S?>",
            "subscription shop.All.onInventory reads inventory.bin, published without its state (inventory-bins), " +
                "so its handler takes a nullable state: StateEvent<S?>",
        )
        // Marked by their Manifest as taking a nullable state, both read it.
        val nullable = shop(
            subscriptions = manifest.contexts.single { it.name == "shop" }.subscriptions.map {
                it.copyWith(source = it.source.copyWith(nullableState = true))
            },
        )
        ContractDirectory(nullable, ContractFixtures.peers).subscriptionOf("shop", "Bins.onBin")!!
            .source.nullableState.assert().isTrue()
    }

    @Test
    fun `a handler the Manifest marks as taking a nullable state should read a stream without its state`() {
        val nullable = SubscriptionSource("inventory", listOf("bin"), nullableState = true)
        val manifest = shop(
            subscriptions = listOf(
                subscription("Bins.onBin", SubscriptionKind.PROJECTION, nullable),
                subscription("Strict.onBin", SubscriptionKind.PROJECTION, nullable.copyWith(nullableState = false)),
            ),
        )
        problems(manifest).assert().containsExactly(
            "subscription shop.Strict.onBin reads inventory.bin, published without its state (inventory-bins), so " +
                "its handler takes a nullable state: StateEvent<S?>",
        )
    }

    @Test
    fun `a subscription's nullable state should be its own, not that of another context's subscription of its name`() {
        // #5526: billing's subscription of the same name takes a nullable state; shop's still does not.
        val strict = SubscriptionSource("inventory", listOf("bin"))
        val nullable = strict.copyWith(nullableState = true)
        val billing = ContextManifest(
            "billing",
            subscriptions = listOf(subscription("Bins.onBin", SubscriptionKind.PROJECTION, nullable)),
        )
        val strictOnly = "subscription shop.Bins.onBin reads inventory.bin, published without its state " +
            "(inventory-bins), so its handler takes a nullable state: StateEvent<S?>"
        problems(shop(subscriptions = listOf(subscription("Bins.onBin", SubscriptionKind.PROJECTION, strict))))
            .assert().containsExactly(strictOnly)
        problems(
            shop(
                subscriptions = listOf(subscription("Bins.onBin", SubscriptionKind.PROJECTION, strict)),
                contexts = listOf(billing),
            ),
        ).assert().containsExactly(strictOnly)
    }

    @Test
    fun `a source in another context of the service itself should be checked against its Manifest`() {
        val billing = ContextManifest("billing")
        problems(
            shop(
                subscriptions = listOf(
                    subscription("A.onAccount", source = SubscriptionSource("billing", listOf("account")))
                ),
                contexts = listOf(billing),
            ),
        ).assert().containsExactly(
            "subscription shop.A.onAccount reads aggregate billing.account, which context billing does not have",
        )
    }

    @Test
    fun `two contracts declaring one context should fail`() {
        val rival = ManifestFragment(
            "rival-api.jar!/META-INF/wow/contract.json",
            Manifest(contexts = listOf(ContextManifest("inventory"), ContextManifest("shop"))),
        )
        assertThrows<ContractException> { ContractDirectory(shop(), ContractFixtures.peers + rival) }
            .problems.assert().containsExactly(
                "context inventory is declared by the contracts ${ContractFixtures.peers.first().source} and " +
                    "rival-api.jar!/META-INF/wow/contract.json",
            )
    }

    @Test
    fun `the contract of the service's own contexts should be no peer of them`() {
        // The service's own api is on its class path, twice here (on a class path several services share, DX gap
        // G21), and a third contract declares a context the node serves besides another one.
        val copy = ManifestFragment("shop-api.jar!/META-INF/wow/contract.json", shop().copyWith(service = null))
        val again = ManifestFragment("other.jar!/META-INF/wow/contract.json", shop().copyWith(service = null))
        val monolith = ManifestFragment(
            "monolith-api.jar!/META-INF/wow/contract.json",
            Manifest(contexts = listOf(ContextManifest("shop"), ContextManifest("audit"))),
        )
        val contracts = ContractDirectory(shop(), ContractFixtures.peers + copy + again + monolith)

        contracts.peers.map { it.source }.assert().containsExactly(
            ContractFixtures.peers[0].source,
            ContractFixtures.peers[1].source,
            "monolith-api.jar!/META-INF/wow/contract.json",
        )
        contracts.peers.last().manifest.contexts.map { it.name }.assert().containsExactly("audit")
        contracts.isLocal("shop").assert().isTrue()
        contracts.isLocal("audit").assert().isFalse()
        contracts.hasContext("audit").assert().isTrue()
    }

    @Test
    fun `a contract of the service's own contexts should keep the contexts the node does not serve`() {
        val own = shop()
        val copy = ManifestFragment(
            "shop-api.jar!/META-INF/wow/contract.json",
            own.copyWith(service = null, contexts = own.contexts + ContextManifest("shop-admin")),
        )
        val contracts = ContractDirectory(own, ContractFixtures.peers + copy)

        contracts.peers.last().manifest.contexts.map { it.name }.assert().containsExactly("shop-admin")
        contracts.isLocal("shop-admin").assert().isFalse()
        contracts.hasContext("shop-admin").assert().isTrue()
    }

    @Test
    fun `load should read the contracts on the class loader`() {
        val loaded = ContractDirectory.load(shop(), contractsLoader("inventory", "payment"))
        loaded.peers.map { it.manifest.contexts.single().name }.assert().containsExactly("inventory", "payment")
        loaded.local.assert().isEqualTo(shop())
    }

    private companion object {
        const val KEY = "spring.application.name"
    }
}
