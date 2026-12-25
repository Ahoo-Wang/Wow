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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.hostProperties
import me.ahoo.wow.spring.boot.startHost
import me.ahoo.wow.spring.boot.store.MemoryStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.io.DefaultResourceLoader
import java.net.URLClassLoader

/** `wow.contexts.include` / `exclude` (decision D169). */
class ContextSelectionTest {
    private class Provider(override val context: String) : ModelProvider {
        override val binding: Int = ModelProvider.BINDING
        override val fragment: String = "META-INF/wow/manifest/$context.json"

        override fun models(dependencies: Dependencies): List<AggregateModel<*>> = emptyList()
    }

    private val providers = listOf(Provider("eshop-basket"), Provider("eshop-catalog"), Provider("eshop-ordering"))

    private fun ContextSelection.contexts(): List<String> = select(providers).map { it.context }

    @Test
    fun `no selection should serve every context on the class path`() {
        ContextSelection().isAll.assert().isTrue()
        ContextSelection().contexts().assert().containsExactly("eshop-basket", "eshop-catalog", "eshop-ordering")
    }

    @Test
    fun `an include should serve only the contexts it names`() {
        ContextSelection(include = setOf("eshop-catalog")).contexts().assert().containsExactly("eshop-catalog")
    }

    @Test
    fun `an exclude should serve every other context`() {
        ContextSelection(exclude = setOf("eshop-catalog")).contexts().assert()
            .containsExactly("eshop-basket", "eshop-ordering")
    }

    @Test
    fun `an exclude should remove contexts from the include`() {
        ContextSelection(include = setOf("eshop-catalog", "eshop-basket"), exclude = setOf("eshop-ordering"))
            .contexts().assert().containsExactly("eshop-basket", "eshop-catalog")
    }

    @Test
    fun `a context not on the class path should be refused`() {
        assertThrows<IllegalStateException> { ContextSelection(include = setOf("eshop-payment")).contexts() }
            .message.assert()
            .contains("wow.contexts names eshop-payment")
            .contains("[eshop-basket, eshop-catalog, eshop-ordering]")
        assertThrows<IllegalStateException> { ContextSelection(exclude = setOf("payment")).contexts() }
            .message.assert().contains("wow.contexts names payment")
    }

    @Test
    fun `a context both included and excluded should be refused`() {
        assertThrows<IllegalStateException> {
            ContextSelection(include = setOf("eshop-catalog"), exclude = setOf("eshop-catalog")).contexts()
        }.message.assert().contains("both includes and excludes eshop-catalog")
    }

    @Test
    fun `a selection that leaves no context should be refused`() {
        assertThrows<IllegalStateException> {
            ContextSelection(exclude = setOf("eshop-basket", "eshop-catalog", "eshop-ordering")).contexts()
        }.message.assert().contains("selects no context")
    }

    @Test
    fun `the host should serve the included context`() {
        startHost("wow.contexts.include" to BANK).use { host ->
            host.node.contexts.keys.assert().containsExactly(BANK)
        }
    }

    @Test
    fun `the host should not start on a selection of a context not on the class path`() {
        val failure = assertThrows<Exception> { startHost("wow.contexts.include" to "shop") }
        generateSequence<Throwable>(failure) { it.cause }.last().message.assert()
            .contains("wow.contexts names shop, which no domain module on the class path declares")
    }

    @Test
    fun `a host serving a subset of contexts records left-out contexts and does not warn about their logs`() {
        val library = checkNotNull(javaClass.getResource("/host-test-library/")) { "No host-test-library resources." }
        val loader = URLClassLoader(arrayOf(library), javaClass.classLoader)
        Host(
            SpringApplicationBuilder(HostTestApp::class.java, SeededStoreConfiguration::class.java)
                .resourceLoader(DefaultResourceLoader(loader))
                .properties(
                    hostProperties + mapOf(
                        "wow.contexts.include" to BANK,
                        "wow.backend" to "seeded",
                        "wow.log.partitions" to 4,
                    ),
                )
                .run(),
        ).use { host ->
            host.context.getBean(WowModels::class.java).leftOut.assert().containsExactly("library")
            host.node.unmodelledLogTypes.assert().containsExactly(AggregateType(BANK, "savings"))
        }
    }

    @Configuration(proxyBeanMethods = false)
    internal class SeededStoreConfiguration {
        @Bean
        fun seededStoreProvider(): StoreProvider = object : StoreProvider {
            override val type: String = "seeded"

            override fun available(config: StoreConfig): Boolean = true

            override fun open(config: StoreConfig): Store = MemoryStore(config).also { store ->
                runBlocking {
                    listOf(AggregateType("library", "book"), AggregateType(BANK, "savings")).forEach { type ->
                        val ref = type.ref(Caller.DEFAULT_TENANT, "seed-1")
                        val events = listOf(EventRecord("$type.Seeded", 1, "{}"))
                        val stream = EventStreamRecord(ref, 1, "c-1", "r-1", "$type.Seed", 1L, events, Scope.NONE)
                        store.log(type.context, 4).append(stream)
                            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    }
                }
            }
        }
    }
}
