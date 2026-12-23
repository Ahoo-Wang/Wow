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

package me.ahoo.wow.migrate

/**
 * Where the history of a 9.x instance of [streams] streams breaks: at [stream], whose version is [found], as JSON
 * writes it (null for none). [missing] is the lowest version from 1 that no stream holds; null when [stream]'s is held
 * by another as well.
 */
internal data class NineXBreak(val streams: Long, val stream: String, val found: String, val missing: Long?)

/**
 * The history of one 9.x instance, whose streams are [add]ed in the order a store sorts their versions, any that is no
 * number before or after the others: whole when they are every version from 1 to their last, each held once.
 */
internal class NineXHistory {
    private var missing = 1L
    private var unreadable: NineXBreak? = null
    private var misplaced: NineXBreak? = null

    /** Adds [stream], whose version is [version], null when it is no whole number, and which JSON writes as [found]. */
    fun add(stream: String, version: Long?, found: String) {
        when {
            version == null -> unreadable = unreadable ?: NineXBreak(0, stream, found, missing)
            version == missing -> missing++
            misplaced == null -> misplaced = NineXBreak(0, stream, found, missing.takeIf { version !in 1..<missing })
        }
    }

    /**
     * Where this history of [streams] streams breaks; null when it is whole. A stream whose version is no whole number
     * comes first: it may be the one that seems to be missing.
     */
    fun breakOf(streams: Long): NineXBreak? =
        unreadable?.copy(streams = streams, missing = missing)
            ?: misplaced?.let { it.copy(streams = streams, missing = it.missing?.let { missing }) }
}
