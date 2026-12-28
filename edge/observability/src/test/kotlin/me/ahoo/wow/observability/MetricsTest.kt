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

import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.query.admission.AdaptiveQueryLimit
import me.ahoo.wow.query.admission.AdaptiveQueryLimits
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.observation.CommandTopicMismatch
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.observation.observe
import me.ahoo.wow.spi.store.WritePressure
import me.ahoo.wow.spi.store.WritePressureSample
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The metrics and spans of wow-observability beside the core's observer: queries, Kafka produces, parked entries. */
class MetricsTest {
    private val telemetry = Telemetry()

    @Test
    fun `a query should be a span and a timer by its outcome`(): Unit = runBlocking {
        val queries = OtelQueryObserver(telemetry.sdk, telemetry.meters)
        queries.start(QueryModelRef.Snapshot(ORDER), QueryType.LIST).observe { }
        assertThrows<IllegalArgumentException> {
            queries.start(
                QueryModelRef.Events(ORDER),
                QueryType.PAGED,
            ).observe { throw IllegalArgumentException("A bad filter.") }
        }
        assertThrows<CancellationException> {
            queries.start(
                QueryModelRef.Snapshot(ORDER),
                QueryType.LIST,
            ).observe { throw CancellationException("The collector left.") }
        }
        val (list, paged) = telemetry.named("query $ORDER")
        list.attr(WowAttributes.QUERY_TYPE).assert().isEqualTo("list")
        list.attr(WowAttributes.AGGREGATE).assert().isEqualTo("order")
        paged.status.statusCode.assert().isEqualTo(StatusCode.ERROR)
        fun count(type: QueryType, outcome: String) = telemetry.meters.find(WowMetrics.QUERY_DURATION.name)
            .tags(WowMetrics.QUERY_DURATION.tagsOf(SALES, "order", type.name.lowercase(), outcome))
            .timer()?.count()
        count(QueryType.LIST, ObservedOutcome.OK.value).assert().isEqualTo(1L)
        count(QueryType.PAGED, ObservedOutcome.ERROR.value).assert().isEqualTo(1L)
        count(QueryType.LIST, ObservedOutcome.CANCELLED.value).assert().isEqualTo(1L)
    }

    @Test
    fun `a dataset's query should be tagged with the dataset, not an aggregate type`(): Unit = runBlocking {
        val queries = OtelQueryObserver(telemetry.sdk, telemetry.meters)
        val dataset = DatasetName.of(SALES, "revenue")
        queries.start(QueryModelRef.Dataset(dataset), QueryType.COUNT).observe { }
        val span = telemetry.named("query $dataset").single()
        span.attr("wow.context").assert().isEqualTo(SALES)
        span.attr("wow.dataset").assert().isEqualTo("revenue")
        span.attr("wow.query.type").assert().isEqualTo("count")
        span.attributes.asMap().keys.map { it.key }.assert().doesNotContain(WowAttributes.AGGREGATE)
        telemetry.meters.find("wow.query.dataset.duration")
            .tags(WowMetrics.DATASET_QUERY_DURATION.tagsOf(SALES, "revenue", "count", ObservedOutcome.OK.value))
            .timer()?.count().assert().isEqualTo(1L)
        telemetry.meters.find(WowMetrics.QUERY_DURATION.name).timer().assert().isNull()
    }

    @Test
    fun `a produce should be a producer span, and close what it wraps`(): Unit = runBlocking {
        val topics = InMemoryTopics(1)
        val producer = TracingTopicProducer(topics, telemetry.sdk)
        producer.send("orders", TopicMessage.of("o-1", "{}".toByteArray(), 0))
        val publish = telemetry.single("send orders")
        publish.kind.assert().isEqualTo(SpanKind.PRODUCER)
        publish.attr(WowAttributes.MESSAGING_SYSTEM).assert().isEqualTo(OtelObserver.MEMORY_SYSTEM)
        publish.attr(WowAttributes.MESSAGING_DESTINATION).assert().isEqualTo("orders")
        publish.attr(WowAttributes.MESSAGING_OPERATION_NAME).assert().isEqualTo("send")
        publish.attr(WowAttributes.MESSAGING_OPERATION).assert().isEqualTo("send")
        publish.attr(WowAttributes.OUTCOME).assert().isEqualTo(ObservedOutcome.OK.value)
        publish.attributes.get(io.opentelemetry.api.common.AttributeKey.longKey(WowAttributes.MESSAGING_BATCH_COUNT))
            .assert().isEqualTo(1L)
        producer.toString().assert().isEqualTo("TracingTopicProducer($topics)")
        producer.close()
    }

    @Test
    fun `a produce that fails should be recorded on its span, and a cancelled one only ended`(): Unit = runBlocking {
        val topics = InMemoryTopics(1).apply { failure = IllegalStateException("The broker is down.") }
        assertThrows<IllegalStateException> {
            TracingTopicProducer(
                topics,
                telemetry.sdk,
                "kafka"
            ).send("orders", TopicMessage.of("o-1", "{}".toByteArray(), 0))
        }
        val leaving = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>) =
                throw CancellationException("The sender left.")
        }
        val cancelled = TracingTopicProducer(leaving, telemetry.sdk)
        assertThrows<CancellationException> { cancelled.send("orders", TopicMessage.of("o-1", "{}".toByteArray(), 0)) }
        // A producer that holds nothing to close is closed as a no-op.
        cancelled.close()
        val (failed, left) = telemetry.named("send orders")
        failed.status.statusCode.assert().isEqualTo(StatusCode.ERROR)
        // The class alone: a message may hold a value it failed on, and a span leaves the node (#7529).
        failed.status.description.assert().isEqualTo(IllegalStateException::class.java.name)
        failed.events.assert().isEmpty()
        failed.attr(WowAttributes.MESSAGING_SYSTEM).assert().isEqualTo("kafka")
        failed.attr(WowAttributes.OUTCOME).assert().isEqualTo(ObservedOutcome.ERROR.value)
        failed.attr(WowAttributes.ERROR_TYPE).assert().isEqualTo(IllegalStateException::class.java.name)
        left.status.statusCode.assert().isEqualTo(StatusCode.UNSET)
        left.attr(WowAttributes.OUTCOME).assert().isEqualTo(ObservedOutcome.CANCELLED.value)
    }

    @Test
    fun `each parked notice should be counted by group, subscription and kind`(): Unit = runBlocking {
        val parked = ParkedMetrics(telemetry.meters)
        val entry = ParkedAggregate(SubscriptionId("shop", "Board.onOrder"), ORDER.ref("t", "o-1"), 0, 1, "boom", 0)
        parked.notify(ParkedNotice(ParkedNotice.Kind.PARKED, testGroup("g"), entry, ParkedRetrySpec(), 0))
        parked.notify(ParkedNotice(ParkedNotice.Kind.PARKED, testGroup("g"), entry, ParkedRetrySpec(), 0))
        parked.notify(ParkedNotice(ParkedNotice.Kind.EXHAUSTED, testGroup("g"), entry, ParkedRetrySpec(), 0))
        // A group of a topic's incarnation: its name and the incarnation are tags of their own, the service none.
        val topic = CheckpointGroup.of(LeaseGroup.of("sales-service", "topic:other"), "inc-1")
        parked.notify(ParkedNotice(ParkedNotice.Kind.PARKED, topic, entry, ParkedRetrySpec(), 0))
        fun count(group: String, incarnation: String, kind: String) = telemetry.meters.find(
            WowMetrics.PARKED_NOTICES.name
        )
            .tags(WowMetrics.PARKED_NOTICES.tagsOf(group, incarnation, "Board.onOrder", kind)).counter()!!.count()
        count("g", "", "parked").assert().isEqualTo(2.0)
        count("g", "", "exhausted").assert().isEqualTo(1.0)
        count("topic:other", "inc-1", "parked").assert().isEqualTo(1.0)
    }

    @Test
    fun `each undecodable message should be counted by topic and whether it parked its aggregate`() {
        // Review A3-14.
        telemetry.observer.observed(ObservedEvent.Undecodable("orders", 0, 7, parked = true))
        telemetry.observer.observed(ObservedEvent.Undecodable("orders", 1, 8, parked = false))
        telemetry.observer.observed(ObservedEvent.Undecodable("orders", 1, 9, parked = false))
        fun count(outcome: String) = telemetry.meters.find(WowMetrics.UNDECODABLE_MESSAGES.name)
            .tags(WowMetrics.TOPIC, "orders", WowMetrics.OUTCOME, outcome).counter()!!.count()
        count(WowMetrics.PARKED_OUTCOME).assert().isEqualTo(1.0)
        count(WowMetrics.SKIPPED_OUTCOME).assert().isEqualTo(2.0)
    }

    @Test
    fun `each check of a command topic of another partition count than its log's should be counted by topic`() {
        telemetry.observer.observed(CommandTopicMismatch("wow.sales.commands", 8, 4))
        telemetry.observer.observed(CommandTopicMismatch("wow.sales.commands", 8, 4))
        telemetry.observer.observed(CommandTopicMismatch("wow.stock.commands", 0, 4))
        fun count(topic: String) = telemetry.meters.find("wow.command.topic.mismatches")
            .tags("messaging.destination.name", topic).counter()!!.count()
        count("wow.sales.commands").assert().isEqualTo(2.0)
        count("wow.stock.commands").assert().isEqualTo(1.0)
    }

    @Test
    fun `each failed evaluation of an adaptive query limit should be counted by its store`() {
        var failing = true
        fun limitOf(store: String) = AdaptiveQueryLimit(
            QueryBulkhead(store, maxConcurrent = 4),
            WritePressure {
                check(!failing || store != "primary") { "The pressure cannot be read." }
                WritePressureSample.NONE
            },
        )
        val limits = listOf(limitOf("primary"), limitOf("side"))
        QueryLimitMetrics.register(limits.map { it.bulkhead }, limits, telemetry.meters)
        fun count(store: String) = telemetry.meters.find("wow.query.limit.evaluation_failures")
            .tags("wow.store", store).functionCounter()!!.count()
        count("primary").assert().isZero()
        AdaptiveQueryLimits(limits).use {
            it.evaluate()
            it.evaluate()
            failing = false
            it.evaluate()
        }
        // An evaluation that succeeds takes no failure back.
        count("primary").assert().isEqualTo(2.0)
        count("side").assert().isZero()
    }

    @Test
    fun `each commit of a dataset's change a listener fails should be counted`() {
        var failing = true
        val datasets = QueryDatasets()
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) = check(!failing) { "The gateway cannot follow." }
            },
        )
        QueryLimitMetrics.registerDatasets(datasets, telemetry.meters)
        fun count() = telemetry.meters.find("wow.query.dataset.commit_failures").functionCounter()!!.count()
        count().assert().isZero()
        val sales = QueryDataset.of(DatasetName.of(SALES, "revenue")) {
            tenant("tenant_id")
            field("tenant_id") {}
        }
        datasets.put(sales)
        datasets.put(sales)
        failing = false
        datasets.put(sales)
        count().assert().isEqualTo(2.0)
    }
}
