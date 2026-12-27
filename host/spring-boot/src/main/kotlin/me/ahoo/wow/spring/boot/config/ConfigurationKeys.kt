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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.config.bindingForm
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.http.CallerPermitsProperties
import me.ahoo.wow.spring.boot.http.HttpProperties
import me.ahoo.wow.spring.boot.http.PeerTargetProperties
import me.ahoo.wow.spring.boot.node.AggregateProperties
import me.ahoo.wow.spring.boot.node.ScheduleProperties
import me.ahoo.wow.spring.boot.node.SubscriptionSettingsProperties
import me.ahoo.wow.spring.boot.store.StoreProperties
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.source.ConfigurationPropertyName
import org.springframework.boot.context.properties.source.ConfigurationPropertyName.Form
import org.springframework.boot.context.properties.source.ConfigurationPropertyState
import org.springframework.boot.context.properties.source.IterableConfigurationPropertySource
import org.springframework.core.ResolvableType
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import org.springframework.util.ClassUtils
import org.springframework.util.ObjectUtils

/**
 * The keys of the environment under `wow` that nothing reads: Spring binds what it knows and ignores the rest, so
 * `wow.cluster.forward-timout` would be a silent no-op. A key is under `wow` when Spring maps it there, however its
 * root is written (`Wow.cluster.forward-timout`, the variable `wow_cluster_forwardtimout`; #7637), since the binder
 * reads every such spelling; a key Spring maps elsewhere (`wowza.region`) is left alone. The keys that exist are the
 * `wow.*` keys of the configuration metadata on the class path ([METADATA], the host's and any module's; never Spring
 * Boot's own), each with its type, and the options the node's providers declare; whether a key or a variable is read is
 * decided by binding (#7515): the check binds each of them as its type over the environment, as the host does, and
 * under each entry of `wow.stores` the options the store providers declare ([BoundKeys]). A key of a property source is
 * known when it gives a name the binder read, asked as the binder asks for it (as written or relaxed: `laneCapacity` is
 * `lane-capacity`), and an environment variable the same way, in Spring's mapping of a variable to a name, both its
 * forms (`WOW_KAFKA_COMMANDINTAKE_ENABLED` and the legacy `WOW_COSEC_TENANT_LEVEL_ROLES`). So a key under one read as
 * one value is unknown (`wow.kafka.bootstrap-servers[0]`), and so is a variable for a map's entry whose name it cannot
 * write: Spring takes a variable's first element after the map as the entry, so `WOW_AGGREGATES_SHOP_CART_TENANT` names
 * no entry `[shop.cart]`, and `WOW_PEERS_ESHOP_ORDERING_URL` reaches `eshop-ordering` only when the configuration
 * defines that peer ([ENTRIES]). A key under the prefix of another `@ConfigurationProperties` bean of the application
 * that no metadata describes (its `owned` prefixes) is known in any form: this check cannot tell its keys. Only
 * property sources that list their names are read.
 *
 * Environment variables are checked when Spring maps them under one of Wow's groups (`WOW_<GROUP>_…` in any case: the
 * first element of a key or a [MODULES] prefix, in either of Spring's forms), so `WOW_BENCH_…` or a user's
 * `wow_pg_password` is left alone; so are the variables Kubernetes gives a pod for a Service named `wow-<group>`, told
 * from settings by their names and values together ([ServiceLinks]), unless the binder reads one of them. A name of the
 * environment's variables written with dots (`wow.bench.x`) is taken as a key, not a variable ([isVariable]).
 *
 * [check] refuses the startup for every unknown key: a mistyped `wow.cosec.authorizer.enabled` would otherwise leave
 * the authorizer that allows all in place, and a key of an earlier version would do nothing. It refuses two entries of a
 * map that are one name to Spring, as a variable writing a dashed entry without its dashes makes
 * (`WOW_STORES_MAINSTORE_TYPE` beside `wow.stores.main-store`, a second store), and a Service's variable the binder
 * reads (`WOW_INTERNAL_PORT` of a Service `wow-internal`). The refusal points at the migration guide's configuration
 * page ([MIGRATION]), which maps the keys of earlier versions to today's.
 */
@InternalWowApi
class ConfigurationKeys(
    private val keys: Map<ConfigurationPropertyName, Bindable<*>>,
    private val owned: List<ConfigurationPropertyName> = emptyList(),
    private val storeOptions: Collection<ProviderOption<*>> = emptyList(),
    private val retired: RetiredConfigurationKeys = RetiredConfigurationKeys.DEFAULT,
) {
    /** The groups of Wow's keys: `wow.<first element>` of the keys, owned prefixes, retired keys and [MODULES]. */
    private val groups: Set<ConfigurationPropertyName> = (keys.keys + owned).filter { it.numberOfElements > 1 }
        .map { it.chop(2) }
        .toSet() + retired.groups + MODULES.keys.map { ConfigurationPropertyName.of(it.trimEnd('.')) }

    /**
     * The keys and variables of [environment] under `wow` that nothing reads, as far as the check can tell for how
     * they are written, in the order it lists them. Retired keys in [retired] are warned on and excluded.
     */
    fun unknown(environment: ConfigurableEnvironment): List<String> =
        refusals(environment).filter { it.kind == Kind.UNKNOWN }.map { it.key }

    /** The retired 10.x keys and variables of [environment] that [check] logs as warnings without refusing startup. */
    fun retired(environment: ConfigurableEnvironment): List<String> {
        val matches = mutableListOf<RetiredConfigurationKeys.Match>()
        refusals(environment, onRetired = { matches += it })
        return matches.map { it.configuredKey }.distinct()
    }

    /**
     * Every key and variable of [environment] the check refuses, in the order it lists them: those nothing reads
     * ([unknown]), those whose value the binder cannot read, those that make a second entry of a map, a Service's
     * variables the binder reads, those under an entry a source gives an empty value, an empty value at the name of a
     * group of settings, and a value at `wow` itself written as a key ([rootValues]).
     */
    fun refused(environment: ConfigurableEnvironment): List<String> = refusals(environment).map { it.key }

    /**
     * Refuses the startup when [environment] has a key or a variable [refused] lists, each kind under its own heading
     * with what to do: of an unknown key, the module that declares it when that module is not on the class path; of
     * an unknown variable under a map, how a variable writes a map's entry; of a key under an entry given an empty
     * value, the entry and the source that empties it, and whether to remove that value or, where no variable writes
     * the entry's name, keep the entry with a key of its own (#7656); a key of an earlier version is unknown as any
     * other, the message pointing at the migration guide. It never prints a value; the values it reads besides
     * binding, of keys nothing reads, it reads only to see whether they are empty ([isEmptyGroup], [rootValues]). The
     * variables of Kubernetes' Services it leaves alone are logged once.
     */
    fun check(environment: ConfigurableEnvironment) {
        val retiredMatches = mutableListOf<RetiredConfigurationKeys.Match>()
        val refusals = refusals(
            environment,
            leftAlone = { links ->
                logger.info {
                    "Wow leaves alone the variables Kubernetes gives for the Services ${links.keys}: " +
                        "${links.values.flatten().sorted()}. A pod that sets enableServiceLinks: false has none."
                }
            },
            onRetired = { retiredMatches += it },
        )
        retired.formatWarning(retiredMatches)?.let { logger.warn { it } }
        if (refusals.isEmpty()) {
            return
        }
        val kinds = refusals.groupBy { it.kind }
        val message = listOfNotNull(
            kinds[Kind.UNKNOWN]?.let { "Unknown Wow configuration keys: ${linesOf(it)}. Nothing reads them." },
            kinds[Kind.UNREADABLE]?.let {
                "Wow configuration values that cannot be read: ${linesOf(it)}. $CONVERSIONS"
            },
            kinds[Kind.MISREAD]?.let { "Wow configuration keys read wrongly: ${linesOf(it)}." },
            kinds[Kind.EMPTIED]?.let {
                "Wow configuration keys under an entry given an empty value: ${linesOf(it)}. Nothing reads them: " +
                    "Spring binds such an entry as its defaults and reads no key under it from any source, so their " +
                    "spelling is checked once their entry reads them."
            },
            kinds[Kind.EMPTY]?.let {
                "Wow configuration groups given an empty value: ${linesOf(it)}. Nothing reads such a value, and " +
                    "it can hide the group's keys from every source: Spring binds settings given an empty value as " +
                    "their defaults."
            },
            kinds[Kind.ROOT]?.let { "A value at wow itself, which nothing reads: ${linesOf(it)}." },
            VARIABLES.takeIf { kinds[Kind.UNKNOWN].orEmpty().any { it.variable } },
            ENTRIES.takeIf { refusals.any { it.entries } },
        ).joinToString(" ")
        val fix = Kind.entries.filter { it in kinds }.joinToString(" ") { it.fix }
        throw WowConfigurationException(refusals.first().key, null, message, fix)
    }

    private fun linesOf(refusals: List<Refusal>): String =
        refusals.joinToString("; ") { refusal -> refusal.note?.let { "${refusal.key} ($it)" } ?: refusal.key }

    /** Why a key is refused, and what to do about it ([fix]). */
    private enum class Kind(val fix: String) {
        /** Nothing reads it. */
        UNKNOWN(
            "Fix the spelling of the unknown keys; the configuration reference lists every key, and $MIGRATION maps " +
                "the keys of earlier versions to today's.",
        ),

        /** The binder reads it, and cannot convert its value. */
        UNREADABLE("Give each value that cannot be read one its key takes, as its note says."),

        /** The binder reads it into what it was not meant for. */
        MISREAD("Write each key read wrongly as its note says."),

        /** Nothing reads it, since a source gives an entry above it an empty value. */
        EMPTIED(
            "Write each entry a note names as the note says, an empty value being {} or nothing after the entry's " +
                "name: the keys under the entry are then read, and checked.",
        ),

        /** An empty value at the name of a group of settings, which nothing reads and which can hide the group. */
        EMPTY("Remove the empty value at each group named (written {} or with nothing after it), and set its keys."),

        /** A value at `wow` itself, which nothing reads. */
        ROOT(
            "Remove the value at wow: Wow's settings are the keys under it, as the configuration reference lists " +
                "them.",
        ),
    }

    /**
     * A key or variable refused, the [name] Spring gives it, why ([kind]), a [note] on it, whether it is a [variable]
     * of the environment's, however it is spelt, and whether the advice on how a variable writes a map's entry
     * ([ENTRIES]) is for it.
     */
    private class Refusal(
        val key: String,
        val name: ConfigurationPropertyName?,
        val note: String? = null,
        val kind: Kind = Kind.UNKNOWN,
        val variable: Boolean = false,
        val entries: Boolean = false,
    )

    private fun refusals(
        environment: ConfigurableEnvironment,
        leftAlone: (Map<String, Set<String>>) -> Unit = {},
        onRetired: (List<RetiredConfigurationKeys.Match>) -> Unit = {},
    ): List<Refusal> {
        val bound = BoundKeys.of(environment, keys, storeOptions)
        val sources = environment.propertySources.filterIsInstance<EnumerablePropertySource<*>>()
        val retiredEntries = retired.definedEntries(sources)
        val refused = sources.flatMap { source ->
            val variables = source is SystemEnvironmentPropertySource
            val checked = source.propertyNames.filter { key ->
                val single = BoundKeys.single(source, key)
                single.any { WOW.isAncestorOf(it) } && (!isVariable(source, key) || isGroupVariable(single))
            }
            val links = if (variables) linksOf(source, checked, bound, leftAlone) else emptyMap()
            val unread = checked.filterNot { key ->
                key in links || bound.isRead(source, key) || isOwned(source, key)
            }
            val (matchedRetired, remaining) = retired.partition(source, unread, retiredEntries)
            if (matchedRetired.isNotEmpty()) onRetired(matchedRetired)
            val unknown = remaining.map { key -> unknownOf(source, key, bound) }
            val serviceLinks = links.filterKeys { bound.isRead(source, it) }.map { (key, service) ->
                Refusal(key, BoundKeys.nameOf(source, key), serviceLink(service), Kind.MISREAD)
            }
            // A Service's variable or a second entry the binder cannot convert either is told as what it is.
            unknown + serviceLinks + secondEntries(source, checked, bound) + unreadable(source, checked, bound) +
                rootValues(source)
        }
        return refused.distinctBy { it.key }
    }

    /**
     * The refusal of [key] of [source], which nothing reads: under an entry a source gives an empty value, with what to
     * do, which tells a key that writes the entry's name from a variable that cannot ([isWritableByVariable]); an empty
     * value at the name of a group of settings ([isEmptyGroup]); otherwise unknown, its spelling to fix.
     */
    private fun unknownOf(source: EnumerablePropertySource<*>, key: String, bound: BoundKeys): Refusal {
        val name = BoundKeys.nameOf(source, key)
        val variable = isVariable(source, key)
        val emptied = bound.emptiedAbove(source, key)
        return when {
            emptied != null && variable && !isWritableByVariable(emptied.name) -> {
                val note = "${emptied.name} is given an empty value in ${emptied.source}, a name no variable writes: " +
                    "give the entry a key of its own in the application's file in place of that value"
                Refusal(key, name, note, Kind.EMPTIED, variable, entries = true)
            }
            emptied != null -> {
                val note = "${emptied.name} is given an empty value in ${emptied.source}: remove that value"
                Refusal(key, name, note, Kind.EMPTIED, variable)
            }
            isEmptyGroup(source, key, name) -> Refusal(key, name, "in ${source.name}", Kind.EMPTY, variable)
            else -> {
                val module = name?.let { moduleOf(it.toString()) }
                Refusal(key, name, module, variable = variable, entries = variable && isUnderMap(name))
            }
        }
    }

    /**
     * Whether [key] of [source] gives an empty value at [name], the name of a group of Wow's settings: keys the
     * metadata or a provider declares lie under it.
     */
    private fun isEmptyGroup(
        source: EnumerablePropertySource<*>,
        key: String,
        name: ConfigurationPropertyName?,
    ): Boolean = name != null && ObjectUtils.isEmpty(source.getProperty(key)) && keys.keys.any { name.isAncestorOf(it) }

    /**
     * Whether a variable can write [name] as it is: every element of it in Spring's binding form ([bindingForm]), which
     * is how a variable writes an element. A variable cannot write `ordering-service` or `[shop.cart]`.
     */
    private fun isWritableByVariable(name: ConfigurationPropertyName): Boolean =
        (0 until name.numberOfElements).all { index ->
            val element = name.getElement(index, Form.ORIGINAL)
            element == bindingForm(element)
        }

    /**
     * The variables of [checked], of the [source] of the environment's variables, that Kubernetes' Services give, each
     * with the name of the Service that gives it, each Service's group recognised among all of the source's `WOW_`
     * variables (a Service named `wow` gives `WOW_PORT`, under no group); the Services the binder reads none of told to
     * [leftAlone].
     */
    private fun linksOf(
        source: EnumerablePropertySource<*>,
        checked: List<String>,
        bound: BoundKeys,
        leftAlone: (Map<String, Set<String>>) -> Unit,
    ): Map<String, String> {
        val variables = source.propertyNames.filter { it.startsWith(ENV_PREFIX) }
        val links = ServiceLinks.of(variables.associateWith { source.getProperty(it).toString() })
        val ignored = links.services.filterValues { group -> group.none { bound.isRead(source, it) } }
        if (ignored.isNotEmpty()) {
            leftAlone(ignored)
        }
        val checkedNames = checked.toSet()
        return links.services.flatMap { (service, group) -> group.filter { it in checkedNames }.map { it to service } }
            .toMap()
    }

    /**
     * The keys of [checked] that write an entry of a map that is another entry's name to Spring
     * ([BoundKeys.sameEntries]): a variable that writes `main-store` without its dash gives `wow.stores` a second
     * store, `mainstore`, whose settings both entries read. The entry with the most dashes is kept, the keys that write
     * the others refused, saying how to write the kept one; when two have as many, the keys of each are refused, naming
     * the others.
     */
    private fun secondEntries(
        source: EnumerablePropertySource<*>,
        checked: List<String>,
        bound: BoundKeys
    ): List<Refusal> =
        bound.sameEntries.flatMap { (root, groups) ->
            checked.mapNotNull { key ->
                val name = BoundKeys.nameOf(source, key)?.takeIf { root.isAncestorOf(it) } ?: return@mapNotNull null
                val entry = name.getElement(root.numberOfElements, Form.ORIGINAL)
                val same = groups.firstOrNull { entry in it } ?: return@mapNotNull null
                val kept = keptOf(same)
                val note = when (kept) {
                    entry -> return@mapNotNull null
                    null -> "makes $root.$entry beside ${(same - entry).joinToString { "$root.$it" }}, one name to " +
                        "Spring: keep one of them"
                    else ->
                        "makes $root.$entry beside $root.$kept: write " +
                            writing(bound.nameRead(source, key) ?: name, root, kept, isVariable(source, key))
                }
                Refusal(key, name, note, Kind.MISREAD)
            }
        }

    /**
     * The keys of [checked] whose value, taken from [source], the binder could not convert, each with the source's
     * name and how to write it ([noteOf]).
     */
    private fun unreadable(
        source: EnumerablePropertySource<*>,
        checked: List<String>,
        bound: BoundKeys
    ): List<Refusal> =
        bound.failures.filter { it.source === source }.flatMap { failure ->
            checked.filter { bound.gives(source, it, listOf(failure.name)) }.map { key ->
                Refusal(key, BoundKeys.nameOf(source, key), "from ${source.name}: ${noteOf(failure)}", Kind.UNREADABLE)
            }
        }

    /**
     * How to write a value the binder could not convert, never the value, which may be a secret: the values of an
     * enumeration, or of a list's, the keys a map or nested settings take, or the type.
     */
    private fun noteOf(failure: BoundKeys.Failure): String {
        val type = failure.target.type.resolve(Any::class.java)
        val element = failure.target.type.asCollection().getGeneric(0).resolve()
        return when {
            type.isEnum -> "one of " + valuesOf(type)
            BoundKeys.takesKeys(failure.target) ->
                "a value where settings go: set the keys under ${failure.name}, as the configuration reference lists them"
            element?.isEnum == true -> "one or more of " + valuesOf(element)
            else -> "cannot be read as ${type.simpleName}"
        }
    }

    /**
     * The keys of [source] that give `wow` itself a value (`wow: x`), each with the source's name: nothing reads it,
     * since Spring binds Wow's settings, as their bean, from the keys under `wow` alone, and so does
     * `WowProperties.of` (#7663). Only keys are refused, never a variable (`WOW` may be another tool's), and never an
     * empty value, which hides nothing.
     */
    private fun rootValues(source: EnumerablePropertySource<*>): List<Refusal> =
        source.propertyNames.filter { key ->
            !isVariable(source, key) && BoundKeys.single(source, key).any { it == WOW } &&
                !ObjectUtils.isEmpty(source.getProperty(key))
        }.map { key -> Refusal(key, WOW, "from ${source.name}", Kind.ROOT) }

    /** The constants of the enumeration [type] as the reference writes them: `auto, validate, none`. */
    private fun valuesOf(type: Class<*>): String =
        type.enumConstants.joinToString(", ") { (it as Enum<*>).name.lowercase().replace('_', '-') }

    /** The entry of [same] with the most dashes; none when two have as many. */
    private fun keptOf(same: Set<String>): String? {
        val dashes = same.associateWith { entry -> entry.count { it == '-' } }
        val most = dashes.values.max()
        return dashes.filterValues { it == most }.keys.singleOrNull()
    }

    /**
     * How to write a key whose [name] writes an entry of the map [root] other than [kept], to reach [kept]: a key as
     * the entry, a variable ([asVariable]) in Spring's legacy form, every dash of the key an underscore, the entry's
     * and the setting's ([name] as the binder read it).
     */
    private fun writing(
        name: ConfigurationPropertyName,
        root: ConfigurationPropertyName,
        kept: String,
        asVariable: Boolean,
    ): String {
        if (!asVariable) {
            return "the entry as $root.$kept"
        }
        val variable = (0 until name.numberOfElements).joinToString("_") { index ->
            val element = if (index == root.numberOfElements) kept else name.getElement(index, Form.ORIGINAL)
            element.uppercase().replace('-', '_').replace('.', '_')
        }
        return "the variable $variable, every dash of the key an underscore"
    }

    /**
     * Whether [key] of [source] is taken as an environment variable: a name of the environment's variables written
     * without a dot, in any case (`WOW_CLUSTER_FORWARDTIMEOUT`, `wow_cluster_forwardtimeout`). One written with dots
     * there (`wow.bench.x`) is a property key put in the environment, which no shell exports as a variable of its own:
     * it is taken as a key, checked whatever its group and told as a key.
     */
    private fun isVariable(source: EnumerablePropertySource<*>, key: String): Boolean =
        source is SystemEnvironmentPropertySource && '.' !in key

    /**
     * Whether a variable, alone in [single], is named for one of Wow's [groups], in either of Spring's forms and in any
     * case: under one, or one itself (`WOW_DDL`).
     */
    private fun isGroupVariable(single: IterableConfigurationPropertySource): Boolean =
        groups.any { group ->
            single.containsDescendantOf(group) == ConfigurationPropertyState.PRESENT ||
                single.getConfigurationProperty(group) != null
        }

    /** Whether [key] of [source] is under an [owned] prefix, in any form Spring reads it. */
    private fun isOwned(source: EnumerablePropertySource<*>, key: String): Boolean {
        if (owned.isEmpty()) {
            return false
        }
        val single = BoundKeys.single(source, key)
        return owned.any { prefix ->
            single.containsDescendantOf(prefix) == ConfigurationPropertyState.PRESENT ||
                single.getConfigurationProperty(prefix) != null
        }
    }

    private fun isUnderMap(name: ConfigurationPropertyName?): Boolean =
        name != null && MAPS.any { ConfigurationPropertyName.of(it.name).isAncestorOf(name) }

    @InternalWowApi
    companion object {
        private val logger = KotlinLogging.logger {}

        private const val ROOT = "wow."

        /** The root of Wow's keys: only the metadata's keys under it are bound, never Spring Boot's own. */
        private val WOW = ConfigurationPropertyName.of("wow")

        /**
         * Why a value an application's converter may read is refused all the same: the conditions, the environment
         * post-processors and this check read the settings before any bean exists (#7639).
         */
        private const val CONVERSIONS = "Wow reads its settings with Spring Boot's conversions alone; an " +
            "application's converters do not reach them."

        /** Why a variable of the application's own under a Wow group is refused too, and what to do. */
        const val VARIABLES: String = "An environment variable under a Wow group is read as configuration; rename a " +
            "variable of your own outside these groups."

        /** How a variable writes a map's entry, when one under a map is refused. */
        const val ENTRIES: String = "A variable cannot write the dash or the dot of a map entry's name: define the " +
            "entry in the application's file, and a variable then overrides its settings, every dash of the key an " +
            "underscore, the entry's and the setting's (WOW_PEERS_ESHOP_ORDERING_PUBLIC_URL for " +
            "wow.peers.eshop-ordering.public-url); an entry whose name holds a dot is set in the configuration alone."

        /** Why a variable Kubernetes gives for the Service [service] is refused, and what to do. */
        fun serviceLink(service: String): String = "a variable Kubernetes gives for the Service $service, which " +
            "Spring reads as this key: set enableServiceLinks: false on the pod, or rename the Service"

        /** The migration guide's page of the configuration keys of earlier versions. */
        const val MIGRATION: String = "https://wow.ahoo.me/migrate/configuration"

        /**
         * The prefix of the variables Kubernetes gives for a Service named `wow-…` ([ServiceLinks]): Spring maps
         * `WOW_X_Y` to `wow.x.y`.
         */
        const val ENV_PREFIX: String = "WOW_"

        /** The metadata Spring Boot's tooling reads, in the host's jar and any module's. */
        const val METADATA: String = "META-INF/spring-configuration-metadata.json"

        /** The metadata a module adds by hand to what its properties classes give. */
        const val ADDITIONAL_METADATA: String = "META-INF/additional-spring-configuration-metadata.json"

        /**
         * The modules whose own metadata declares the keys under a prefix: a key there is unknown when the module is
         * not on the class path, and the refusal names it.
         */
        val MODULES: Map<String, String> = mapOf(
            "wow.cocache." to "wow-cocache",
            "wow.cosid." to "wow-cosid",
        )

        /** The module that declares [key], when its prefix is one of [MODULES]. */
        fun moduleOf(key: String): String? =
            MODULES.entries.firstOrNull { key.startsWith(it.key) }?.let { "needs ${it.value} on the class path" }

        /**
         * The maps of beans whose entries the reference lists to the value's properties, by the map's name: the
         * permits of the calling services, the peers this one calls, and each aggregate's, store's, subscription's,
         * schedule's and error code's settings.
         */
        val MAPS: List<CheckedMap> = listOf(
            CheckedMap("wow.callers", "<service>", CallerPermitsProperties::class.java),
            CheckedMap("wow.peers", "<context>", PeerTargetProperties::class.java),
            CheckedMap("wow.aggregates", "[<context>.<aggregate>]", AggregateProperties::class.java),
            CheckedMap("wow.stores", "<name>", StoreProperties::class.java),
            CheckedMap("wow.subscriptions", "[<context>.<name>]", SubscriptionSettingsProperties::class.java),
            CheckedMap("wow.schedules", "<name>", ScheduleProperties::class.java),
            CheckedMap("wow.http.errors", "[<code>]", HttpProperties.Error::class.java),
        )

        /**
         * The `wow.*` keys of every [METADATA] and [ADDITIONAL_METADATA] resource of [classLoader], each module's, as
         * their types; the [declared] options of the node's providers (`wow.<type>.<key>`), as the host reads them; the
         * prefixes of the application's other properties beans ([prefixes]) that no metadata describes; and the
         * [storeOptions] the store providers declare, which a store sets as `wow.stores.<name>.<key>`.
         */
        fun of(
            classLoader: ClassLoader?,
            prefixes: Collection<String> = emptyList(),
            declared: Collection<Pair<String, ProviderOption<*>>> = emptyList(),
            storeOptions: Collection<ProviderOption<*>> = emptyList(),
            retired: RetiredConfigurationKeys = RetiredConfigurationKeys.DEFAULT,
        ): ConfigurationKeys {
            val resolver = PathMatchingResourcePatternResolver(classLoader)
            val resources = resolver.getResources("classpath*:$METADATA") +
                resolver.getResources("classpath*:$ADDITIONAL_METADATA")
            val keys = LinkedHashMap<ConfigurationPropertyName, Bindable<*>>()
            resources.forEach { resource ->
                resource.inputStream.use { WowJson.mapper.readTree(it) }["properties"]?.forEach { property ->
                    val name = property["name"]?.asString()?.let { ConfigurationPropertyName.adapt(it, '.') }
                    if (name != null && WOW.isAncestorOf(name)) {
                        keys[name] = bindableOf(property["type"]?.asString(), classLoader)
                    }
                }
            }
            declared.forEach { (key, option) -> keys[ConfigurationPropertyName.adapt(key, '.')] = BoundKeys.bindableOf(option) }
            val owned = prefixes
                .filter { it.startsWith(ROOT) }
                .map { ConfigurationPropertyName.adapt(it, '.') }
                .filterNot { prefix -> keys.keys.any { prefix == it || prefix.isAncestorOf(it) } }
            return ConfigurationKeys(keys, owned, storeOptions, retired)
        }

        /**
         * How a key of the metadata's [type] is bound (`java.lang.String`, `java.util.Map<java.lang.String,…>`):
         * a type no class of [classLoader] names is bound as one value of any type.
         */
        internal fun bindableOf(type: String?, classLoader: ClassLoader?): Bindable<*> = runCatching {
            Bindable.of<Any>(resolvableTypeOf(type!!, classLoader))
        }.getOrElse { Bindable.of(Any::class.java) }

        private fun resolvableTypeOf(type: String, classLoader: ClassLoader?): ResolvableType {
            val open = type.indexOf('<')
            if (open < 0) {
                return ResolvableType.forClass(ClassUtils.forName(type.trim(), classLoader))
            }
            val raw = ClassUtils.forName(type.substring(0, open).trim(), classLoader)
            val arguments = topLevel(type.substring(open + 1, type.lastIndexOf('>')))
                .map { resolvableTypeOf(it, classLoader) }
            return ResolvableType.forClassWithGenerics(raw, *arguments.toTypedArray())
        }

        /** The comma-separated parts of [arguments] outside any nested `<…>`. */
        private fun topLevel(arguments: String): List<String> {
            val parts = mutableListOf<String>()
            var depth = 0
            var start = 0
            arguments.forEachIndexed { index, char ->
                when {
                    char == '<' -> depth++
                    char == '>' -> depth--
                    char == ',' && depth == 0 -> {
                        parts += arguments.substring(start, index)
                        start = index + 1
                    }
                }
            }
            return parts + arguments.substring(start)
        }
    }
}

/**
 * A map of beans whose entries the reference lists to the value's properties: the map's [name], how the reference
 * writes one of its entries ([entry], `<name>` or `[<context>.<aggregate>]`), and the [type] of its values.
 */
@InternalWowApi
class CheckedMap(val name: String, val entry: String, val type: Class<*>)
