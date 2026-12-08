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

package me.ahoo.wow.test

import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.childFilters
import kotlin.reflect.KClass

/**
 * Every node of this filter tree in depth-first pre-order, starting with `this` and descending through
 * [childFilters] (`AndFilter`, `OrFilter`, `NorFilter`, and `ElementMatchFilter`).
 *
 * Production filter `toString()` output redacts literal values, so tests inspect filter structure through typed
 * traversal rather than string matching or manual casts of nested logical nodes.
 */
fun FilterExpression.flatten(): List<FilterExpression> = buildList {
    val stack = ArrayDeque<FilterExpression>()
    stack.addLast(this@flatten)
    while (stack.isNotEmpty()) {
        val current = stack.removeLast()
        add(current)
        val children = current.childFilters()
        for (i in children.lastIndex downTo 0) {
            stack.addLast(children[i])
        }
    }
}

/**
 * Every node of [type] in this filter tree, in depth-first pre-order, that matches [predicate].
 */
fun <T : FilterExpression> FilterExpression.findFilters(
    type: KClass<T>,
    predicate: (T) -> Boolean = { true },
): List<T> = flatten().mapNotNull { node ->
    if (type.isInstance(node)) {
        @Suppress("UNCHECKED_CAST")
        (node as T).takeIf(predicate)
    } else {
        null
    }
}

/**
 * Every [T] in this filter tree, in depth-first pre-order, that matches [predicate].
 */
inline fun <reified T : FilterExpression> FilterExpression.findFilters(
    noinline predicate: (T) -> Boolean = { true },
): List<T> = findFilters(T::class, predicate)

/**
 * Every [FieldPredicate] of [type] targeting [field] in this filter tree, in depth-first pre-order.
 */
fun <T : FieldPredicate> FilterExpression.findFilters(
    type: KClass<T>,
    field: QueryField<*>,
): List<T> = findFilters(type) { it.field == field }

/**
 * Every [T] targeting [field] in this filter tree, in depth-first pre-order.
 */
inline fun <reified T : FieldPredicate> FilterExpression.findFilters(
    field: QueryField<*>,
): List<T> = findFilters(T::class, field)

/**
 * The first node of [type] in this filter tree, in depth-first pre-order, that matches [predicate], or `null` when
 * none matches.
 */
fun <T : FilterExpression> FilterExpression.findFilter(
    type: KClass<T>,
    predicate: (T) -> Boolean = { true },
): T? = findFilters(type, predicate).firstOrNull()

/**
 * The first [T] in this filter tree, in depth-first pre-order, that matches [predicate], or `null` when none matches.
 */
inline fun <reified T : FilterExpression> FilterExpression.findFilter(
    noinline predicate: (T) -> Boolean = { true },
): T? = findFilter(T::class, predicate)

/**
 * The first [FieldPredicate] of [type] targeting [field] in this filter tree, in depth-first pre-order, or `null`
 * when none matches.
 */
fun <T : FieldPredicate> FilterExpression.findFilter(
    type: KClass<T>,
    field: QueryField<*>,
): T? = findFilters(type, field).firstOrNull()

/**
 * The first [T] targeting [field] in this filter tree, in depth-first pre-order, or `null` when none matches.
 */
inline fun <reified T : FieldPredicate> FilterExpression.findFilter(
    field: QueryField<*>,
): T? = findFilter(T::class, field)

/**
 * Asserts that this filter tree holds exactly one node of [type], runs [check] on it, and returns it.
 */
fun <T : FilterExpression> FilterExpression.expectFilter(
    type: KClass<T>,
    check: T.() -> Unit = {},
): T {
    val matches = findFilters(type)
    val filter = matches.singleOrNull() ?: throw AssertionError(
        if (matches.isEmpty()) {
            "Expected a ${type.simpleName} in $this, but none was found."
        } else {
            "Expected one ${type.simpleName} in $this, but found ${matches.size}: $matches."
        },
    )
    return filter.apply(check)
}

/**
 * Asserts that this filter tree holds exactly one [T], runs [check] on it, and returns it.
 */
inline fun <reified T : FilterExpression> FilterExpression.expectFilter(
    noinline check: T.() -> Unit = {},
): T = expectFilter(T::class, check)

/**
 * Asserts that this filter tree holds exactly one [FieldPredicate] of [type] targeting [field], runs [check] on it,
 * and returns it.
 */
fun <T : FieldPredicate> FilterExpression.expectFilter(
    type: KClass<T>,
    field: QueryField<*>,
    check: T.() -> Unit = {},
): T {
    val matches = findFilters(type, field)
    val filter = matches.singleOrNull() ?: throw AssertionError(
        if (matches.isEmpty()) {
            "Expected a ${type.simpleName} on field ${field.path} in $this, but none was found."
        } else {
            "Expected one ${type.simpleName} on field ${field.path} in $this, but found ${matches.size}: $matches."
        },
    )
    return filter.apply(check)
}

/**
 * Asserts that this filter tree holds exactly one [T] targeting [field], runs [check] on it, and returns it.
 */
inline fun <reified T : FieldPredicate> FilterExpression.expectFilter(
    field: QueryField<*>,
    noinline check: T.() -> Unit = {},
): T = expectFilter(T::class, field, check)
