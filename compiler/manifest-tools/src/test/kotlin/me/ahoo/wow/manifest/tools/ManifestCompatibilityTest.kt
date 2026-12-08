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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionStart
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.ADD_ITEM
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.COMMITTED
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CONTEXT
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.DELETE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.ERROR
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.INTEGER
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.NARROWED_EVENT
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.TRANSFER_SPACE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.addItem
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.itemAdded
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.published
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.subscription
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** The classification table of [ManifestCompatibility]: each structural change kind, additive or breaking. */
class ManifestCompatibilityTest {
    companion object {
        private fun row(name: String, current: Manifest, vararg expected: String): Arguments =
            Arguments.of(name, current, expected.toList())

        @JvmStatic
        @Suppress("LongMethod") // The table.
        fun table(): List<Arguments> = listOf(
            row("no change", BASELINE),
            row(
                "descriptions, fingerprints, schedules and start positions are not contract",
                BASELINE.cart {
                    it.copyWith(
                        description = "a cart",
                        state = it.state.copyWith(fingerprint = "b"),
                        schedules = listOf("x")
                    )
                }.subscription { it.copyWith(start = SubscriptionStart.END) },
            ),
            row(
                "format changed",
                BASELINE.copyWith(format = 2),
                "BREAKING format: the Manifest format changed from 1 to 2"
            ),
            row(
                "service renamed",
                BASELINE.copyWith(service = ServiceInfo("store", "10.1.0")),
                "BREAKING service: the service was renamed from shop-service to store",
            ),
            row(
                "context removed",
                BASELINE.copyWith(contexts = emptyList()),
                "BREAKING $CONTEXT: context removed",
                "UNREADABLE $CONTEXT: context removed: the stored history of its aggregates cart is no longer read. A " +
                    "context's name has no alias: it is the storage key of its aggregates' logs and snapshots, so a " +
                    "context renamed loads each existing aggregate as empty, with no error, and its next creation " +
                    "command creates it anew. To rename the code, keep the context's name with " +
                    "@BoundedContext(name = \"shop\")",
            ),
            row(
                "context added",
                BASELINE.copyWith(contexts = BASELINE.contexts + ContextManifest("billing")),
                "ADDITIVE contexts[billing]: context added",
            ),
            row(
                "context renamed",
                BASELINE.context { it.copyWith(name = "store") },
                "BREAKING $CONTEXT: context removed",
                "UNREADABLE $CONTEXT: context removed: the stored history of its aggregates cart is no longer read. A " +
                    "context's name has no alias: it is the storage key of its aggregates' logs and snapshots, so a " +
                    "context renamed loads each existing aggregate as empty, with no error, and its next creation " +
                    "command creates it anew. To rename the code, keep the context's name with " +
                    "@BoundedContext(name = \"shop\")",
                "ADDITIVE contexts[store]: context added",
            ),
            row(
                "aggregate removed",
                BASELINE.context { it.copyWith(aggregates = emptyList()) },
                "BREAKING $CART: aggregate removed",
                "UNREADABLE $CART: aggregate removed: its stored history is no longer read. An aggregate's name has no " +
                    "alias: it is the storage key of its log and snapshots, so an aggregate renamed loads each existing " +
                    "one as empty, with no error, and its next creation command creates it anew. To rename the class, " +
                    "keep the aggregate's name with @Name(\"cart\")",
            ),
            row(
                "aggregate added",
                BASELINE.context {
                    it.copyWith(
                        aggregates = it.aggregates + AggregateManifest("order", state = StateManifest(Manifest.schemaRef("shop.CartState")))
                    )
                },
                "ADDITIVE $CONTEXT.aggregates[order]: aggregate added",
            ),
            row(
                "command removed",
                BASELINE.cart { it.copyWith(commands = it.commands - ADD_ITEM) },
                "BREAKING $CART.commands[AddItem]: command removed",
            ),
            row(
                "command added",
                BASELINE.cart {
                    it.copyWith(
                        commands = it.commands + ADD_ITEM.copyWith(name = "Clear", routes = emptyList())
                    )
                },
                "ADDITIVE $CART.commands[Clear]: command added",
            ),
            row(
                "command renamed with an alias",
                BASELINE.addItem { it.copyWith(name = "PutItem", aliases = listOf("AddItem")) },
                "ADDITIVE $CART.commands[AddItem]: command renamed to PutItem, which keeps AddItem as an alias",
                "ADDITIVE $CART.commands[PutItem].aliases: alias AddItem added",
            ),
            // The full name keeps the simple one, as AliasCheck and the kernel take it (#6843).
            row(
                "command renamed with its full name as an alias",
                BASELINE.addItem { it.copyWith(name = "PutItem", aliases = listOf("shop.cart.AddItem")) },
                "ADDITIVE $CART.commands[AddItem]: command renamed to PutItem, which keeps AddItem as an alias",
                "ADDITIVE $CART.commands[PutItem].aliases: alias shop.cart.AddItem added",
            ),
            // The body field clients name the aggregate by (#6842).
            row(
                "command's aggregate id named by the body",
                BASELINE.addItem { it.copyWith(idProperty = "cartId") },
                "ADDITIVE $CART.commands[AddItem].idProperty: the body names the command's aggregate, by cartId",
            ),
            row(
                "command alias added",
                BASELINE.addItem { it.copyWith(aliases = listOf("Put")) },
                "ADDITIVE $CART.commands[AddItem].aliases: alias Put added",
            ),
            row(
                "command creation narrowed",
                BASELINE.addItem { it.copyWith(creation = Creation.REQUIRED) },
                "BREAKING $CART.commands[AddItem].creation: creation changed from NONE to REQUIRED",
            ),
            row(
                "command creation widened",
                BASELINE.addItem { it.copyWith(creation = Creation.ALLOWED) },
                "ADDITIVE $CART.commands[AddItem].creation: creation changed from NONE to ALLOWED",
            ),
            row(
                "command declares when it occurred",
                BASELINE.addItem { it.copyWith(occurredAtProperty = "placedAt") },
                "ADDITIVE $CART.commands[AddItem].occurredAtProperty: the command declares when it occurred, by placedAt",
            ),
            row(
                "command made internal",
                BASELINE.addItem { it.copyWith(internal = true) },
                "BREAKING $CART.commands[AddItem].internal: the command was made internal: the public port no " +
                    "longer serves its routes",
            ),
            row(
                "produced event removed",
                BASELINE.addItem { it.copyWith(produces = emptyList()) },
                "BREAKING $CART.commands[AddItem].produces: produced event ItemAdded removed",
            ),
            row(
                "produced event added",
                BASELINE.addItem { it.copyWith(produces = listOf("ItemAdded", "CartFull")) },
                "ADDITIVE $CART.commands[AddItem].produces: produced event CartFull added",
            ),
            row(
                "produced events no longer declared",
                BASELINE.addItem { it.copyWith(produces = null) },
                "ADDITIVE $CART.commands[AddItem].produces: produced events no longer declared",
            ),
            row(
                "route removed",
                BASELINE.addItem { it.copyWith(routes = emptyList()) },
                "BREAKING $CART.commands[AddItem].routes: route POST /shop/cart/{id}/add-item removed",
            ),
            row(
                "route added",
                BASELINE.addItem { it.copyWith(routes = it.routes + RouteManifest("POST", "/shop/cart/add-item")) },
                "ADDITIVE $CART.commands[AddItem].routes: route POST /shop/cart/add-item added",
            ),
            row(
                "command field required",
                BASELINE.def(
                    "shop.AddItem",
                    schema("productId" to STRING, "quantity" to STRING, required = listOf("productId", "quantity"))
                ),
                "BREAKING $CART.commands[AddItem].schema.quantity: ${CommandRolloutCompatibilityTest.REQUIRED}",
            ),
            row(
                // #7534: a value a newer node writes whenever its client gave none, refused by a node of the release
                // before; additive until then.
                "command field optional, admitting no null",
                BASELINE.def(
                    "shop.AddItem",
                    schema("productId" to STRING, "quantity" to STRING, required = listOf("productId"))
                ),
                "BREAKING $CART.commands[AddItem].schema.quantity: ${CommandRolloutCompatibilityTest.DEFAULTED}",
            ),
            row(
                "command field nullable",
                BASELINE.def(
                    "shop.AddItem",
                    schema(
                        "productId" to STRING,
                        "quantity" to mapOf("type" to listOf("string", "null")),
                        required = listOf("productId"),
                    )
                ),
                "ADDITIVE $CART.commands[AddItem].schema.quantity: optional field added",
            ),
            row(
                "event removed",
                BASELINE.cart { it.copyWith(events = emptyList()) },
                "UNREADABLE $CART.events[ItemAdded]: event removed: its stored records no longer load, and an " +
                    "aggregate that holds one fails to load. List ItemAdded in @AggregateRoot(retiredEvents) to retire " +
                    "it: its records are then skipped",
            ),
            row(
                "event retired",
                BASELINE.cart { it.copyWith(events = emptyList(), retired = listOf("ItemAdded")) },
                "ADDITIVE $CART.events[ItemAdded]: event retired",
                "ADDITIVE $CART.retired: retired event ItemAdded added",
            ),
            row(
                "event retired by its full name",
                BASELINE.cart { it.copyWith(events = emptyList(), retired = listOf("shop.cart.ItemAdded")) },
                "ADDITIVE $CART.events[ItemAdded]: event retired",
                "ADDITIVE $CART.retired: retired event shop.cart.ItemAdded added",
            ),
            // An event renamed with an alias: RenameCompatibilityTest.
            row(
                "event schema broken without a new revision",
                BASELINE.def("shop.ItemAdded", NARROWED_EVENT),
                "UNREADABLE $CART.events[ItemAdded].schema.quantity: required field added: its records stored at " +
                    "revision 1 no longer read as written. Raise the event's @Revision, with its @Upgrade from revision 1",
            ),
            row(
                "event schema broken with a new revision, of a published aggregate",
                BASELINE.def("shop.ItemAdded", NARROWED_EVENT).itemAdded { it.copyWith(revision = 2) },
                "ADDITIVE $CART.events[ItemAdded].revision: revision raised from 1 to 2",
                "BREAKING $CART.events[ItemAdded].schema.quantity: required field added: the service upgrades its " +
                    "records from revision 1, but the state trace's clients and the subscribers of its published stream " +
                    "read the event at its current revision",
            ),
            row(
                "event field type changed with a new revision, of a published aggregate",
                BASELINE.def("shop.ItemAdded", schema("productId" to INTEGER, required = listOf("productId")))
                    .itemAdded { it.copyWith(revision = 2) },
                "ADDITIVE $CART.events[ItemAdded].revision: revision raised from 1 to 2",
                "BREAKING $CART.events[ItemAdded].schema.productId: type narrowed from [string] to [integer]: the " +
                    "service upgrades its records from revision 1, but the state trace's clients and the subscribers of " +
                    "its published stream read the event at its current revision",
            ),
            row(
                "event revised with an optional field",
                BASELINE.def(
                    "shop.ItemAdded",
                    schema("productId" to STRING, "note" to STRING, required = listOf("productId"))
                )
                    .itemAdded { it.copyWith(revision = 2) },
                "ADDITIVE $CART.events[ItemAdded].revision: revision raised from 1 to 2",
                "ADDITIVE $CART.events[ItemAdded].schema.note: optional field added",
            ),
            row(
                "subscription source context changed",
                BASELINE.subscription { it.copyWith(source = it.source.copyWith(context = "store")) },
                "BREAKING $CONTEXT.subscriptions[CartProjector.onItemAdded].source: source stream changed from " +
                    "shop[cart] to store[cart]: its checkpoint belongs to the old one",
            ),
            row(
                "event field added optional",
                BASELINE.def(
                    "shop.ItemAdded",
                    schema("productId" to STRING, "note" to STRING, required = listOf("productId"))
                ),
                "ADDITIVE $CART.events[ItemAdded].schema.note: optional field added",
            ),
            row(
                "event revision lowered",
                BASELINE.itemAdded { it.copyWith(revision = 0) }.def("shop.ItemAdded", NARROWED_EVENT),
                "UNREADABLE $CART.events[ItemAdded].revision: revision lowered from 1 to 0: its records stored at " +
                    "revision 1 no longer load, as no model reads a record above its own revision. Keep the revision " +
                    "at 1 or above",
                "UNREADABLE $CART.events[ItemAdded].schema.quantity: required field added",
            ),
            row(
                "query field removed",
                BASELINE.def("shop.CartState", schema()),
                "BREAKING $CART.state.items: field removed: the state read's clients and the snapshot query's clients " +
                    "and the subscribers of its published stream read the state, which a new state revision does not change",
            ),
            row(
                "state field removed with a new state revision, of a queried and published aggregate",
                BASELINE.def(
                    "shop.CartState",
                    schema()
                ).cart { it.copyWith(snapshot = SnapshotManifest(stateRevision = 2)) },
                "ADDITIVE $CART.snapshot.stateRevision: state revision raised from 1 to 2",
                "BREAKING $CART.state.items: field removed: snapshots are rebuilt at state revision 2, but the state " +
                    "read's clients and the snapshot query's clients and the subscribers of its published stream read the state",
            ),
            row(
                "state revision raised alone",
                BASELINE.cart { it.copyWith(snapshot = SnapshotManifest(stateRevision = 3)) },
                "ADDITIVE $CART.snapshot.stateRevision: state revision raised from 1 to 3",
            ),
            row(
                "state revision raised with an optional field",
                BASELINE.def(
                    "shop.CartState",
                    schema("items" to mapOf("type" to "array", "items" to STRING), "total" to STRING)
                ).cart { it.copyWith(snapshot = SnapshotManifest(stateRevision = 2)) },
                "ADDITIVE $CART.snapshot.stateRevision: state revision raised from 1 to 2",
                "ADDITIVE $CART.state.total: optional field added",
            ),

            row(
                "query field added",
                BASELINE.def(
                    "shop.CartState",
                    schema("items" to mapOf("type" to "array", "items" to STRING), "total" to STRING)
                ),
                "ADDITIVE $CART.state.total: optional field added",
            ),
            row(
                "snapshots disabled",
                BASELINE.cart { it.copyWith(snapshot = SnapshotManifest(false)) },
                "BREAKING $CART.snapshot: snapshots disabled"
            ),
            row(
                "ownership changed",
                BASELINE.cart { it.copyWith(ownership = Ownership.TENANT) },
                "BREAKING $CART.ownership: ownership changed from OWNER to TENANT",
            ),
            row(
                "lifecycle command removed",
                BASELINE.cart { it.copyWith(commands = it.domainCommands) },
                "BREAKING $CART.commands[$DELETE]: command removed",
            ),
            row(
                "lifecycle command added",
                BASELINE.cart {
                    it.copyWith(
                        commands = it.commands + SystemCommands.lifecycle("shop", "cart", TRANSFER_SPACE)
                    )
                },
                "ADDITIVE $CART.commands[$TRANSFER_SPACE]: command added",
            ),
            row(
                "query model removed",
                BASELINE.cart { it.copyWith(queries = emptyList()) },
                "BREAKING $CART.queries[snapshot]: query model removed"
            ),
            row(
                "query route removed",
                BASELINE.cart { it.copyWith(queries = listOf(QueryManifest("snapshot"))) },
                "BREAKING $CART.queries[snapshot].routes: route POST /shop/cart/snapshot/query removed",
            ),
            row(
                "subscription removed",
                BASELINE.context { it.copyWith(subscriptions = emptyList()) },
                "BREAKING $CONTEXT.subscriptions[CartProjector.onItemAdded]: subscription removed",
            ),
            row(
                "subscription handler renamed",
                BASELINE.subscription {
                    it.copyWith(
                        name = "CartProjector.onItemsAdded",
                        function = it.function.copyWith(name = "onItemsAdded")
                    )
                },
                "BREAKING $CONTEXT.subscriptions[CartProjector.onItemAdded]: subscription removed: if " +
                    "CartProjector.onItemsAdded is its handler renamed, annotate it @Name(\"onItemAdded\") to keep the " +
                    "subscription, its checkpoint and its executions",
                "ADDITIVE $CONTEXT.subscriptions[CartProjector.onItemsAdded]: subscription added",
            ),
            row(
                "subscription kind changed",
                BASELINE.subscription { it.copyWith(kind = SubscriptionKind.REACTOR) },
                "BREAKING $CONTEXT.subscriptions[CartProjector.onItemAdded].kind: kind changed from PROJECTION to REACTOR",
            ),
            row(
                "subscription function changed",
                BASELINE.subscription { it.copyWith(function = it.function.copyWith(name = "on")) },
                "BREAKING $CONTEXT.subscriptions[CartProjector.onItemAdded].function: function changed from " +
                    "FunctionManifest(kind=PROJECT, context=shop, processor=CartProjector, name=onItemAdded) to " +
                    "FunctionManifest(kind=PROJECT, context=shop, processor=CartProjector, name=on)",
            ),
            row(
                "subscription source changed",
                BASELINE.subscription { it.copyWith(source = it.source.copyWith(aggregates = listOf("order"))) },
                "BREAKING $CONTEXT.subscriptions[CartProjector.onItemAdded].source: source stream changed from " +
                    "shop[cart] to shop[order]: its checkpoint belongs to the old one",
            ),
            row(
                "subscription events changed",
                BASELINE.subscription { it.copyWith(source = it.source.copyWith(events = listOf("ItemAdded"))) },
                "ADDITIVE $CONTEXT.subscriptions[CartProjector.onItemAdded].source.events: events changed from [] to [ItemAdded]",
            ),
            row(
                "derived command removed",
                BASELINE.subscription { it.copyWith(derives = emptyList()) },
                "BREAKING $CONTEXT.subscriptions[CartProjector.onItemAdded].derives: derived command shop.cart.Checkout removed",
            ),
            row(
                "derived commands no longer declared",
                BASELINE.subscription { it.copyWith(derives = null) },
                "ADDITIVE $CONTEXT.subscriptions[CartProjector.onItemAdded].derives: derived commands no longer declared",
            ),
            row(
                "committed handler added",
                BASELINE.context {
                    it.copyWith(subscriptions = it.subscriptions + COMMITTED)
                },
                "ADDITIVE $CONTEXT.subscriptions[CheckoutSaga.onCommitted]: subscription added",
            ),
            row(
                "commits handled",
                BASELINE.subscription { it.copyWith(committed = listOf("shop.cart.Checkout")) },
                "ADDITIVE $CONTEXT.subscriptions[CartProjector.onItemAdded].committed: handles commits",
            ),
            row(
                "call declared",
                BASELINE.subscription { it.copyWith(calls = listOf("ordering.order.SubmitOrder")) },
                "ADDITIVE $CONTEXT.subscriptions[CartProjector.onItemAdded].calls: called command " +
                    "ordering.order.SubmitOrder added",
            ),
            row(
                "rejections handled",
                BASELINE.subscription { it.copyWith(rejected = emptyList()) },
                "ADDITIVE $CONTEXT.subscriptions[CartProjector.onItemAdded].rejected: handles rejections",
            ),
            row(
                "stream topic changed",
                BASELINE.published { it.copyWith(topic = "cart") },
                "BREAKING $CONTEXT.published[cart].topic: topic changed from wow.shop.cart.state to cart",
            ),
            row(
                "stream state dropped",
                BASELINE.published { it.copyWith(includeState = false) },
                "BREAKING $CONTEXT.published[cart].includeState: the state is no longer included",
            ),
            row(
                "stream removed",
                BASELINE.context { it.copyWith(published = emptyList()) },
                "BREAKING $CONTEXT.published[cart]: published stream removed",
            ),
            row(
                "error code removed",
                BASELINE.context { it.copyWith(errors = emptyList()) },
                "BREAKING $CONTEXT.errors[shop.cart.full]: error code removed"
            ),
            row(
                "error status changed",
                BASELINE.context { it.copyWith(errors = listOf(ERROR.copyWith(status = 422))) },
                "BREAKING $CONTEXT.errors[shop.cart.full]: status changed from 409 to 422",
            ),
            row(
                "framework error code added",
                BASELINE.copyWith(errors = BASELINE.errors + ErrorManifest("wow.command.busy", 429)),
                "ADDITIVE errors[wow.command.busy]: error code added",
            ),
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("table")
    fun `each structural change should be classified`(name: String, current: Manifest, expected: List<String>) {
        ManifestCompatibility.compare(BASELINE, current).changes.map { it.toString() }
            .assert().describedAs(name).containsExactlyInAnyOrderElementsOf(expected)
    }
}
