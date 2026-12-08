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

package me.ahoo.wow.test.server

import org.springframework.context.ConfigurableApplicationContext
import org.springframework.test.context.ContextConfigurationAttributes
import org.springframework.test.context.ContextCustomizer
import org.springframework.test.context.ContextCustomizerFactory
import org.springframework.test.context.MergedContextConfiguration
import org.springframework.test.context.TestContextAnnotationUtils

/**
 * Activates [WowTestInMemoryInitializer] for Spring TestContext tests annotated with [@WowTestInMemory][WowTestInMemory]
 * (directly, via meta-annotation, on a superclass, or on an enclosing class). Returns `null` when the annotation is
 * absent so tests without it keep `wow-spring-boot`'s fail-closed `wow.dev-profiles` default.
 */
internal class WowTestInMemoryContextCustomizerFactory : ContextCustomizerFactory {
    override fun createContextCustomizer(
        testClass: Class<*>,
        configAttributes: MutableList<ContextConfigurationAttributes>,
    ): ContextCustomizer? =
        if (TestContextAnnotationUtils.hasAnnotation(testClass, WowTestInMemory::class.java)) {
            WowTestInMemoryContextCustomizer
        } else {
            null
        }
}

/**
 * Singleton [ContextCustomizer] for [@WowTestInMemory][WowTestInMemory]: its identity equality keeps Spring's test
 * context cache shared across tests annotated with `@WowTestInMemory` and distinct from tests without it.
 */
internal object WowTestInMemoryContextCustomizer : ContextCustomizer {
    override fun customizeContext(
        context: ConfigurableApplicationContext,
        mergedConfig: MergedContextConfiguration,
    ) {
        WowTestInMemoryInitializer.apply(context.environment)
    }
}
