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

package me.ahoo.wow.query.store

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

class QueryIndexNamesTest {
    @Test
    fun `a managed name is the stem, the mark and sixteen hex digits of the definition and the declared name`() {
        val name = QueryIndexNames.managed("wow_snapshot__shop__order_by_status", "(tenant_id, status)", "by_status")
        name.assert().startsWith("wow_snapshot__shop__order_by_status__wq_").hasSize(35 + 5 + 16)
        name.assert().matches("[a-z_]+__wq_[0-9a-f]{16}")
        QueryIndexNames.managed("wow_snapshot__shop__order_by_status", "(tenant_id, status)", "by_status")
            .assert().isEqualTo(name)
        // Another definition, or another declaration of the same one, is another index.
        QueryIndexNames.managed("wow_snapshot__shop__order_by_status", "(tenant_id, status, id)", "by_status")
            .assert().isNotEqualTo(name)
        QueryIndexNames.managed("wow_snapshot__shop__order_by_status", "(tenant_id, status)", "by_state")
            .assert().isNotEqualTo(name)
    }

    @Test
    fun `a long stem is cut so the name fits PostgreSQL's 63 characters`() {
        val name = QueryIndexNames.managed("a".repeat(40) + "__" + "b".repeat(30), "d", "x")
        name.length.assert().isEqualTo(QueryIndexNames.MAX_STEM - 2 + QueryIndexNames.MARK.length + 16)
        name.assert().startsWith("a".repeat(40) + "__wq_")
        QueryIndexNames.managed("c".repeat(100), "d", "x").length.assert().isEqualTo(63)
    }

    @Test
    fun `only a name that ends with the mark and a fingerprint is managed`() {
        QueryIndexNames.isManaged(QueryIndexNames.managed("by_status", "d", "x")).assert().isTrue()
        QueryIndexNames.isManaged("by_status").assert().isFalse()
        QueryIndexNames.isManaged("by_status__wq_0123").assert().isFalse()
        QueryIndexNames.isManaged("by_status__wq_0123456789ABCDEF").assert().isFalse()
        QueryIndexNames.isManaged("by_status__wq_0123456789abcdef_copy").assert().isFalse()
        QueryIndexNames.isManaged("owner_ix").assert().isFalse()
    }
}
