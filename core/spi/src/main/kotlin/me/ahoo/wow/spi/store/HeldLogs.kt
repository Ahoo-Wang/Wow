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

package me.ahoo.wow.spi.store

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.StorageRefusedException

/**
 * Which logs a store holds, asked without opening one there: a facet of a [Store] ([Store.facet]).
 *
 * A node asks it at its start of the stores a type's log is not on, to refuse a log store changed once the type had
 * commits (#10783), of the log store of a type whose tenant is fixed, to refuse a tenant that hides commits in others
 * (#10424), and of every log-capable store, to report aggregate types recorded in its logs that the service's
 * model does not know (#10331). It is no port's question: opening a log ([Store.log]) registers its schema to be
 * created and asks of the store what a log needs, commits that wait for the disk or a replica set, where the store may
 * hold snapshots alone. A store without the facet cannot be asked.
 *
 * Internal to Wow: its runtime and its own stores use it; a third-party store may ask for it later.
 */
@InternalWowApi
interface HeldLogs {
    /**
     * Where the history of [type] is, when the store holds a stream of it; null when it holds none, whatever it
     * recorded of the type before its first commit. Two stores' places are equal when both read the one table or
     * collection, however each reaches it. It creates nothing, on a store that never held a log too. An account that
     * may not read what tells is a [HeldLogsDeniedException].
     */
    suspend fun placeOf(type: AggregateType): Any?

    /**
     * The aggregate types recorded in this store's logs, of every bounded context: each with a commit, and any
     * recorded before its first. Returns an empty set when the store has never held a log; creates nothing. An account
     * that may not read what tells is a [HeldLogsDeniedException].
     */
    suspend fun types(): Set<AggregateType>

    /**
     * One aggregate of [type] whose log holds a commit in a tenant other than [tenant], or null when there is none, no
     * log of the type, or no registry record of it; a void is no commit. Its cost does not grow with committed streams
     * (PostgreSQL steps over void-only tenants by tenant; MongoDB still examines void entries of a void-only tenant on
     * `request_key` within the store's operation timeout). It creates nothing. An account that may not read what tells
     * is a [HeldLogsDeniedException]; a missing required index is a [StorageRefusedException].
     */
    suspend fun outside(type: AggregateType, tenant: String): AggregateRef?

    /**
     * The partition count this store persisted for [context]'s log, which a host that configures none opens the log
     * with. Null when no log of the context is persisted yet, and when what is persisted is no valid count or the
     * store's account may not read it: creating the log's schema then refuses the start, naming the cause. Null by
     * default, for a store that persists no count.
     *
     * It blocks its caller, as opening a store's ports does. It creates no table or collection and writes nothing. Any
     * other failure (a store out of reach, a timeout) is thrown: taken for a missing log, it would open an existing one
     * with another count.
     */
    fun partitionsOf(context: String): Int? = null
}

/**
 * The store's account may not read which logs the store holds ([HeldLogs]). Its [message] is for an operator: it names
 * what the account may not read and the grant that lets it.
 */
@InternalWowApi
class HeldLogsDeniedException(override val message: String, cause: Throwable) : IllegalStateException(message, cause)
