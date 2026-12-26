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

package me.ahoo.wow.api.aggregate

/**
 * Who an aggregate belongs to besides its tenant, as `@AggregateRoot(ownership)` declares it.
 *
 * Every aggregate belongs to its tenant. Callers come at two levels: an owner-level caller (its scope has an owner)
 * reads and writes only its own aggregates; a tenant-level caller, one its resolver states to be so
 * ([me.ahoo.wow.api.caller.Caller.tenantLevel]), reads and writes every aggregate of its tenant, each action protected by
 * action-level authorization. A caller with neither an owner nor that statement reads and writes the aggregates that
 * record no owner ([me.ahoo.wow.api.access.ScopeAccess]).
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class Ownership {
    /**
     * The aggregate belongs to the owner of the command that creates it, when that command has one: an owner-level
     * caller reads and writes it only when it is theirs. The default, such as an order or a basket.
     */
    OWNER,

    /**
     * The aggregate belongs to its tenant alone, such as a product every shopper reads: its owner is never recorded,
     * a read is not restricted by the caller's owner, and a write is not checked against it. Its writes are protected
     * by action-level authorization (CoSec). A space still applies.
     */
    TENANT,
    ;

    /**
     * The part of [scope] this ownership keeps: all of it for [OWNER], its space alone for [TENANT]. It is what an
     * aggregate created in [scope] records. What a caller in [scope] reaches is the default rule's to say
     * ([me.ahoo.wow.api.access.ScopeAccess]): the owner missing here for [TENANT] is not a caller without one.
     */
    fun scopeOf(scope: Scope): Scope = when {
        this == TENANT && scope.ownerId != null -> scope.copy(ownerId = null)
        else -> scope
    }
}
