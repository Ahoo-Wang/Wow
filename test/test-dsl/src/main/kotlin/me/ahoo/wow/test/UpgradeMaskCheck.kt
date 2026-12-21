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

package me.ahoo.wow.test

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JsonNode

/**
 * Whether the upgrades of an event read a record of an earlier revision the same way as it is stored and as it is
 * published (#7644): a consumer that holds the event's class upgrades the published record, its `@Sensitive` values
 * masked and its write-only values left out, while the producer upgrades the stored record and masks what it publishes.
 * Both must give one body, so an upgrade may not read what a publication takes out.
 *
 * Masks are the event's current schema's, applied to the earlier revision's record by the names of its properties,
 * the masks an earlier revision with the same marks had; every `@Sensitive` value is masked, `DISPLAY` ones too, and
 * every upgrade of the chain runs. A property marked otherwise at the earlier revision, or renamed by an upgrade, may
 * fail the check where the publications agree: it never passes one that would not.
 */
internal object UpgradeMaskCheck {
    @OptIn(InternalWowApi::class)
    fun check(model: AggregateModel<*>, schemas: ClassPathSchemas.AggregateSchemas?, record: PublishedEvent) {
        val type = model.eventType(record.name)
        require(record.revision < type.revision) {
            "${record.name} is at revision ${type.revision}: give a record of an earlier revision than ${type.revision}, " +
                "not of revision ${record.revision}."
        }
        val schema = schemas?.eventSchemas?.get(type.name)?.let(schemas::definition)
            ?: throw AssertionError(
                "${type.name} has no schema in a Manifest on the class path: the check needs the event's masks.",
            )
        val masks = SchemaValidator(schemas.defs)
        fun upgraded(payload: JsonNode): JsonNode =
            (record.revision until type.revision).fold(payload.deepCopy()) { node, from ->
                type.upgrades.getValue(from).upgrade(node)
            }
        val stored = StateJson.mapper.readTree(record.body)
        val published = masks.redact(upgraded(stored), schema)
        val consumed = upgraded(masks.redact(stored, schema))
        if (published != consumed) {
            throw AssertionError(
                "The upgrades of ${type.name} read the record of revision ${record.revision} otherwise as it is " +
                    "published, masked, than as it is stored: a consumer that upgrades the published record reads " +
                    "what the second side shows, the producer publishes what the first does." +
                    StructuralDiff.lines(StructuralDiff.of(published, consumed)),
            )
        }
    }
}
