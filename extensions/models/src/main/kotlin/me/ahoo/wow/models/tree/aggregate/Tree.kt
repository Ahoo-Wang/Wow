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

import me.ahoo.wow.api.annotation.OnCommand
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.models.tree.Flat
import me.ahoo.wow.models.tree.TreeCoded
import me.ahoo.wow.models.tree.TreeCoded.Companion.CODE_DELIMITER
import me.ahoo.wow.models.tree.TreeCoded.Companion.childCodePrefix
import me.ahoo.wow.models.tree.TreeCoded.Companion.isDirectChild
import me.ahoo.wow.models.tree.TreeCoded.Companion.isRootNode
import me.ahoo.wow.models.tree.TreeCoded.Companion.parentCode
import me.ahoo.wow.models.tree.TreeCoded.Companion.treeCode
import me.ahoo.wow.models.tree.command.Create
import me.ahoo.wow.models.tree.command.Created
import me.ahoo.wow.models.tree.command.Delete
import me.ahoo.wow.models.tree.command.Move
import me.ahoo.wow.models.tree.command.Update

/**
 * A reusable aggregate of one tree, such as a tenant's categories or departments: subclass it with the concrete
 * commands, annotate the subclass `@AggregateRoot`, and the compiler binds the command functions declared here, with
 * the type arguments the subclass gives (its state [T], and its commands [C], [U], [D] and [M]):
 *
 * ```kotlin
 * @AggregateRoot
 * class Category(state: CategoryState) :
 *     Tree<CategoryState, CreateCategory, UpdateCategory, DeleteCategory, MoveCategory>(state) {
 *     override fun maxLevel(): Int = 3
 * }
 * ```
 *
 * A node has a name: the tree rejects a creation or an update that leaves one blank, whether or not the host
 * validates commands. A command that breaks a rule of the tree is rejected with a [TreeRejections] code, its message from the overridable
 * `...ErrorMessage` functions. The `verify...` hooks run after the tree's own rules and may reject too, after I/O if
 * they need it (they suspend). Creating a node answers the caller with the node's code under the result key `code`
 * ([DecideScope.putResult]).
 */
abstract class Tree<T : TreeState<*, *, *, *, *>, C : Create<*>, U : Update<*>, D : Delete<*>, M : Move<*>>(
    protected val state: T,
) {
    /**
     * The new node's own code, the last segment of its tree code: by default a new global id of the decision
     * ([DecideScope.ids]) without [CODE_DELIMITER], which separates the segments. It must be neither empty
     * nor hold the delimiter.
     */
    protected open fun generateCode(scope: DecideScope): String =
        scope.ids.next().replace(CODE_DELIMITER, "")

    /** The deepest level a node may have; the first level is 1. */
    protected abstract fun maxLevel(): Int

    protected open fun nameBlankErrorMessage(): String = "A tree node has a name."

    protected open fun onCreateNotFoundParentErrorMessage(command: C): String =
        "Parent node not found. parentCode:${command.parentCode}."

    protected open fun onCreateExceedMaxLevelErrorMessage(event: Created): String =
        "Tree node level exceeds the maximum level. level:${event.level} maxLevel:${maxLevel()}"

    protected open fun nodeNotFoundErrorMessage(treeCoded: TreeCoded): String =
        "Tree node not found. code:${treeCoded.code}"

    protected open fun hasChildErrorMessage(treeCoded: TreeCoded): String =
        "Tree node has children. code:${treeCoded.code}"

    protected open fun invalidMoveErrorMessage(command: M): String =
        "A move names every child of one parent, each once, in their new order. codes:${command.codes}"

    /** Rejects a creation the tree's rules allow; null accepts it. */
    protected open suspend fun verifyCreate(command: C, scope: DecideScope): Rejection? = null

    /** Rejects an update the tree's rules allow; null accepts it. */
    protected open suspend fun verifyUpdate(command: U, scope: DecideScope): Rejection? = null

    /** Rejects a deletion the tree's rules allow; null accepts it. */
    protected open suspend fun verifyDelete(command: D, scope: DecideScope): Rejection? = null

    /**
     * Creates a node under its parent, after its siblings, with a generated code ([generateCode]); the node must have
     * a name, the parent must exist and the node must not be deeper than [maxLevel].
     */
    @OnCommand
    open suspend fun onCreate(command: C, scope: DecideScope): Decision {
        if (command.name.isBlank()) {
            return reject(TreeRejections.NAME_BLANK, nameBlankErrorMessage())
        }
        val parentCode = command.parentCode
        if (!parentCode.isRootNode() && state.children.none { it.code == parentCode }) {
            return reject(
                TreeRejections.PARENT_NOT_FOUND,
                onCreateNotFoundParentErrorMessage(command),
                PARENT_CODE to parentCode,
            )
        }
        val own = generateCode(scope)
        check(own.isNotEmpty() && CODE_DELIMITER !in own) {
            "generateCode() gave [$own]: a node's own code is not empty and holds no '$CODE_DELIMITER'."
        }
        val code = parentCode.treeCode(own)
        val sortId = state.children.filter { parentCode.isDirectChild(it.code) }.maxOfOrNull { it.sortId + 1 } ?: 0
        val event = command.toEvent(code = code, sortId = sortId)
        check(event.code == code && event.sortId == sortId) {
            "Create.toEvent() must keep the code [$code] and sortId [$sortId] it was given, " +
                "not [${event.code}] and [${event.sortId}]."
        }
        if (event.level > maxLevel()) {
            return reject(
                TreeRejections.MAX_LEVEL_EXCEEDED,
                onCreateExceedMaxLevelErrorMessage(event),
                LEVEL to event.level,
                MAX_LEVEL to maxLevel(),
            )
        }
        verifyCreate(command, scope)?.let { return Decision.Rejected(it) }
        scope.putResult(Flat::code.name, event.code)
        return Decision.events(event)
    }

    /** Updates an existing node, which keeps a name. */
    @OnCommand
    open suspend fun onUpdate(command: U, scope: DecideScope): Decision {
        val previous = state.children.firstOrNull { it.code == command.code }
            ?: return reject(TreeRejections.NODE_NOT_FOUND, nodeNotFoundErrorMessage(command), CODE to command.code)
        val event = command.toEvent(previous)
        check(event.code == command.code && event.sortId == previous.sortId) {
            "Update.toEvent() must keep the node's code [${command.code}] and sortId [${previous.sortId}], " +
                "not [${event.code}] and [${event.sortId}]."
        }
        if (event.name.isBlank()) {
            return reject(TreeRejections.NAME_BLANK, nameBlankErrorMessage(), CODE to command.code)
        }
        verifyUpdate(command, scope)?.let { return Decision.Rejected(it) }
        return Decision.events(event)
    }

    /** Deletes an existing node without children. */
    @OnCommand
    open suspend fun onDelete(command: D, scope: DecideScope): Decision {
        val previous = state.children.firstOrNull { it.code == command.code }
            ?: return reject(TreeRejections.NODE_NOT_FOUND, nodeNotFoundErrorMessage(command), CODE to command.code)
        val childCodePrefix = command.code.childCodePrefix()
        if (state.children.any { it.code.startsWith(childCodePrefix) }) {
            return reject(TreeRejections.NODE_HAS_CHILDREN, hasChildErrorMessage(command), CODE to command.code)
        }
        verifyDelete(command, scope)?.let { return Decision.Rejected(it) }
        val event = command.toEvent(previous)
        check(event.code == command.code) {
            "Delete.toEvent() must keep the node's code [${command.code}], not [${event.code}]."
        }
        return Decision.events(event)
    }

    /**
     * Orders the children of one parent: the codes name each of them once, in their new order. A list that leaves a
     * child out, names one twice, or names a node that is not a child of that parent is rejected: a child left out
     * would keep its sort id, and the order kept would not be the one asked for.
     */
    @OnCommand
    open fun onMove(command: M): Decision {
        val codes = command.codes
        val siblings = codes.map { it.parentCode() }.distinct().singleOrNull()?.let { parent ->
            state.children.filter { parent.isDirectChild(it.code) }.mapTo(HashSet()) { it.code }
        }
        if (siblings == null || codes.size != siblings.size || codes.toSet() != siblings) {
            return reject(TreeRejections.INVALID_MOVE, invalidMoveErrorMessage(command), CODES to codes)
        }
        val event = command.toEvent()
        check(event.codes == codes) {
            "Move.toEvent() must keep the command's codes $codes, not ${event.codes}."
        }
        return Decision.events(event)
    }

    private fun reject(code: String, message: String, vararg extensions: Pair<String, Any?>): Decision =
        Decision.reject(code, message, extensions = extensions.toMap())

    private companion object {
        const val CODE = "code"
        const val CODES = "codes"
        const val PARENT_CODE = "parentCode"
        const val LEVEL = "level"
        const val MAX_LEVEL = "maxLevel"
    }
}
