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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.example.quickstart.AccountState
import me.ahoo.wow.example.quickstart.BankServer
import me.ahoo.wow.example.quickstart.Deposit
import me.ahoo.wow.example.quickstart.OpenAccount
import me.ahoo.wow.http.internal.InternalPort
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.config.DevelopmentMode
import me.ahoo.wow.spring.boot.store.HostBackends
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.Environment
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.SimpleCommandLinePropertySource
import org.springframework.mock.env.MockEnvironment
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestContextManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** Composed annotation verifying meta-annotation discovery by [WowTestInMemoryContextCustomizerFactory]. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@WowTestInMemory
private annotation class ComposedInMemoryTest

/**
 * Spring Boot test using `@ActiveProfiles("test")` and `@WowTestInMemory`: starts in memory without listing `test` in
 * `wow.dev-profiles` or activating `dev`.
 */
@SpringBootTest(
    classes = [BankServer::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@ActiveProfiles("test")
@WowTestInMemory
class WowTestInMemorySpringBootTest {
    @Autowired
    private lateinit var context: ConfigurableApplicationContext

    @Autowired
    private lateinit var environment: Environment

    @Autowired
    private lateinit var properties: WowProperties

    @Autowired
    private lateinit var developmentMode: DevelopmentMode

    @Autowired
    private lateinit var backends: HostBackends

    @Autowired
    private lateinit var topics: InMemoryTopics

    @Autowired
    private lateinit var sourceTopics: SourceTopics

    @Autowired
    private lateinit var internalPort: InternalPort

    @Test
    fun `SpringBootTest with ActiveProfiles test and WowTestInMemory should run in memory without dev profile`() {
        environment.activeProfiles.assert().containsExactly("test")
        properties.devProfiles.assert().contains("dev", "local", "test")
        developmentMode.active.assert().isTrue()
        developmentMode.profiles.assert().containsExactly("test")
        backends.type.assert().isEqualTo("memory")
        sourceTopics.source.assert().isSameAs(topics)
        internalPort.boundPort.assert().isPositive()

        val server = WowServer(context)
        val alice = Caller.owner("alice-test")
        runBlocking {
            server.commands(alice).wait(OpenAccount("Alice"), "alice-test")
            server.commands(alice).wait(Deposit(250), "alice-test").version.assert().isEqualTo(2)
            val state = server.queries(alice).snapshots<AccountState>().state("alice-test")!!
            state.state.balance.assert().isEqualTo(250L)
        }
        eventually("the account stream published to in-memory topics") {
            topics.messages("wow.bank.account.state").isNotEmpty()
        }
    }
}

/** Spring Boot test with `@WowTestInMemory` and explicit test-level property override (`wow.transport=none`). */
@SpringBootTest(
    classes = [BankServer::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["wow.transport=none"],
)
@ActiveProfiles("test")
@WowTestInMemory
class WowTestInMemoryOverrideSpringBootTest {
    @Autowired
    private lateinit var environment: Environment

    @Autowired
    private lateinit var backends: HostBackends

    @Autowired
    private lateinit var sourceTopics: ObjectProvider<SourceTopics>

    @Test
    fun `explicit SpringBootTest properties should still override WowTestInMemory defaults`() {
        environment.activeProfiles.assert().containsExactly("test")
        environment.getProperty("wow.transport").assert().isEqualTo("none")
        backends.type.assert().isEqualTo("memory")
        sourceTopics.ifAvailable.assert().isNull()
    }
}

/** Spring Boot test with `@WowTestInMemory` and `@DynamicPropertySource` override (`wow.transport=none`). */
@SpringBootTest(
    classes = [BankServer::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@ActiveProfiles("test")
@WowTestInMemory
class WowTestInMemoryDynamicPropertySpringBootTest {
    @Autowired
    private lateinit var environment: Environment

    @Autowired
    private lateinit var backends: HostBackends

    @Autowired
    private lateinit var sourceTopics: ObjectProvider<SourceTopics>

    @Test
    fun `DynamicPropertySource should override WowTestInMemory defaults without inline properties`() {
        environment.activeProfiles.assert().containsExactly("test")
        environment.getProperty("wow.transport").assert().isEqualTo("none")
        backends.type.assert().isEqualTo("memory")
        sourceTopics.ifAvailable.assert().isNull()
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun registerProperties(registry: DynamicPropertyRegistry) {
            registry.add("wow.transport") { "none" }
        }
    }
}

/** Spring Boot test with `@WowTestInMemory` and no `@ActiveProfiles` (runs under Spring's default profile). */
@SpringBootTest(
    classes = [BankServer::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@WowTestInMemory
class WowTestInMemoryDefaultProfileSpringBootTest {
    @Autowired
    private lateinit var environment: Environment

    @Autowired
    private lateinit var developmentMode: DevelopmentMode

    @Autowired
    private lateinit var backends: HostBackends

    @Test
    fun `SpringBootTest with WowTestInMemory and no ActiveProfiles should admit the default profile`() {
        environment.activeProfiles.assert().isEmpty()
        developmentMode.active.assert().isTrue()
        backends.type.assert().isEqualTo("memory")
    }
}

/** Unannotated Spring Boot test fixture used to verify `@ActiveProfiles("test")` remains fail-closed without opt-in. */
@SpringBootTest(
    classes = [BankServer::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@ActiveProfiles("test")
private class UnannotatedTestProfileSpringBootTest

@ComposedInMemoryTest
private class MetaAnnotatedTestFixture

class WowTestInMemoryTest {
    @Test
    fun `host wow dev-profiles default should remain fail-closed and exclude test`() {
        val defaults = WowProperties()
        defaults.devProfiles.assert().containsExactly("dev", "local")
        val testEnv = MockEnvironment().apply { setActiveProfiles("test") }
        DevelopmentMode.of(defaults, testEnv).active.assert().isFalse()
    }

    @Test
    fun `wowServer with test profile without explicit opt-in should fail closed`() {
        val failure = assertThrows<Exception> { wowServer<BankServer>("test").close() }
        val refusal = generateSequence<Throwable>(failure) { it.cause }
            .filterIsInstance<WowConfigurationException>()
            .firstOrNull()
        refusal.assert().describedAs("expected WowConfigurationException refusal, got: $failure").isNotNull()
        refusal!!.message.assert().contains("wow.dev-profiles")
    }

    @Test
    fun `SpringBootTest with ActiveProfiles test and no WowTestInMemory should fail closed`() {
        val manager = TestContextManager(UnannotatedTestProfileSpringBootTest::class.java)
        val failure = assertThrows<Exception> {
            manager.testContext.applicationContext
        }
        val refusal = generateSequence<Throwable>(failure) { it.cause }
            .filterIsInstance<WowConfigurationException>()
            .firstOrNull()
        refusal.assert().describedAs("expected fail-closed refusal without @WowTestInMemory: $failure").isNotNull()
    }

    @Test
    fun `wowInMemoryServer with test profile should run in memory without dev profile`() {
        val sharedTopics = InMemoryTopics(2)
        wowInMemoryServer<BankServer>("test", topics = sharedTopics).use { server ->
            server.bean<Environment>().activeProfiles.assert().containsExactly("test")
            server.bean<DevelopmentMode>().active.assert().isTrue()
            server.bean<DevelopmentMode>().profiles.assert().containsExactly("test")
            server.bean<HostBackends>().type.assert().isEqualTo("memory")
            server.bean<SourceTopics>().source.assert().isSameAs(sharedTopics)

            val bob = Caller.owner("bob-test")
            runBlocking {
                server.commands(bob).wait(OpenAccount("Bob"), "bob-test")
                server.queries(bob).snapshots<AccountState>().state("bob-test")!!
                    .state.owner.assert().isEqualTo("Bob")
            }
        }
    }

    @Test
    fun `wowInMemoryServer should let explicit properties override defaults`() {
        wowInMemoryServer<BankServer>("test", properties = mapOf("wow.transport" to "none")).use { server ->
            server.bean<Environment>().getProperty("wow.transport").assert().isEqualTo("none")
            server.context.getBeanProvider(SourceTopics::class.java).ifAvailable.assert().isNull()
        }
    }

    @Test
    fun `wowInMemoryServer by class with default arguments should start in memory and execute commands`() {
        wowInMemoryServer(BankServer::class.java).use { server ->
            server.bean<Environment>().activeProfiles.assert().isEmpty()
            server.bean<DevelopmentMode>().active.assert().isTrue()
            server.bean<HostBackends>().type.assert().isEqualTo("memory")
            server.bean<SourceTopics>().source.assert().isInstanceOf(InMemoryTopics::class.java)

            val carol = Caller.owner("carol-test")
            runBlocking {
                server.commands(carol).wait(OpenAccount("Carol"), "carol-test")
                server.commands(carol).wait(Deposit(100), "carol-test").version.assert().isEqualTo(2)
                val state = server.queries(carol).snapshots<AccountState>().state("carol-test")!!
                state.state.owner.assert().isEqualTo("Carol")
                state.state.balance.assert().isEqualTo(100L)
            }
        }
    }

    @Test
    fun `wowInMemoryServer by class should apply explicit profiles, properties, and clock`() {
        val fixedClock = Clock.fixed(Instant.parse("2031-05-01T12:00:00Z"), ZoneOffset.UTC)
        wowInMemoryServer(
            BankServer::class.java,
            profiles = listOf("test"),
            properties = mapOf("wow.wait.max-timeout" to "10s"),
            clock = fixedClock,
        ).use { server ->
            val environment = server.bean<Environment>()
            environment.activeProfiles.assert().containsExactly("test")
            environment.getProperty("wow.wait.max-timeout").assert().isEqualTo("10s")
            server.bean<DevelopmentMode>().active.assert().isTrue()
            server.bean<HostBackends>().type.assert().isEqualTo("memory")
            server.bean<ServiceNode>().clock.assert().isSameAs(fixedClock)
        }
    }

    @Test
    fun `wowInMemoryServer reified with default arguments should start in memory`() {
        wowInMemoryServer<BankServer>().use { server ->
            server.bean<DevelopmentMode>().active.assert().isTrue()
            server.bean<HostBackends>().type.assert().isEqualTo("memory")
            server.bean<SourceTopics>().source.assert().isInstanceOf(InMemoryTopics::class.java)

            val dave = Caller.owner("dave-test")
            runBlocking {
                server.commands(dave).wait(OpenAccount("Dave"), "dave-test")
                server.queries(dave).snapshots<AccountState>().state("dave-test")!!
                    .state.owner.assert().isEqualTo("Dave")
            }
        }
    }

    @Test
    fun `ContextCustomizerFactory should only customize tests annotated with WowTestInMemory`() {
        val factory = WowTestInMemoryContextCustomizerFactory()
        factory.createContextCustomizer(UnannotatedTestProfileSpringBootTest::class.java, mutableListOf())
            .assert().isNull()
        val direct = factory.createContextCustomizer(WowTestInMemorySpringBootTest::class.java, mutableListOf())
        val meta = factory.createContextCustomizer(MetaAnnotatedTestFixture::class.java, mutableListOf())
        direct.assert().isNotNull()
        meta.assert().isEqualTo(direct)
        meta.hashCode().assert().isEqualTo(direct.hashCode())
    }

    @Test
    fun `WowTestInMemoryInitializer should preserve existing dev-profiles and stay idempotent`() {
        val environment = MockEnvironment().apply {
            setActiveProfiles("test", "ci")
            propertySources.addLast(MapPropertySource("app", mapOf("wow.dev-profiles" to "dev,sandbox")))
        }
        WowTestInMemoryInitializer.apply(environment)
        WowTestInMemoryInitializer.apply(environment)

        WowProperties.of(environment).devProfiles.assert().containsExactly("dev", "sandbox", "test", "ci")
        environment.getProperty("wow.backend").assert().isEqualTo("memory")
        environment.getProperty("wow.transport").assert().isEqualTo("memory")
    }

    @Test
    fun `WowTestInMemoryInitializer should place defaults after commandLineArgs and before app properties`() {
        val app = MapPropertySource("app", mapOf("wow.backend" to "postgres", "wow.transport" to "kafka"))
        val environment = MockEnvironment().apply {
            setActiveProfiles("test")
            propertySources.addFirst(SimpleCommandLinePropertySource("--wow.transport=none"))
            propertySources.addLast(app)
        }
        WowTestInMemoryInitializer.apply(environment)

        environment.getProperty("wow.transport").assert().isEqualTo("none")
        environment.getProperty("wow.backend").assert().isEqualTo("memory")
        val names = environment.propertySources.map { it.name }
        val inMemoryIndex = names.indexOf(WowTestInMemoryInitializer.PROPERTY_SOURCE_NAME)
        names.indexOf("commandLineArgs").assert().isLessThan(inMemoryIndex)
        inMemoryIndex.assert().isLessThan(names.indexOf("app"))
    }

    @Test
    fun `WowTestInMemoryInitializer should place defaults after Inlined Test Properties and before app properties`() {
        val inlined = MapPropertySource("Inlined Test Properties", mapOf("wow.transport" to "none"))
        val app = MapPropertySource("app", mapOf("wow.backend" to "postgres", "wow.transport" to "kafka"))
        val environment = MockEnvironment().apply {
            setActiveProfiles("test")
            propertySources.addFirst(inlined)
            propertySources.addLast(app)
        }
        WowTestInMemoryInitializer.apply(environment)

        environment.getProperty("wow.transport").assert().isEqualTo("none")
        environment.getProperty("wow.backend").assert().isEqualTo("memory")
        val names = environment.propertySources.map { it.name }
        val inMemoryIndex = names.indexOf(WowTestInMemoryInitializer.PROPERTY_SOURCE_NAME)
        names.indexOf("Inlined Test Properties").assert().isLessThan(inMemoryIndex)
        inMemoryIndex.assert().isLessThan(names.indexOf("app"))
    }

    @Test
    fun `WowTestInMemoryInitializer should fall back to default dev-profiles when existing wow properties fail to bind`() {
        val environment = MockEnvironment().apply {
            setActiveProfiles("test")
            propertySources.addLast(MapPropertySource("broken", mapOf("wow.routing" to "not-a-valid-routing")))
        }
        WowProperties.ofOrNull(environment).assert().isNull()

        WowTestInMemoryInitializer.apply(environment)

        environment.getProperty("wow.dev-profiles").assert().isEqualTo("dev,local,test")
        environment.getProperty("wow.backend").assert().isEqualTo("memory")
        environment.getProperty("wow.transport").assert().isEqualTo("memory")
    }
}
