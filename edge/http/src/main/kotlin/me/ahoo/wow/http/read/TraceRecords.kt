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

package me.ahoo.wow.http.read

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.runtime.state.CommitView
import me.ahoo.wow.runtime.state.EventView
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.EventFields
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.json.query.toRecordValue
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * This trace commit of [ref] in the `events` query record's layout ([EventStreamFields]), with its access attributes as
 * of that commit (`owner` and `space` included) plus [SnapshotFields.DELETED] and [SnapshotFields.STATE].
 */
internal fun CommitView.toRecord(ref: AggregateRef, state: JsonNode, events: List<EventView>): ObjectNode =
    WowJson.mapper.createObjectNode().apply {
        put(EventStreamFields.AGGREGATE_ID, ref.id)
        put(EventStreamFields.TENANT_ID, ref.tenantId)
        put(EventStreamFields.VERSION, version)
        put(EventStreamFields.COMMIT_TIME, commitTime)
        put(EventStreamFields.COMMAND_ID, commandId)
        put(EventStreamFields.REQUEST_ID, requestId)
        put(EventStreamFields.COMMAND_TYPE, commandType)
        put(EventStreamFields.OWNER_ID, scope.ownerId)
        put(EventStreamFields.SPACE_ID, scope.spaceId)
        set(EventStreamFields.OPERATOR, operator.toRecordValue())
        set(EventStreamFields.ACCESS, AccessValues.json(AccessValues.ofStream(access, scope)))
        putArray(EventStreamFields.EVENTS).also { list ->
            events.forEach { event ->
                list.addObject()
                    .put(EventFields.NAME, event.name)
                    .put(EventFields.REVISION, event.revision)
                    .set(EventFields.BODY, event.body)
            }
        }
        put(SnapshotFields.DELETED, deleted)
        set(SnapshotFields.STATE, state)
    }
