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

import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.tools.Changes

// The names an aggregate's events are stored under, as [AggregateCompatibility] compares them: an event removed, its
// former names and the names the aggregate retires, each read as the kernel reads a stored record's name (#8431).

/**
 * Whether two stored names of an event of the aggregate [scope] (`shop.cart`) are one, as the kernel reads them: a
 * name without a dot is the aggregate's own, `shop.cart.ItemAdded`, and a name with dots is the full name of a type
 * that moved from another aggregate, which a record of this one never holds (#8431).
 */
internal fun sameStoredName(scope: String, left: String, right: String): Boolean =
    storedName(scope, left) == storedName(scope, right)

internal fun storedName(scope: String, name: String): String = if ('.' in name) name else "$scope.$name"

/**
 * An event the current Manifest no longer has: retired when each name its records
 * may be stored under, its name and its aliases, is in [retired]; else its history no longer loads, which no version
 * allows (#8431).
 */
internal fun Changes.removedEvent(
    path: String,
    event: EventManifest,
    retired: List<String>,
    same: (String, String) -> Boolean,
) {
    val names = listOf(event.name) + event.aliases
    val unretired = names.filterNot { name -> retired.any { same(it, name) } }
    when {
        unretired.isEmpty() -> additive(path, "event retired")
        unretired.size == names.size -> unreadable(
            path,
            "event removed: its stored records no longer load, and an aggregate that holds one fails to load. List " +
                "${names.joinToString()} in @AggregateRoot(retiredEvents) to retire it: its records are then skipped",
        )

        else -> unreadable(
            path,
            "event retired without its former names ${unretired.joinToString()}: their records no longer load. List " +
                "them in @AggregateRoot(retiredEvents) too",
        )
    }
}

/**
 * An event's former names: one removed leaves the records stored under it unreadable unless it is now [retired]
 * (#8431); one added is additive. An alias is the service's own: its readers outside the service never see it. One
 * rewritten between its simple and its full name ([same], as the kernel qualifies it) is the same name, and no change
 * (#6843).
 */
internal fun Changes.compareEventAliases(
    path: String,
    baseline: List<String>,
    current: List<String>,
    retired: List<String>,
    same: (String, String) -> Boolean,
) {
    baseline.filter { old -> current.none { same(old, it) } }.forEach { alias ->
        if (retired.any { same(it, alias) }) {
            additive(path, "alias $alias retired")
        } else {
            unreadable(
                path,
                "alias $alias removed: the records stored under it no longer load. Keep it with @Alias(\"$alias\"), or " +
                    "list it in @AggregateRoot(retiredEvents) to skip them",
            )
        }
    }
    current.filter { new -> baseline.none { same(new, it) } }.forEach { additive(path, "alias $it added") }
}

/**
 * The names an aggregate retires: one no longer retired leaves the records stored under it unreadable, or read as the
 * event that now takes the name (#8431); one newly retired is additive.
 */
internal fun Changes.compareRetired(
    path: String,
    baseline: List<String>,
    current: List<String>,
    same: (String, String) -> Boolean,
) {
    baseline.filter { old -> current.none { same(old, it) } }.forEach {
        unreadable(
            path,
            "retired event $it no longer retired: the records stored under it no longer load, or load as the event " +
                "that now takes the name. Keep it in @AggregateRoot(retiredEvents)",
        )
    }
    current.filter { new -> baseline.none { same(new, it) } }.forEach { additive(path, "retired event $it added") }
}
