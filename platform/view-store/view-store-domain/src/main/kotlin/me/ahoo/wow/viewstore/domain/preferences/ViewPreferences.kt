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

package me.ahoo.wow.viewstore.domain.preferences

import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.OnCommand
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.reject
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.viewstore.api.preferences.SetViewPreferences
import me.ahoo.wow.viewstore.api.preferences.ViewPreferencesSet
import me.ahoo.wow.viewstore.domain.ScopedIds
import me.ahoo.wow.viewstore.domain.ViewApps
import me.ahoo.wow.viewstore.domain.ViewStoreRejections
import me.ahoo.wow.viewstore.domain.view.ViewConfigs

/**
 * One owner's preferences for one definition in one space (they belong to the tenant and the owner). The service
 * derives their id ([me.ahoo.wow.viewstore.domain.ScopedIds.preferences]), refusing a write under another one, and
 * [SetViewPreferences] creates them on the first write. They are never deleted, so they handle no lifecycle command.
 */
@AggregateRoot(lifecycle = [])
@Description("One owner's view preferences for one definition in one application")
class ViewPreferences(private val state: ViewPreferencesState) {
    @OnCommand
    fun onSet(command: Command<SetViewPreferences>): ViewPreferencesSet? {
        val appId = if (state.appId.isEmpty()) {
            ViewApps.appOf(command) ?: ViewApps.appRequired()
        } else {
            ViewApps.rejectOtherApp(command, state.appId)
            state.appId
        }
        val body = command.body
        problemOf(body)?.let { reject(ViewStoreRejections.INVALID, it) }
        ScopedIds.rejectUnderived(
            command,
            ScopedIds.preferences(
                command.ref.tenantId,
                command.scope.ownerId,
                appId,
                body.definitionId,
                command.scope.spaceId,
            ),
        )
        val set = ViewPreferencesSet(
            definitionId = body.definitionId,
            appId = appId,
            order = body.order,
            defaultInstanceId = body.defaultInstanceId,
            autoRun = body.autoRun,
            lastTabs = body.lastTabs?.ifEmpty { null },
        )
        return if (state.definitionId.isNotEmpty() && set == state.toSet()) null else set
    }

    /**
     * What is wrong with [body], or null. The ids the preferences hold are indexed whole as exact values, so none is
     * blank and each is at most [ViewConfigs.MAX_ID_LENGTH] characters, as a view's definition id and panel references
     * are; the order and the remembered tabs hold at most [MAX_PREFERENCE_ENTRIES] each, and the whole is at most
     * [MAX_PREFERENCES_BYTES].
     */
    private fun problemOf(body: SetViewPreferences): String? {
        if (body.definitionId.isBlank()) {
            return "The preferences' definitionId must not be blank."
        }
        ScopedIds.partProblem("preferences' definitionId", body.definitionId)?.let { return it }
        if (state.definitionId.isNotEmpty() && state.definitionId != body.definitionId) {
            return "The preferences belong to definition [${state.definitionId}]."
        }
        if (isTooLong(body.definitionId)) {
            return "The preferences' definitionId holds an id longer than ${ViewConfigs.MAX_ID_LENGTH} characters."
        }
        return changeProblem(body)
    }

    /**
     * What is wrong with the members [body] changes. A write carries the whole preferences, so a member it leaves as
     * stored is not checked again: one stored before these limits would otherwise refuse every change of another. Nor
     * is a `lastTabs` that only leaves out some of what is stored, as the pruning of a deleted view does. A null among
     * the ids is the exception: it is refused though it is stored ([holdsNull]).
     */
    private fun changeProblem(body: SetViewPreferences): String? {
        val existing = state.definitionId.isNotEmpty()
        val lastTabs = body.lastTabs?.ifEmpty { null }
        val orderNeedsCheck = !existing || body.order != state.order || holdsNull(body.order)
        val defaultChanged = !existing || body.defaultInstanceId != state.defaultInstanceId
        val lastTabsNeedsCheck = !existing || !isLastTabsSubset(lastTabs.orEmpty(), state.lastTabs.orEmpty())
        return body.order.takeIf { orderNeedsCheck }?.let(::orderProblem)
            ?: body.defaultInstanceId?.takeIf { defaultChanged }?.let(::defaultInstanceIdProblem)
            ?: lastTabs?.takeIf { lastTabsNeedsCheck }?.let(::lastTabsProblem)
            ?: body.copy(lastTabs = lastTabs).takeIf { orderNeedsCheck || lastTabsNeedsCheck }?.let(::sizeProblem)
    }

    /**
     * Whether [next] only leaves out some of what [stored] remembers. Compared by entry after refusing nulls: looked up
     * by key, an absent one reads as null, as one holding null does.
     */
    private fun isLastTabsSubset(next: Map<String, String>, stored: Map<String, String>): Boolean =
        !holdsNull(next.keys) && !holdsNull(next.values) && stored.entries.containsAll(next.entries)

    private fun orderProblem(order: List<String>): String? = when {
        order.size > MAX_PREFERENCE_ENTRIES ->
            "The preferences' order holds ${order.size} entries; the limit is $MAX_PREFERENCE_ENTRIES."

        order.any(::namesNothing) -> "The preferences' order must not hold a blank id."

        order.any(::isTooLong) ->
            "The preferences' order holds an id longer than ${ViewConfigs.MAX_ID_LENGTH} characters."

        order.toSet().size != order.size -> "The preferences' order must not hold duplicate ids."

        else -> null
    }

    private fun defaultInstanceIdProblem(defaultInstanceId: String): String? = when {
        defaultInstanceId.isBlank() -> "The preferences' defaultInstanceId must not be blank."

        isTooLong(defaultInstanceId) ->
            "The preferences' defaultInstanceId holds an id longer than ${ViewConfigs.MAX_ID_LENGTH} characters."

        else -> null
    }

    private fun lastTabsProblem(lastTabs: Map<String, String>): String? = when {
        lastTabs.size > MAX_PREFERENCE_ENTRIES ->
            "The preferences' lastTabs holds ${lastTabs.size} entries; the limit is $MAX_PREFERENCE_ENTRIES."

        lastTabs.keys.any(::namesNothing) -> "The preferences' lastTabs must not hold a blank key."

        lastTabs.keys.any(::isTooLong) ->
            "The preferences' lastTabs holds a key longer than ${ViewConfigs.MAX_ID_LENGTH} characters."

        lastTabs.values.any(::namesNothing) -> "The preferences' lastTabs must not hold a blank value."

        lastTabs.values.any(::isTooLong) ->
            "The preferences' lastTabs holds a value longer than ${ViewConfigs.MAX_ID_LENGTH} characters."

        else -> null
    }

    /** The size is that of the JSON of [preferences], every member written: one never set as null. */
    private fun sizeProblem(preferences: SetViewPreferences): String? {
        val bytes = WowJson.mapper.writeValueAsBytes(preferences).size
        return if (bytes > MAX_PREFERENCES_BYTES) {
            "The preferences are $bytes bytes; the limit is $MAX_PREFERENCES_BYTES."
        } else {
            null
        }
    }

    /**
     * Whether [values] holds a null: the JVM erases Kotlin's nullability, so an in-process caller or a lenient reader
     * can pass one inside a collection or map. It is no value of the schema, so one already stored is refused too,
     * unlike an id past the limits.
     */
    private fun holdsNull(values: Collection<*>): Boolean = values.any { it == null }

    /** Whether [id] is blank, or a null the JVM let in ([holdsNull]). */
    private fun namesNothing(id: String?): Boolean = id.isNullOrBlank()

    private fun isTooLong(id: String): Boolean = id.length > ViewConfigs.MAX_ID_LENGTH

    /** The state as the event that sets it; a stored empty map remembers no tab, as null does. */
    private fun ViewPreferencesState.toSet() =
        ViewPreferencesSet(definitionId, appId, order, defaultInstanceId, autoRun, lastTabs?.ifEmpty { null })

    internal companion object {
        /**
         * The most ids the order holds, and the most boards a tab is remembered of: room for the 5000 views a host is
         * told it may list of one definition (`maxListedViews`), and for those it declares in code.
         */
        const val MAX_PREFERENCE_ENTRIES = 6000

        /**
         * The largest preferences, in UTF-8 bytes of their JSON: as [ViewConfigs.MAX_CONFIG_BYTES], below the 256 KB
         * request body WebFlux buffers by default.
         */
        const val MAX_PREFERENCES_BYTES = 240 * 1024
    }
}
