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
import me.ahoo.wow.kernel.EventUpgrade
import me.ahoo.wow.kernel.UnreadableEventException
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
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

    /**
     * `revision`: N+1 raises it to revision 2, with a value its `@Upgrade` from revision 1 writes (`none`). The value
     * has a default, as an added one often has, so an upgrade that did not run would still decode, its value wrong:
     * the cell compares the values the handler received.
     */
    data class ItemAddedSku(override val n: Int, val sku: String? = null) : CartEvent

    /** `rename-and-revision`: N+1 renames it `ItemPut` and raises it to revision 2, as [ItemAddedSku]. */
    data class ItemPutSku(override val n: Int, val sku: String? = null) : CartEvent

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

    /** What N+1's publisher writes over the card ([masksOf]). */
    const val MASKED = "***"

    /** The value N+1's upgrade writes into a commit of N, and the one N+1 itself commits. */
    private const val UPGRADED = "none"
    private const val SKU = "sku"
    private const val NOTE = "noted"

    /**
     * The event a consumer holding [consumer]'s contract is promised for the row's event numbered [n] that [writer]
     * committed, whoever published it: N's class for a consumer on N, its values as N wrote them; for one on N+1, N+1's
     * class, with the value N+1's upgrade writes into a commit of N (`sku = none`, no note) or N+1's own (`sku`,
     * `noted`), and the card masked where N+1's [publisher] masks it. Null for a consumer whose contract retired the
     * event.
     */
    fun promised(row: EventRow, consumer: Version, writer: Version, publisher: Version, n: Int): CartEvent? {
        if (consumer == Version.N) return CartEvent.ItemAdded(n)
        val sku = if (writer == Version.N) UPGRADED else SKU
        return when (row) {
            EventRow.RENAME_SIMPLE, EventRow.RENAME_FULL -> CartEvent.ItemPut(n)
            EventRow.REVISION -> CartEvent.ItemAddedSku(n, sku)
            EventRow.RENAME_AND_REVISION -> CartEvent.ItemPutSku(n, sku)
            EventRow.OPTIONAL_PROPERTY -> CartEvent.ItemAddedNoted(n, if (writer == Version.N) null else NOTE)
            // N+1's publisher writes its mask whether the card is there or not, so a commit of N it publishes reads
            // masked too. A commit of N that N publishes, at revision 1, has no card, and its upgrade adds none (#7644).
            EventRow.SENSITIVE_ADDED -> CartEvent.ItemAddedCard(n, if (publisher == Version.N) null else MASKED)
            EventRow.RETIRED -> null
        }
    }

    /**
     * How a publisher of N fails a commit of N+1 it cannot read: the [UnreadableEventException] its read of the state
     * throws, which its sink subscription retries and parks the aggregate with, naming the record [name] at [revision],
     * with its [cause]'s message.
     */
    data class Unread(val name: String, val revision: Int, val cause: String?) {
        companion object {
            fun of(failure: UnreadableEventException): Unread =
                Unread(failure.name, failure.revision, failure.cause.message)
        }
    }

    /**
     * How a publisher of N fails a commit of [row]'s N+1: a name it does not know (a rename), a revision newer than its
     * own (a raised revision, the `@Sensitive` value's among them, so it never publishes the card unmasked); null where
     * it reads them (an optional value it ignores; a retired event N+1 no longer commits).
     */
    fun unreadByN(row: EventRow): Unread? = when (row) {
        EventRow.RENAME_SIMPLE, EventRow.RENAME_FULL -> Unread(ITEM_PUT, 1, "$CART has no event named $ITEM_PUT.")
        EventRow.RENAME_AND_REVISION -> Unread(ITEM_PUT, 2, "$CART has no event named $ITEM_PUT.")
        EventRow.REVISION, EventRow.SENSITIVE_ADDED ->
            Unread(ITEM_ADDED, 2, "$ITEM_ADDED revision 2 is newer than revision 1 this model reads.")

        EventRow.OPTIONAL_PROPERTY, EventRow.RETIRED -> null
    }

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

    /** N+1's upgrade from revision 1 of `revision` and `rename-and-revision`: the value it writes, `sku = none`. */
    private val ADD_SKU = EventUpgrade { (it as ObjectNode).deepCopy().put(SKU, UPGRADED) }

    /** N+1's upgrade from revision 1 of `sensitive-added`: a record of N has no card, and gains none. */
    private val KEEP = EventUpgrade { it }

    /**
     * The upgrade from revision 1 that N+1's class of [row] carries on itself (#7644), by the class: the one its
     * model upgrades the log's records with, and the one a consumer holding N+1's contract binds, as the compiler
     * binds a class's `@Upgrade` functions for a typed handler of another context. Null where N+1 raises no revision.
     */
    fun travelling(row: EventRow): Pair<Class<*>, EventUpgrade>? = when (row) {
        EventRow.REVISION -> CartEvent.ItemAddedSku::class.java to ADD_SKU
        EventRow.RENAME_AND_REVISION -> CartEvent.ItemPutSku::class.java to ADD_SKU
        EventRow.SENSITIVE_ADDED -> CartEvent.ItemAddedCard::class.java to KEEP
        else -> null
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
                decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(CartEvent.ItemAddedSku(body.n, SKU)) }
                evolve<CartEvent.ItemAddedSku>(ITEM_ADDED, revision = 2) { events++ }
                upgrade<CartEvent.ItemAddedSku>(1, ADD_SKU)
            }

            EventRow.RENAME_AND_REVISION -> {
                decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(CartEvent.ItemPutSku(body.n, SKU)) }
                evolve<CartEvent.ItemPutSku>(ITEM_PUT, revision = 2) { events++ }
                upgrade<CartEvent.ItemPutSku>(1, ADD_SKU)
                alias<CartEvent.ItemPutSku>(ITEM_ADDED)
            }

            EventRow.OPTIONAL_PROPERTY -> {
                decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(CartEvent.ItemAddedNoted(body.n, NOTE)) }
                evolve<CartEvent.ItemAddedNoted>(ITEM_ADDED) { events++ }
            }

            EventRow.SENSITIVE_ADDED -> {
                decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(CartEvent.ItemAddedCard(body.n, SECRET)) }
                evolve<CartEvent.ItemAddedCard>(ITEM_ADDED, revision = 2) { events++ }
                upgrade<CartEvent.ItemAddedCard>(1, KEEP)
            }

            EventRow.RETIRED -> retired(ITEM_ADDED)
        }
    }

    /**
     * The masks [version]'s publisher takes, as its schema gives them: `sensitive-added`'s N+1 masks the card it
     * added; every other version's schema marks nothing sensitive. The runtime's test masks stand for the query side's
     * (`PayloadMasks`, in `:query`), whose own matrix is #7613's: this row holds who publishes the card, not how it is
     * masked.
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
        val types = listOfNotNull(eventOf(row, version), CartEvent.Marked::class.java)
        val events = types.map { type ->
            val event = model.eventType(type)
            val simple = event.name.substringAfterLast('.')
            EventManifest(
                name = simple,
                aliases = if (event.aliases.isEmpty()) emptyList() else listOf(row.alias!!),
                revision = event.revision,
                schema = Manifest.schemaRef("${CART.context}.${CART.name}.$simple"),
            )
        }
        return Manifest(
            contexts = listOf(
                ContextManifest(
                    CART.context,
                    aggregates = listOf(
                        AggregateManifest(
                            CART.name,
                            state = StateManifest(Manifest.schemaRef("${CART.context}.${CART.name}")),
                            events = events,
                            retired = model.retiredEvents.toList(),
                        ),
                    ),
                    published = listOf(PublishedManifest(CART.name, TOPIC, includeState = false)),
                ),
            ),
            defs = buildMap {
                put("${CART.context}.${CART.name}", mapOf("type" to "object", CLASS_KEYWORD to Cart::class.java.name))
                types.forEach { type ->
                    val simple = model.eventType(type).name.substringAfterLast('.')
                    put("${CART.context}.${CART.name}.$simple", mapOf("type" to "object", CLASS_KEYWORD to type.name))
                }
            },
        )
    }
}
