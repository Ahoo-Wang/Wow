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

package me.ahoo.wow.query.schema

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.read.QueryNotServedException
import org.junit.jupiter.api.Test

class QueryModelRefTest {
    private val order = AggregateType("shop", "order")
    private val sales = DatasetName.of("shop", "sales")
    private val sameNameDataset = DatasetName.of("shop", "order")

    @Test
    fun `each variant exposes its model, context, aggregate or dataset, and wire-compatible toString`() {
        val snapshot: QueryModelRef = QueryModelRef.Snapshot(order)
        snapshot.model.assert().isEqualTo(QueryModel.SNAPSHOT)
        snapshot.context.assert().isEqualTo("shop")
        snapshot.aggregate.assert().isEqualTo(order)
        snapshot.dataset.assert().isNull()
        snapshot.toString().assert().isEqualTo("shop.order")

        val events: QueryModelRef = QueryModelRef.Events(order)
        events.model.assert().isEqualTo(QueryModel.EVENTS)
        events.context.assert().isEqualTo("shop")
        events.aggregate.assert().isEqualTo(order)
        events.dataset.assert().isNull()
        events.toString().assert().isEqualTo("shop.order")

        val dataset: QueryModelRef = QueryModelRef.Dataset(sales)
        dataset.model.assert().isEqualTo(QueryModel.DATASET)
        dataset.context.assert().isEqualTo("shop")
        dataset.aggregate.assert().isNull()
        dataset.dataset.assert().isEqualTo(sales)
        dataset.toString().assert().isEqualTo("shop.sales")
    }

    @Test
    fun `variants compare by value and distinguish snapshot, events, and dataset even with the same text`() {
        val snapshot = QueryModelRef.Snapshot(order)
        val events = QueryModelRef.Events(order)
        val dataset = QueryModelRef.Dataset(sameNameDataset)

        snapshot.assert().isEqualTo(QueryModelRef.Snapshot(AggregateType("shop", "order")))
            .hasSameHashCodeAs(QueryModelRef.Snapshot(AggregateType("shop", "order")))
            .isNotEqualTo(events)
            .isNotEqualTo(dataset)
            .isNotEqualTo(QueryModelRef.Snapshot(AggregateType("shop", "cart")))
            .isNotEqualTo("shop.order")

        events.assert().isEqualTo(QueryModelRef.Events(AggregateType("shop", "order")))
            .hasSameHashCodeAs(QueryModelRef.Events(AggregateType("shop", "order")))
            .isNotEqualTo(dataset)
            .isNotEqualTo(QueryModelRef.Events(AggregateType("shop", "cart")))

        dataset.assert().isEqualTo(QueryModelRef.Dataset(DatasetName.of("shop", "order")))
            .hasSameHashCodeAs(QueryModelRef.Dataset(DatasetName.of("shop", "order")))
            .isNotEqualTo(QueryModelRef.Dataset(sales))
    }

    @Test
    fun `QueryNotServedException carries QueryModelRef and names it in its message`() {
        val snapshotRef = QueryModelRef.Snapshot(order)
        val snapshotEx = QueryNotServedException(snapshotRef)
        snapshotEx.ref.assert().isEqualTo(snapshotRef)
        snapshotEx.message.assert().contains("snapshot").contains("shop.order")

        val datasetRef = QueryModelRef.Dataset(sales)
        val datasetEx = QueryNotServedException(datasetRef)
        datasetEx.ref.assert().isEqualTo(datasetRef)
        datasetEx.message.assert().contains("dataset").contains("shop.sales")
    }
}
