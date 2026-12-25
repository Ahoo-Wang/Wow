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

package me.ahoo.wow.ops.api

import me.ahoo.wow.api.ledger.Ledger

/**
 * The ops context: the aggregation and operation surface of every service's failure ledger and static topology.
 * Its `parked` aggregate is the read model of one service's entry of one parked aggregate, whose id is
 * [Ledger.parkedId]; an operator's action on it goes back to the owning service as a ledger system command.
 * Its `topology` aggregate holds each bounded context's static topology, kept up to date by the ops service reading
 * each context's Manifest.
 */
object OpsContext {
    const val NAME: String = Ledger.OPS_CONTEXT
    const val PARKED: String = Ledger.PARKED
    const val TOPOLOGY: String = "topology"
}
