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

package me.ahoo.wow.elasticsearch

import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test

/** An index of another layout is refused with what to do, as an index that maps otherwise is (#9828). */
class ElasticsearchLayoutRefusalTest {
    @Test
    fun `an index of another layout is refused naming the index to delete and how to rebuild it`() {
        assertThrownBy<IllegalStateException> {
            ElasticsearchIndices.checkLayout("wow.shop.cart.snapshot", TypeMapping.of { it }, "snapshot", 1)
        }.hasMessageContaining("records the layout null/null; this version reads snapshot/1")
            .hasMessageContaining("delete [${ElasticsearchIndices.concreteOf("wow.shop.cart.snapshot")}]")
            .hasMessageContaining("rebuild it from the log")
    }
}
