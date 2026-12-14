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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ManifestMergerTest {
    private val shared = mapOf("sample.Money" to mapOf("type" to "string"))

    @Test
    fun `fragments of different contexts should merge into one manifest`() {
        val shop = ManifestFragment("shop.json", Manifests.fragment("shop", defs = shared + ("a" to 1)))
        val billing = ManifestFragment("billing.json", Manifests.fragment("billing", defs = shared + ("b" to 2)))
        val service = ServiceInfo("store", "1.0.0")

        val merged = ManifestMerger.merge(listOf(shop, billing), service)

        merged.service.assert().isEqualTo(service)
        merged.contexts.map { it.name }.assert().containsExactly("billing", "shop")
        merged.defs.keys.assert().containsExactly("a", "b", "sample.Money")
        merged.errors.assert().isEqualTo(FrameworkErrors.ALL)
        merged.contexts.first().errors.map { it.code }.assert().containsExactly("cart.empty")
        merged.contexts.flatMap { context -> context.aggregates.flatMap { it.commands.flatMap { it.routes } } }
            .map { it.path }.assert().containsExactly(
                "/billing/cart/{id}/create-cart",
                "/billing/cart/create-cart",
                "/billing/cart/{id}/put-item",
                "/billing/cart/{id}/wow.lifecycle.transfer-space",
                "/billing/cart/{id}",
                "/shop/cart/{id}/create-cart",
                "/shop/cart/create-cart",
                "/shop/cart/{id}/put-item",
                "/shop/cart/{id}/wow.lifecycle.transfer-space",
                "/shop/cart/{id}",
            )
    }

    @Test
    fun `a merged manifest should merge again into itself`() {
        val merged = ManifestMerger.merge(listOf(ManifestFragment("shop.json", Manifests.fragment())))
        ManifestMerger.merge(listOf(ManifestFragment("manifest.json", merged))).assert().isEqualTo(merged)
    }

    @Test
    fun `a route declared by two commands should conflict`() {
        val cart = Manifests.cart()
        val addItem = CommandManifest(
            name = "Put_Item",
            schema = Manifest.schemaRef("sample.PutItem2"),
            routes = CommandRoutes.of("shop", "cart", "Put_Item", Creation.NONE),
        )
        val shop = ManifestFragment(
            "shop.json",
            Manifests.fragment(aggregates = listOf(cart.copyWith(commands = cart.commands + addItem))),
        )
        // A hand-written fragment of another context claiming a path of shop.
        val billing = Manifests.fragment("billing").let { fragment ->
            val context = fragment.contexts.single()
            val account = context.aggregates.single().let { aggregate ->
                aggregate.copyWith(
                    commands = aggregate.commands.map {
                        if (it.name == "CreateCart") it.copyWith(routes = cart.commands[0].routes.take(1)) else it
                    },
                )
            }
            fragment.copyWith(contexts = listOf(context.copyWith(aggregates = listOf(account))))
        }
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(shop, ManifestFragment("billing.json", billing)))
        }.conflicts
        conflicts.assert().containsExactly(
            "route POST /shop/cart/{id}/create-cart is declared by shop.cart.CreateCart (shop.json) and " +
                "billing.cart.CreateCart (billing.json)",
            "route POST /shop/cart/{id}/put-item is declared by shop.cart.PutItem (shop.json) and " +
                "shop.cart.Put_Item (shop.json)",
        )
    }

    /** A basket whose id is its owner's, its commands routed by id and by none, with the [extra] commands. */
    private fun ownedBasket(vararg extra: CommandManifest): AggregateManifest {
        val routed = { name: String, creation: Creation ->
            CommandManifest(
                name = name,
                schema = Manifest.schemaRef("sample.$name"),
                creation = creation,
                routes = CommandRoutes.of("shop", "basket", name, creation, unaddressed = true),
            )
        }
        return Manifests.cart(aggregate = "basket").copyWith(
            idSource = AggregateIdSource.OWNER,
            commands = listOf(routed("CreateBasket", Creation.REQUIRED), routed("PutItem", Creation.NONE)) + extra +
                Manifests.LIFECYCLE.map { SystemCommands.lifecycle("shop", "basket", it, owned = true) },
            events = emptyList(),
        )
    }

    @Test
    fun `the routes without an id of an aggregate whose id is its owner's should conflict like the others`() {
        val duplicate = CommandManifest(
            name = "Put_Item",
            schema = Manifest.schemaRef("sample.Put_Item"),
            routes = CommandRoutes.of("shop", "basket", "Put_Item", Creation.NONE, unaddressed = true),
        )
        // A domain command routed where the caller's own DeleteAggregate is.
        val shadow = CommandManifest(
            name = "Empty",
            schema = Manifest.schemaRef("sample.Empty"),
            routes = listOf(CommandRoutes.ownDeleteRoute("shop", "basket")),
        )
        val fragment = Manifests.fragment(aggregates = listOf(Manifests.cart(), ownedBasket(duplicate, shadow)))
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
        }.conflicts
        conflicts.assert().containsExactly(
            "route POST /shop/basket/{id}/put-item is declared by shop.basket.PutItem (a.json) and " +
                "shop.basket.Put_Item (a.json)",
            "route POST /shop/basket/put-item is declared by shop.basket.PutItem (a.json) and " +
                "shop.basket.Put_Item (a.json)",
            "route DELETE /shop/basket is declared by shop.basket.Empty (a.json) and " +
                "shop.basket.wow.lifecycle.DeleteAggregate (a.json)",
        )
    }

    @Test
    fun `the routes without an id should merge beside the routes of an aggregate of assigned ids`() {
        val fragment = Manifests.fragment(aggregates = listOf(Manifests.cart(), ownedBasket()))
        val merged = ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
        merged.contexts.single().aggregates.single { it.name == "basket" }.commands.flatMap { it.routes }
            .map { "${it.method} ${it.path}" }.assert().containsExactly(
                "POST /shop/basket/{id}/create-basket",
                "POST /shop/basket/create-basket",
                "POST /shop/basket/{id}/put-item",
                "POST /shop/basket/put-item",
                "POST /shop/basket/{id}/wow.lifecycle.transfer-space",
                "POST /shop/basket/wow.lifecycle.transfer-space",
                "DELETE /shop/basket/{id}",
                "DELETE /shop/basket",
            )
    }

    @Test
    fun `reserved names should be refused, every one at once`() {
        val cart = Manifests.cart(context = "wow")
        val reserved = listOf("Query", "State", "wow.lifecycle.RestoreAggregate").map { name ->
            CommandManifest(
                name = name,
                schema = Manifest.schemaRef("sample.$name"),
                creation = Creation.ALLOWED,
                routes = CommandRoutes.of("wow", "cart", name, Creation.ALLOWED),
            )
        }
        val fragment = Manifests.fragment("wow", listOf(cart.copyWith(commands = cart.commands + reserved)))
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
        }.conflicts
        conflicts.assert().containsExactly(
            "context wow of a.json takes a name the framework reserves",
            "command wow.cart.wow.lifecycle.RestoreAggregate of a.json takes a name the framework reserves (wow.*)",
            "route POST /wow/cart/{id}/query of wow.cart.Query (a.json) ends in a segment the framework reserves",
            "route POST /wow/cart/query of wow.cart.Query (a.json) ends in a segment the framework reserves",
            "route POST /wow/cart/{id}/state of wow.cart.State (a.json) ends in a segment the framework reserves",
            "route POST /wow/cart/state of wow.cart.State (a.json) ends in a segment the framework reserves",
            "route POST /wow/cart/{id}/wow.lifecycle.restore-aggregate of wow.cart.wow.lifecycle.RestoreAggregate " +
                "(a.json) ends in a segment the framework reserves",
            "route POST /wow/cart/wow.lifecycle.restore-aggregate of wow.cart.wow.lifecycle.RestoreAggregate " +
                "(a.json) ends in a segment the framework reserves",
        )
    }

    @Test
    fun `partition merges while schedule and snapshot in any case are refused at merge time in every context`() {
        listOf("partition", "Partition", "PARTITION").forEach { name ->
            val aggregate = Manifests.cart(aggregate = name)
            val fragment = Manifests.fragment(aggregates = listOf(aggregate))
            val merged = ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
            merged.contexts.single().aggregates.single().name.assert().isEqualTo(name)
        }
        val expected = mapOf(
            "schedule" to "used by the context's built-in job aggregate",
            "snapshot" to "used by the context's built-in snapshot rebuild aggregate",
        )
        // Refused in a context with no jobs and snapshots disabled too.
        listOf("schedule", "Schedule", "SCHEDULE", "snapshot", "Snapshot", "SNAPSHOT").forEach { name ->
            val canonical = name.lowercase()
            val aggregate = Manifests.cart(aggregate = name).copyWith(snapshot = SnapshotManifest(enabled = false))
            val fragment = Manifests.fragment(aggregates = listOf(aggregate))
            val conflicts = assertThrows<ManifestConflictException> {
                ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
            }.conflicts
            val expectedReason = expected.getValue(canonical)
            conflicts.assert().describedAs(name).containsExactly(
                "aggregate shop.$name of a.json takes the reserved name \"$canonical\" ($expectedReason)",
            )
        }
    }

    private fun conflictsOf(fragment: Manifest): List<String> = runCatching {
        ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
    }.exceptionOrNull()?.let { (it as ManifestConflictException).conflicts }.orEmpty()

    private fun cartIn(context: String, aggregate: String): Manifest =
        Manifests.fragment(context, aggregates = listOf(Manifests.cart(context, aggregate)))

    @Test
    fun `a route by id whose other segments take more than its share of a gateway's path should be refused`() {
        // The cart's longest route by id: "/" the context "/" the aggregate "/" "/" and its lifecycle command's segment,
        // wow.lifecycle.transfer-space (28): with 256 characters of aggregate, 224 of context leave it 512.
        val aggregate = "a".repeat(256)
        conflictsOf(cartIn("c".repeat(224), aggregate)).assert().isEmpty()
        val context = "c".repeat(225)
        conflictsOf(cartIn(context, aggregate)).assert().containsExactly(
            "route POST /$context/$aggregate/{id}/wow.lifecycle.transfer-space of " +
                "$context.$aggregate.wow.lifecycle.TransferSpace (a.json) takes 513 characters percent-encoded " +
                "besides its id, more than the 512 a route by id may take of a gateway's 2048-character path: " +
                "shorten the aggregate $aggregate, its longest name",
        )
        // The state read's trace, the framework's longest route by id of an aggregate: 6 + 2 + "state/trace" (11); a
        // name a path escapes counts three characters a byte.
        val unicode = "购".repeat(167)
        val traced = Manifests.cart(aggregate = unicode).copyWith(commands = emptyList())
        conflictsOf(Manifests.fragment(aggregates = listOf(traced))).assert().containsExactly(
            "route GET /shop/$unicode/{id}/state/trace of the state read of shop.$unicode (a.json) takes 1522 " +
                "characters percent-encoded besides its id, more than the 512 a route by id may take of a gateway's " +
                "2048-character path: shorten the aggregate $unicode, its longest name",
        )
    }

    @Test
    fun `a segment of a route by id longer than a gateway takes should be refused, counted in UTF-16 units`() {
        // 256 characters of aggregate are a segment a gateway takes; 257 are not, on each of the cart's routes by id.
        conflictsOf(cartIn("shop", "a".repeat(256))).assert().isEmpty()
        val long = "a".repeat(257)
        val conflicts = conflictsOf(cartIn("shop", long))
        conflicts.map { it.substringBefore(" of ") }.assert().containsExactly(
            "route POST /shop/$long/{id}/create-cart",
            "route POST /shop/$long/{id}/put-item",
            "route POST /shop/$long/{id}/wow.lifecycle.transfer-space",
            "route DELETE /shop/$long/{id}",
            "route GET /shop/$long/{id}/state/trace",
        )
        conflicts.last().assert().isEqualTo(
            "route GET /shop/$long/{id}/state/trace of the state read of shop.$long (a.json) has a segment of 257 " +
                "characters, more than the 256 a gateway takes of one: shorten the aggregate $long",
        )
        // Counted in UTF-16 units, as a gateway counts a segment decoded: 200 two-byte characters are a segment it
        // takes (their route too long percent-encoded), 129 emoji, 258 units, are not.
        conflictsOf(cartIn("shop", "é".repeat(200))).filter { "has a segment" in it }.assert().isEmpty()
        conflictsOf(cartIn("shop", "😀".repeat(129))).filter { "has a segment of 258 characters" in it }.assert()
            .hasSize(5)
    }

    @Test
    fun `a route breaking both bounds should be refused for each, naming the command or the segment to shorten`() {
        val cart = Manifests.cart()
        val name = "Put" + "Item".repeat(124)
        val segment = CommandRoutes.segment(name)
        val command = CommandManifest(
            name = name,
            schema = Manifest.schemaRef("sample.PutItem2"),
            routes = CommandRoutes.of("shop", "cart", name, Creation.NONE),
        )
        conflictsOf(Manifests.fragment(aggregates = listOf(cart.copyWith(commands = cart.commands + command))))
            .assert().containsExactly(
                "route POST /shop/cart/{id}/$segment of shop.cart.$name (a.json) takes 635 characters " +
                    "percent-encoded besides its id, more than the 512 a route by id may take of a gateway's " +
                    "2048-character path: shorten the command $name, its longest name",
                "route POST /shop/cart/{id}/$segment of shop.cart.$name (a.json) has a segment of 623 characters, " +
                    "more than the 256 a gateway takes of one: shorten the command $name",
            )
        // A hand-written route whose segment is none of its names: the segment is named.
        val written = "x".repeat(257)
        val route = RouteManifest("POST", "/shop/cart/{id}/$written")
        val handWritten = command.copyWith(name = "Put", routes = listOf(route))
        conflictsOf(Manifests.fragment(aggregates = listOf(cart.copyWith(commands = cart.commands + handWritten))))
            .assert().containsExactly(
                "route POST /shop/cart/{id}/$written of shop.cart.Put (a.json) has a segment of 257 characters, more " +
                    "than the 256 a gateway takes of one: shorten the segment $written",
            )
    }

    @Test
    fun `a context's job routes should be held to the same share, naming the context to shorten`() {
        // "/" (1), the context, "/schedule/" (10), "/wow.schedule.reschedule-job" (28): 474 characters of context take
        // 513.
        val context = "c".repeat(474)
        val fragment = Manifests.fragment(context, aggregates = emptyList()).let { fragment ->
            fragment.copyWith(
                contexts = fragment.contexts.map { it.copyWith(commands = SystemCommands.jobs(context)) },
            )
        }
        assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
        }.conflicts.assert().contains(
            "route POST /$context/schedule/{id}/wow.schedule.reschedule-job of $context.wow.schedule.RescheduleJob (a.json) " +
                "takes 513 characters percent-encoded besides its id, more than the 512 a route by id may take of a " +
                "gateway's 2048-character path: shorten the context $context, its longest name",
        )
    }

    @Test
    fun `a system command should be named in the system namespace, and its routes the framework's alone`() {
        val cart = Manifests.cart()
        val misnamed = CommandManifest(
            name = "Purge",
            schema = Manifest.schemaRef("sample.Purge"),
            routes = listOf(RouteManifest("POST", "/shop/cart/{id}/purge")),
            system = true,
        )
        // A domain command routed where the framework's DeleteAggregate is.
        val shadow = CommandManifest(
            name = "Remove",
            schema = Manifest.schemaRef("sample.Remove"),
            routes = listOf(CommandRoutes.deleteRoute("shop", "cart")),
        )
        val fragment = Manifests.fragment(
            aggregates = listOf(cart.copyWith(commands = cart.commands + misnamed + shadow))
        )
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
        }.conflicts
        conflicts.assert().containsExactly(
            "system command shop.cart.Purge of a.json is not named in the system namespace (wow.*)",
            "route DELETE /shop/cart/{id} is declared by shop.cart.wow.lifecycle.DeleteAggregate (a.json) and " +
                "shop.cart.Remove (a.json)",
        )
    }

    @Test
    fun `a context's errors should be its own and declared once`() {
        val fragment = Manifests.fragment().let { fragment ->
            val context = fragment.contexts.single()
            val errors = context.errors + context.errors + ErrorManifest(FrameworkCodes.COMMAND_BUSY, 429)
            fragment.copyWith(contexts = listOf(context.copyWith(errors = errors)))
        }
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
        }.conflicts
        conflicts.assert().containsExactly(
            "error cart.empty of context shop is declared twice in a.json",
            "error wow.command.busy of context shop in a.json takes the framework's prefix",
        )
    }

    @Test
    fun `a fragment's top-level errors should be the framework's`() {
        val fragment = Manifests.fragment().copyWith(
            errors = FrameworkErrors.ALL.take(1) + ErrorManifest("cart.empty", 422) +
                ErrorManifest(FrameworkCodes.COMMAND_BUSY, 503),
        )
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
        }.conflicts
        conflicts.assert().containsExactly(
            "error cart.empty of a.json is not the framework's; a context lists its domain's errors",
            "error wow.command.busy of a.json is not the framework's; a context lists its domain's errors",
        )
    }

    @Test
    fun `merging should be the same whatever the order of the fragments`() {
        val shop = ManifestFragment("shop.json", Manifests.fragment("shop", defs = mapOf("z" to 1, "a" to 2)))
        val billing = ManifestFragment("billing.json", Manifests.fragment("billing", defs = mapOf("m" to 3)))
        ManifestMerger.merge(listOf(shop, billing)).assert().isEqualTo(ManifestMerger.merge(listOf(billing, shop)))
    }

    @Test
    fun `aggregates listing the same lifecycle commands should not conflict and keep their lists`() {
        val basket = Manifests.cart(aggregate = "basket").let { basket ->
            basket.copyWith(
                commands = listOf(SystemCommands.lifecycle("shop", "basket", Manifests.LIFECYCLE.first())),
                events = emptyList(),
            )
        }
        val shop = ManifestFragment("shop.json", Manifests.fragment("shop", listOf(Manifests.cart(), basket)))
        val billing = ManifestFragment("billing.json", Manifests.fragment("billing"))

        val merged = ManifestMerger.merge(listOf(shop, billing))

        merged.contexts.flatMap { context ->
            context.aggregates.map { aggregate ->
                "${context.name}.${aggregate.name}" to aggregate.commands.filter { it.system }.map { it.name }
            }
        }
            .assert().containsExactly(
                "billing.cart" to Manifests.LIFECYCLE,
                "shop.cart" to Manifests.LIFECYCLE,
                "shop.basket" to Manifests.LIFECYCLE.take(1),
            )
    }

    @Test
    fun `a context declared by two fragments should conflict`() {
        val exception = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(
                listOf(
                    ManifestFragment("a.json", Manifests.fragment("shop")),
                    ManifestFragment("b.json", Manifests.fragment("shop")),
                ),
            )
        }
        exception.conflicts.assert().contains("context shop is declared by a.json and b.json")
    }

    @Test
    fun `a command name taken by another command's alias should conflict`() {
        val cart = Manifests.cart()
        val addItem = cart.commands[0].copyWith(name = "AddItem", aliases = emptyList(), routes = emptyList())
        val clash = cart.copyWith(commands = cart.commands + addItem)
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", Manifests.fragment(aggregates = listOf(clash)))))
        }.conflicts
        conflicts.assert().containsExactly(
            "command type shop.cart.AddItem is declared by shop.cart.PutItem (a.json) and shop.cart.AddItem (a.json)",
        )
    }

    @Test
    fun `an event's full former name taken by an event of another aggregate should conflict`() {
        val basket = Manifests.cart(aggregate = "basket").let { basket ->
            val events = basket.events.map { it.copyWith(aliases = emptyList()) }
            basket.copyWith(events = events + EventManifest("ItemAdded", schema = "#/\$defs/x"))
        }
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(
                listOf(ManifestFragment("a.json", Manifests.fragment(aggregates = listOf(Manifests.cart(), basket)))),
            )
        }.conflicts
        conflicts.assert().containsExactly(
            "event type shop.basket.ItemAdded is declared by shop.cart.ItemPut (a.json) and shop.basket.ItemAdded (a.json)",
        )
    }

    @Test
    fun `a subscription declared twice in a context should conflict`() {
        val fragment = Manifests.fragment().let { fragment ->
            val context = fragment.contexts.single()
            fragment.copyWith(
                contexts = listOf(
                    context.copyWith(subscriptions = context.subscriptions + context.subscriptions.first())
                )
            )
        }
        assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
        }.conflicts.assert().containsExactly(
            "subscription CartSummary.onEvent of context shop is declared twice in a.json"
        )
    }

    @Test
    fun `a query model declared twice, or on a route another declares, should conflict`() {
        val cart = Manifests.cart()
        val twice = cart.copyWith(queries = cart.queries + cart.queries.last())
        val clash = Manifests.cart(aggregate = "basket").let { basket ->
            basket.copyWith(
                events = emptyList(),
                queries = basket.queries.map { it.copyWith(routes = QueryRoutes.of("shop", "cart", it.model)) },
            )
        }
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(
                listOf(ManifestFragment("a.json", Manifests.fragment(aggregates = listOf(twice, clash)))),
            )
        }.conflicts
        conflicts.assert().containsExactly(
            "query model events of aggregate shop.cart is declared twice in a.json",
            "route POST /shop/cart/snapshot/query is declared by query shop.cart.snapshot (a.json) and " +
                "query shop.basket.snapshot (a.json)",
            "route GET /shop/cart/snapshot/query is declared by query shop.cart.snapshot (a.json) and " +
                "query shop.basket.snapshot (a.json)",
            "route POST /shop/cart/events/query is declared by query shop.cart.events (a.json) and " +
                "query shop.cart.events (a.json) and query shop.basket.events (a.json)",
            "route GET /shop/cart/events/query is declared by query shop.cart.events (a.json) and " +
                "query shop.cart.events (a.json) and query shop.basket.events (a.json)",
        )
    }

    @Test
    fun `a published stream should be of an aggregate of its context, once, on a topic of its own`() {
        val shop = Manifests.fragment().let { fragment ->
            val context = fragment.contexts.single()
            val published = context.published + PublishedManifest("cart", "wow.shop.cart.v2") +
                PublishedManifest("order", "wow.billing.cart.state")
            fragment.copyWith(contexts = listOf(context.copyWith(published = published)))
        }
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(
                listOf(ManifestFragment("a.json", shop), ManifestFragment("b.json", Manifests.fragment("billing"))),
            )
        }.conflicts
        conflicts.assert().containsExactly(
            "context shop in a.json publishes order, which is not one of its aggregates",
            "aggregate shop.cart is published twice in a.json",
            "topic wow.billing.cart.state is published by shop.order (a.json) and billing.cart (b.json)",
        )
    }

    @Test
    fun `only a saga should handle rejections`() {
        val fragment = Manifests.fragment().let { fragment ->
            val context = fragment.contexts.single()
            val projection = context.subscriptions.first().copyWith(rejected = emptyList())
            fragment.copyWith(contexts = listOf(context.copyWith(subscriptions = listOf(projection))))
        }
        assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
        }.conflicts.assert().containsExactly(
            "subscription CartSummary.onEvent of context shop in a.json handles receipts but is a PROJECTION",
        )
    }

    @Test
    fun `a job declared twice differently, or beside an aggregate named schedule, should conflict`() {
        val fragment = Manifests.fragment().let { fragment ->
            val context = fragment.contexts.single()
            val saga = context.subscriptions.first().copyWith(kind = SubscriptionKind.SAGA)
            val nightly = saga.copyWith(name = "Jobs.nightly", job = JobManifest("nightly", "0 0 3 * * *"))
            val again = nightly.copyWith(name = "Jobs.again")
            val other = nightly.copyWith(name = "Jobs.other", job = JobManifest("nightly", "0 0 4 * * *"))
            val schedule = context.aggregates.first().copyWith(name = "schedule")
            fragment.copyWith(
                contexts = listOf(
                    context.copyWith(
                        aggregates = context.aggregates + schedule,
                        subscriptions = listOf(nightly, again, other),
                    ),
                ),
            )
        }
        assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
        }.conflicts.assert().contains(
            "job nightly of context shop is declared twice, differently, in a.json",
            "aggregate shop.schedule of a.json takes the reserved name \"schedule\" " +
                "(used by the context's built-in job aggregate)",
        )
    }

    @Test
    fun `a schema that differs between fragments should conflict`() {
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(
                listOf(
                    ManifestFragment("a.json", Manifests.fragment("shop", defs = shared)),
                    ManifestFragment(
                        "b.json",
                        Manifests.fragment("billing", defs = mapOf("sample.Money" to mapOf("type" to "number")))
                    ),
                ),
            )
        }.conflicts
        conflicts.assert().containsExactly("schema sample.Money differs between a.json and b.json")
    }

    @Test
    fun `a fragment of another format should be refused`() {
        val exception = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", Manifests.fragment().copyWith(format = 2))))
        }
        exception.conflicts.assert().containsExactly("a.json is of format 2, not 1")
        exception.message.assert().contains("- a.json is of format 2, not 1")
    }

    @Test
    fun `a server module's fragment should add its service routes to the context its domain declares`() {
        val domain = ManifestFragment("shop-domain.json", Manifests.fragment())
        val summary = ServiceRouteManifest(
            name = "summary",
            route = RouteManifest("GET", "/shop/summaries/{day}"),
            parameters = listOf(
                RouteParameterManifest("day", RouteParameterManifest.Location.PATH, mapOf("type" to "string")),
            ),
            // A framework code is every Manifest's own: a route may refuse with it without its context declaring it.
            errors = listOf("shop.summary.closed", FrameworkCodes.COMMAND_UNHANDLED),
        )
        val server = ManifestFragment(
            "shop-server.json",
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        name = "shop",
                        errors = listOf(ErrorManifest("shop.summary.closed", 409)),
                        routes = listOf(summary),
                    ),
                ),
            ),
        )
        val context = ManifestMerger.merge(listOf(domain, server)).contexts.single()
        context.aggregates.map { it.name }.assert().containsExactly("cart")
        context.routes.assert().containsExactly(summary)
        context.errors.map { it.code }.assert().contains("cart.empty", "shop.summary.closed")
    }

    @Test
    fun `a service route should be named once, refuse with its context's errors and take no one else's route`() {
        val fragment = Manifests.fragment().let { fragment ->
            val context = fragment.contexts.single()
            val routes = listOf(
                ServiceRouteManifest("summary", RouteManifest("GET", "/shop/summaries")),
                ServiceRouteManifest("summary", RouteManifest("GET", "/shop/summaries/today")),
                ServiceRouteManifest("carts", RouteManifest("GET", "/shop/cart/all")),
                ServiceRouteManifest("states", RouteManifest("GET", "/shop/reports/state")),
                ServiceRouteManifest("odd", RouteManifest("GET", "/shop/odd"), errors = listOf("shop.odd")),
                // The framework's code, and one the framework does not have.
                ServiceRouteManifest(
                    "lookup",
                    RouteManifest("GET", "/shop/lookup"),
                    errors = listOf(FrameworkCodes.AGGREGATE_NOT_FOUND, "wow.aggregate.notfound"),
                ),
            )
            fragment.copyWith(contexts = listOf(context.copyWith(routes = routes)))
        }
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
        }.conflicts
        conflicts.assert().contains(
            "service route summary of context shop is declared twice in a.json",
            "service route shop.odd (a.json) refuses with shop.odd, which is not an error of the context",
            "service route shop.lookup (a.json) refuses with wow.aggregate.notfound, which is not an error of the " +
                "framework",
        )
        conflicts.filter { it.contains(FrameworkCodes.AGGREGATE_NOT_FOUND) }.assert().isEmpty()
        conflicts.filter { it.contains("takes a segment an aggregate, the jobs or the framework reserves") }
            .assert().hasSize(2)
    }

    @Test
    fun `two server fragments in either order should merge into one Manifest`() {
        // The routes and errors they add are ordered by their sources, not by the class path's order (#6841).
        val domain = ManifestFragment("shop-domain.json", Manifests.fragment())
        fun server(file: String, route: String, code: String) = ManifestFragment(
            file,
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        name = "shop",
                        errors = listOf(ErrorManifest(code, 409)),
                        routes = listOf(
                            ServiceRouteManifest(route, RouteManifest("GET", "/shop/$route"), errors = listOf(code)),
                        ),
                    ),
                ),
            ),
        )
        val reports = server("shop-reports.json", "reports", "shop.reports.closed")
        val summaries = server("shop-summaries.json", "summaries", "shop.summaries.closed")
        ManifestMerger.merge(listOf(domain, reports, summaries)).assert()
            .isEqualTo(ManifestMerger.merge(listOf(summaries, domain, reports)))
    }
}
