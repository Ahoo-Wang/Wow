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
     * are; the order and the remembered tabs hold at most [MAX_PREFERENCE_ENTRIES] each.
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
        return orderProblem(body.order)
            ?: body.defaultInstanceId?.let(::defaultInstanceIdProblem)
            ?: body.lastTabs?.let(::lastTabsProblem)
    }

    private fun orderProblem(order: List<String>): String? = when {
        order.size > MAX_PREFERENCE_ENTRIES ->
            "The preferences' order holds ${order.size} entries; the limit is $MAX_PREFERENCE_ENTRIES."

        order.any(String::isBlank) -> "The preferences' order must not hold a blank id."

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

        lastTabs.keys.any(String::isBlank) -> "The preferences' lastTabs must not hold a blank key."

        lastTabs.keys.any(::isTooLong) ->
            "The preferences' lastTabs holds a key longer than ${ViewConfigs.MAX_ID_LENGTH} characters."

        lastTabs.values.any(String::isBlank) -> "The preferences' lastTabs must not hold a blank value."

        lastTabs.values.any(::isTooLong) ->
            "The preferences' lastTabs holds a value longer than ${ViewConfigs.MAX_ID_LENGTH} characters."

        else -> null
    }

    private fun isTooLong(id: String): Boolean = id.length > ViewConfigs.MAX_ID_LENGTH

    /** The state as the event that sets it; a stored empty map remembers no tab, as null does. */
    private fun ViewPreferencesState.toSet() =
        ViewPreferencesSet(definitionId, appId, order, defaultInstanceId, autoRun, lastTabs?.ifEmpty { null })

    private companion object {
        /** The most ids the order holds, and the most boards a tab is remembered of. */
        const val MAX_PREFERENCE_ENTRIES = 1000
    }
}
