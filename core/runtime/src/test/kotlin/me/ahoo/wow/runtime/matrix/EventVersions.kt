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

package me.ahoo.wow.runtime.matrix

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.AggregateModelBuilder
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.runtime.sink.FieldMasks
import me.ahoo.wow.runtime.sink.NoMasks
import me.ahoo.wow.spi.read.StateMasks
import tools.jackson.databind.node.ObjectNode

/** A version of the producer's contract: N, the earlier, and N+1, the one a row's change makes. */
enum class Version(val key: String) { N("n"), N1("n1") }

/**
 * The events of the producer's `shop.cart`, of both versions, each a class of its own as two releases of an api
 * jar hold them. The consumer's typed handler takes this type: every class of its contract's version is one, the row's
 * event and the sentinel alike, so the sentinel is handled in order behind the row's event, by the same subscription.
 */
sealed interface CartEvent {
    /** The number of the command that committed it. */
    val n: Int

    /** Contract N's event, in every row: `shop.cart.ItemAdded` at revision 1. */
    data class ItemAdded(override val n: Int) : CartEvent

    /** `rename-simple`, `rename-full`: N+1 renames it `ItemPut`, keeping `ItemAdded` as an alias. */
    data class ItemPut(override val n: Int) : CartEvent

    /** `revision`: N+1 raises it to revision 2, with a value its `@Upgrade` from revision 1 fills. */
    data class ItemAddedSku(override val n: Int, val sku: String) : CartEvent

    /** `rename-and-revision`: N+1 renames it `ItemPut` and raises it to revision 2. */
    data class ItemPutSku(override val n: Int, val sku: String) : CartEvent

    /** `optional-property`: N+1 adds an optional value, at the same revision. */
    data class ItemAddedNoted(override val n: Int, val note: String? = null) : CartEvent

    /** `sensitive-added`: N+1 adds a `@Sensitive` value, at revision 2 as #7394 requires. */
    data class ItemAddedCard(override val n: Int, val card: String? = null) : CartEvent

    /** The sentinel, the same in both versions: committed after a stream's events, so its handling decides them. */
    data class Marked(override val n: Int) : CartEvent
}

/** The command that commits a row's event, numbered [n]. */
data class Add(val n: Int)

/** The command that commits the sentinel. */
data class Mark(val n: Int)

/** The cart's state: how many events it took. */
class Cart {
    var events: Int = 0
}

/**
 * Both versions of the producer for a row of the event half (#7611): its kernel model, which its writer commits and
 * its publisher reads with, and its contract, the Manifest of `shop` the compiler writes from the same declarations,
 * which a consumer on that version holds and the compatibility check compares. Contract N is the same in every row.
 */
internal object EventVersions {
    val CART = AggregateType("shop", "cart")

    /** The stream's topic, as the contract names it. */
    const val TOPIC = "wow.shop.cart.state"

    /** The value `sensitive-added`'s N+1 commits, which no publication may carry. */
    const val SECRET = "4111-1111-1111-1111"

    /** The full name of contract N's event, as the log stores it. */
    const val ITEM_ADDED = "shop.cart.ItemAdded"

    /** The full name a rename gives it in N+1. */
    const val ITEM_PUT = "shop.cart.ItemPut"

    /** The row's event class of [version], null where that version has none (`retired`'s N+1). */
    fun eventOf(row: EventRow, version: Version): Class<out CartEvent>? = when {
        version == Version.N -> CartEvent.ItemAdded::class.java
        else -> when (row) {
            EventRow.RENAME_SIMPLE, EventRow.RENAME_FULL -> CartEvent.ItemPut::class.java
            EventRow.REVISION -> CartEvent.ItemAddedSku::class.java
            EventRow.RENAME_AND_REVISION -> CartEvent.ItemPutSku::class.java
            EventRow.OPTIONAL_PROPERTY -> CartEvent.ItemAddedNoted::class.java
            EventRow.SENSITIVE_ADDED -> CartEvent.ItemAddedCard::class.java
            EventRow.RETIRED -> null
        }
    }

    /** The model of [version]: the row's event (or its retirement) beside the sentinel. */
    fun model(row: EventRow, version: Version): AggregateModel<Cart> = aggregate<Cart>(CART.context, CART.name) {
        initial { Cart() }
        decide<Mark>(Creation.ALLOWED) { _, body -> Decision.events(CartEvent.Marked(body.n)) }
        evolve<CartEvent.Marked> { events++ }
        if (version == Version.N) {
            decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(CartEvent.ItemAdded(body.n)) }
            evolve<CartEvent.ItemAdded> { events++ }
        } else {
            newer(row)
        }
    }

    /** N+1's declarations of [row]: what the row changes, as the compiler writes the model from the annotations. */
    private fun AggregateModelBuilder<Cart>.newer(row: EventRow) {
        when (row) {
            EventRow.RENAME_SIMPLE, EventRow.RENAME_FULL -> {
                decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(CartEvent.ItemPut(body.n)) }
                evolve<CartEvent.ItemPut> { events++ }
                alias<CartEvent.ItemPut>(ITEM_ADDED)
            }

            EventRow.REVISION -> {
                decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(CartEvent.ItemAddedSku(body.n, "sku")) }
                evolve<CartEvent.ItemAddedSku>(ITEM_ADDED, revision = 2) { events++ }
                upgrade<CartEvent.ItemAddedSku>(1) { (it as ObjectNode).deepCopy().put("sku", "none") }
            }

            EventRow.RENAME_AND_REVISION -> {
                decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(CartEvent.ItemPutSku(body.n, "sku")) }
                evolve<CartEvent.ItemPutSku>(ITEM_PUT, revision = 2) { events++ }
                upgrade<CartEvent.ItemPutSku>(1) { (it as ObjectNode).deepCopy().put("sku", "none") }
                alias<CartEvent.ItemPutSku>(ITEM_ADDED)
            }

            EventRow.OPTIONAL_PROPERTY -> {
                decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(CartEvent.ItemAddedNoted(body.n, "noted")) }
                evolve<CartEvent.ItemAddedNoted>(ITEM_ADDED) { events++ }
            }

            EventRow.SENSITIVE_ADDED -> {
                decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(CartEvent.ItemAddedCard(body.n, SECRET)) }
                evolve<CartEvent.ItemAddedCard>(ITEM_ADDED, revision = 2) { events++ }
                upgrade<CartEvent.ItemAddedCard>(1) { it }
            }

            EventRow.RETIRED -> retired(ITEM_ADDED)
        }
    }

    /**
     * The masks [version]'s publisher takes, as its schema gives them: `sensitive-added`'s N+1 masks the card it
     * added; every other version's schema marks nothing sensitive.
     */
    fun masksOf(row: EventRow, version: Version): StateMasks =
        if (row == EventRow.SENSITIVE_ADDED && version == Version.N1) {
            FieldMasks("card", setOf(ITEM_ADDED), masksStates = false)
        } else {
            NoMasks
        }

    /**
     * The contract of [version]: its events as its model names and revises them, each referring to its class, with
     * the former name as `@Alias` writes it (the model holds the full one, as the compiler writes it), the retired
     * names, and the published stream.
     */
    fun contractOf(row: EventRow, version: Version): Manifest {
        val model = model(row, version)
        val events = listOfNotNull(eventOf(row, version), CartEvent.Marked::class.java).map { type ->
            val event = model.eventType(type)
            EventManifest(
                name = event.name.substringAfterLast('.'),
                aliases = if (event.aliases.isEmpty()) emptyList() else listOf(row.alias!!),
                revision = event.revision,
                schema = Manifest.schemaRef(type.name),
            )
        }
        return Manifest(
            contexts = listOf(
                ContextManifest(
                    CART.context,
                    aggregates = listOf(
                        AggregateManifest(
                            CART.name,
                            state = StateManifest(Manifest.schemaRef(Cart::class.java.name)),
                            events = events,
                            retired = model.retiredEvents.toList(),
                        ),
                    ),
                    published = listOf(PublishedManifest(CART.name, TOPIC, includeState = false)),
                ),
            ),
        )
    }
}
