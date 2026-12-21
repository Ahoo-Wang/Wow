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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.http.ops.WebhookNotifier
import me.ahoo.wow.manifest.ContextName
import me.ahoo.wow.runtime.ledger.LedgerPublishing
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spring.boot.WowProperties.Switch
import java.net.URI
import java.time.Duration
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

/**
 * The operator's side of the node: the webhook told when an entry parks, the failure ledger published to the ops
 * context, and the static topology synced to the ops service on startup. Their routes are the edge's,
 * `wow.http.ops.enabled`.
 */
@InternalWowApi
class OpsProperties {
    /** The webhook told when an entry parks or spends its retries. */
    var webhook: WebhookProperties = WebhookProperties()

    /** Publishing the failure ledger to the ops context. */
    var publish: PublishProperties = PublishProperties()

    /** Syncing this service's static context topologies to the ops service over HTTP on startup. */
    var topology: TopologyProperties = TopologyProperties()
}

/**
 * Syncing this service's static topologies to the ops service over its internal HTTP port on startup, so the ops
 * console shows every context's aggregates, commands, events, processors and cross-context collaborations.
 */
@InternalWowApi
class TopologyProperties {
    /**
     * Whether the node syncs its contexts' static topologies to the ops service on startup: `auto` (the default) syncs
     * to [url], to this node itself when it hosts the ops context, or to the ops endpoints resolved by the node's peer
     * discovery (`wow.peers.<context>.url`, a contract on the class path, `wow.peer.discovery=dns` SRV lookup for
     * [service] when set, or a custom `EndpointResolver`); `true` requires a URL or discoverable ops endpoint (unless
     * this node hosts the ops context); `false` never syncs.
     */
    var enabled: Switch = Switch.AUTO

    /** The ops service's internal port base URL (for example `http://ops-service:9098`). */
    var url: URI? = null

    /** The ops context the topologies are synced to, a context name (`ops` by default). */
    var context: String = Ledger.OPS_CONTEXT

    /**
     * The ops service's name (`spring.application.name`, unset by default), used by startup topology sync peer
     * discovery (such as `wow.peer.discovery=dns` SRV lookup) when neither [url], `wow.peers.<context>.url`, nor a
     * contract on the class path names the ops service.
     */
    var service: String? = null

    /** How long one sync request may take. */
    var timeout: Duration = DEFAULT_TIMEOUT

    /** The initial wait before retrying after a transient sync failure. */
    var initialBackoff: Duration = DEFAULT_INITIAL_BACKOFF

    /** The longest wait between transient sync retries. */
    var maxBackoff: Duration = DEFAULT_MAX_BACKOFF

    /** Validates the topology sync settings eagerly at startup without touching the node's bound address. */
    fun validate(selfHosted: Boolean, discoverable: Boolean) {
        configCheck(
            ContextName.isValid(context),
            "wow.ops.topology.context",
            context,
            "Set the ops service's context name, such as ${Ledger.OPS_CONTEXT}: lower-case letters, digits and " +
                "hyphens, starting with a letter.",
        ) { "The static topology would be synced to context \"$context\", which is not a valid context name." }
        url?.let { configuredUrl ->
            configCheck(
                (configuredUrl.scheme == "http" || configuredUrl.scheme == "https") &&
                    !configuredUrl.host.isNullOrBlank(),
                "wow.ops.topology.url",
                null,
                "Set an http or https URL with a host, such as http://ops-service:9098.",
            ) {
                "wow.ops.topology.url must be an http or https URL with a host; " +
                    "it is not shown, as a URL may hold a credential."
            }
        }
        configCheck(
            timeout > Duration.ZERO,
            "wow.ops.topology.timeout",
            timeout,
            "Set a positive duration such as 5s.",
        ) { "The topology sync timeout must be positive." }
        configCheck(
            initialBackoff > Duration.ZERO,
            "wow.ops.topology.initial-backoff",
            initialBackoff,
            "Set a positive duration such as 5s.",
        ) { "The topology sync initial backoff must be positive." }
        configCheck(
            maxBackoff >= initialBackoff,
            "wow.ops.topology.max-backoff",
            maxBackoff,
            "Set a duration greater than or equal to wow.ops.topology.initial-backoff ($initialBackoff).",
        ) { "The topology sync max backoff ($maxBackoff) must not be shorter than initial backoff ($initialBackoff)." }
        val hasTarget = url != null || selfHosted || discoverable
        if (enabled == Switch.TRUE && !hasTarget) {
            configCheck(
                false,
                "wow.ops.topology.url",
                null,
                "Set wow.ops.topology.url (or wow.peers.$context.url) to the ops service's internal port URL, " +
                    "or set wow.ops.topology.service with wow.peer.discovery enabled.",
            ) { "wow.ops.topology.enabled is true, but no ops endpoint is configured or discoverable." }
        }
    }

    /** Whether startup topology syncing should run given the configured target, hosting and peer discovery state. */
    fun isActive(selfHosted: Boolean, discoverable: Boolean): Boolean {
        validate(selfHosted, discoverable)
        val hasTarget = url != null || selfHosted || discoverable
        return when (enabled) {
            Switch.FALSE -> false
            Switch.AUTO, Switch.TRUE -> hasTarget
        }
    }

    internal companion object {
        val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(5)
        val DEFAULT_INITIAL_BACKOFF: Duration = Duration.ofSeconds(5)
        val DEFAULT_MAX_BACKOFF: Duration = Duration.ofSeconds(60)
    }
}

/**
 * Publishing the failure ledger to the ops context, so one console sees the parked entries of every service: each
 * entry goes to the `parked` aggregate of the ops context through its command topic, which needs a topic transport.
 */
@InternalWowApi
class PublishProperties {
    /**
     * Whether the node publishes its failure ledger to the ops context: `auto` (the default) while the ops context's
     * command topic exists on the node's transport, which the ops service creates once it is deployed, checked at
     * start and every `wow.kafka.topics.partition-refresh-interval`, and not at all without a transport; `true` always, which
     * needs a transport; `false` never.
     */
    var enabled: Switch = Switch.AUTO

    /**
     * The ops context the ledger is published to, a context name (lower-case letters, digits and hyphens, starting with
     * a letter): its command topic is named after it, so another name would never be found, and `auto` would never
     * publish. Another name refuses the start.
     */
    var context: String = Ledger.OPS_CONTEXT

    /** How often the node scans its ledger and publishes it; an entry is also published at once when it parks. */
    var interval: Duration = LedgerPublishing.DEFAULT_INTERVAL.toJavaDuration()

    /**
     * Where the node publishes its ledger, null when it does not; [transport] is whether it has one. A [context] that is
     * no context name refuses the start, whether the node publishes or not.
     */
    fun options(transport: Boolean): LedgerPublishing? {
        configCheck(
            ContextName.isValid(context),
            "wow.ops.publish.context",
            context,
            "Set the ops service's context name, such as ${Ledger.OPS_CONTEXT}: lower-case letters, digits and " +
                "hyphens, starting with a letter.",
        ) { "The failure ledger would be published to the topics of the context \"$context\", which no context has." }
        return when (enabled) {
            Switch.TRUE -> LedgerPublishing(context, interval.toKotlinDuration())
            Switch.AUTO -> LedgerPublishing(context, interval.toKotlinDuration(), automatic = true).takeIf { transport }
            Switch.FALSE -> null
        }
    }
}

/**
 * The webhook of the parked entries, told when an entry parks or spends its retries.
 */
@InternalWowApi
class WebhookProperties {
    /** The URL the webhook posts to; none is posted when not set. */
    var url: URI? = null

    /** The body's format: `generic`, Wow's JSON, or `wecom`, a WeCom robot's Markdown message. */
    var format: WebhookNotifier.Format = WebhookNotifier.Format.GENERIC

    /**
     * The events posted: `parked`, an entry parked, and `exhausted`, an entry spent its retries; both by default.
     */
    var events: MutableSet<ParkedNotice.Kind> = ParkedNotice.Kind.entries.toCollection(LinkedHashSet())

    /** How long one post may take. */
    var timeout: Duration = WebhookNotifier.DEFAULT_TIMEOUT.toJavaDuration()

    /** The headers added to each post, such as a token the receiver checks. */
    var headers: MutableMap<String, String> = LinkedHashMap()
}
