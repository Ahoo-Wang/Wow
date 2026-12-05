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

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** Its arguments grow through its supertype, which holds it back under the supertype's argument. */
class GtThroughSuper<T> : GtSuper<List<T>>()

open class GtSuper<T> {
    val back: GtThroughSuper<T>? = null
}

/** Its arguments grow through its constructor's parameter only, which Jackson's reader reads. */
class GtThroughCreator<T>(@Suppress("UNUSED_PARAMETER") next: GtThroughCreator<List<T>>?)

/** Its arguments grow through a method a Jackson annotation marks, not a getter by name. */
class GtThroughAnnotated<T> {
    // Its declared type is the row; a field would hold the same type where the analysis reads it anyway.
    @Suppress("FunctionOnlyReturningConstant")
    @JsonProperty("next")
    fun following(): GtThroughAnnotated<Set<T>>? = null
}

/** Its arguments grow through a wildcard's bound. */
class GtThroughWildcard<T>(val next: List<GtThroughWildcard<out List<T>>>)

/** Its arguments grow through an array, held in an array: an array of its arguments at each level. */
class GtThroughArray<T>(val next: Array<GtThroughArray<Array<T>>>?)

/** Its arguments grow on a cycle through two other classes: the class that wraps them is the first, not the last. */
class GtCycleA<T>(val b: GtCycleB<List<T>>?)

class GtCycleB<T>(val c: GtCycleC<T>?)

class GtCycleC<T>(val a: GtCycleA<T>?)

/** A tree of nodes: recursive, its arguments none. */
class GtTree(val children: List<GtTree>)

/** Its arguments swap at each level, and come back. */
class GtSwap<A, B>(val next: GtSwap<B, A>?)

/** Its argument is fixed below the first level. */
class GtFixed<T>(val inner: GtFixed<List<String>>?)

/** A tree keyed by its own key type, its values its own type. */
class GtMapTree<K, V>(val children: Map<K, GtMapTree<K, V>>, val value: V?)

/** A recursive type read through a wildcard of its own argument. */
class GtOutTree<T>(val children: List<GtOutTree<out T>>)

/** Its own arguments grow only in a method Jackson does not read. */
class GtUnread<T>(val value: T?) {
    fun nested(): GtUnread<List<T>> = GtUnread(null)
}

/** Its own arguments grow only below a wildcard's lower bound, which Jackson reads as `Object`. */
class GtThroughLowerBound<T>(val sink: MutableList<in GtThroughLowerBound<List<T>>>)

/** Its own arguments grow through an `is…` method that returns no boolean, which Wow's JSON reads as a getter. */
class GtThroughIsMethod<T>(val value: T?) {
    fun isDeeper(): GtThroughIsMethod<List<T>>? = GtThroughIsMethod(null)
}

/**
 * Which classes grow is told from their declarations alone ([GrowingTypes]): a cycle of type parameters along which an
 * argument is wrapped, through the class itself, another class or a supertype. A recursive type whose arguments stay,
 * swap or are fixed does not grow, nor does a class that only holds one that does, nor one whose arguments grow only
 * in a member Jackson does not read (a private field, an ignored getter, a method of no getter's name, a lower bound).
 */
class GrowingTypesTest {
    @ParameterizedTest
    @MethodSource("rows")
    fun `a class grows where a cycle of its declarations wraps an argument`(type: Class<*>, grows: Boolean) {
        GrowingTypes().isGrowing(type).assert().describedAs(type.name).isEqualTo(grows)
    }

    @Test
    fun `a class judged after another that reaches it gets the same answer`() {
        val types = GrowingTypes()
        types.isGrowing(WoDeepHolder::class.java).assert().isFalse()
        types.isGrowing(WoDeep::class.java).assert().isTrue()
        types.isGrowing(WoGrowsB::class.java).assert().isTrue()
        types.isGrowing(WoGrowsA::class.java).assert().isTrue()
    }

    companion object {
        @JvmStatic
        fun rows(): List<Arguments> = listOf(
            WmDeep::class.java to true,
            WoDeep::class.java to true,
            WoGrowsA::class.java to true,
            WoGrowsB::class.java to true,
            GtThroughSuper::class.java to true,
            GtSuper::class.java to true,
            GtThroughCreator::class.java to true,
            GtThroughAnnotated::class.java to true,
            GtThroughWildcard::class.java to true,
            GtThroughArray::class.java to true,
            // On the cycle, though the argument it passes on is its own as it is.
            GtCycleC::class.java to true,
            WoNode::class.java to false,
            GtTree::class.java to false,
            GtSwap::class.java to false,
            GtFixed::class.java to false,
            GtMapTree::class.java to false,
            GtOutTree::class.java to false,
            GtThroughIsMethod::class.java to true,
            GtUnread::class.java to false,
            GtThroughLowerBound::class.java to false,
            UrPrivatelyGrowing::class.java to false,
            UrIgnoredDeeper::class.java to false,
            WoDeepHolder::class.java to false,
            WoWrittenAsDeep::class.java to false,
            WmChain::class.java to false,
        ).map { (type, grows) -> Arguments.of(type, grows) }
    }
}
