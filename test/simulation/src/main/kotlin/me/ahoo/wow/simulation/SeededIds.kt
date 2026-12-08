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

package me.ahoo.wow.simulation

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.id.Ids
import java.util.UUID

/**
 * The ids of one incarnation of node [node], counted: the kernel's own are random (UUIDv7), which would make two runs
 * of one tape record different streams. Each is a UUID whose high bits are the node and its [incarnation] (a restart
 * is another) and whose low bits count.
 */
@OptIn(InternalWowApi::class)
class SeededIds(private val node: Int, private val incarnation: Int = 0) : Ids {
    private var issued = 0L

    override fun next(): String = UUID(node.toLong() shl Int.SIZE_BITS or incarnation.toLong(), ++issued).toString()

    override fun next(type: AggregateType): String = next()
}
