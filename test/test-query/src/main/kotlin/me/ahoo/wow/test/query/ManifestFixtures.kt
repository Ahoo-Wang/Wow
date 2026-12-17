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

package me.ahoo.wow.test.query

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ClassPathContracts
import me.ahoo.wow.manifest.ContractClasses
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestAssembly
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.json.WowJson

/**
 * Loads and assembles the service's [Manifest] in-process from all [ModelProvider] fragments and peer contracts on
 * [classLoader]'s class path, without starting Spring or running Gradle merge tasks.
 */
fun serviceManifest(
    serviceName: String = "test-service",
    serviceVersion: String = "0.0.0",
    classLoader: ClassLoader = defaultTestClassLoader(),
): Manifest {
    val providers = ModelProvider.load(classLoader)
    check(providers.isNotEmpty()) {
        "No ModelProvider bindings were found on the class path. " +
            "Ensure the domain module is compiled and its Manifest fragment is on the test class path."
    }
    val fragments = providers.map { it.fragment }.distinct().map { source -> readFragment(classLoader, source) }
    val contracts = loadPeerContracts(classLoader).map { it.manifest }
    return ManifestAssembly.assemble(
        fragments = fragments,
        service = ServiceInfo(serviceName, serviceVersion),
        contracts = contracts,
        systemCommands = SystemCommandGroups.SENT_BY_A_SAGA.namesByClass,
        locate = ContractClasses.locator(classLoader),
    )
}

/**
 * Loads every peer contract [Manifest] (`META-INF/wow/contract.json`) present on [classLoader]'s class path; empty
 * when no peer contracts are present.
 */
fun peerContracts(classLoader: ClassLoader = defaultTestClassLoader()): List<Manifest> =
    loadPeerContracts(classLoader).map { it.manifest }

/**
 * Loads the peer contract [Manifest] on [classLoader]'s class path that declares [context].
 *
 * Fails with [IllegalStateException] when no peer contract on [classLoader] declares [context].
 */
fun peerContractOf(
    context: String,
    classLoader: ClassLoader = defaultTestClassLoader(),
): Manifest {
    val contracts = peerContracts(classLoader)
    return contracts.firstOrNull { manifest -> manifest.contexts.any { it.name == context } }
        ?: throw IllegalStateException(missingPeerContractMessage(contracts, context))
}

/** The [AggregateManifest] of [type] declared in this [Manifest], or `null` when absent. */
fun Manifest.aggregateOf(type: AggregateType): AggregateManifest? =
    contexts.firstOrNull { it.name == type.context }?.aggregates?.firstOrNull { it.name == type.name }

/** The [AggregateManifest] of [aggregate] in [context] declared in this [Manifest], or `null` when absent. */
fun Manifest.aggregateOf(context: String, aggregate: String): AggregateManifest? =
    aggregateOf(AggregateType(context, aggregate))

/**
 * The resolved state JSON Schema map of [type] from [Manifest.defs], or `null` when [type] is absent or its state
 * schema reference is not defined in [Manifest.defs].
 */
fun Manifest.stateSchemaOf(type: AggregateType): Map<String, Any?>? {
    val schemaRef = aggregateOf(type)?.state?.schema ?: return null
    if (!Manifest.isSchemaRef(schemaRef)) return null
    @Suppress("UNCHECKED_CAST")
    return defs[Manifest.schemaKey(schemaRef)] as? Map<String, Any?>
}

/** The resolved state JSON Schema map of [aggregate] in [context] from [Manifest.defs], or `null` when absent. */
fun Manifest.stateSchemaOf(context: String, aggregate: String): Map<String, Any?>? =
    stateSchemaOf(AggregateType(context, aggregate))

/**
 * The top-level property names declared on [type]'s resolved state JSON Schema in this [Manifest]; empty when [type]
 * is absent or its state schema declares no `properties` map.
 */
fun Manifest.statePropertiesOf(type: AggregateType): Set<String> {
    val properties = stateSchemaOf(type)?.get("properties") as? Map<*, *> ?: return emptySet()
    val names = LinkedHashSet<String>(properties.size)
    properties.keys.forEach { key ->
        if (key is String) {
            names.add(key)
        }
    }
    return names
}

/** The top-level property names declared on [aggregate] in [context]'s resolved state JSON Schema. */
fun Manifest.statePropertiesOf(context: String, aggregate: String): Set<String> =
    statePropertiesOf(AggregateType(context, aggregate))

internal fun defaultTestClassLoader(): ClassLoader =
    Thread.currentThread().contextClassLoader ?: Manifest::class.java.classLoader

private fun loadPeerContracts(classLoader: ClassLoader): List<ManifestFragment> =
    ClassPathContracts.load(classLoader, warn = {}) { bytes ->
        WowJson.mapper.readValue(bytes, Map::class.java)
    }

private fun readFragment(classLoader: ClassLoader, source: String): ManifestFragment {
    val bytes = checkNotNull(classLoader.getResourceAsStream(source)?.use { it.readBytes() }) {
        "The Manifest fragment $source is not on the class path."
    }
    val tree = WowJson.mapper.readValue(bytes, Map::class.java)
    return ManifestFragment(source, ManifestTree.read(tree, ManifestTree.REFUSE))
}

private fun missingPeerContractMessage(contracts: List<Manifest>, context: String): String {
    val discovered = contracts.flatMap { it.contexts }.map { it.name }.distinct().sorted()
    if (discovered.isEmpty()) {
        return "No peer contracts (META-INF/wow/contract.json) were found on the class path while looking up " +
            "context '$context'."
    }
    return "No peer contract declaring context '$context' was found on the class path. Found: " +
        "${discovered.joinToString()}."
}
