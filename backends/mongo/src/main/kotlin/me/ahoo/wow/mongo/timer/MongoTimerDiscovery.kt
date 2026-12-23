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

package me.ahoo.wow.mongo.timer

import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.MongoTimeouts
import me.ahoo.wow.mongo.mapNotNullClosing
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.PREFIX
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.REGISTRY
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.REGISTRY_ID
import org.bson.Document
import java.util.regex.Pattern

/**
 * Startup check for unrecorded timer collections of a context on MongoDB (#8748): finds every collection in the
 * database whose name matches [PREFIX] for the context and is not listed in [REGISTRY] (for any context), and refuses
 * startup naming them so timers are never silently dropped by `due` or `parked`.
 */
internal object MongoTimerDiscovery {
    private const val NAME = "name"

    fun checkUnregistered(database: MongoDatabase, registry: MongoCollection<Document>, context: String) {
        val prefix = Pattern.quote(MongoNames.scanPrefix(PREFIX, context))
        val candidates = MongoTimeouts.ddl(database).listCollectionNames()
            .filter(Filters.regex(NAME, "^$prefix"))
            .mapNotNullClosing { it.takeIf { name -> MongoNames.matchesContext(PREFIX, context, name) } }
            .sorted()
        if (candidates.isEmpty()) return
        val recorded = registry.find(Filters.`in`(REGISTRY_ID, candidates))
            .projection(Projections.include(REGISTRY_ID))
            .map { it.getString(REGISTRY_ID) }
            .into(HashSet())
        val missing = candidates.filter { it !in recorded }
        check(missing.isEmpty()) {
            "The timer store of $context found timer collection(s) not listed in $REGISTRY: " +
                "${missing.joinToString(", ")}. Their timers would not be read as due or parked. Restore a complete " +
                "backup, which holds $REGISTRY with its collections, or drop unused collection(s)."
        }
    }
}
