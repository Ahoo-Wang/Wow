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

package me.ahoo.wow.spring.boot.query

import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.filter.QueryFilter
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.policy.DatasetAccessSourceResolver
import me.ahoo.wow.query.policy.DatasetPolicyResolver
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QuerySchemaSource
import org.springframework.beans.factory.ObjectProvider

/** The application's beans a [QueryEngine] is built of: each it may give, or not. */
@InternalWowApi
class QueryBeans internal constructor(
    internal val datasetBindings: HostDatasetBindings,
    internal val datasetVisibility: ObjectProvider<DatasetVisibility>,
    internal val strategies: ObjectProvider<MaskStrategyResolver>,
    internal val sources: ObjectProvider<QuerySchemaSource>,
    internal val filters: ObjectProvider<QueryFilter>,
    internal val observers: ObjectProvider<QueryObserver>,
    internal val access: ObjectProvider<AccessPolicy<*>>,
    /** Who may read each model at all: every bean asked, in its order, before each read. */
    internal val readers: ObjectProvider<ReadAuthorizer>,
    /** Delegated Layer 2 resolver for governed wide-table sources without local policy or Layer 1 IR. */
    internal val datasetAccessSources: ObjectProvider<DatasetAccessSourceResolver>,
    /** Layer 3 enterprise dataset policy resolvers composed via AND with Layers 1 and 2. */
    internal val datasetPolicies: ObjectProvider<DatasetPolicyResolver>,
)
