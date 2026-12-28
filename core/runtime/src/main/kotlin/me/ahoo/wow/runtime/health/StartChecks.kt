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

package me.ahoo.wow.runtime.health

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import java.util.Collections
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap

/**
 * The checks at a node's start that failed without refusing it (#11565), which [NodeHealth] shows under
 * [NodeHealth.FAILED_CHECKS]: a check that could not be made says nothing about what it checks, and a log line alone
 * would be all that tells it. It keeps the last failure of each step on each target, so at most one for every store,
 * topic and aggregate type of the node, and of a failure the exception's class alone, never its message.
 *
 * It is no [Observer] on purpose: a host asks its observers on every command, and this one has nothing to see there.
 * What opens a store or a transport is given [observer] instead.
 */
@InternalWowApi
class StartChecks {
    private data class CheckKey(val step: NodeStepFailed.Step, val target: String) {
        /** What the check is shown by. */
        val name: String get() = if (target.isEmpty()) step.value else "${step.value}/$target"
    }

    private val failed = ConcurrentHashMap<CheckKey, String>()

    /**
     * The class of each failed check's exception, by `<step>/<target>`, or by the step alone when its target is blank,
     * in the keys' order; empty when none failed.
     */
    val failures: Map<String, String> get() = failed.mapKeys { it.key.name }.toSortedMap()

    /** The check [step] of [target] failed with [failure], of which the class alone is kept. */
    fun record(step: NodeStepFailed.Step, target: String, failure: Throwable) {
        record(step, target, failure.javaClass.name)
    }

    /** The check [step] of [target] failed with an exception of the class [error]. */
    fun record(step: NodeStepFailed.Step, target: String, error: String) {
        failed[CheckKey(step, target.trim())] = error
    }

    /** The check [event] tells of failed. */
    fun record(event: NodeStepFailed) {
        record(event.step, event.target, event.error)
    }

    /** The check [step] of [target] was made after all: its failure is no longer shown. */
    fun clear(step: NodeStepFailed.Step, target: String) {
        failed.remove(CheckKey(step, target.trim()))
    }

    /**
     * [delegate], with the failures of [START_STEPS] it is told of recorded here too: the observer of what a host opens
     * for the node, its stores and its transport.
     */
    fun observer(delegate: Observer = Observer.NONE): Observer = object : Observer by delegate {
        override fun observed(event: ObservedEvent) {
            if (event is NodeStepFailed && event.step in START_STEPS) {
                record(event)
            }
            delegate.observed(event)
        }
    }

    @InternalWowApi
    companion object {
        /** The steps that are checks at the node's start; the others are work the node does again, or its stop. */
        val START_STEPS: Set<NodeStepFailed.Step> = Collections.unmodifiableSet(
            EnumSet.of(
                NodeStepFailed.Step.SERVER_VERSION,
                NodeStepFailed.Step.LOG_CATALOG,
                NodeStepFailed.Step.TOPIC_DURABILITY,
                NodeStepFailed.Step.LEDGER_TOPIC,
                NodeStepFailed.Step.FIXED_TENANTS,
                NodeStepFailed.Step.UNMODELLED_LOG_TYPES,
            ),
        )
    }
}
