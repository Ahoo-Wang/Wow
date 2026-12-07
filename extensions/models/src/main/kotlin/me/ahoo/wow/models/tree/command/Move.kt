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

package me.ahoo.wow.models.tree.command

import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.Summary

/**
 * Orders the children of one parent: [codes] names each of them once, in their new order, and they take the sort ids
 * 0, 1, 2… A list that leaves a child out, names one twice, or names a node that is not a child of that parent is
 * rejected (`tree.invalid-move`).
 */
@Summary("Move tree node order")
@Description("Names every child of one parent, each once, in their new order.")
interface Move<E : Moved> {
    val codes: List<String>

    /** The event of this move: its [Moved.codes] must equal this command's [codes] in the same order. */
    fun toEvent(): E
}

/**
 * The children of one parent were ordered as [codes], each named once, as [Move] requires. An event stored before that
 * rule may name only some of them; it replays as stored.
 */
interface Moved {
    val codes: List<String>
}
