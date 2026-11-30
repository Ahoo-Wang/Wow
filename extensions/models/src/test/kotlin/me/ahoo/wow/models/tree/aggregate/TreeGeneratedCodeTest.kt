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

import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.models.tree.command.CreateCategory
import me.ahoo.wow.models.tree.command.DeleteCategory
import me.ahoo.wow.models.tree.command.MoveCategory
import me.ahoo.wow.models.tree.command.UpdateCategory
import org.junit.jupiter.api.Test

/** A tree whose own [Tree.generateCode] gives a code the tree's codes cannot hold: its creation fails, naming it. */
class TreeGeneratedCodeTest {
    private class FixedCodeTree(private val code: String) :
        Tree<CategoryState, CreateCategory, UpdateCategory, DeleteCategory, MoveCategory>(CategoryState("tree")) {
        override fun maxLevel(): Int = Category.MAX_LEVEL

        override fun generateCode(scope: DecideScope): String = code
    }

    @Test
    fun `a generated code that is empty or holds the delimiter should fail the creation`() {
        listOf("", "a-b").forEach { code ->
            assertThrownBy<IllegalStateException> {
                runBlocking { FixedCodeTree(code).onCreate(CreateCategory("name", ""), mockk<DecideScope>()) }
            }.message().isEqualTo("generateCode() gave [$code]: a node's own code is not empty and holds no '-'.")
        }
    }
}
