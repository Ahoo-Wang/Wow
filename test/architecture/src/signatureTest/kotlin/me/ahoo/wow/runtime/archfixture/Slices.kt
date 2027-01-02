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

package me.ahoo.wow.runtime.archfixture

/** Refused: its concrete owner constructs it with itself. */
class FriendSlice(val owner: SliceOwner)

/** Refused: as [FriendSlice], though its owner calls the synthetic constructor that fills the default in. */
class DefaultedFriendSlice(val owner: SliceOwner, val limit: Int = 1)

/** Refused: it holds a lock another class owns. */
class BorrowedMonitorSlice(val monitor: Any)

/** Refused: it accepts a lock another class owns, and no field of it is named after one. */
class PassedOnLockSlice(lock: Any) {
    val held: List<Any> = listOf(lock)
}

/** Allowed: an interface is a port, not a concrete owner. */
class PortSlice(val port: SlicePort)

/** Allowed: a type parameter erased to `Object`. */
class GenericLockSlice<T>(val lock: T)

/** Allowed: a value class of the owner's file is a value, not an owner. */
class CountedSlice(val count: SliceCount?)

/** Allowed: nothing of the owner's file constructs it. */
class UnrelatedConsumer(val owner: SliceOwner)

/** Allowed: the caller gets a copy of the object's class, which accepts what [shown] captures and names this file. */
inline fun portShowing(crossinline shown: () -> Any): SlicePort = object : SlicePort {
    override fun toString(): String = shown().toString()
}
