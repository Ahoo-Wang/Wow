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

package me.ahoo.wow.runtime.archfixture

import me.ahoo.wow.runtime.node.archfixture.NodeTarget
import java.util.function.Supplier

/**
 * Refused once: it depends on [NodeTarget] itself and in a lambda, and so do the classes that the compiler makes of its
 * suspending lambda and its anonymous object.
 */
class NodeLambdaCaller(val direct: NodeTarget) {
    val lambda: () -> NodeTarget = { NodeTarget() }

    val suspendLambda: suspend () -> NodeTarget = { NodeTarget() }

    val anonymous: Supplier<NodeTarget> = object : Supplier<NodeTarget> {
        override fun get(): NodeTarget = NodeTarget()
    }
}
