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

import java.util.Objects

/** Refused: its concrete owner constructs it with itself. */
class FriendSlice(val owner: SliceOwner)

/** Refused: as [FriendSlice], though its owner calls the synthetic constructor that fills the default in. */
class DefaultedFriendSlice(val owner: SliceOwner, val limit: Int = 1)

/** Refused for the constructor its owner calls, and not for the one that only begins with the same parameters. */
class OverloadedSlice(val owner: SliceOwner, val limit: Int = 1, val name: String = "") {
    constructor(owner: SliceOwner, limit: Int) : this(owner, limit, "overloaded")
}

/** Refused: an anonymous object of its owner constructs it with the owner it holds. */
class CapturedOwnerSlice(val owner: SliceOwner)

/** Refused: it locks on what another class owns, whatever it calls it. */
class BorrowedMonitorSlice(private val guard: Any) {
    private var reads = 0

    fun read(): Int = synchronized(guard) { ++reads }
}

/** Refused: it passes the monitor on to a class that locks on it, and keeps it in no field. */
class PassedOnLockSlice(guard: Any) {
    val inner: BorrowedMonitorSlice = BorrowedMonitorSlice(guard)
}

/** Refused: it locks in a lambda that captures the monitor. */
class CapturedMonitorSlice(guard: Any) {
    private var reads = 0

    val read: () -> Int = { synchronized(guard) { ++reads } }
}

/** Refused: a class inside it locks, through the accessor of the private field. */
class NestedReaderSlice(private val guard: Any) {
    private var reads = 0

    inner class Reader {
        fun read(): Int = synchronized(guard) { ++reads }
    }
}

/** Refused: it locks on what it borrows, which a method of another library hands back to it. */
class ValidatedLockSlice(guard: Any) {
    private val guard = Objects.requireNonNull(guard)
    private var reads = 0

    fun read(): Int = synchronized(guard) { ++reads }
}

/** Refused: a class declared in a function borrows a monitor as any other does. */
fun localMonitorSlice(external: Any): Any {
    class LocalMonitorSlice(private val guard: Any) {
        private var reads = 0

        fun read(): Int = synchronized(guard) { ++reads }
    }
    return LocalMonitorSlice(external)
}

/** Allowed: it locks on a monitor of its own; what it accepts is data. */
class OwnedMonitorSlice(val payload: Any) {
    private val lock = Any()

    fun read(): Any = synchronized(lock) { payload }
}

/** Allowed: the payload it shows and the lock of its own come from one helper. */
class SharedHelperSlice(payload: Any?) {
    val payload: Any = orNew(payload)
    private val lock = orNew(null)

    fun read(): Any = synchronized(lock) { payload }

    private fun orNew(value: Any?): Any = value ?: Any()
}

/** Allowed: a name makes no monitor, and the class shows what it accepts. */
class NamedLockSlice(val lock: Any)

/** Allowed: an interface is a port, not a concrete owner. */
class PortSlice(val port: SlicePort)

/** Allowed: a type parameter erased to `Object`. */
class GenericLockSlice<T>(val lock: T)

/** Allowed: a value class of the owner's file is a value, not an owner. */
class CountedSlice(val count: SliceCount?)

/** Allowed: [SliceOwner] constructs it, and not the tally, which only stands in the owner's file. */
class TalliedSlice(val tally: SliceOwner.Tally)

/** Allowed: [SliceOwner.Mapper], which holds no owner, constructs it with the one it is given. */
class MappedSlice(val owner: SliceOwner)

/** Allowed: nothing of the owner's file constructs it. */
class UnrelatedConsumer(val owner: SliceOwner)

/** Allowed: the caller gets a copy of the object's class, which accepts what [shown] captures and names this file. */
inline fun portShowing(crossinline shown: () -> Any): SlicePort = object : SlicePort {
    override fun toString(): String = shown().toString()
}
