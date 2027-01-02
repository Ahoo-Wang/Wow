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

/** What a slice may accept in place of its concrete owner. */
interface SlicePort

/**
 * Constructs every slice of `Slices.kt` but [MappedSlice] and [UnrelatedConsumer], with itself and with a lock only it
 * owns.
 */
class SliceOwner : SlicePort {
    private val gateLock = Any()

    /** A collaborator, which constructs no slice. */
    class Tally

    /** Nested here, yet it holds no owner: it constructs [MappedSlice] with the one it is given. */
    class Mapper {
        fun map(owner: SliceOwner): MappedSlice = MappedSlice(owner)
    }

    val slices: List<Any> = listOf(
        FriendSlice(this),
        DefaultedFriendSlice(this),
        OverloadedSlice(this, name = "called"),
        BorrowedMonitorSlice(gateLock),
        PassedOnLockSlice(gateLock),
        CapturedMonitorSlice(gateLock),
        NestedReaderSlice(gateLock),
        ValidatedLockSlice(gateLock),
        localMonitorSlice(gateLock),
        OwnedMonitorSlice(gateLock),
        SharedHelperSlice(gateLock),
        NamedLockSlice(gateLock),
        PortSlice(this),
        GenericLockSlice(gateLock),
        CountedSlice(SliceCount(1)),
        TalliedSlice(Tally()),
        SameFileSlice(this),
    )

    /** Allowed, as [inlinedPort] and [sliceCount] are: what captures the owner is no slice of it. */
    val anonymousPort: SlicePort = object : SlicePort {
        override fun toString(): String = slices.toString()
    }

    /** Allowed itself, but what it constructs is a slice of the owner it holds. */
    val slicingPort: SlicePort = object : SlicePort {
        override fun toString(): String = CapturedOwnerSlice(this@SliceOwner).toString()
    }

    val inlinedPort: SlicePort = portShowing { slices }

    val sliceCount: () -> Int = { slices.size }
}

@JvmInline
value class SliceCount(val value: Int)

/** Allowed: a helper in its owner's own file. */
class SameFileSlice(val owner: SliceOwner)
