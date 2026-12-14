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

import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spring.boot.store.storeKey
import org.springframework.boot.context.properties.bind.AbstractBindHandler
import org.springframework.boot.context.properties.bind.BindContext
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationProperty
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.boot.context.properties.source.ConfigurationPropertyName.Form
import org.springframework.boot.context.properties.source.ConfigurationPropertySource
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.context.properties.source.ConfigurationPropertyState
import org.springframework.boot.context.properties.source.IterableConfigurationPropertySource
import org.springframework.boot.origin.PropertySourceOrigin
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.PropertySource
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.util.ObjectUtils

/**
 * What Spring's binder reads of an environment's `wow.*` configuration (#7515): every key of [keys] bound as its
 * type, as the host binds it, and under each entry of `wow.stores` the [storeOptions] as the host reads a store's
 * own settings, each read recorded by name ([Reads]). A key of a property source, or an environment variable, is read
 * when, alone in a source of its kind, it gives one of those names as the binder asks for it
 * ([ConfigurationPropertySource.getConfigurationProperty]: Spring's own mapping of a name to a variable, in both its
 * forms, and its relaxed names), or when it is an element of a list another source gives whole, as Spring's own unbound
 * check takes it.
 */
internal class BoundKeys private constructor(
    private val reads: Reads,
    val sameEntries: Map<ConfigurationPropertyName, List<Set<String>>>,
) {
    /** The values the binder found and could not convert, each with the property source it came from. */
    val failures: List<Failure> get() = reads.failures

    /**
     * The entry above [key] of [source] that the binder bound from an empty value at the entry's own name, which it
     * reads no key under from any source: `basket: {}` in a file hides `WOW_CALLERS_BASKET_COMMANDS_0`. The key is
     * under the entry as its source's mapping compares names, a variable's legacy form included
     * (`WOW_PEERS_ESHOP_ORDERING_URL` under `eshop-ordering`). None when there is none.
     */
    fun emptiedAbove(source: PropertySource<*>, key: String): Emptied? {
        val single = single(source, key)
        return reads.emptied.firstOrNull { single.containsDescendantOf(it.name) == ConfigurationPropertyState.PRESENT }
    }

    /**
     * The name the binder read [key] of [source] as, written as the binder asked for it (`wow.peers.eshop-ordering.url`
     * for the variable `WOW_PEERS_ESHOPORDERING_URL`); none when it read nothing of it.
     */
    fun nameRead(source: PropertySource<*>, key: String): ConfigurationPropertyName? {
        val single = single(source, key)
        return reads.names.firstOrNull { single.getConfigurationProperty(it) != null }
    }

    /** Whether the binder read [key] of [source]: it gives a name the binder read, or is an [isOverriddenElement]. */
    fun isRead(source: PropertySource<*>, key: String): Boolean =
        gives(source, key, reads.names) || isOverriddenElement(source, key)

    /**
     * Whether [key] of [source], alone in a source of its kind, gives one of [names] as the binder asks for it: the
     * key as written or in any form Spring relaxes, a variable in either of Spring's forms.
     */
    fun gives(source: PropertySource<*>, key: String, names: Collection<ConfigurationPropertyName>): Boolean {
        val single = single(source, key)
        return names.any { single.getConfigurationProperty(it) != null }
    }

    /**
     * Whether [key] of [source] is an element of a list the binder read from another source, which Spring then reads
     * whole: `wow.callers.basket.commands[0]` of the application's file under the variable
     * `WOW_CALLERS_BASKET_COMMANDS=a,b`. An element under a key read as one value is no such element.
     */
    private fun isOverriddenElement(source: PropertySource<*>, key: String): Boolean {
        val name = nameOf(source, key) ?: return false
        val last = name.numberOfElements - 1
        if (last > 0 && name.isLastElementIndexed) {
            return name.chop(last) in reads.lists
        }
        val index = (1 until name.numberOfElements).firstOrNull { name.isNumericIndex(it) } ?: return false
        val list = name.chop(index)
        if (list !in reads.lists || index + 1 >= name.numberOfElements) {
            return false
        }
        val nested = name.getElement(index + 1, Form.UNIFORM)
        return ConfigurationPropertyName.of("$list[0].$nested") in reads.attempted
    }

    /** A value the binder found at [name] and could not bind as [target], and the property [source] it came from. */
    class Failure(
        val name: ConfigurationPropertyName,
        val source: Any?,
        val target: Bindable<*>,
    )

    /**
     * Settings the binder bound from an empty value at their own [name], written as the property [source] (its name)
     * writes it: the binder may have asked for it in another spelling (`orderingservice` for `ordering-service`).
     */
    class Emptied(
        val name: ConfigurationPropertyName,
        val source: String,
    )

    /**
     * What the binder read: the names it bound, or failed to convert ([failures]), the lists among them, the settings
     * it bound from an empty value ([emptied]), and every name it tried.
     */
    private class Reads : AbstractBindHandler() {
        val names = LinkedHashSet<ConfigurationPropertyName>()
        val lists = HashSet<ConfigurationPropertyName>()
        val attempted = HashSet<ConfigurationPropertyName>()
        val failures = mutableListOf<Failure>()
        val emptied = mutableListOf<Emptied>()

        override fun <T : Any> onStart(
            name: ConfigurationPropertyName,
            target: Bindable<T>,
            context: BindContext,
        ): Bindable<T>? {
            attempted += name
            return super.onStart(name, target, context)
        }

        /**
         * A name the binder bound is read. When it built settings or a map from the keys under the name, a value at the
         * name itself, which the binder passed over, goes where settings go, and is recorded as a failure with its
         * source, as one the binder could not convert; an empty one is none, as the binder takes it. When it bound
         * settings from an empty value at the name itself, it took their defaults and read no key under the name from
         * any source: the settings are recorded as [emptied] ([emptiedBy]).
         */
        override fun onSuccess(
            name: ConfigurationPropertyName,
            target: Bindable<*>,
            context: BindContext,
            result: Any,
        ): Any? {
            names += name
            val type = target.type.resolve(Any::class.java)
            if (Collection::class.java.isAssignableFrom(type) || type.isArray) {
                lists += name
            } else if (context.configurationProperty?.name != name) {
                context.sources.forEach { source ->
                    source.getConfigurationProperty(name)?.takeUnless { ObjectUtils.isEmpty(it.value) }?.let {
                        failures += Failure(name, source.underlyingSource, target)
                    }
                }
            } else {
                emptiedBy(name, target, context.configurationProperty)
            }
            return super.onSuccess(name, target, context, result)
        }

        /**
         * Records the settings at [name], of [target]'s type, as [emptied] when the [property] they were bound from is
         * an empty value, named as the key that gave it, with the name of its property source: the property's origin
         * holds both ([PropertySourceOrigin], the key as the source writes it), and the binder may have asked for the
         * name in another spelling (`orderingservice` for `ordering-service`).
         */
        private fun emptiedBy(name: ConfigurationPropertyName, target: Bindable<*>, property: ConfigurationProperty?) {
            val origin = property?.origin as? PropertySourceOrigin ?: return
            if (takesKeys(target) && ObjectUtils.isEmpty(property.value)) {
                val source = origin.propertySource
                emptied += Emptied(nameOf(source, origin.propertyName) ?: name, source.name)
            }
        }

        /**
         * A value the binder found and converted to none (an empty text, for a duration, a number or an enumeration)
         * is read: the key's default applies.
         */
        override fun onFinish(
            name: ConfigurationPropertyName,
            target: Bindable<*>,
            context: BindContext,
            result: Any?,
        ) {
            if (result == null && context.configurationProperty?.name == name) {
                names += name
            }
            super.onFinish(name, target, context, result)
        }

        /**
         * A value the binder found and could not convert is read, and recorded with its source ([sourceOf]), for the
         * check to refuse it, saying how to write it; nothing is bound in its place, and the binding goes on with the
         * next name.
         */
        override fun onFailure(
            name: ConfigurationPropertyName,
            target: Bindable<*>,
            context: BindContext,
            error: Exception,
        ): Any? {
            names += name
            sourceOf(name, target, context)?.let { failures += Failure(name, it, target) }
            return null
        }

        /**
         * The property source the binder took [name]'s value from: the first of the context's that holds it, as the
         * binder finds a property, or for a list or a map the first that holds it or keys under it, as the binder takes
         * one whole from one source. The context's own property is no guide, since a bean's binder clears it.
         */
        private fun sourceOf(name: ConfigurationPropertyName, target: Bindable<*>, context: BindContext): Any? {
            val type = target.type.resolve(Any::class.java)
            val whole = Collection::class.java.isAssignableFrom(type) || type.isArray ||
                Map::class.java.isAssignableFrom(type)
            return context.sources.firstOrNull { source ->
                source.getConfigurationProperty(name) != null ||
                    whole && source.containsDescendantOf(name) == ConfigurationPropertyState.PRESENT
            }?.underlyingSource
        }
    }

    companion object {
        private val STRING: Bindable<String> = Bindable.of(String::class.java)
        private val STRING_MAP: Bindable<Map<String, String>> =
            Bindable.mapOf(String::class.java, String::class.java)

        /** The package of Wow's nested settings, which take keys under them, not a value. */
        private const val SETTINGS = "me.ahoo.wow."

        /** How the host reads [option], a provider's setting: one value, or a map's entries one by one. */
        fun bindableOf(option: ProviderOption<*>): Bindable<*> = if (option.isMap) STRING_MAP else STRING

        /** Whether [target] takes keys under its name, not a value: a map, or Wow's nested settings. */
        fun takesKeys(target: Bindable<*>): Boolean {
            val type = target.type.resolve(Any::class.java)
            return !type.isEnum && (Map::class.java.isAssignableFrom(type) || type.name.startsWith(SETTINGS))
        }

        /**
         * Binds [keys] (each by name, as its type) and the [storeOptions] of each store over [environment], and finds
         * the entries of each map bound that are one name to Spring ([sameNamed]).
         */
        fun of(
            environment: ConfigurableEnvironment,
            keys: Map<ConfigurationPropertyName, Bindable<*>>,
            storeOptions: Collection<ProviderOption<*>>,
        ): BoundKeys {
            val binder = Binder.get(environment)
            val sources = ConfigurationPropertySources.get(environment)
                .filterIsInstance<IterableConfigurationPropertySource>()
            val reads = Reads()
            val sameEntries = LinkedHashMap<ConfigurationPropertyName, List<Set<String>>>()
            var stores = emptySet<String>()
            keys.forEach { (name, bindable) ->
                val bound = binder.bind(name, bindable, reads).orElse(null)
                if (bound is Map<*, *>) {
                    val entries = bound.keys.mapTo(LinkedHashSet()) { it.toString() }
                    sameNamed(name, entries, sources).takeIf { it.isNotEmpty() }?.let { sameEntries[name] = it }
                    if (name == STORES) {
                        stores = entries
                    }
                }
            }
            // A store's own settings, read by their full keys as the host reads them.
            stores.forEach { store ->
                val prefix = storeKey(store)
                storeOptions.forEach { option ->
                    runCatching { ConfigurationPropertyName.of("$prefix.${option.key}") }.getOrNull()?.let {
                        binder.bind(it, bindableOf(option), reads)
                    }
                }
            }
            return BoundKeys(reads, sameEntries)
        }

        /**
         * The groups of [entries], the keys of the map [root], whose names under [root] in [sources] Spring finds
         * equal (`main-store`, `mainstore` and `main_store`, never `[a-b]` and `[ab]`), so that each reads the keys of
         * the others: two or more entries a group.
         */
        private fun sameNamed(
            root: ConfigurationPropertyName,
            entries: Set<String>,
            sources: List<IterableConfigurationPropertySource>,
        ): List<Set<String>> = sources.flatMap { source -> source.stream().filter(root::isAncestorOf).toList() }
            .map { it.chop(root.numberOfElements + 1) }
            .filter { it.getElement(root.numberOfElements, Form.ORIGINAL) in entries }
            .groupBy { it }
            .values
            .map { same -> same.mapTo(LinkedHashSet()) { it.getElement(root.numberOfElements, Form.ORIGINAL) } }
            .filter { it.size > 1 }

        private val STORES = ConfigurationPropertyName.of("wow.stores")

        /**
         * The name Spring gives [key] of [source]: for an environment variable as the binder maps it (lower case,
         * an underscore a dot, a number an index), for any other key as written.
         */
        fun nameOf(source: PropertySource<*>, key: String): ConfigurationPropertyName? =
            single(source, key).firstOrNull()?.takeUnless { it.isEmpty }

        /** [key] alone, in a source of [source]'s kind, as Spring reads it. */
        fun single(source: PropertySource<*>, key: String): IterableConfigurationPropertySource {
            val alone = mapOf<String, Any>(key to "")
            val single = if (source is SystemEnvironmentPropertySource) {
                SystemEnvironmentPropertySource(source.name, alone)
            } else {
                MapPropertySource(source.name, alone)
            }
            return ConfigurationPropertySource.from(single) as IterableConfigurationPropertySource
        }
    }
}
