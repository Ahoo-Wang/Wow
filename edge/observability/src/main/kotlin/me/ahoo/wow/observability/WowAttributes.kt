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

package me.ahoo.wow.observability

import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.Tracer
import me.ahoo.wow.spi.subscription.CheckpointGroup

/**
 * The attributes of Wow's spans, named as OpenTelemetry's semantic conventions name attributes: Wow's
 * own under `wow.`, a convention's where one exists (`messaging.*`, `error.type`). The metrics' tags are the same
 * attributes ([WowMetrics]), so a span and a metric of one stage are queried by one name. No attribute's name is
 * another's namespace: the aggregate type is `wow.aggregate.name` beside `wow.aggregate.id`.
 */
internal object WowAttributes {
    /** The instrumentation scope of Wow's spans. */
    const val INSTRUMENTATION: String = "me.ahoo.wow"

    /** The version of the instrumentation scope: Wow's, as its jar names it; null outside a jar. */
    val INSTRUMENTATION_VERSION: String? = WowAttributes::class.java.`package`?.implementationVersion

    const val CONTEXT: String = "wow.context"
    const val AGGREGATE: String = "wow.aggregate.name"
    const val AGGREGATE_ID: String = "wow.aggregate.id"
    const val VERSION: String = "wow.aggregate.version"
    const val DATASET: String = "wow.dataset"
    const val TENANT_ID: String = "wow.tenant.id"
    const val COMMAND: String = "wow.command.name"
    const val COMMAND_ID: String = "wow.command.id"
    const val REQUEST_ID: String = "wow.request.id"
    const val SUBSCRIPTION: String = "wow.subscription"
    const val TIMER_ID: String = "wow.timer.id"
    const val QUERY_TYPE: String = "wow.query.type"
    const val OUTCOME: String = "wow.outcome"
    const val GROUP: String = "wow.group"
    const val INCARNATION: String = "wow.incarnation"

    /** OpenTelemetry's attribute of a failure's type: its full class name on a span. */
    const val ERROR_TYPE: String = "error.type"

    /** OpenTelemetry's messaging attributes of a topic's span. */
    const val MESSAGING_SYSTEM: String = "messaging.system"
    const val MESSAGING_DESTINATION: String = "messaging.destination.name"
    const val MESSAGING_OPERATION_NAME: String = "messaging.operation.name"
    const val MESSAGING_OPERATION: String = "messaging.operation.type"
    const val MESSAGING_BATCH_COUNT: String = "messaging.batch.message_count"

    /** Every attribute of a span above. */
    val NAMES: List<String> = listOf(
        CONTEXT, AGGREGATE, AGGREGATE_ID, VERSION, DATASET, TENANT_ID, COMMAND, COMMAND_ID, REQUEST_ID, SUBSCRIPTION,
        TIMER_ID, QUERY_TYPE, OUTCOME, GROUP, INCARNATION, ERROR_TYPE, MESSAGING_SYSTEM, MESSAGING_DESTINATION,
        MESSAGING_OPERATION_NAME, MESSAGING_OPERATION, MESSAGING_BATCH_COUNT,
    )
}

/**
 * The values of [WowMetrics.GROUP] and [WowMetrics.INCARNATION] of [group], each a part of it as its store keeps it: its
 * name within its service (the service is the resource's `service.name`), and the incarnation of the topic it reads,
 * empty for none, so every meter of a metric carries the same tags.
 */
internal fun groupTags(group: CheckpointGroup): Array<String> = arrayOf(group.group.name, group.incarnation)

/** Wow's tracer of [this]: the scope [WowAttributes.INSTRUMENTATION] at Wow's version. */
internal fun OpenTelemetry.wowTracer(): Tracer = tracerBuilder(WowAttributes.INSTRUMENTATION)
    .apply { WowAttributes.INSTRUMENTATION_VERSION?.let(::setInstrumentationVersion) }
    .build()
