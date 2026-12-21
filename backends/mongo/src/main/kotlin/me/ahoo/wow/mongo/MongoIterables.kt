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

package me.ahoo.wow.mongo

import com.mongodb.client.MongoIterable

/**
 * Walks a [MongoIterable] inside `iterator().use { ... }` so the driver's [com.mongodb.client.MongoCursor] and its
 * implicit server session are always closed even when the per-document callback throws or exits early.
 */
internal fun <T, R> MongoIterable<T>.mapClosing(transform: (T) -> R): List<R> = iterator().use { cursor ->
    val results = ArrayList<R>()
    while (cursor.hasNext()) {
        results += transform(cursor.next())
    }
    results
}

internal fun <T, R : Any> MongoIterable<T>.mapNotNullClosing(transform: (T) -> R?): List<R> =
    iterator().use { cursor ->
        val results = ArrayList<R>()
        while (cursor.hasNext()) {
            transform(cursor.next())?.let { results += it }
        }
        results
    }

internal fun <T> MongoIterable<T>.forEachClosing(action: (T) -> Unit) {
    iterator().use { cursor ->
        while (cursor.hasNext()) {
            action(cursor.next())
        }
    }
}

internal fun <T> MongoIterable<T>.anyClosing(predicate: (T) -> Boolean): Boolean = iterator().use { cursor ->
    while (cursor.hasNext()) {
        if (predicate(cursor.next())) return true
    }
    false
}

internal fun MongoIterable<*>.hasMoreThan(limit: Int): Boolean = iterator().use { cursor ->
    var seen = 0
    while (cursor.hasNext()) {
        cursor.next()
        if (++seen > limit) return true
    }
    false
}
