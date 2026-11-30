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

package me.ahoo.wow.spring.boot.config

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.transport.TopicTransportOptions
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.http.PeerDiscoveries
import me.ahoo.wow.spring.boot.http.PeerTargetProperties
import me.ahoo.wow.spring.boot.query.HostDatasets
import me.ahoo.wow.spring.boot.store.ProviderOptionKeys
import me.ahoo.wow.spring.boot.store.StoreProviders
import me.ahoo.wow.spring.boot.transport.PortProviders
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment
import java.net.URLClassLoader
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * The configuration key check against what Spring's binder then reads (#7515): every key and variable here is bound
 * as the host binds it, over the property sources a real environment gives (the variables in a
 * [SystemEnvironmentPropertySource] named `systemEnvironment`, ahead of the application's files), and the check accepts
 * exactly what that binding reads.
 */
class ConfigurationKeysBindingTest {
    private val keys = ConfigurationKeys.of(javaClass.classLoader)

    /** An environment of [variables], as the operating system gives them, over the application's [files]. */
    private fun environment(
        variables: Map<String, String> = emptyMap(),
        files: Map<String, String> = emptyMap(),
    ) = MockEnvironment().apply {
        propertySources.addFirst(
            SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables),
        )
        propertySources.addLast(MapPropertySource("application.yaml", files))
    }

    /** The host's configuration as Spring binds it from [environment]. */
    private fun bound(environment: MockEnvironment): WowProperties =
        Binder.get(environment).bind(WowProperties.PREFIX, WowProperties::class.java).orElseGet { WowProperties() }

    /** The Kafka transport's settings as the host reads them from [environment]. */
    private fun kafka(environment: MockEnvironment): Map<String, String> {
        val provider = PortProviders.load(javaClass.classLoader).transports.getValue("kafka")
        return PortProviders.bound(environment, "wow.kafka", TopicTransportOptions.of(provider))
    }

    @Test
    fun `a variable alone for an entry whose key holds a dot or a dash binds nothing, and is refused`() {
        val variables = mapOf(
            "WOW_AGGREGATES_SHOP_CART_TENANT" to "acme",
            "WOW_CALLERS_ORDERING_SERVICE_COMMANDS_0" to "shop.cart.Add",
            "WOW_PEERS_ESHOP_ORDERING_URL" to "http://ordering:9090",
        )
        val environment = environment(variables)
        val properties = bound(environment)
        // Spring takes the variable's first element after the map as the entry, which has no such property.
        properties.aggregates.assert().doesNotContainKey("shop.cart")
        properties.callers.assert().doesNotContainKey("ordering-service")
        properties.peers.assert().doesNotContainKey("eshop-ordering")
        keys.unknown(environment).assert().containsExactlyInAnyOrderElementsOf(variables.keys)
    }

    @Test
    fun `a variable never reaches an entry whose key holds a dot, even one the configuration defines, and is refused`() {
        val variables = mapOf(
            "WOW_AGGREGATES_SHOP_CART_TENANT" to "acme",
            "WOW_HTTP_ERRORS_WOW_QUERY_BUSY_STATUS" to "503",
        )
        val environment = environment(
            variables,
            files = mapOf(
                "wow.aggregates.[shop.cart].tenant" to "default",
                "wow.http.errors.[wow.query.busy].status" to "429",
            ),
        )
        val properties = bound(environment)
        properties.aggregates.getValue("shop.cart").tenant.assert().isEqualTo("default")
        properties.http.errors.getValue("wow.query.busy").status.assert().isEqualTo(429)
        keys.unknown(environment).assert().containsExactlyInAnyOrderElementsOf(variables.keys)
    }

    @Test
    fun `a variable that overrides an entry another source defines is read, and known`() {
        val environment = environment(
            variables = mapOf(
                "WOW_CALLERS_ORDERING_SERVICE_COMMANDS_0" to "shop.cart.Add",
                "WOW_PEERS_ESHOP_ORDERING_URL" to "http://ordering:9090",
                "WOW_STORES_MAIN_STORE_TYPE" to "memory",
            ),
            files = mapOf(
                "wow.callers.ordering-service.commands[0]" to "shop.order.Submit",
                "wow.peers.eshop-ordering.url" to "http://localhost:9090",
                "wow.stores.main-store.type" to "postgres",
            ),
        )
        val properties = bound(environment)
        properties.callers.getValue("ordering-service").commands.assert().containsExactly("shop.cart.Add")
        properties.peers.getValue("eshop-ordering").url.toString().assert().isEqualTo("http://ordering:9090")
        properties.stores.getValue("main-store").type.assert().isEqualTo("memory")
        keys.unknown(environment).assert().isEmpty()
    }

    @Test
    fun `an indexed child of a scalar key is read by nothing, and is refused`() {
        val environment = environment(
            variables = mapOf("WOW_SERVICE_NAME" to "shop"),
            files = mapOf("wow.kafka.bootstrap-servers[0]" to "a:9092", "wow.kafka.bootstrap-servers[1]" to "b:9092"),
        )
        kafka(environment).assert().doesNotContainKey("bootstrap-servers")
        bound(environment).service.assert().isNull()
        keys.unknown(environment).assert()
            .containsExactlyInAnyOrder(
                "wow.kafka.bootstrap-servers[0]",
                "wow.kafka.bootstrap-servers[1]",
                "WOW_SERVICE_NAME"
            )
    }

    @Test
    fun `a refused variable under a map says how a variable writes an entry, and the way it names binds`() {
        val environment = environment(mapOf("WOW_PEERS_ESHOP_ORDERING_URL" to "http://ordering:9090"))
        val failure = assertThrows<WowConfigurationException> { keys.check(environment) }
        failure.message.assert().contains("WOW_PEERS_ESHOP_ORDERING_URL", ConfigurationKeys.ENTRIES)
        // A key in the configuration, or a variable under no map, is told nothing of entries.
        assertThrows<WowConfigurationException> { keys.check(environment(mapOf("WOW_KAFKA_LINGER" to "5"))) }
            .message.assert().doesNotContain(ConfigurationKeys.ENTRIES)
        assertThrows<WowConfigurationException> { keys.check(environment(files = mapOf("wow.peers.x.uri" to "u"))) }
            .message.assert().doesNotContain(ConfigurationKeys.ENTRIES)
        // As the note says: the entry in the configuration, the variable over it, every dash of the key an underscore.
        val written = environment(
            mapOf("WOW_PEERS_ESHOP_ORDERING_URL" to "http://ordering:9090"),
            mapOf("wow.peers.eshop-ordering.url" to "http://localhost:9090"),
        )
        bound(written).peers.mapValues { it.value.url.toString() }.assert()
            .isEqualTo(mapOf("eshop-ordering" to "http://ordering:9090"))
        keys.unknown(written).assert().isEmpty()
    }

    @Test
    fun `a variable that writes a dashed entry without its dashes makes a second entry, and is refused`() {
        val files = mapOf("wow.stores.main-store.type" to "postgres", "wow.peers.eshop-ordering.url" to "http://l:9090")
        val environment = environment(
            mapOf("WOW_STORES_MAINSTORE_TYPE" to "memory", "WOW_PEERS_ESHOPORDERING_URL" to "http://o:9090"),
            files,
        )
        // Spring reads each into the configuration's entry, and into a second one of the variable's own: a second store.
        bound(environment).stores.mapValues { it.value.type }.assert()
            .isEqualTo(mapOf("mainstore" to "memory", "main-store" to "memory"))
        bound(environment).peers.keys.assert().containsExactlyInAnyOrder("eshopordering", "eshop-ordering")
        keys.unknown(environment).assert().isEmpty()
        keys.refused(environment).assert()
            .containsExactlyInAnyOrder("WOW_STORES_MAINSTORE_TYPE", "WOW_PEERS_ESHOPORDERING_URL")
        assertThrows<WowConfigurationException> { keys.check(environment) }.message.assert().doesNotContain(
            "Unknown Wow configuration keys",
        ).contains(
            "Wow configuration keys read wrongly: ",
            "WOW_STORES_MAINSTORE_TYPE (makes wow.stores.mainstore beside " +
                "wow.stores.main-store: write the variable " +
                "WOW_STORES_MAIN_STORE_TYPE, every dash of the key an underscore)",
            "write the variable WOW_PEERS_ESHOP_ORDERING_URL",
        )
        // The variables it names reach the configuration's entries alone.
        val written = environment(
            mapOf("WOW_STORES_MAIN_STORE_TYPE" to "memory", "WOW_PEERS_ESHOP_ORDERING_URL" to "http://o:9090"),
            files,
        )
        bound(written).stores.mapValues { it.value.type }.assert().isEqualTo(mapOf("main-store" to "memory"))
        bound(written).peers.keys.assert().containsExactly("eshop-ordering")
        keys.refused(written).assert().isEmpty()
        // Two such entries in the configuration: the one without its dashes is refused, naming the other.
        val twice = environment(files = files + ("wow.stores.mainstore.type" to "memory"))
        keys.refused(twice).assert().containsExactly("wow.stores.mainstore.type")
        assertThrows<WowConfigurationException> { keys.check(twice) }.message.assert()
            .contains(
                "wow.stores.mainstore.type (makes wow.stores.mainstore beside wow.stores.main-store: write the entry as wow.stores.main-store)"
            )
    }

    @Test
    fun `the elements of a list another source gives whole are read, an index under one value is not`() {
        val environment = environment(
            mapOf("WOW_CALLERS_BASKET_COMMANDS" to "c,d", "WOW_KAFKA_BOOTSTRAPSERVERS" to "a:9092"),
            mapOf(
                "wow.callers.basket.commands[0]" to "a",
                "wow.callers.basket.commands[1]" to "b",
                "wow.kafka.bootstrap-servers[0]" to "b:9092",
            ),
        )
        bound(environment).callers.getValue("basket").commands.assert().containsExactly("c", "d")
        kafka(environment)["bootstrap-servers"].assert().isEqualTo("a:9092")
        keys.unknown(environment).assert().containsExactly("wow.kafka.bootstrap-servers[0]")
        // A list of beans: a lower source's element is read when the property it names is one the binder tried.
        val items = ConfigurationPropertyName.of("wow.items")
        val beans = ConfigurationKeys(mapOf(items to Bindable.listOf(PeerTargetProperties::class.java)))
        val listed = environment().apply {
            propertySources.addFirst(MapPropertySource("commandLineArgs", mapOf("wow.items[0].url" to "http://a")))
            propertySources.addLast(
                MapPropertySource(
                    "defaults",
                    mapOf(
                        "wow.items[0].url" to "http://b",
                        "wow.items[1].url" to "http://c",
                        "wow.items[1].urll" to "x"
                    ),
                ),
            )
        }
        Binder.get(listed).bind(items, Bindable.listOf(PeerTargetProperties::class.java)).get()
            .map { it.url.toString() }.assert().containsExactly("http://a")
        beans.unknown(listed).assert().containsExactly("wow.items[1].urll")
    }

    @Test
    fun `a value the binder cannot convert is refused by the check, saying how to write it`() {
        val environment = environment(
            mapOf("WOW_DDL" to "sometimes"),
            mapOf(
                "wow.peers.ordering.timeout" to "soon",
                "wow.callers.basket" to "t",
                "wow.kafka.properties" to "linger.ms=5",
            ),
        )
        // The host's own binding refuses each too, as Spring words it.
        assertThrows<BindException> { bound(environment) }
        keys.unknown(environment).assert().isEmpty()
        keys.refused(environment).assert().containsExactlyInAnyOrder(
            "WOW_DDL",
            "wow.peers.ordering.timeout",
            "wow.callers.basket",
            "wow.kafka.properties",
        )
        assertThrows<WowConfigurationException> { keys.check(environment) }.message.assert().contains(
            "Wow configuration values that cannot be read: ",
            "WOW_DDL (from systemEnvironment: one of auto, validate, none)",
            "wow.peers.ordering.timeout (from application.yaml: cannot be read as Duration)",
            "wow.callers.basket (from application.yaml: a value where settings go: set the keys under wow.callers.basket, as the " +
                "configuration reference lists them)",
            "wow.kafka.properties (from application.yaml: a value where settings go: set the keys under wow.kafka.properties",
        ).doesNotContain("Unknown Wow configuration keys")
        // Only the value the binder took is refused: a variable over a file's wrong value, a file's under a right one.
        val over = environment(
            mapOf("WOW_PEERS_ORDERING_TIMEOUT" to "5s"),
            mapOf("wow.peers.ordering.timeout" to "soon")
        )
        bound(over).peers.getValue("ordering").timeout.assert().isEqualTo(Duration.ofSeconds(5))
        keys.refused(over).assert().isEmpty()
        val under = environment(
            mapOf("WOW_PEERS_ORDERING_TIMEOUT" to "soon"),
            mapOf("wow.peers.ordering.timeout" to "5s")
        )
        keys.refused(under).assert().containsExactly("WOW_PEERS_ORDERING_TIMEOUT")
    }

    @Test
    fun `a key of the metadata is bound as its type, and as one value when the type names no class`() {
        val loader = javaClass.classLoader
        ConfigurationKeys.bindableOf("java.util.Map<java.lang.String,java.util.List<java.time.Duration>>", loader)
            .type.toString().assert().isEqualTo("java.util.Map<java.lang.String, java.util.List<java.time.Duration>>")
        ConfigurationKeys.bindableOf(
            "java.util.Map<java.lang.String,java.util.Map<java.lang.String,java.lang.Integer>>",
            loader,
        ).type.toString().assert()
            .isEqualTo("java.util.Map<java.lang.String, java.util.Map<java.lang.String, java.lang.Integer>>")
        val missing = ConfigurationKeys.bindableOf("com.example.Missing", loader)
        missing.type.resolve().assert().isEqualTo(Any::class.java)
        ConfigurationKeys.bindableOf(null, loader).type.resolve().assert().isEqualTo(Any::class.java)
        val keys = ConfigurationKeys(mapOf(ConfigurationPropertyName.of("wow.acme.region") to missing))
        keys.unknown(environment(files = mapOf("wow.acme.region" to "eu", "wow.acme.region[0]" to "us")))
            .assert().containsExactly("wow.acme.region[0]")
    }

    @Test
    fun `a metadata file without properties, a property without a name and one of an empty name give no key`(
        @TempDir directory: Path,
    ) {
        val metadata = directory.resolve(ConfigurationKeys.METADATA).apply { parent.createDirectories() }
        val additional = directory.resolve(ConfigurationKeys.ADDITIONAL_METADATA)
        val properties = """[{"type": "java.lang.String"}, {"name": ""}, {"name": "wow.acme.zone"}]"""
        metadata.writeText("""{"properties": $properties}""")
        additional.writeText("""{"hints": []}""")
        val keys = ConfigurationKeys.of(URLClassLoader(arrayOf(directory.toUri().toURL()), null))
        keys.unknown(environment(files = mapOf("wow.acme.zone" to "a", "wow.acme.region" to "eu")))
            .assert().containsExactly("wow.acme.region")
    }

    @Test
    fun `a list of an array's type is read whole from one source, as a collection's`() {
        val items = ConfigurationPropertyName.of("wow.acme.items")
        val keys = ConfigurationKeys(mapOf(items to Bindable.of(Array<String>::class.java)))
        val environment = environment(mapOf("WOW_ACME_ITEMS" to "a,b"), mapOf("wow.acme.items[0]" to "c"))
        Binder.get(environment).bind(items, Bindable.of(Array<String>::class.java)).get().assert()
            .containsExactly("a", "b")
        keys.refused(environment).assert().isEmpty()
    }

    @Test
    fun `a key Spring cannot name, and a store whose options it cannot name, are read by nothing`() {
        // A store named in capitals: the host reads its options by a name Spring refuses, so the start fails there too.
        val environment = environment(
            files = mapOf(
                "wow.acme[" to "x",
                "wow.stores.Main.type" to "memory",
                "wow.stores.Main.region" to "eu",
            ),
        )
        val stores = listOf(ProviderOption.string("region", "the region."))
        ConfigurationKeys.of(javaClass.classLoader, storeOptions = stores).unknown(environment).assert()
            .containsExactlyInAnyOrder("wow.acme[", "wow.stores.Main.region")
    }

    @Test
    fun `a key under another bean's prefix is known in any form, a variable of another group left alone`() {
        // A prefix that is a key of the metadata, or under one, is that key's, not a bean's of its own.
        val keys = ConfigurationKeys.of(javaClass.classLoader, listOf("wow.acme", "wow.service", "wow.kafka"))
        val environment = environment(
            mapOf("WOW_ACME_REGION" to "eu", "WOW_ACME" to "on", "WOW_ACMEX_REGION" to "eu"),
            mapOf("wow.acme" to "on", "wow.acme.zone" to "a"),
        )
        keys.unknown(environment).assert().isEmpty()
        keys.unknown(environment(files = mapOf("wow.acmex.zone" to "a"))).assert().containsExactly("wow.acmex.zone")
        keys.unknown(environment(files = mapOf("wow.service.name" to "a", "wow.kafka.linger" to "5"))).assert()
            .containsExactlyInAnyOrder("wow.service.name", "wow.kafka.linger")
    }

    /**
     * The check binds each key of the metadata as its type there, which is the host's properties classes' own
     * (`ConfigurationMetadataTest`): a type that named no class would be bound as one value of any type instead.
     */
    @Test
    fun `every key of the host's metadata is bound as the type the host binds it`() {
        val metadata = WowJson.mapper.readTree(javaClass.getResource("/" + ConfigurationKeys.METADATA)!!.readText())
        val types = metadata["properties"].associate { it["name"].asString() to it["type"].asString() }
        types.assert().isNotEmpty()
        types.filter { (_, type) ->
            ConfigurationKeys.bindableOf(type, javaClass.classLoader).type.toString().replace(" ", "") != type
        }.assert().isEmpty()
    }

    /**
     * The options the node's providers declare, each written as an operator writes it: the check accepts it exactly
     * when the host reads it ([PortProviders.bound], for a type's options and a store's own), and refuses a key under
     * an option read as one value, which the host does not read.
     */
    @Test
    fun `each option a provider declares is accepted exactly when the host reads it`() {
        val loader = javaClass.classLoader
        val ports = PortProviders.load(loader)
        val stores = StoreProviders.load(loader)
        val providers = stores.stores.values.map { it.type to it.options } +
            ports.transports.values.map { it.type to TopicTransportOptions.of(it) } +
            ports.sinks.values.map { it.type to it.options } +
            HostDatasets.providers(loader).map { it.type to it.options } +
            PeerDiscoveries.load(loader).declared
        val keys = ConfigurationKeys.of(
            loader,
            declared = ProviderOptionKeys.of(providers),
            storeOptions = stores.options
        )
        val read = providers.flatMap { (type, options) ->
            options.filter { it.scope == ProviderOption.Scope.TYPE }.map { "wow.$type" to it }
        } + stores.stores.values.flatMap { store -> store.options.map { "wow.stores.${store.type}-store" to it } }
        read.assert().isNotEmpty()
        read.forEach { (prefix, option) ->
            val key = "$prefix.${option.key}"
            val store = prefix.removePrefix("wow.stores.").takeIf { it != prefix }?.removeSuffix("-store")
            val files = listOfNotNull(store?.let { "$prefix.type" to it }).toMap()
            val written = environment(files = files + ((if (option.isMap) "$key.a.b" else key) to "x"))
            PortProviders.bound(written, prefix, listOf(option), ProviderOption.Scope.entries).assert().describedAs(key)
                .isNotEmpty()
            keys.refused(written).assert().describedAs(key).isEmpty()
            if (!option.isMap) {
                val child = environment(files = files + ("$key[0]" to "x"))
                PortProviders.bound(child, prefix, listOf(option), ProviderOption.Scope.entries).assert()
                    .describedAs(key).isEmpty()
                keys.refused(child).assert().describedAs(key).containsExactly("$key[0]")
            }
        }
    }

    /**
     * What the kubelet gives every pod of the namespace for a Service named `wow-kafka` of one TCP port, 9092, named
     * `broker`, on the cluster IP 10.96.0.12, when the pod leaves `enableServiceLinks` on.
     */
    private val serviceLinks = mapOf(
        "WOW_KAFKA_SERVICE_HOST" to "10.96.0.12",
        "WOW_KAFKA_SERVICE_PORT" to "9092",
        "WOW_KAFKA_SERVICE_PORT_BROKER" to "9092",
        "WOW_KAFKA_PORT" to "tcp://10.96.0.12:9092",
        "WOW_KAFKA_PORT_9092_TCP" to "tcp://10.96.0.12:9092",
        "WOW_KAFKA_PORT_9092_TCP_PROTO" to "tcp",
        "WOW_KAFKA_PORT_9092_TCP_PORT" to "9092",
        "WOW_KAFKA_PORT_9092_TCP_ADDR" to "10.96.0.12",
    )

    @Test
    fun `the variables Kubernetes gives a pod for a Service named wow-something are read by nothing, and left alone`() {
        val environment = environment(serviceLinks)
        kafka(environment).assert().isEmpty()
        keys.unknown(environment).assert().isEmpty()
    }
}
