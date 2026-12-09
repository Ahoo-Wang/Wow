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

package me.ahoo.wow.models.tree

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.models.tree.aggregate.TreeState
import me.ahoo.wow.models.tree.command.CategoryCreated
import me.ahoo.wow.models.tree.command.CategoryDeleted
import me.ahoo.wow.models.tree.command.CategoryMoved
import me.ahoo.wow.models.tree.command.CategoryUpdated
import org.junit.jupiter.api.Test

/** Verifies [TreeState.updateChildren] is usable from subclasses across packages while keeping [TreeState.children] sorted and unmodifiable. */
class TreeStateUpdateChildrenTest {
    private data class EnrichedCategory(
        override val name: String,
        override val code: String,
        override val sortId: Int,
        val attributes: Set<String> = emptySet(),
    ) : CopySortIdFlat<EnrichedCategory> {
        override fun withSortId(sortId: Int): EnrichedCategory = copy(sortId = sortId)
    }

    private data class CategoryAttributesBound(
        val code: String,
        val attributes: Set<String>,
    )

    private class EnrichedCategoryState(override val id: String) :
        TreeState<EnrichedCategory, CategoryCreated, CategoryUpdated, CategoryDeleted, CategoryMoved>() {
        override fun Flat.toFlat(): EnrichedCategory = EnrichedCategory(name, code, sortId)

        override fun onUpdated(event: CategoryUpdated) {
            updateChildren { nodes ->
                val existing = nodes.firstOrNull { it.code == event.code }
                nodes.removeIf { it.code == event.code }
                nodes.add(
                    EnrichedCategory(
                        name = event.name,
                        code = event.code,
                        sortId = event.sortId,
                        attributes = existing?.attributes.orEmpty(),
                    ),
                )
            }
        }

        fun onAttributesBound(event: CategoryAttributesBound) {
            updateChildren { nodes ->
                val existing = nodes.firstOrNull { it.code == event.code } ?: return@updateChildren
                nodes.remove(existing)
                nodes.add(existing.copy(attributes = event.attributes))
            }
        }

        fun replaceAll(vararg items: EnrichedCategory) {
            updateChildren { nodes ->
                nodes.clear()
                nodes.addAll(items)
            }
        }

        fun clearAll() {
            updateChildren { it.clear() }
        }

        fun failDuringUpdate() {
            updateChildren { nodes ->
                nodes.clear()
                error("update failed")
            }
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `subclass custom OnSourcing handler updates children atomically and keeps children unmodifiable`() {
        val state = EnrichedCategoryState("tree-1").apply {
            onCreated(CategoryCreated(name = "l1", code = "l1", sortId = 0))
            onCreated(CategoryCreated(name = "l11", code = "l11", sortId = 1))
            onCreated(CategoryCreated(name = "l2", code = "l1-l2", sortId = 0))
        }
        val beforeSnapshot = state.children

        state.onAttributesBound(CategoryAttributesBound(code = "l11", attributes = setOf("color", "size")))

        state.children.assert().containsExactly(
            EnrichedCategory("l1", "l1", 0),
            EnrichedCategory("l11", "l11", 1, setOf("color", "size")),
            EnrichedCategory("l2", "l1-l2", 0),
        )
        // Atomic replacement leaves previously read snapshots untouched.
        beforeSnapshot.first { it.code == "l11" }.attributes.assert().isEmpty()

        val exposed = state.children as MutableSet<EnrichedCategory>
        assertThrownBy<UnsupportedOperationException> {
            exposed.add(EnrichedCategory("forged", "forged", 99))
        }
        assertThrownBy<UnsupportedOperationException> {
            exposed.clear()
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `subclass overriding onUpdated preserves custom fields via updateChildren`() {
        val state = EnrichedCategoryState("tree-2").apply {
            onCreated(CategoryCreated(name = "Electronics", code = "elec", sortId = 0))
            onAttributesBound(CategoryAttributesBound(code = "elec", attributes = setOf("brand", "warranty")))
        }

        state.onUpdated(CategoryUpdated(name = "Consumer Electronics", code = "elec", sortId = 0))

        state.children.assert().containsExactly(
            EnrichedCategory("Consumer Electronics", "elec", 0, setOf("brand", "warranty")),
        )
        assertThrownBy<UnsupportedOperationException> {
            (state.children as MutableSet<EnrichedCategory>).clear()
        }
    }

    @Test
    fun `updateChildren preserves sorted order regardless of insertion order`() {
        val state = EnrichedCategoryState("tree-3")

        state.replaceAll(
            EnrichedCategory("child", "r0-c0", 0),
            EnrichedCategory("third", "r2", 2),
            EnrichedCategory("first", "r0", 0),
            EnrichedCategory("second", "r1", 1),
        )

        state.children.map { it.code to it.sortId }.assert().containsExactly(
            "r0" to 0,
            "r1" to 1,
            "r2" to 2,
            "r0-c0" to 0,
        )
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `updateChildren is atomic on failure and wraps cleared state as an empty unmodifiable set`() {
        val state = EnrichedCategoryState("tree-4").apply {
            onCreated(CategoryCreated(name = "l1", code = "l1", sortId = 0))
        }

        assertThrownBy<IllegalStateException> {
            state.failDuringUpdate()
        }.hasMessageContaining("update failed")

        state.children.assert().containsExactly(EnrichedCategory("l1", "l1", 0))

        state.clearAll()
        state.children.assert().isEmpty()
        (state.children is MutableSet<*>).assert().isFalse()
    }
}
