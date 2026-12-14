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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.models.tree.CategoryContext
import me.ahoo.wow.models.tree.Flat
import me.ahoo.wow.models.tree.command.CategoryCreated
import me.ahoo.wow.models.tree.command.CategoryDeleted
import me.ahoo.wow.models.tree.command.CategoryMoved
import me.ahoo.wow.models.tree.command.CategoryUpdated
import me.ahoo.wow.models.tree.command.Create
import me.ahoo.wow.models.tree.command.Delete
import me.ahoo.wow.models.tree.command.Move
import me.ahoo.wow.models.tree.command.MoveCategory
import me.ahoo.wow.models.tree.command.Update
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * A move names every child of one parent, each once, in their new order, whatever the commands before it left
 * (#7908): a list that leaves a child out, as one read before a creation does, names one twice, or names a node that
 * is not a child of that parent is rejected, as a child left out would keep its sort id and the tree would keep
 * another order than the one asked for. Each row is the tree's events, the list moved, and the nodes as the state
 * orders them after, each with its sort id, or the rejection.
 */
class TreeMoveTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a move names every child of one parent, each once`(
        case: String,
        events: List<Any>,
        codes: List<String>,
        expected: List<Pair<String, Int>>?,
    ) = aggregateSpec(categoryModel(CategoryContext.NAME)) {
        given(*events.toTypedArray())
        whenCommand(MoveCategory(codes)) {
            if (expected == null) {
                expectRejected(TreeRejections.INVALID_MOVE) { extensions.assert().isEqualTo(mapOf("codes" to codes)) }
            } else {
                expectEvents(CategoryMoved(codes = codes))
                expectState { children.map { it.code to it.sortId }.assert().describedAs(case).isEqualTo(expected) }
            }
        }
    }

    @Test
    fun `stored Moved events naming an unknown or duplicate code replay without throwing (#7972)`() =
        aggregateSpec(categoryModel(CategoryContext.NAME)) {
            given(l1, l11, CategoryMoved(codes = listOf("l11", "unknown", "l11", "l1")))
            whenCommand(MoveCategory(listOf("l1", "l11"))) {
                expectEvents(CategoryMoved(codes = listOf("l1", "l11")))
                expectState {
                    children.map { it.code to it.sortId }.assert().containsExactly("l1" to 0, "l11" to 1)
                }
            }
        }

    @Test
    fun `toEvent implementations that alter codes, code, or sortId fail fast (#7972)`() {
        val state = CategoryState("t1").apply {
            onCreated(l1)
            onCreated(l11)
        }
        val tree = object :
            Tree<
                CategoryState,
                Create<CategoryCreated>,
                Update<CategoryUpdated>,
                Delete<CategoryDeleted>,
                Move<CategoryMoved>,
                >(state) {
            override fun maxLevel(): Int = 3
        }
        val scope = mockk<DecideScope>(relaxed = true) {
            every { ids.next() } returns "n1"
        }

        // Move.toEvent() altering the command's codes (filtering or reordering)
        val tamperingMove = object : Move<CategoryMoved> {
            override val codes: List<String> = listOf("l11", "l1")
            override fun toEvent(): CategoryMoved = CategoryMoved(codes = listOf("l1"))
        }
        assertThrownBy<IllegalStateException> { tree.onMove(tamperingMove) }
            .hasMessageContaining("Move.toEvent() must keep the command's codes [l11, l1], not [l1].")

        // Create.toEvent() altering code or sortId
        val wrongCreateCode = object : Create<CategoryCreated> {
            override val name: String = "x"
            override val parentCode: String = ""
            override fun toEvent(code: String, sortId: Int) = CategoryCreated(name, "other", sortId)
        }
        assertThrownBy<IllegalStateException> { runBlocking { tree.onCreate(wrongCreateCode, scope) } }
            .hasMessageContaining("Create.toEvent() must keep the code [n1] and sortId [2]")

        val wrongCreateSortId = object : Create<CategoryCreated> {
            override val name: String = "x"
            override val parentCode: String = ""
            override fun toEvent(code: String, sortId: Int) = CategoryCreated(name, code, sortId + 5)
        }
        assertThrownBy<IllegalStateException> { runBlocking { tree.onCreate(wrongCreateSortId, scope) } }
            .hasMessageContaining("Create.toEvent() must keep the code [n1] and sortId [2]")

        // Update.toEvent() altering code or sortId
        val wrongUpdateCode = object : Update<CategoryUpdated> {
            override val code: String = "l1"
            override fun toEvent(previous: Flat) = CategoryUpdated("renamed", "l11", previous.sortId)
        }
        assertThrownBy<IllegalStateException> { runBlocking { tree.onUpdate(wrongUpdateCode, scope) } }
            .hasMessageContaining("Update.toEvent() must keep the node's code [l1] and sortId [0]")

        val wrongUpdateSortId = object : Update<CategoryUpdated> {
            override val code: String = "l1"
            override fun toEvent(previous: Flat) = CategoryUpdated("renamed", code, previous.sortId + 10)
        }
        assertThrownBy<IllegalStateException> { runBlocking { tree.onUpdate(wrongUpdateSortId, scope) } }
            .hasMessageContaining("Update.toEvent() must keep the node's code [l1] and sortId [0]")

        // Delete.toEvent() altering code (#9376)
        val wrongDeleteCode = object : Delete<CategoryDeleted> {
            override val code: String = "l1"
            override fun toEvent(previous: Flat) = CategoryDeleted(code = "${previous.code}-forged")
        }
        assertThrownBy<IllegalStateException> { runBlocking { tree.onDelete(wrongDeleteCode, scope) } }
            .hasMessageContaining("Delete.toEvent() must keep the node's code [l1], not [l1-forged].")
    }

    companion object {
        private val l1 = CategoryCreated(name = "l1", code = "l1", sortId = 0)
        private val l11 = CategoryCreated(name = "l11", code = "l11", sortId = 1)
        private val l12 = CategoryCreated(name = "l12", code = "l12", sortId = 2)
        private val l2 = CategoryCreated(name = "l2", code = "l1-l2", sortId = 0)
        private val l22 = CategoryCreated(name = "l22", code = "l1-l22", sortId = 1)

        private fun row(case: String, events: List<Any>, codes: List<String>, expected: List<Pair<String, Int>>?) =
            Arguments.of(case, events, codes, expected)

        @JvmStatic
        fun rows(): List<Arguments> = listOf(
            row(
                "every child of the root, in a new order",
                listOf(l1, l11, l12, l2),
                listOf("l12", "l1", "l11"),
                listOf("l12" to 0, "l1" to 1, "l11" to 2, "l1-l2" to 0),
            ),
            row(
                "every child of a node",
                listOf(l1, l2, l22),
                listOf("l1-l22", "l1-l2"),
                listOf("l1" to 0, "l1-l22" to 0, "l1-l2" to 1),
            ),
            row("a node's only child", listOf(l1, l2), listOf("l1-l2"), listOf("l1" to 0, "l1-l2" to 0)),
            row(
                "every child left after a deletion",
                listOf(l1, l11, l12, CategoryDeleted(code = "l11")),
                listOf("l12", "l1"),
                listOf("l12" to 0, "l1" to 1),
            ),
            row(
                "every child, after a move",
                listOf(l1, l11, CategoryMoved(codes = listOf("l11", "l1"))),
                listOf("l1", "l11"),
                listOf("l1" to 0, "l11" to 1),
            ),
            row("partial: one of two children (#7908)", listOf(l1, l11), listOf("l11"), null),
            row("partial: two of three children", listOf(l1, l11, l12), listOf("l12", "l1"), null),
            row("partial: one of a node's two children", listOf(l1, l2, l22), listOf("l1-l22"), null),
            row("stale: without a child created since", listOf(l1, l11, l12), listOf("l11", "l1"), null),
            row(
                "stale: with a child deleted since",
                listOf(l1, l11, CategoryDeleted(code = "l11")),
                listOf("l11", "l1"),
                null,
            ),
            row("duplicated: every child, one twice", listOf(l1, l11), listOf("l11", "l1", "l1"), null),
            row("duplicated: one child twice", listOf(l1, l11), listOf("l1", "l1"), null),
            row(
                "foreign: every child of the root, and a grandchild",
                listOf(l1, l11, l2),
                listOf("l11", "l1", "l1-l2"),
                null,
            ),
            row("foreign: every child, and a code no node has", listOf(l1, l11), listOf("l11", "l1", "unknown"), null),
            row("foreign: a child of a node that does not exist", listOf(l1), listOf("l9-l2"), null),
            row("foreign: the root", listOf(l1), listOf(""), null),
            row("foreign: a child left out for a code no node has", listOf(l1, l11), listOf("l1", "unknown"), null),
            row("empty", listOf(l1, l11), emptyList(), null),
        )
    }
}
