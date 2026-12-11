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

package me.ahoo.wow.http.caller

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.config.bindingForm
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The commands each service may call on the internal port's call routes, by service
 * name: `wow.callers.<service>.commands`, command names or patterns.
 *
 * - A **system command**, one in the framework's namespace (`wow.*`: the lifecycle's delete, restore, owner and space
 *   transfers and tags, the snapshot rebuild, the schedules and the jobs), is refused unless an entry that names the
 *   system namespace (`wow.`) matches it, such as `wow.lifecycle.DeleteAggregate` or `wow.lifecycle.*`: a wildcard
 *   alone (`*`, `shop.cart.*`) never opens one.
 * - A **domain command** is allowed when the service's entries name no domain command; otherwise only those they
 *   match: the list then narrows the service to an allowlist.
 *
 * An entry matches a command by its name (`AddItem`, `wow.lifecycle.DeleteAggregate`) or by its name qualified with
 * its context and aggregate (`shop.cart.AddItem`); `*` stands for any characters. A service is the one the request
 * names (`Wow-Service`, [DeclaredServices]); the lists catch a misconfiguration, not an attacker. A
 * service without entries calls the domain commands alone.
 *
 * The models each service may read on the internal port's read routes ([reads], `wow.callers.<service>.reads`):
 * by `context.aggregate.model` (`ordering.order.snapshot`, `ordering.order.events`, and
 * `ordering.order.state` for the state reads) or a dataset's `context.dataset`, `*` standing for any characters. A
 * service without entries reads every model the node serves; with entries, only those they match.
 *
 * A service without entries of its own, while an entry that is its name as Spring's binding compares names
 * ([bindingForm]: letters in any case and digits) lists commands or reads, is refused every command it calls and every
 * model it reads, the Manifest aside, and each such group of entries is warned of once: an environment variable cannot
 * write a dash or a dot, so `WOW_CALLERS_ORDERINGSERVICE_COMMANDS_0` writes `orderingservice`'s entries, which would
 * otherwise leave `ordering-service` calling every domain command (#7515). An entry that lists nothing restricts no one,
 * so it is no misspelt allow-list. A service with entries of its own takes its own, an empty one included, as two
 * services really named so do; when `wow.callers` holds two or more entries sharing one [bindingForm], a startup
 * warning names them so an operator notices an environment variable landing beside a bracketed entry (#7651).
 */
@InternalWowApi
class CallPermits @JvmOverloads constructor(
    services: Map<String, Collection<String>>,
    reads: Map<String, Collection<String>> = emptyMap(),
) {
    private val entries: Map<String, Entries> = services.mapValues { (service, patterns) ->
        require(patterns.none { it.isBlank() }) { "A command of service $service (wow.callers) is blank." }
        Entries(patterns.map(String::trim))
    }

    private val reads: Map<String, List<Regex>> = reads.mapValues { (service, patterns) ->
        require(patterns.none { it.isBlank() }) { "A read of service $service (wow.callers) is blank." }
        patterns.map { regexOf(it.trim()) }
    }

    /**
     * The entries that list commands or reads, by their names as Spring's binding compares them, each such name warned
     * of once: the configuration bounds them. An entry that lists nothing restricts no one, so it is left out.
     */
    private val spellings: Map<String, Spelling> =
        (entries.filterValues { it.lists }.keys + this.reads.filterValues { it.isNotEmpty() }.keys)
            .groupBy(::bindingForm)
            .mapValues { (_, names) -> Spelling(names) }

    init {
        (entries.keys + this.reads.keys)
            .groupBy(::bindingForm)
            .values
            .filter { it.size > 1 }
            .forEach { names ->
                val sorted = names.sorted()
                logger.warn {
                    "wow.callers lists $sorted, which share one name as Spring's binding compares names " +
                        "(letters in any case and digits): each is treated as a service of its own, and an " +
                        "environment variable reaches only the unbracketed entry."
                }
            }
    }

    /**
     * Why [service] may not [act] [what] at all, when it has no entries of its own and some that list commands or
     * reads are its name as Spring's binding compares names; null otherwise. Nothing is compared when there are no entries, and no text is built
     * unless it is refused.
     */
    private fun misnamed(service: String?, act: String, what: String): String? {
        if (service == null || spellings.isEmpty() || hasEntries(service)) {
            return null
        }
        return spellings[bindingForm(service)]?.refusal(service, act, what)
    }

    /** Whether [service] has entries of its own, of commands or of reads. */
    private fun hasEntries(service: String): Boolean = service in entries || service in reads

    /**
     * Why [caller], a service, may not read [model] (`context.aggregate.model` or a dataset's `context.dataset`), or
     * null when it may.
     */
    fun readRefusal(caller: Caller, model: String): String? {
        val service = serviceOf(caller)
        misnamed(service, "read", model)?.let { return it }
        val entries = service?.let { reads[it] }.orEmpty()
        return if (entries.isEmpty() || entries.any { it.matches(model) }) {
            null
        } else {
            "Service $service may not read $model: its wow.callers.$service.reads do not list it."
        }
    }

    /**
     * Why [caller], a service, may not call [command] of [aggregate] in [context], or null when it may.
     */
    fun refusal(caller: Caller, context: String, aggregate: String, command: String): String? {
        val service = serviceOf(caller)
        val entries = service?.let { entries[it] } ?: NONE
        val qualified = "$context.$aggregate.$command"
        misnamed(service, "call", qualified)?.let { return it }
        return if (command.startsWith(SYSTEM_PREFIX)) {
            if (entries.system.any { it.matches(command) || it.matches(qualified) }) {
                null
            } else {
                "Service ${service ?: caller.subject} may not call the system command $qualified: list it in " +
                    "wow.callers.${service ?: "<service>"}.commands."
            }
        } else {
            if (entries.domain.isEmpty() || entries.domain.any { it.matches(command) || it.matches(qualified) }) {
                null
            } else {
                "Service $service may not call $qualified: its wow.callers.$service.commands do not list it."
            }
        }
    }

    /** Entries that are one name to Spring's binding: a service of that name with none of its own is refused. */
    private class Spelling(val names: List<String>) {
        private val warned = AtomicBoolean()

        fun refusal(service: String, act: String, what: String): String {
            val key = if (service.contains('.')) "[$service]" else service
            val reason = "Service $service has no entries in wow.callers, while it lists $names, its name as " +
                "Spring's binding compares names, by their letters in any case and their digits, as an environment " +
                "variable writes them: write its entries as wow.callers.$key in the configuration; two services so " +
                "named write each one's in brackets, which Spring compares as written."
            if (warned.compareAndSet(false, true)) {
                logger.warn {
                    "$reason Until then every command call and model read of a service so named without entries of " +
                        "its own is refused; the Manifest stays readable."
                }
            }
            return "Service $service may not $act $what. $reason"
        }
    }

    private class Entries(patterns: List<String>) {
        val system: List<Regex> = patterns.filter(::namesSystem).map(::regexOf)
        val domain: List<Regex> = patterns.filterNot(::namesSystem).map(::regexOf)

        /** Whether these entries list any command. */
        val lists: Boolean get() = system.isNotEmpty() || domain.isNotEmpty()
    }

    @InternalWowApi
    companion object {
        private val logger = KotlinLogging.logger {}

        /** The code of a call to a command the calling service may not call: answered 403. */
        const val COMMAND_FORBIDDEN: String = FrameworkCodes.CALL_COMMAND_FORBIDDEN

        /** The framework's namespace of command names. */
        private const val SYSTEM_PREFIX: String = "wow."

        private val NONE = Entries(emptyList())

        /** The service [caller] is, by name ([DeclaredServices.serviceOf]). */
        fun serviceOf(caller: Caller): String? = DeclaredServices.serviceOf(caller)

        private fun namesSystem(pattern: String): Boolean =
            pattern.startsWith(SYSTEM_PREFIX) || pattern.contains(".$SYSTEM_PREFIX")

        private fun regexOf(pattern: String): Regex =
            Regex(pattern.split('*').joinToString(".*") { Regex.escape(it) })
    }
}
