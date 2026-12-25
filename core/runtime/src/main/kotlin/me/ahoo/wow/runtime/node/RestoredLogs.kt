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

package me.ahoo.wow.runtime.node

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import me.ahoo.wow.runtime.sink.LostHistoryException
import me.ahoo.wow.runtime.subscription.Subscription

/**
 * What a node checks before it starts or is activated, before its gateway opens or any context joins: that no log was
 * restored to an earlier point than what is kept beside it.
 */
internal object RestoredLogs {
    /**
     * Refuses the start when a context's log group has no checkpoint under this service while another service holds
     * checkpoints under the same group name (#10697), when a registered subscription's checkpoint is past its log's
     * head (#8764), or when what a sink of its [subscriptions], by context, wrote comes from a commit its log no longer
     * holds (#10449): every such sink and partition named, for the operator to clear in one stop.
     */
    suspend fun requireNoneBehind(subscriptions: Map<ContextNode, List<Subscription>>) {
        subscriptions.keys.forEach { context -> context.logGroups.forEach { it.subscriptions.checkCheckpoints() } }
        val histories = subscriptions.values.flatten().mapNotNull { it.externalSink?.history }
        // A destination away answers after its client's timeout: asked together, so the start does not wait for each.
        val lost = coroutineScope { histories.map { async { it.lost() } }.awaitAll() }.flatten()
        if (lost.isNotEmpty()) {
            throw LostHistoryException.of(lost).also { refused -> logger.error { refused.message } }
        }
    }

    private val logger = KotlinLogging.logger(ServiceNode::class.java.name)
}
