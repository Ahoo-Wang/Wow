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

package me.ahoo.wow.models.tree.aggregate

import me.ahoo.wow.api.annotation.OnSourcing
import me.ahoo.wow.models.tree.CopySortIdFlat
import me.ahoo.wow.models.tree.Flat
import me.ahoo.wow.models.tree.ITreeState
import me.ahoo.wow.models.tree.command.Created
import me.ahoo.wow.models.tree.command.Deleted
import me.ahoo.wow.models.tree.command.Moved
import me.ahoo.wow.models.tree.command.Updated
import java.util.Collections
import java.util.SortedSet
import java.util.TreeSet

/**
 * The state of a [Tree]: its nodes as flat [F]s. Subclass it with the concrete events ([C], [U], [D], [M]) and
 * [toFlat]; the compiler binds the sourcing functions declared here with the subclass's type arguments:
 *
 * ```kotlin
 * class CategoryState(override val id: String) :
 *     TreeState<FlatCategory, CategoryCreated, CategoryUpdated, CategoryDeleted, CategoryMoved>() {
 *     override fun Flat.toFlat(): FlatCategory = FlatCategory(name, code, sortId)
 * }
 * ```
 */
abstract class TreeState<F : CopySortIdFlat<F>, C : Created, U : Updated, D : Deleted, M : Moved> : ITreeState<F> {
    final override var children: Set<F> = emptySet()
        private set(value) {
            field = if (value.isEmpty()) emptySet() else Collections.unmodifiableSet(TreeSet(value))
        }

    /** This node as the state keeps it. */
    protected abstract fun Flat.toFlat(): F

    @OnSourcing
    open fun onCreated(event: C) {
        updateChildren { it.add(event.toFlat()) }
    }

    @OnSourcing
    open fun onUpdated(event: U) {
        updateChildren { nodes ->
            nodes.removeIf { it.code == event.code }
            nodes.add(event.toFlat())
        }
    }

    @OnSourcing
    open fun onDeleted(event: D) {
        updateChildren { nodes -> nodes.removeIf { it.code == event.code } }
    }

    /**
     * Reorders the children named by [event] to match its list. Stored events from before [Tree.onMove]'s full-list
     * check may name an unknown or duplicate code: any code not currently in [children] is skipped so historical
     * streams replay without throwing.
     */
    @OnSourcing
    open fun onMoved(event: M) {
        updateChildren { nodes ->
            val moved = event.codes.mapIndexedNotNull { index, code ->
                val flat = nodes.firstOrNull { it.code == code } ?: return@mapIndexedNotNull null
                nodes.remove(flat)
                flat.withSortId(sortId = index)
            }
            nodes.addAll(moved)
        }
    }

    /**
     * Replaces [children] atomically by applying [update] to a mutable sorted copy and assigning the result back as an
     * unmodifiable sorted set.
     *
     * Subclasses overriding [onCreated], [onUpdated], [onDeleted], or [onMoved], or handling custom `@OnSourcing`
     * events, should mutate [children] through this helper rather than exposing a mutable collection.
     */
    protected fun updateChildren(update: (SortedSet<F>) -> Unit) {
        val next = TreeSet(children)
        update(next)
        children = next
    }
}
