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

package me.ahoo.wow.runtime.state

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord

/** Reads a recorded view at [version] for tests without promoting any pending append. */
internal fun SharedStates.at(ref: AggregateRef, version: Int): SerializedState? = get(
    EventStreamRecord(
        ref = ref,
        version = version,
        commandId = "probe",
        requestId = "probe",
        commandType = "probe",
        commitTime = 0L,
        events = listOf(EventRecord("probe", 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-probe",
    ),
)
