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

package me.ahoo.wow.architecture.fixture

/** A type the fixture dump leaves out, as one an `@InternalWowApi` mark leaves out of a real dump. */
class Hidden

/** A type the fixture dump lists. */
class Shown

/** Members whose JVM signatures erase the type they name: a suspend function's result, a generic argument. */
class Exposed {
    suspend fun hiddenLater(): Hidden = Hidden()

    fun hiddenList(): List<Hidden> = emptyList()

    fun shownList(): List<Shown> = emptyList()

    fun hiddenButUnlisted(): Map<String, Hidden> = emptyMap()
}

@Retention(AnnotationRetention.BINARY)
annotation class FixtureSpi

@Retention(AnnotationRetention.BINARY)
annotation class FixtureExperimental

@FixtureSpi
interface SpiPort {
    class Nested {
        fun back(): SpiPort = throw UnsupportedOperationException()
    }
}

class StableExposingSpi(val ctorArg: SpiPort) : SpiPort {
    suspend fun suspendSpi(): SpiPort = ctorArg

    fun genericSpi(): List<SpiPort.Nested> = emptyList()

    fun <T : SpiPort> bounded(value: T): T = value

    @FixtureSpi
    fun markedMethod(): SpiPort = ctorArg

    @FixtureExperimental
    fun experimentalMethod(): SpiPort = ctorArg

    @property:FixtureSpi
    val markedProp: SpiPort
        get() = ctorArg

    @get:FixtureSpi
    val getterMarkedProp: SpiPort
        get() = ctorArg

    @field:FixtureSpi
    val leakedFieldProp: SpiPort = ctorArg

    @set:FixtureSpi
    var leakedSetterProp: SpiPort = ctorArg

    val unmarkedProp: SpiPort
        get() = ctorArg
}

class CompanionOwner(val id: Int = 0) {
    companion object {
        @JvmField
        val UNMARKED_FIELD: List<SpiPort> = emptyList()

        @FixtureSpi
        @JvmField
        val MARKED_FIELD: List<SpiPort> = emptyList()

        @JvmField
        val HIDDEN_FIELD: List<Hidden> = emptyList()

        fun companionSpi(): SpiPort = throw UnsupportedOperationException()
    }
}

fun topLevelSpi(): SpiPort = throw UnsupportedOperationException()

fun SpiPort.extReceiver(): Int = hashCode()

fun topLevelOverload(): Int = System.identityHashCode(Unit)

@FixtureSpi
fun topLevelOverload(port: SpiPort): Int = port.hashCode()

fun topLevelMixed(): Int = System.identityHashCode(Unit)

fun topLevelMixed(port: SpiPort): Int = port.hashCode()

@FixtureExperimental
class ExperimentalHolder {
    fun usesSpi(): SpiPort = throw UnsupportedOperationException()

    fun usesTrial(): TrialPort = throw UnsupportedOperationException()
}

@FixtureSpi
class SpiHolder {
    fun usesTrial(): TrialPort = throw UnsupportedOperationException()
}

@FixtureExperimental
interface TrialPort {
    class Nested {
        fun back(): TrialPort = throw UnsupportedOperationException()
    }
}

class StableExposingTrial(val ctorArg: TrialPort) : TrialPort {
    suspend fun suspendTrial(): TrialPort = ctorArg

    fun genericTrial(): List<TrialPort.Nested> = emptyList()

    fun <T : TrialPort> bounded(value: T): T = value

    @FixtureExperimental
    fun markedMethod(): TrialPort = ctorArg

    @FixtureSpi
    fun spiMethod(): TrialPort = ctorArg

    @property:FixtureExperimental
    val markedProp: TrialPort
        get() = ctorArg

    val unmarkedProp: TrialPort
        get() = ctorArg
}

class TrialCompanionOwner(val id: Int = 0) {
    companion object {
        @JvmField
        val UNMARKED_FIELD: List<TrialPort> = emptyList()

        @FixtureExperimental
        @JvmField
        val MARKED_FIELD: List<TrialPort> = emptyList()

        fun companionTrial(): TrialPort = throw UnsupportedOperationException()
    }
}

fun topLevelTrial(): TrialPort = throw UnsupportedOperationException()

fun TrialPort.trialReceiver(): Int = hashCode()

@FixtureExperimental
fun topLevelMarkedTrial(): TrialPort = throw UnsupportedOperationException()
