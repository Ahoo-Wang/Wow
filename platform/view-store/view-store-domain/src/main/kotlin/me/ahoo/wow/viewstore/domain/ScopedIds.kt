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

package me.ahoo.wow.viewstore.domain

import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.reject
import java.security.MessageDigest
import java.util.HexFormat

/**
 * The ids the view store derives from what an aggregate is for, so a route finds the aggregate without a lookup:
 * the same parts always give the same id. They are derived exactly as the 9.x view store derived them
 * (`ViewPreferencesIds`, `DatasetWordingIds`): the tenant first, then the parts, joined by NUL, the first 32 hex
 * digits of their SHA-256. So the preferences and the wordings `migrate-data` imports from 9.x keep their ids, and a
 * route finds them after the cut-over (found by the 8c.1 rehearsal). The tenant is redundant in 10.x,
 * whose ids are unique per tenant, and no part names the aggregate type, since each type has its own
 * streams; both stay for this compatibility.
 *
 * Preferences and a wording are one per space (#8976): the caller's space joins the parts last, and only when its
 * scope names one, so an id derived without a space is the one `main` and the 9.x view store derived. The view store's
 * access policies keep a caller to the streams of its exact space, or of none when it names none, so each caller sees
 * one stream of a definition or a dataset. As the parts are joined by NUL, a part a request gives (a definition id, a
 * dataset) holding a control character is refused ([partProblem]): one holding NUL would derive a spaced id.
 */
object ScopedIds {
    private const val SEPARATOR = '\u0000'
    private const val ID_LENGTH = 32

    /**
     * The id of [ownerId]'s preferences for [definitionId] in [appId], in [tenantId], in [spaceId] when the caller's
     * scope names one; an owner-less caller's are its tenant's.
     */
    fun preferences(
        tenantId: String,
        ownerId: String?,
        appId: String,
        definitionId: String,
        spaceId: String? = null,
    ): String = of(listOf(tenantId, ownerId.orEmpty(), appId, definitionId), spaceId)

    /**
     * The id of the wording over [dataset] in [appId], in [tenantId], in [spaceId] when the caller's scope names one.
     */
    fun wording(tenantId: String, appId: String, dataset: String, spaceId: String? = null): String =
        of(listOf(tenantId, appId, dataset), spaceId)

    /**
     * Why [value], the [name] a request gives and an id is derived from, is no part of one, or null: it holds a control
     * character. The parts are joined by NUL, so a value holding one could derive the id of another caller's stream,
     * that of a caller in a space.
     */
    fun partProblem(name: String, value: String): String? = if (value.any(Char::isISOControl)) {
        "The $name holds a control character (\\u0000 to \\u001f, \\u007f to \\u009f): the view store derives the " +
            "id it is kept under from it, joined to the other parts by \\u0000."
    } else {
        null
    }

    /**
     * Refuses [command] when it is not sent to [derived], the id its aggregate is kept under. Only the view store's own
     * port derives that id (the server's `PreferencesTarget` and the wording's), from the caller its authorizer admits.
     * A command on the command topic does not pass that port, and is refused here rather than creating an aggregate
     * that no read by the derived id finds.
     */
    fun rejectUnderived(command: Command<*>, derived: String) {
        if (command.ref.id != derived) {
            reject(
                ViewStoreRejections.INVALID,
                "${command.body.javaClass.simpleName} is kept under the id the view store derives, $derived, not " +
                    "${command.ref.id}: only a request to the view store's own port, which derives that id for the " +
                    "caller it admits, writes it; a command on the command topic does not.",
            )
        }
    }

    private fun of(parts: List<String>, spaceId: String?): String {
        val source = (parts + listOfNotNull(spaceId)).joinToString(SEPARATOR.toString())
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        return HexFormat.of().formatHex(digest).take(ID_LENGTH)
    }
}
