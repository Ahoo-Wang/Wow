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

package me.ahoo.wow.manifest.tools.compat

import me.ahoo.wow.manifest.JobManifest
import me.ahoo.wow.manifest.SubscriptionHandlerManifest
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.tools.Changes
import me.ahoo.wow.manifest.tools.codegen.ReferencedCommands

// The comparison of a subscription with its baseline, as [ManifestCompatibility] states it.

/**
 * Reports [old] removed, breaking: its checkpoint and executions are lost — unless [old] moved into a shared ordered
 * saga subscription in [current] that [baseline] does not have, whose first start takes over its checkpoint and parked
 * entries (additive). Into one [baseline] has, the move breaks: that subscription reads on from its own checkpoint, so
 * the commits between [old]'s checkpoint and its own are not handled by [old]'s handler (#8841). When a handler of the
 * same processor reading the same source is added in [current], it is likely [old]'s function renamed, and the report
 * says to keep the subscription with `@Name("<old function>")` on it.
 */
internal fun Changes.removedSubscription(
    path: String,
    old: SubscriptionManifest,
    baseline: List<SubscriptionManifest>,
    current: List<SubscriptionManifest>,
) {
    if (old.handlers.isEmpty()) {
        val shared = current.firstOrNull { candidate -> candidate.handlers.any { it.name == old.name } }
        if (shared != null) {
            val existing = baseline.any { it.name == shared.name }
            movedIntoShared(path, old, shared, shared.handlers.first { it.name == old.name }, existing)
            return
        }
    }
    val names = baseline.map { it.name }.toSet()
    val renamed = current.filter { it.name !in names && it.handlers.isEmpty() }.firstOrNull { added ->
        added.kind == old.kind && added.function.processor == old.function.processor &&
            added.source.context == old.source.context &&
            added.source.aggregates.toSet() == old.source.aggregates.toSet()
    }
    val hint = renamed?.let {
        ": if ${it.name} is its handler renamed, annotate it @Name(\"${old.function.name}\") to keep the " +
            "subscription, its checkpoint and its executions"
    }.orEmpty()
    breaking(path, "subscription removed$hint")
}

private fun Changes.movedIntoShared(
    path: String,
    old: SubscriptionManifest,
    shared: SubscriptionManifest,
    member: SubscriptionHandlerManifest,
    existing: Boolean,
) {
    var incompatible = false
    if (shared.kind != old.kind) {
        breaking("$path.kind", "kind changed from ${old.kind} to ${shared.kind}")
        incompatible = true
    }
    if (shared.function.processor != old.function.processor) {
        breaking(
            "$path.function",
            "moved from processor ${old.function.processor} into ${shared.name} of ${shared.function.processor}",
        )
        incompatible = true
    }
    if (old.source.context != shared.source.context ||
        old.source.aggregates.toSet() != shared.source.aggregates.toSet()
    ) {
        breaking(
            "$path.source",
            "source stream changed from ${old.source.context}${old.source.aggregates} to " +
                "${shared.source.context}${shared.source.aggregates}: its checkpoint belongs to the old one",
        )
        incompatible = true
    }
    if (incompatible) {
        return
    }
    if (existing) {
        breaking(
            path,
            "handler moved into shared subscription ${shared.name}, which the baseline already has: ${shared.name} " +
                "reads on from its own checkpoint, so the commits between ${old.name}'s checkpoint and " +
                "${shared.name}'s in each partition are not handled by ${old.name}, and a node of the release " +
                "before that runs ${shared.name} retries and resolves its parked aggregates without ${old.name}. " +
                "Deploy the move with every node of the release before stopped, once ${old.name} stands at or past " +
                "${shared.name} in every partition (GET /wow/ops/subscriptions shows both), or keep it a " +
                "subscription of its own; while commands are written this cannot be known at the instant of the " +
                "deploy, so record the move with a new major version or -Pwow.manifest.allowBreaking once that " +
                "loss is accepted",
        )
    } else {
        additive(path, "handler moved into shared subscription ${shared.name}")
    }
    if (old.source.events.toSet() != member.events.toSet()) {
        additive("$path.source.events", "events changed from ${old.source.events} to ${member.events}")
    }
    compareDerives("$path.derives", old.derives, member.derives)
    compareCommands(
        "$path.calls",
        commands.recorded(old.calls.orEmpty()),
        commands.built(member.calls.orEmpty()),
        "called command",
    )
}

internal fun Changes.compareSubscription(path: String, baseline: SubscriptionManifest, current: SubscriptionManifest) {
    if (baseline.kind != current.kind) {
        breaking("$path.kind", "kind changed from ${baseline.kind} to ${current.kind}")
    }
    if (baseline.function != current.function) {
        breaking("$path.function", "function changed from ${baseline.function} to ${current.function}")
    }
    val oldSource = baseline.source
    val newSource = current.source
    if (oldSource.context != newSource.context || oldSource.aggregates.toSet() != newSource.aggregates.toSet()) {
        breaking(
            "$path.source",
            "source stream changed from ${oldSource.context}${oldSource.aggregates} to " +
                "${newSource.context}${newSource.aggregates}: its checkpoint belongs to the old one",
        )
    }
    if (oldSource.events.toSet() != newSource.events.toSet()) {
        additive("$path.source.events", "events changed from ${oldSource.events} to ${newSource.events}")
    }
    compareDerives("$path.derives", baseline.derives, current.derives)
    compareCommands(
        "$path.calls",
        commands.recorded(baseline.calls.orEmpty()),
        commands.built(current.calls.orEmpty()),
        "called command",
    )
    compareReceipts(
        "$path.rejected",
        baseline.rejected?.let(commands::recorded),
        current.rejected?.let(commands::built),
        "rejections",
    )
    compareReceipts(
        "$path.committed",
        baseline.committed?.let(commands::recorded),
        current.committed?.let(commands::built),
        "commits",
    )
    compareJob("$path.job", baseline.job, current.job)
    compareSharedHandlers(path, baseline, current)
}

/**
 * A schedule job (`@OnSchedule`): removing a job, renaming it, or changing its [JobManifest.scope] (`SYSTEM` / `TENANT`
 * / `SHARDED`) breaks, because stored job instances and host configuration belong to the old name and scope, and nodes
 * of the two releases run the job under different scopes during a rolling upgrade (#9035). Its default schedule rule
 * (`cron`, `timeZone`, `misfire`) is an operational default overridable by host configuration and is not compared.
 */
private fun Changes.compareJob(path: String, baseline: JobManifest?, current: JobManifest?) {
    when {
        baseline == null && current == null -> Unit
        baseline == null -> additive(path, "schedule job ${current!!.name} added")
        current == null -> breaking(path, "schedule job ${baseline.name} removed")
        else -> {
            if (baseline.name != current.name) {
                breaking(
                    "$path.name",
                    "job name changed from ${baseline.name} to ${current.name}: existing job instances and host " +
                        "configuration belong to the old name",
                )
            }
            if (baseline.scope != current.scope) {
                breaking(
                    "$path.scope",
                    "job scope changed from ${baseline.scope} to ${current.scope}: existing job instances belong to " +
                        "the old scope and nodes of the two releases run the job under different scopes during a " +
                        "rolling upgrade",
                )
            }
        }
    }
}

private fun Changes.compareDerives(path: String, baseline: List<String>?, current: List<String>?) {
    val oldDerives = baseline?.let(commands::recorded)
    val newDerives = current?.let(commands::built)
    if (oldDerives != null && newDerives != null) {
        compareCommands(path, oldDerives, newDerives, "derived command")
    } else if (oldDerives != newDerives) {
        additive(path, if (newDerives == null) "derived commands no longer declared" else "derived commands declared")
    }
}

private fun Changes.compareSharedHandlers(
    path: String,
    baseline: SubscriptionManifest,
    current: SubscriptionManifest,
) {
    if (baseline.handlers.isEmpty() && current.handlers.isEmpty()) {
        return
    }
    val oldMembers = baseline.handlers.associateBy { it.name }
    val newMembers = current.handlers.associateBy { it.name }
    oldMembers.forEach { (name, oldMember) ->
        val newMember = newMembers[name]
        if (newMember == null) {
            breaking(
                "$path.handlers.$name",
                "member handler $name left shared subscription ${baseline.name}: in a rolling upgrade, a node of the " +
                    "release before adopts entries parked under $name (its failures and rejection receipts) into " +
                    "${baseline.name}, and a node of this release retries and resolves them under ${baseline.name} " +
                    "without $name, so a standalone $name never sees them. Deploy with every node of the release " +
                    "before stopped, or keep $name in ${baseline.name}; record the break with a new major version or " +
                    "-Pwow.manifest.allowBreaking once that stop is planned",
            )
        } else {
            if (oldMember.events.toSet() != newMember.events.toSet()) {
                additive(
                    "$path.handlers.$name.events",
                    "events changed from ${oldMember.events} to ${newMember.events}",
                )
            }
            compareDerives("$path.handlers.$name.derives", oldMember.derives, newMember.derives)
            compareCommands(
                "$path.handlers.$name.calls",
                commands.recorded(oldMember.calls.orEmpty()),
                commands.built(newMember.calls.orEmpty()),
                "called command",
            )
        }
    }
    newMembers.keys.filterNot { it in oldMembers }.forEach { name ->
        additive("$path.handlers.$name", "member handler $name added to shared subscription ${current.name}")
    }
}

/**
 * The commands a list of a subscription refers to, each side's by its name on the wire ([ReferencedCommands]): one
 * removed breaks, one added is additive. A name removed beside one added may be the same command under another name,
 * which the description says where the gate cannot tell ([ReferencedCommands.hint]).
 */
internal fun Changes.compareCommands(path: String, baseline: List<String>, current: List<String>, noun: String) {
    val added = current - baseline.toSet()
    (baseline - current.toSet()).forEach { removed ->
        breaking(path, "$noun $removed removed${if (added.isEmpty()) "" else commands.hint(removed)}")
    }
    added.forEach { additive(path, "$noun $it added") }
}

/**
 * The commands an `@OnRejected` or `@OnCommitted` handler takes the receipts of, by their names on the wire: null when
 * the handler takes none, empty for any command its saga derives. A handler that stops taking a kind of receipt,
 * or a command's, breaks; one that starts, or widens to any command, is additive.
 */
private fun Changes.compareReceipts(path: String, baseline: List<String>?, current: List<String>?, receipts: String) {
    when {
        baseline == current -> Unit
        current == null -> breaking(path, "no longer handles $receipts")
        baseline == null -> additive(path, "handles $receipts")
        current.isEmpty() -> additive(path, "handles the $receipts of any derived command")
        baseline.isEmpty() -> breaking(path, "handles the $receipts of $current only, not of any derived command")
        else -> compareCommands(path, baseline, current, "command with handled $receipts")
    }
}
