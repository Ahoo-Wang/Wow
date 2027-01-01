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

package me.ahoo.wow.viewstore.server

import io.mockk.every
import io.mockk.mockk
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.api.read.TrustedQueries
import me.ahoo.wow.query.read.QueryNotServedException
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.viewstore.api.ViewStoreContract
import tools.jackson.databind.node.ObjectNode

/** A node whose trusted code reads the views' snapshots through [rows], told that they are [freshness]. */
internal fun viewQueries(
    rows: RowQueries<ObjectNode>,
    freshness: ReadFreshness = ReadFreshness.CURRENT,
): NodeQueryApi {
    val asTrusted = mockk<TrustedQueries>()
    every { asTrusted.observing(any()) } answers {
        firstArg<FreshnessListener>().read(freshness)
        asTrusted
    }
    every { asTrusted.snapshots(ViewStoreContract.View.TYPE).dynamic(ObjectNode::class.java) } returns rows
    return mockk { every { trusted() } returns asTrusted }
}

/** A node no backend of which serves the views' snapshot queries. */
internal fun unservedViewQueries(): NodeQueryApi {
    val view = ViewStoreContract.View.TYPE
    val asTrusted = mockk<TrustedQueries>()
    every { asTrusted.observing(any()) } returns asTrusted
    every { asTrusted.snapshots(view) } throws QueryNotServedException(QueryModelRef.Snapshot(view))
    return mockk { every { trusted() } returns asTrusted }
}
