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

package me.ahoo.wow.spring.boot.node

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import me.ahoo.wow.query.admission.AdaptiveQueryLimits
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.redacted
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.core.Ordered
import org.springframework.core.PriorityOrdered
import kotlin.coroutines.CoroutineContext

/**
 * The way the host's parts that are built before or apart from the node (its signal sender, its peers' lookups, its
 * adaptive query limits) reach the node's [NodeFatals]: the node is assembled over them, so none can take it as a
 * parameter. It starts [AdaptiveQueryLimits] with its handler before Spring's no-arg `start`, takes the node's once
 * the node is built (at [Ordered.HIGHEST_PRECEDENCE], before ordered or unordered post-processors can force early
 * instantiation), and hands it what failed before that.
 */
internal class HostFatals : BeanPostProcessor, PriorityOrdered {
    private val lock = Any()

    /** The node's, once it is built; under [lock]. */
    private var node: NodeFatals? = null

    /** What failed before the node was built; under [lock]. */
    private val early = ArrayList<Report>()

    /**
     * What a coroutine scope of [component]'s work on [name] adds to its context: a handler that reports what escapes
     * its coroutines to the node's [NodeFatals] as that part's.
     */
    fun contextOf(component: ObservedEvent.Fatal.Component, name: String): CoroutineContext =
        CoroutineExceptionHandler { context, failure -> report(Report(component, name, context, failure)) }

    override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE

    override fun postProcessBeforeInitialization(bean: Any, beanName: String): Any {
        if (bean is AdaptiveQueryLimits) {
            bean.start(contextOf(ObservedEvent.Fatal.Component.NODE, "query-limits"))
        }
        return bean
    }

    override fun postProcessAfterInitialization(bean: Any, beanName: String): Any {
        if (bean is ServiceNode) bind(bean.fatals)
        return bean
    }

    /** Takes the node's [fatals], and hands it what failed before. */
    fun bind(fatals: NodeFatals) {
        val waiting = synchronized(lock) {
            node = fatals
            early.toList().also { early.clear() }
        }
        waiting.forEach { it.to(fatals) }
    }

    private fun report(report: Report) {
        val fatals = synchronized(lock) {
            node.also { if (it == null) early += report }
        }
        if (fatals != null) {
            report.to(fatals)
        } else {
            logger.error(report.failure.redacted()) {
                "${report.component.value} ${report.name} failed before the node was built."
            }
        }
    }

    /** A [failure] that escaped a coroutine of [context], in [component]'s work on [name]. */
    private class Report(
        val component: ObservedEvent.Fatal.Component,
        val name: String,
        val context: CoroutineContext,
        val failure: Throwable,
    ) {
        fun to(fatals: NodeFatals) {
            // The node's part last, so nothing the failed coroutine's context holds shadows it or its handler.
            fatals.handler.handleException(context + fatals.contextOf(component, name), failure)
        }
    }

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}

/**
 * Runs [block], handing a fatal error it throws to this coroutine's handler as well as throwing it: an `async` keeps
 * what it failed with for its `Deferred`, which may never be awaited, and tells no handler.
 */
@Suppress("TooGenericExceptionCaught") // Every failure is inspected for a fatal error and thrown on.
internal fun <T> CoroutineScope.reportingFatals(block: () -> T): T = try {
    block()
} catch (failure: Throwable) {
    if (Fatals.fatalIn(failure) != null) {
        coroutineContext[CoroutineExceptionHandler]?.handleException(coroutineContext, failure)
    }
    throw failure
}
