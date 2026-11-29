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

package me.ahoo.wow.runtime.admission

import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes

/**
 * Whether the node's gateway admits commands now, by the node's state, decided before anything of a request is read
 * ([CommandGateway]): not before the node is ready to join ([started]), so that a command reaching one of its ports
 * while it starts is not decided by a node that has not decided whether it is on standby nor readied its stores and
 * topics (#7310); not while it is on [standby] until the cut-over; not once its gateway is [closed].
 */
internal class NodeGate(started: Boolean) {
    /**
     * Whether the node is ready to join: its start decided whether it is on [standby], created its stores' schemas,
     * prepared its topics and registered its subscriptions.
     */
    @Volatile
    var started: Boolean = started

    /**
     * Whether the node is on standby ([me.ahoo.wow.runtime.node.ServiceNode.start]): every request is refused with
     * [FrameworkCodes.NODE_STANDBY], before anything of it is read, until the node is activated.
     */
    @Volatile
    var standby: Boolean = false

    /** Whether the gateway is closing ([CommandGateway.close]). */
    @Volatile
    var closed = false

    /** Why [facts]' request is refused now, or null when the node admits commands. */
    fun refusalOf(facts: Facts): Admission? {
        if (closed) {
            return closing(facts)
        }
        if (!started) {
            return facts.refuse(
                FrameworkCodes.NODE_STARTING,
                "The node is starting: it refuses commands until it is ready to join.",
                CommandResult.Status.FAILED,
            )
        }
        if (standby) {
            return facts.refuse(
                FrameworkCodes.NODE_STANDBY,
                "The node is on standby until the cut-over: it serves reads and refuses commands.",
                CommandResult.Status.FAILED,
            )
        }
        return null
    }

    /** [facts] refused because the node is closing. */
    fun closing(facts: Facts): Admission =
        facts.refuse(FrameworkCodes.NODE_CLOSING, "The node is closing.", CommandResult.Status.FAILED)
}
