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

package me.ahoo.wow.api.query.annotation

/**
 * Other logical paths a query may use for this field, typically its names before a rename.
 *
 * Each value is a full logical path of the query model, such as `state.oldName`. Filters, sorts, projections and
 * aggregations may use an alias (or a path below it); admission replaces it with the field's canonical path, so
 * results, sort uniqueness, protection and cursors are all decided by the canonical name, and the capability
 * descriptor lists the aliases under the canonical field.
 *
 * A field kept only for old callers is not marked so by Kotlin's deprecation annotation or by swagger's
 * `@Schema(deprecated = true)`: neither reaches the Manifest's schema, so neither shows in the query model. The
 * capability descriptor shows a field deprecated only when its schema says `"deprecated": true`, which a module writes
 * in a schema it declares in `wow { schemaOverrides }`.
 *
 * An alias names one field, and it belongs to the query model its path's root names: a `state` alias is the snapshot
 * model's (ignored by the `events` model, so a class shared by a state and its events can carry a `state.…` alias),
 * an `events` alias is the `events` model's (ignored by the snapshot model), and every other root is read by whichever
 * model holds its class. The build refuses, naming the places, an alias on a class its model holds at two places (two
 * properties of a state or of one event, or two events under different names), one below a map's values, and one that
 * is the path of a field of that model (another one's, its own, or a system field's such as `tenantId`). Every alias,
 * a command's too, must be a query path; nothing else is checked of a command's, which no query model holds and whose
 * mask reads no alias.
 *
 * An alias is a query's input alone. The stored snapshots, a query's answers and the published stream carry the
 * field's own name, so renaming a state field still breaks whoever reads that JSON, and the Manifest's compatibility
 * check reports the rename as breaking, alias or not. Raise `@AggregateRoot(stateRevision)` when renaming a state
 * field: without a new revision, stored snapshots keep the old name until their aggregates commit again or are loaded
 * past the cache, and admission maps the alias to the new path, so queries by either name miss unrewritten snapshots.
 *
 * ```kotlin
 * data class OrderState(
 *     @field:QueryAlias("state.customer")
 *     val buyer: Buyer,
 * )
 * ```
 */
@Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
annotation class QueryAlias(vararg val value: String)
