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
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.AggregateModelBuilder
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.runtime.cluster.LIFECYCLE_BODIES
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The events of `shop.cart` for the self-log matrix (#7611): version N and version N+1 each hold their own event
 * classes, as two adjacent releases of the service jar do.
 */
sealed interface SelfLogEvent {
    val n: Int

    data class ItemAdded(override val n: Int) : SelfLogEvent

    data class ItemPut(override val n: Int) : SelfLogEvent

    data class ItemAddedSku(override val n: Int, val sku: String? = null) : SelfLogEvent

    data class ItemPutSku(override val n: Int, val sku: String? = null) : SelfLogEvent

    data class ItemAddedNoted(override val n: Int, val note: String? = null) : SelfLogEvent

    data class ItemAddedCard(override val n: Int, val card: String? = null) : SelfLogEvent

    data class CouponApplied(override val n: Int, val code: String) : SelfLogEvent

    data class Marked(override val n: Int) : SelfLogEvent
}

/** Command committing `ItemAdded` (or its N+1 evolution). */
data class SelfLogAdd(val n: Int)

/** Command committing `CouponApplied` (only in N+1 of `event-added`). */
data class SelfLogApplyCoupon(val n: Int, val code: String)

/** Command committing `Marked` after observing the current aggregate state. */
data class SelfLogMark(val n: Int)

/** Read-only command returning `Decision.unchanged()` after observing the current aggregate state. */
data class SelfLogProbe(val n: Int)

/** Snapshot of the state a decide function observed when running a command. */
internal data class ObservedState(val items: List<String>, val label: String? = null)

/** Version N's state (and N+1's for rows that do not change the state schema). */
open class SelfLogCart {
    var items: MutableList<String> = mutableListOf()
}

/** Version N+1's state for `state-schema` and `state-schema-revision`: adds [label]. */
class SelfLogCartV2 : SelfLogCart() {
    var label: String? = null
}

/**
 * Both versions of `shop.cart` for one row of the self-log matrix (#7611): kernel models (recording what `decide`
 * observed and what `evolve` decoded) and their Manifests.
 */
internal object SelfLogVersions {
    val CART = AggregateType("shop", "cart")

    const val SERVICE = "shop-service"
    const val ITEM_ADDED = "shop.cart.ItemAdded"
    const val ITEM_PUT = "shop.cart.ItemPut"
    const val COUPON_APPLIED = "shop.cart.CouponApplied"
    const val SECRET = "4111-1111-1111-1111"
    const val UPGRADED = "none"
    const val SKU = "sku"
    const val NOTE = "noted"
    const val COUPON = "SAVE10"
    const val PROCESSOR = "SelfLogMatrix"
    const val FUNCTION = "onCart"
    const val MARKED_FUNCTION = "onMarked"

    /** What the deciding node records as it loads and evolves events. */
    class Recorder {
        val seen = CopyOnWriteArrayList<ObservedState>()
        val evolved = CopyOnWriteArrayList<SelfLogEvent>()
    }

    /** The kernel model of [version] for [row], recording every decision's state and every evolved event in [recorder]. */
    fun model(row: SelfLogRow, version: Version, recorder: Recorder = Recorder()): AggregateModel<out SelfLogCart> =
        if (version == Version.N1 && row.changesStateSchema) {
            modelV2(row, recorder)
        } else {
            modelV1(row, version, recorder)
        }

    private fun modelV1(row: SelfLogRow, version: Version, recorder: Recorder): AggregateModel<SelfLogCart> =
        aggregate<SelfLogCart>(CART.context, CART.name) {
            initial { SelfLogCart() }
            commonCommands(recorder) { ObservedState(it.items.toList()) }
            evolve<SelfLogEvent.Marked> {
                recorder.evolved += it
                items += "mark:${it.n}"
            }
            if (version == Version.N) {
                decide<SelfLogAdd>(Creation.ALLOWED) { _, body -> Decision.events(SelfLogEvent.ItemAdded(body.n)) }
                evolve<SelfLogEvent.ItemAdded> {
                    recorder.evolved += it
                    items += "item:${it.n}"
                }
            } else {
                newerV1(row, recorder)
            }
        }

    private fun modelV2(row: SelfLogRow, recorder: Recorder): AggregateModel<SelfLogCartV2> =
        aggregate<SelfLogCartV2>(CART.context, CART.name) {
            if (row == SelfLogRow.STATE_SCHEMA_REVISION) {
                stateRevision(2)
            }
            initial { SelfLogCartV2() }
            commonCommands(recorder) { ObservedState(it.items.toList(), it.label) }
            decide<SelfLogAdd>(Creation.ALLOWED) { _, body -> Decision.events(SelfLogEvent.ItemAdded(body.n)) }
            evolve<SelfLogEvent.ItemAdded> {
                recorder.evolved += it
                items += "item:${it.n}"
                label = "v2:${it.n}"
            }
            evolve<SelfLogEvent.Marked> {
                recorder.evolved += it
                items += "mark:${it.n}"
            }
        }

    private fun <S : SelfLogCart> AggregateModelBuilder<S>.commonCommands(
        recorder: Recorder,
        snapshot: (S) -> ObservedState,
    ) {
        decide<SelfLogMark>(Creation.ALLOWED) { state, body ->
            recorder.seen += snapshot(state)
            Decision.events(SelfLogEvent.Marked(body.n))
        }
        decide<SelfLogProbe>(Creation.ALLOWED) { state, _ ->
            recorder.seen += snapshot(state)
            Decision.NoOp
        }
    }

    private fun AggregateModelBuilder<SelfLogCart>.newerV1(row: SelfLogRow, recorder: Recorder) {
        when (row) {
            SelfLogRow.RENAME_SIMPLE, SelfLogRow.RENAME_FULL -> newerRenamed(recorder)
            SelfLogRow.REVISION -> newerRevision(recorder)
            SelfLogRow.RENAME_AND_REVISION -> newerRenameAndRevision(recorder)
            SelfLogRow.OPTIONAL_PROPERTY, SelfLogRow.OPTIONAL_PROPERTY_SOURCED -> newerOptionalProperty(row, recorder)
            SelfLogRow.SENSITIVE_ADDED -> newerSensitiveAdded(recorder)
            SelfLogRow.RETIRED -> retired(ITEM_ADDED)
            SelfLogRow.EVENT_ADDED -> newerEventAdded(recorder)
            SelfLogRow.STATE_SCHEMA, SelfLogRow.STATE_SCHEMA_REVISION ->
                error("${row.key} uses SelfLogCartV2.")
        }
    }

    private fun AggregateModelBuilder<SelfLogCart>.newerRenamed(recorder: Recorder) {
        decide<SelfLogAdd>(Creation.ALLOWED) { _, body -> Decision.events(SelfLogEvent.ItemPut(body.n)) }
        evolve<SelfLogEvent.ItemPut> {
            recorder.evolved += it
            items += "item:${it.n}"
        }
        alias<SelfLogEvent.ItemPut>(ITEM_ADDED)
    }

    private fun AggregateModelBuilder<SelfLogCart>.newerRevision(recorder: Recorder) {
        decide<SelfLogAdd>(Creation.ALLOWED) { _, body ->
            Decision.events(SelfLogEvent.ItemAddedSku(body.n, SKU))
        }
        evolve<SelfLogEvent.ItemAddedSku>(ITEM_ADDED, revision = 2) {
            recorder.evolved += it
            items += "item:${it.n}"
        }
        upgrade<SelfLogEvent.ItemAddedSku>(1) { (it as ObjectNode).deepCopy().put(SKU, UPGRADED) }
    }

    private fun AggregateModelBuilder<SelfLogCart>.newerRenameAndRevision(recorder: Recorder) {
        decide<SelfLogAdd>(Creation.ALLOWED) { _, body ->
            Decision.events(SelfLogEvent.ItemPutSku(body.n, SKU))
        }
        evolve<SelfLogEvent.ItemPutSku>(ITEM_PUT, revision = 2) {
            recorder.evolved += it
            items += "item:${it.n}"
        }
        upgrade<SelfLogEvent.ItemPutSku>(1) { (it as ObjectNode).deepCopy().put(SKU, UPGRADED) }
        alias<SelfLogEvent.ItemPutSku>(ITEM_ADDED)
    }

    private fun AggregateModelBuilder<SelfLogCart>.newerOptionalProperty(row: SelfLogRow, recorder: Recorder) {
        decide<SelfLogAdd>(Creation.ALLOWED) { _, body ->
            Decision.events(SelfLogEvent.ItemAddedNoted(body.n, NOTE))
        }
        evolve<SelfLogEvent.ItemAddedNoted>(ITEM_ADDED) {
            recorder.evolved += it
            val sourced = it.note.takeIf { row == SelfLogRow.OPTIONAL_PROPERTY_SOURCED }
            items += listOfNotNull("item:${it.n}", sourced).joinToString(":")
        }
    }

    private fun AggregateModelBuilder<SelfLogCart>.newerSensitiveAdded(recorder: Recorder) {
        decide<SelfLogAdd>(Creation.ALLOWED) { _, body ->
            Decision.events(SelfLogEvent.ItemAddedCard(body.n, SECRET))
        }
        evolve<SelfLogEvent.ItemAddedCard>(ITEM_ADDED, revision = 2) {
            recorder.evolved += it
            items += "item:${it.n}"
        }
        upgrade<SelfLogEvent.ItemAddedCard>(1) { it }
    }

    private fun AggregateModelBuilder<SelfLogCart>.newerEventAdded(recorder: Recorder) {
        decide<SelfLogAdd>(Creation.ALLOWED) { _, body -> Decision.events(SelfLogEvent.ItemAdded(body.n)) }
        evolve<SelfLogEvent.ItemAdded> {
            recorder.evolved += it
            items += "item:${it.n}"
        }
        decide<SelfLogApplyCoupon>(Creation.ALLOWED) { _, body ->
            Decision.events(SelfLogEvent.CouponApplied(body.n, body.code))
        }
        evolve<SelfLogEvent.CouponApplied>(COUPON_APPLIED) {
            recorder.evolved += it
            items += "coupon:${it.n}:${it.code}"
        }
    }

    /** The command N+1 commits to produce the row's change on [n]. */
    fun n1Command(row: SelfLogRow, n: Int): Any = when (row) {
        SelfLogRow.RETIRED -> SelfLogMark(n)
        SelfLogRow.EVENT_ADDED -> SelfLogApplyCoupon(n, COUPON)
        else -> SelfLogAdd(n)
    }

    /** The item string expected in N's state after N+1 commits [n1Command] for [row] with [n]. */
    fun n1Item(row: SelfLogRow, n: Int): String = when (row) {
        SelfLogRow.RETIRED -> "mark:$n"
        SelfLogRow.EVENT_ADDED -> "coupon:$n:$COUPON"
        else -> "item:$n"
    }

    /** The item string expected in N+1's own state after it commits [n1Command] for [row] with [n]. */
    fun n1OwnItem(row: SelfLogRow, n: Int): String = when (row) {
        SelfLogRow.OPTIONAL_PROPERTY_SOURCED -> "item:$n:$NOTE"
        else -> n1Item(row, n)
    }

    /** The event class and values N+1 is promised when decoding N's `ItemAdded(n)` from the log; null when retired. */
    fun n1EventOfN(row: SelfLogRow, n: Int): SelfLogEvent? = when (row) {
        SelfLogRow.RENAME_SIMPLE, SelfLogRow.RENAME_FULL -> SelfLogEvent.ItemPut(n)
        SelfLogRow.REVISION -> SelfLogEvent.ItemAddedSku(n, UPGRADED)
        SelfLogRow.RENAME_AND_REVISION -> SelfLogEvent.ItemPutSku(n, UPGRADED)
        SelfLogRow.OPTIONAL_PROPERTY, SelfLogRow.OPTIONAL_PROPERTY_SOURCED -> SelfLogEvent.ItemAddedNoted(n, null)
        SelfLogRow.SENSITIVE_ADDED -> SelfLogEvent.ItemAddedCard(n, null)
        SelfLogRow.RETIRED -> null
        SelfLogRow.EVENT_ADDED, SelfLogRow.STATE_SCHEMA, SelfLogRow.STATE_SCHEMA_REVISION -> SelfLogEvent.ItemAdded(n)
    }

    /** The event class and values N is promised when decoding N+1's commit for readable rows; null when unreadable. */
    fun nEventOfN1(row: SelfLogRow, n: Int): SelfLogEvent? = when (row) {
        SelfLogRow.OPTIONAL_PROPERTY,
        SelfLogRow.OPTIONAL_PROPERTY_SOURCED,
        SelfLogRow.STATE_SCHEMA,
        SelfLogRow.STATE_SCHEMA_REVISION,
        -> SelfLogEvent.ItemAdded(n)

        SelfLogRow.RETIRED -> SelfLogEvent.Marked(n)
        else -> null
    }

    /** The unreadable event name and revision N fails on when reading N+1's commit; null for readable rows. */
    fun unreadByN(row: SelfLogRow): Pair<String, Int>? = when (row) {
        SelfLogRow.RENAME_SIMPLE, SelfLogRow.RENAME_FULL -> ITEM_PUT to 1
        SelfLogRow.RENAME_AND_REVISION -> ITEM_PUT to 2
        SelfLogRow.REVISION, SelfLogRow.SENSITIVE_ADDED -> ITEM_ADDED to 2
        SelfLogRow.EVENT_ADDED -> COUPON_APPLIED to 1
        SelfLogRow.OPTIONAL_PROPERTY,
        SelfLogRow.OPTIONAL_PROPERTY_SOURCED,
        SelfLogRow.RETIRED,
        SelfLogRow.STATE_SCHEMA,
        SelfLogRow.STATE_SCHEMA_REVISION,
        -> null
    }

    private fun eventClassesOf(row: SelfLogRow, version: Version): List<Class<out SelfLogEvent>> = when {
        version == Version.N -> listOf(SelfLogEvent.ItemAdded::class.java, SelfLogEvent.Marked::class.java)
        else -> when (row) {
            SelfLogRow.RENAME_SIMPLE, SelfLogRow.RENAME_FULL ->
                listOf(SelfLogEvent.ItemPut::class.java, SelfLogEvent.Marked::class.java)

            SelfLogRow.REVISION ->
                listOf(SelfLogEvent.ItemAddedSku::class.java, SelfLogEvent.Marked::class.java)

            SelfLogRow.RENAME_AND_REVISION ->
                listOf(SelfLogEvent.ItemPutSku::class.java, SelfLogEvent.Marked::class.java)

            SelfLogRow.OPTIONAL_PROPERTY, SelfLogRow.OPTIONAL_PROPERTY_SOURCED ->
                listOf(SelfLogEvent.ItemAddedNoted::class.java, SelfLogEvent.Marked::class.java)

            SelfLogRow.SENSITIVE_ADDED ->
                listOf(SelfLogEvent.ItemAddedCard::class.java, SelfLogEvent.Marked::class.java)

            SelfLogRow.RETIRED ->
                listOf(SelfLogEvent.Marked::class.java)

            SelfLogRow.EVENT_ADDED ->
                listOf(
                    SelfLogEvent.ItemAdded::class.java,
                    SelfLogEvent.CouponApplied::class.java,
                    SelfLogEvent.Marked::class.java,
                )

            SelfLogRow.STATE_SCHEMA, SelfLogRow.STATE_SCHEMA_REVISION ->
                listOf(SelfLogEvent.ItemAdded::class.java, SelfLogEvent.Marked::class.java)
        }
    }

    /** The Manifest of [model] for [ServiceNode] assembly, with optional own-context subscriptions. */
    fun manifest(
        row: SelfLogRow,
        version: Version,
        model: AggregateModel<out SelfLogCart>,
        withSubscriptions: Boolean = false,
    ): Manifest {
        val domainCommands = model.commandTypes.filter { it.name.startsWith("${CART.context}.${CART.name}.") }
        val eventTypes = eventClassesOf(row, version).map { model.eventType(it) }
        val commands = domainCommands.map { type ->
            val simple = type.name.substringAfterLast('.')
            CommandManifest(
                simple,
                schema = Manifest.schemaRef("${CART.context}.${CART.name}.$simple"),
                creation = Creation.ALLOWED,
            )
        } + Lifecycle.COMMANDS.keys.map { SystemCommands.lifecycle(CART.context, CART.name, it) }
        val events = eventTypes.map { type ->
            val simple = type.name.substringAfterLast('.')
            EventManifest(
                name = simple,
                aliases = if (type.aliases.isEmpty()) emptyList() else listOfNotNull(row.alias),
                revision = type.revision,
                schema = Manifest.schemaRef("${CART.context}.${CART.name}.$simple"),
            )
        }
        return Manifest(
            service = ServiceInfo(SERVICE),
            contexts = listOf(
                ContextManifest(
                    CART.context,
                    aggregates = listOf(
                        AggregateManifest(
                            CART.name,
                            state = StateManifest(schema = Manifest.schemaRef("${CART.context}.${CART.name}")),
                            commands = commands,
                            events = events,
                            snapshot = SnapshotManifest(stateRevision = model.stateRevision),
                            retired = model.retiredEvents.toList(),
                        ),
                    ),
                    subscriptions = if (withSubscriptions) subscriptionManifests() else emptyList(),
                ),
            ),
            defs = defsOf(model, domainCommands, eventTypes),
        )
    }

    private fun subscriptionManifests(): List<SubscriptionManifest> = listOf(
        SubscriptionManifest(
            name = "$PROCESSOR.$FUNCTION",
            kind = SubscriptionKind.PROJECTION,
            source = SubscriptionSource(CART.context, listOf(CART.name)),
            function = FunctionManifest(FunctionKind.PROJECT, CART.context, PROCESSOR, FUNCTION),
        ),
        SubscriptionManifest(
            name = "$PROCESSOR.$MARKED_FUNCTION",
            kind = SubscriptionKind.PROJECTION,
            source = SubscriptionSource(CART.context, listOf(CART.name)),
            function = FunctionManifest(FunctionKind.PROJECT, CART.context, PROCESSOR, MARKED_FUNCTION),
        ),
    )

    private fun defsOf(
        model: AggregateModel<out SelfLogCart>,
        domainCommands: List<me.ahoo.wow.kernel.CommandType>,
        eventTypes: List<me.ahoo.wow.kernel.EventType>,
    ): Map<String, Map<String, Any>> = buildMap {
        put(
            "${CART.context}.${CART.name}",
            mapOf("type" to "object", CLASS_KEYWORD to model.stateType.name),
        )
        domainCommands.forEach { type ->
            val simple = type.name.substringAfterLast('.')
            put(
                "${CART.context}.${CART.name}.$simple",
                mapOf("type" to "object", CLASS_KEYWORD to type.type.name),
            )
        }
        eventTypes.forEach { type ->
            val simple = type.name.substringAfterLast('.')
            put(
                "${CART.context}.${CART.name}.$simple",
                mapOf("type" to "object", CLASS_KEYWORD to type.type.name),
            )
        }
        putAll(LIFECYCLE_BODIES)
    }
}
