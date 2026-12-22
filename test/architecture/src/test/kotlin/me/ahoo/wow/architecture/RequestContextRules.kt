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

package me.ahoo.wow.architecture

import java.io.File

/**
 * Work done for a request outside its coroutine keeps the request's context, whole: `requestContext()` of `:http`,
 * which carries every element the host's filters put there. A coroutine started in another scope, a publisher built
 * from one or subscribed to, and a response body written from a flow (collected once the handler returned) inherit
 * none of it, and one that names the elements it carries loses the next one a host adds.
 *
 * In the projects that serve requests ([PROJECTS]) every call that leaves the calling coroutine ([DETACHES]) therefore
 * names `requestContext(` in its arguments, or is listed in [LISTED] with why it needs nothing of a request. The
 * runtime is not among them: it hands a command, admitted, to its own scopes with what the command holds.
 */
object RequestContextRules {
    /** The projects whose main sources serve requests, or run in the coroutine of one. */
    val PROJECTS: List<WowProject> = with(ArchitectureRules) {
        listOf(HTTP, CLIENT, COSEC, OBSERVABILITY, QUERY, SPRING_BOOT, SPRING_CLOUD, GATEWAY_AFFINITY) +
            PLATFORM_MODULES + PLATFORM_SERVERS
    }

    private const val HTTP = "edge/http/src/main/kotlin/me/ahoo/wow/http"
    private const val CLIENT = "edge/client/src/main/kotlin/me/ahoo/wow/client"
    private const val HOST = "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot"
    private const val CATALOG =
        "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server"

    /**
     * The calls, as [detached] names them, that need nothing of a request's context or are given it another way: each
     * one's reason. A second call of a function is another entry, so none hides behind the first.
     */
    val LISTED: Map<String, String> = mapOf(
        "$HTTP/bff/FederatedDatasetBff.kt relay: asFlux" to
            "its body reads the channel the read of the upstream, which carries it, fills",
        "$HTTP/bff/FederatedDatasetBff.kt hookOnError: subscribe" to
            "a publisher `inRequestContext()`, in a coroutine that carries it",
        "$HTTP/RequestBodies.kt readBoundedBytes: subscribe" to
            "the subscriber's own context is the coroutine's Reactor context",
        "$HTTP/command/CommandHandler.kt stream: bodyAndAwait" to
            "its body reads the channel the collection, which carries it, fills",
        "$HTTP/query/QueryHandler.kt respond: bodyAndAwait" to
            "its body reads the channel the collection, which carries it, fills",
        "$HTTP/internal/InternalRoutes.kt routes: async" to
            "another node's forward: the command holds what was admitted",
        "$HTTP/internal/InternalRoutes.kt handleParked: async" to
            "another node's notification, which names what it is of",
        "$HTTP/internal/FastForwardHandler.kt executeDetached: launch" to
            "another node's forward, on no coroutine",
        "$HTTP/internal/HttpSignalSender.kt init: launch" to
            "the node's loop over one origin's signals",
        "$HTTP/internal/HttpSignalSender.kt dispatch: launch" to
            "one batch of signals, of many commands",
        "$CLIENT/java/JavaFlows.kt async: future" to "called from Java, on no coroutine whose context it could carry",
        "$CLIENT/java/JavaFlows.kt stream: produceIn" to
            "called from Java, on no coroutine whose context it could carry",
        "$HOST/http/PeerDiscoveries.kt collectLate: launch" to "one lookup of DNS, shared by every caller",
        "$HOST/http/PeerDiscoveries.kt lookUp: async" to "one lookup of DNS, shared by every caller",
        "$HOST/node/TopologySyncer.kt start: launch" to "the node's own work, at its start",
        "$HOST/query/HostDatasetCatalogSubscriber.kt start: launch" to "the node's own loop",
        "$HOST/query/HostDatasetCatalogSubscriber.kt start: launch (2)" to "the node's own loop",
        "$HOST/transport/SinkAutoConfiguration.kt start: launch" to "the node's own loop",
        "$CATALOG/CatalogInserterWatcher.kt start: launch" to "the node's own loop",
        "$CATALOG/CatalogWatcher.kt start: launch" to "the node's own loop",
        "$CATALOG/DatasetPublicationWatcher.kt start: launch" to "the node's own loop",
        "$CATALOG/DatasetPublicationsRoute.kt handleEvents: bodyAndAwait" to
            "its body tells every subscriber of the same publications; the caller is decided before",
        "query/query/src/main/kotlin/me/ahoo/wow/query/admission/AdaptiveQueryLimit.kt start: launch" to
            "the node's own loop",
    )

    /**
     * What leaves the calling coroutine: a builder called on a scope (`scope.launch`, never a bare `launch`, a child of
     * the coroutine it is in), a flow collected in one, a publisher's builder, a Reactor subscription (in a file that
     * imports Reactor: the JDK's own publishers have no context), and a flow turned into a publisher or a response's
     * body.
     */
    private val DETACHES = Regex(
        """(?:(?:(?<![\w$])(?:[a-z_]\w*|GlobalScope)|[)\]])\s*(?:\?|!!)?""" +
            """\.\s*(launch|async|produce|future|promise|actor)""" +
            """|\.\s*(launchIn|produceIn|shareIn|stateIn|asFlux|asPublisher|bodyAndAwait)""" +
            """|(?<![\w$.])(mono|flux)|(?<!\bfun )(?<![\w$])(subscribe))\s*(?:<[^>(){}]*>\s*)?([({])""",
    )
    private val FUNCTION = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:[\w.<>?*, ]+\.)?(\w+|`[^`]+`)\s*\(|\b(init)\s*\{""")

    /** The group of [DETACHES] a subscription is. */
    private const val SUBSCRIPTION = 4
    private val REACTOR = Regex("""(?m)^import reactor\.""")

    private const val CARRIED = "requestContext("

    /**
     * The calls that leave a coroutine without its context, outside [LISTED] (or every one, [listedToo]), each as
     * `path function: call`, the second of a function `path function: call (2)`.
     */
    fun detached(
        repositoryRoot: File,
        projects: List<WowProject> = PROJECTS,
        listedToo: Boolean = false,
    ): List<String> = projects.flatMap { project ->
        File(File(repositoryRoot, project.dir), "src/main/kotlin").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
    }.sortedBy { it.path }.flatMap { file ->
        val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
        val source = ArchitectureRules.stripCommentsAndStrings(file.readText())
        val seen = mutableMapOf<String, Int>()
        val reactive = REACTOR.containsMatchIn(source)
        DETACHES.findAll(source).filter { call ->
            CARRIED !in argumentsAt(source, call.range.last) && (reactive || call.groupValues[SUBSCRIPTION].isEmpty())
        }.map { call ->
            val builder = call.groupValues.drop(1).first(String::isNotEmpty)
            val name = "$path ${functionAt(source, call.range.first)}: $builder"
            val nth = seen.merge(name, 1, Int::plus)
            if (nth == 1) name else "$name ($nth)"
        }.toList()
    }.filter { listedToo || it !in LISTED }

    /** The function, or class initializer, [index] is in: the last one opened before it. */
    private fun functionAt(source: String, index: Int): String? =
        FUNCTION.findAll(source.substring(0, index)).lastOrNull()?.run { groupValues[1].ifEmpty { groupValues[2] } }

    /** The arguments in the parentheses opened at [open]; none where a lambda opens there. */
    private fun argumentsAt(source: String, open: Int): String {
        if (source[open] != '(') return ""
        var depth = 0
        for (index in open until source.length) {
            when (source[index]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return source.substring(open, index)
            }
        }
        return source.substring(open)
    }
}
