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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.HeldLogsDeniedException
import me.ahoo.wow.spi.store.Store

/**
 * Where the logs are among all the [stores] of a node, as its host's configuration places them: on the [default] store
 * (`wow.log.store`), but for the types [own] places (`wow.aggregates.[<context>.<aggregate>].log.store`).
 */
@InternalWowApi
class LogPlacements(
    private val stores: Collection<Store>,
    private val default: Store,
    private val own: Map<AggregateType, Store>,
) {
    /** Every store in the host's configuration that may hold a log, each database once by [Store.location]. */
    internal val logStores: List<Store> get() = stores.filter { it.holdsLogs }.distinctBy { it.location }

    /**
     * The stores that hold the history of [type] though its log is not on them ([MovedLogs]). Each database besides its
     * log store's is asked once for a stream, by [Store.location]; one that holds any is still the type's own place
     * when both stores read one table there, two `DataSource` beans of one database say.
     */
    internal suspend fun movedFrom(type: AggregateType): List<MovedLog> {
        val store = own[type] ?: default
        return stores.filter { it.holdsLogs && it.location != store.location }.distinctBy { it.location }
            .filter { other -> other.placeOf(type).let { it != null && it != store.placeOf(type) } }
            .map { MovedLog(type, it.name, store.name, keyOf(type)) }
    }

    private fun keyOf(type: AggregateType): String =
        if (type in own) "wow.aggregates.[$type].log.store" else "wow.log.store"

    private suspend fun Store.placeOf(type: AggregateType): Any? = try {
        facet(HeldLogs::class.java)?.placeOf(type)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (denied: HeldLogsDeniedException) {
        throw IllegalStateException(
            "The store $name cannot say whether it holds commits of $type, which a start asks of every store that can " +
                "hold a log, one kept for snapshots alone too. ${denied.message}",
            denied,
        )
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        throw IllegalStateException(
            "The store $name cannot say whether it holds commits of $type, so the node cannot tell whether the type's " +
                "log was moved away from them. Start again once it answers; take it out of wow.stores only when the " +
                "service uses it for nothing and no log was ever on it.",
            failure,
        )
    }
}

/** The log of [type], on the store [to] by the configuration key [key], while the store [from] holds its commits. */
internal data class MovedLog(val type: AggregateType, val from: String, val to: String, val key: String)

/**
 * What a node checks first as it starts or is activated: that no aggregate type's log store was changed once the type had
 * commits (#10783). On the new, empty log every aggregate of it would load as absent, a command sent again would run
 * again, and a create would begin a second history beside the first.
 *
 * It sees the stores the configuration still names: a store taken out of `wow.stores` in the same change is not asked,
 * nor is one that cannot say what it holds ([HeldLogs]).
 */
internal object MovedLogs {
    /** Refuses the start, every moved type of [contexts] named with both stores and its key, to be decided in one stop. */
    suspend fun requireNone(contexts: Collection<ContextNode>) {
        val moved = contexts.flatMap { context ->
            val types = context.logGroups.flatMap { it.types }
            context.backends.placements?.let { placements -> types.flatMap { placements.movedFrom(it) } }.orEmpty()
        }
        if (moved.isEmpty()) return
        val named = moved.joinToString("; ") {
            "the log of ${it.type} is on the store ${it.to} (${it.key}), but the store ${it.from} holds its commits"
        }.replaceFirstChar(Char::uppercase)
        throw WowConfigurationException(
            moved.first().key,
            moved.first().to,
            "$named. The node would not read those commits, and would begin a second history.",
            "Name the store that holds a type's commits as its log store again, by " +
                "wow.aggregates.[<context>.<aggregate>].log.store or wow.log.store. Only where those commits are no " +
                "longer the type's history, remove them there or take their store out of wow.stores.",
        )
    }
}
