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

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.wow.api.read.DatasetName

/**
 * What [DatasetCatalogSubscriber] made of the catalog's publications, by dataset. Its syncs alone change it; [refused] is
 * read from other threads too.
 */
internal class CatalogOutcomes {
    private val appliedByName = linkedMapOf<DatasetName, Publication>()
    private val withheldByName = HashMap<DatasetName, String>()
    private val unreadableNames = HashSet<DatasetName>()
    private val refusedByName = linkedMapOf<DatasetName, String>()

    /** The publications applied, served or withheld: what an LKG snapshot saves. */
    val applied: Map<DatasetName, Publication> get() = appliedByName

    /** The names served unavailable, or not at all, for a publication this node could not read (#10158): none applied. */
    val unreadable: Set<DatasetName> get() = unreadableNames

    /** Why each dataset is refused whose publication, or whose withdrawal, this node did not follow. */
    @Volatile
    var refused: Map<DatasetName, String> = emptyMap()
        private set

    /** Whether the LKG snapshot misses what was applied last: written again at the next sync. */
    var unsaved: Boolean = false

    /** [publication] is applied, and its dataset served. */
    fun serve(name: DatasetName, publication: Publication) {
        appliedByName[name] = publication
        withheldByName.remove(name)
        unreadableNames.remove(name)
        accept(name)
    }

    /** [publication] is applied, and its dataset withheld for as long as it is, for what [refused] says of it now. */
    fun withhold(name: DatasetName, publication: Publication) {
        appliedByName[name] = publication
        withheldByName[name] = refusedByName.getValue(name)
        unreadableNames.remove(name)
        unsaved = true
    }

    /** Why the publication applied of [name] is withheld; null when it is served. */
    fun withheldFor(name: DatasetName): String? = withheldByName[name]

    /** The publication of [name] could not be read. */
    fun withholdUnread(name: DatasetName) {
        forget(name)
        unreadableNames.add(name)
    }

    /** Takes [name] for neither applied nor unreadable. */
    fun forget(name: DatasetName) {
        if (appliedByName.remove(name) != null) unsaved = true
        withheldByName.remove(name)
        unreadableNames.remove(name)
    }

    /** Lists [name] among the [refused] for [reason]; whether it was not already. */
    fun refuse(name: DatasetName, reason: String): Boolean {
        if (refusedByName.put(name, reason) == reason) return false
        publishRefused()
        return true
    }

    /** Lists [name] among the [refused] no more. */
    fun accept(name: DatasetName) {
        if (refusedByName.remove(name) != null) publishRefused()
    }

    /** Lists none but [names] among the [refused]. */
    fun retainRefused(names: Set<DatasetName>) {
        if (refusedByName.keys.retainAll(names)) publishRefused()
    }

    private fun publishRefused() {
        refused = LinkedHashMap(refusedByName)
    }
}
