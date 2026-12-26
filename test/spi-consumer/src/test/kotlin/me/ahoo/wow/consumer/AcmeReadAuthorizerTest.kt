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

package me.ahoo.wow.consumer

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test

/** Verifies [AcmeReadAuthorizer] matches [QueryModelRef] variants on the public application API with no opt-in. */
class AcmeReadAuthorizerTest {
    private val authorizer = AcmeReadAuthorizer("analyst")
    private val analyst = Caller.of(subject = "alice", roles = listOf("analyst"))
    private val guest = Caller.of(subject = "bob")

    @Test
    fun `matches Snapshot, Dataset, and fallback Events variants`(): Unit = runBlocking {
        val ownSnapshot = ReadAction.of(
            QueryModelRef.Snapshot(AggregateType("acme", "order")),
            QueryType.LIST,
            QueryEntry.HTTP,
        )
        val otherSnapshot = ReadAction.of(
            QueryModelRef.Snapshot(AggregateType("other", "order")),
            QueryType.LIST,
            QueryEntry.HTTP,
        )
        val dataset = ReadAction.of(
            QueryModelRef.Dataset(DatasetName.of("acme", "sales")),
            QueryType.LIST,
            QueryEntry.HTTP,
        )
        val events = ReadAction.of(
            QueryModelRef.Events(AggregateType("other", "order")),
            QueryType.LIST,
            QueryEntry.HTTP,
        )

        authorizer.authorize(guest, ownSnapshot).assert().isSameAs(Authorization.Allowed)
        authorizer.authorize(guest, otherSnapshot).assert().isInstanceOf(Authorization.Denied::class.java)
        authorizer.authorize(analyst, otherSnapshot).assert().isSameAs(Authorization.Allowed)
        authorizer.authorize(guest, dataset).assert().isInstanceOf(Authorization.Denied::class.java)
        authorizer.authorize(analyst, dataset).assert().isSameAs(Authorization.Allowed)
        authorizer.authorize(guest, events).assert().isSameAs(Authorization.Allowed)
    }
}
