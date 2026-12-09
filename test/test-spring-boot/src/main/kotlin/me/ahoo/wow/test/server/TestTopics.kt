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

package me.ahoo.wow.test.server

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.api.annotation.Revision
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.naming.TypeNames
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import tools.jackson.databind.JsonNode

private const val DEFAULT_SCHEMA_FINGERPRINT = "test"

/**
 * Publishes [record] to [topic] (after [topicPrefix], by default `wow.<context>.<aggregate>.state` as
 * [PublishedManifest.defaultTopic] names a context's published state stream), placed in the partition
 * `Partitioner.partitionOf(record.ref, partitions)` with the envelope headers (`wow-format`, `wow-kind`, `wow-type`,
 * `wow-partitions`) that Wow's subscription runtime expects.
 *
 * [partitions] is the publishing context's log partition count (`wow-partitions`): by default the partition count of
 * the resolved topic in this [InMemoryTopics] (creating it with this instance's default partition count when absent).
 * It must be a valid log partition count (a power of two dividing 4096) and at most the topic's partition count.
 *
 * Tests that do not already hold a [StateEventRecord] can call the overload accepting an [AggregateRef], domain event
 * objects and an optional state, which needs no `@OptIn(WowSpi::class)`.
 */
@WowSpi
fun InMemoryTopics.publishStateEvent(
    record: StateEventRecord,
    topic: String = PublishedManifest.defaultTopic(record.ref.type.context, record.ref.type.name),
    topicPrefix: String = "",
    partitions: Int? = null,
) {
    require(topic.isNotBlank()) { "A state topic name must not be blank." }
    val resolvedTopic = topicPrefix + topic
    runBlocking {
        val topicPartitions = partitions(resolvedTopic).size
        val logPartitions = partitions ?: topicPartitions
        Partitioner.requirePartitions(logPartitions)
        require(logPartitions <= topicPartitions) {
            "Topic $resolvedTopic has $topicPartitions partitions, fewer than the $logPartitions log partitions given."
        }
        send(resolvedTopic, listOf(EnvelopeCodec.placed(record, logPartitions)))
    }
}

/**
 * Publishes a peer aggregate's committed state event for [ref] to [topic] (after [topicPrefix], by default
 * `wow.<context>.<aggregate>.state` as [PublishedManifest.defaultTopic] names a context's published state stream),
 * placed in the partition `Partitioner.partitionOf(ref, partitions)` with the envelope headers (`wow-format`,
 * `wow-kind`, `wow-type`, `wow-partitions`) that Wow's subscription runtime expects.
 *
 * Each element of [events] is encoded with [WowJson]:
 * - a [PublishedEvent] keeps its explicit [PublishedEvent.name], [PublishedEvent.revision] and JSON
 *   [PublishedEvent.body];
 * - any domain event object is named `<context>.<aggregate>.<Name>` (honouring `@Name`, or its lifecycle system name
 *   for a `wow.lifecycle.*` event), at its `@Revision` (default `1`), with its body serialized by [WowJson].
 *
 * [state], when non-null, is published as the aggregate's state after [version] (a [JsonNode] as is, or any domain
 * state / view object serialized by [WowJson]) under [schemaFingerprint] (`"test"` by default); leave it `null` for
 * streams published without state.
 *
 * [partitions] is the publishing context's log partition count (`wow-partitions`): by default the partition count of
 * the resolved topic in this [InMemoryTopics] (creating it with this instance's default partition count when absent).
 * It must be a valid log partition count (a power of two dividing 4096) and at most the topic's partition count.
 *
 * ```kotlin
 * val topics = InMemoryTopics(1).apply {
 *     publishStateEvent(
 *         ref = EshopOrderingContract.Order.ref(Caller.DEFAULT_TENANT, "order-1"),
 *         events = listOf(OrderStockConfirmed),
 *         state = orderState,
 *         version = 5,
 *     )
 * }
 * wowServer<PaymentServer>("dev", topics = topics)
 * ```
 */
fun InMemoryTopics.publishStateEvent(
    ref: AggregateRef,
    events: List<Any>,
    state: Any? = null,
    version: Int = 1,
    commandType: String = "${ref.type}.Command",
    commandId: String = "command-$version",
    requestId: String = "request-$version",
    commitTime: Long = System.currentTimeMillis(),
    scope: Scope = Scope.NONE,
    deleted: Boolean = false,
    causation: Causation? = null,
    headers: Map<String, String> = emptyMap(),
    operator: Operator? = null,
    topic: String = PublishedManifest.defaultTopic(ref.type.context, ref.type.name),
    topicPrefix: String = "",
    partitions: Int? = null,
    schemaFingerprint: String = DEFAULT_SCHEMA_FINGERPRINT,
) {
    val record = StateEventRecord.of(
        ref = ref,
        version = version,
        commandId = commandId,
        requestId = requestId,
        commandType = commandType,
        commitTime = commitTime,
        events = events.map { payloadOf(ref, it) },
        state = publishedStateOf(state, version, schemaFingerprint),
        scope = scope,
        deleted = deleted,
        causation = causation,
        headers = headers,
        operator = operator,
    )
    publishStateEvent(record = record, topic = topic, topicPrefix = topicPrefix, partitions = partitions)
}

/**
 * Publishes a peer aggregate's committed state event carrying a single [event] for [ref]; shorthand for the
 * `events: List<Any>` overload of [publishStateEvent].
 */
fun InMemoryTopics.publishStateEvent(
    ref: AggregateRef,
    event: Any,
    state: Any? = null,
    version: Int = 1,
    commandType: String = "${ref.type}.Command",
    commandId: String = "command-$version",
    requestId: String = "request-$version",
    commitTime: Long = System.currentTimeMillis(),
    scope: Scope = Scope.NONE,
    deleted: Boolean = false,
    causation: Causation? = null,
    headers: Map<String, String> = emptyMap(),
    operator: Operator? = null,
    topic: String = PublishedManifest.defaultTopic(ref.type.context, ref.type.name),
    topicPrefix: String = "",
    partitions: Int? = null,
    schemaFingerprint: String = DEFAULT_SCHEMA_FINGERPRINT,
) {
    require(event !is Collection<*>) { "Pass multiple events through the events: List<Any> overload." }
    publishStateEvent(
        ref = ref,
        events = listOf(event),
        state = state,
        version = version,
        commandType = commandType,
        commandId = commandId,
        requestId = requestId,
        commitTime = commitTime,
        scope = scope,
        deleted = deleted,
        causation = causation,
        headers = headers,
        operator = operator,
        topic = topic,
        topicPrefix = topicPrefix,
        partitions = partitions,
        schemaFingerprint = schemaFingerprint,
    )
}

private fun payloadOf(ref: AggregateRef, event: Any): StateEventPayload = when (event) {
    is StateEventPayload -> event
    is PublishedEvent -> StateEventPayload.of(event.name, event.revision, WowJson.mapper.readTree(event.body))
    else -> {
        require(event !is Collection<*>) { "Pass multiple events through the events: List<Any> overload." }
        val type = event.javaClass
        val name = Lifecycle.nameOf(type)
            ?: "${ref.type}.${TypeNames.typeName(type.simpleName, type.getDeclaredAnnotation(Name::class.java)?.value)}"
        val revision = type.getDeclaredAnnotation(Revision::class.java)?.value ?: 1
        StateEventPayload.of(name, revision, WowJson.mapper.valueToTree(event))
    }
}

private fun publishedStateOf(state: Any?, version: Int, schemaFingerprint: String): PublishedState? = when (state) {
    null -> null
    is PublishedState -> state
    is JsonNode -> PublishedState.of(version, schemaFingerprint, state)
    else -> PublishedState.of(version, schemaFingerprint, WowJson.mapper.valueToTree(state))
}
