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

package me.ahoo.wow.manifest.tools.probe

import me.ahoo.wow.manifest.tools.model.WrittenHierarchies
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import java.lang.reflect.Modifier
import kotlin.reflect.full.primaryConstructor

/**
 * The classes of a state or an event the snapshot probes ([StateSnapshotProbe], [StateRoundTripProbe]) cannot round-trip an
 * instance of, and why: the build cannot make one, or Wow's JSON cannot write or read back the one it made. Where they
 * cannot, the checks that a snapshot holds a member's value go only as far as the build can tell without one, and
 * refuse nothing on a guess (#9838); the build is told so, one warning a class.
 */
internal object UnprobedClasses {
    /** Why the probes cannot round-trip an instance of [type], or none where they can. */
    fun reasonOf(type: JavaType): String? {
        val instance = StateSnapshotProbe.instantiate(type) ?: return unbuiltReason(type)
        val json = runProbe(StateJson.mapper::clearCaches) {
            StateJson.mapper.writerFor(type).writeValueAsString(instance)
        }.getOrElse { failure ->
            return if (failure is StackOverflowError) {
                "Wow's JSON overflowed the stack while writing the instance the build made of it"
            } else {
                "Wow's JSON could not write the instance the build made of it (${summary(failure)})"
            }
        }
        return runProbe(StateJson.mapper::clearCaches) {
            StateJson.mapper.readerFor(type).readValue<Any>(json)
        }.exceptionOrNull()?.let { failure ->
            if (failure is StackOverflowError) {
                "Wow's JSON overflowed the stack while reading back the instance it wrote of it"
            } else {
                "Wow's JSON could not read back the instance it wrote of it (${summary(failure)})"
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    internal fun <T> runProbe(onOverflow: () -> Unit, block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (failure: Exception) {
        Result.failure(failure)
    } catch (failure: NotImplementedError) {
        Result.failure(failure)
    } catch (failure: LinkageError) {
        Result.failure(failure)
    } catch (failure: StackOverflowError) {
        onOverflow()
        Result.failure(failure)
    }

    internal fun summary(failure: Throwable): String =
        "${failure.javaClass.simpleName}: ${failure.message.orEmpty().lineSequence().first()}"

    /** The warning of [type], which the probes could not round-trip for [reason]. */
    fun warning(type: JavaType, reason: String): String =
        "The build could not probe ${type.rawClass.name} by a snapshot round trip: $reason. The checks that a " +
            "snapshot or the event log holds each of its members' values (a member Jackson does not see, one @JsonInclude leaves out " +
            "for some values, one @JsonSetter(nulls) skips) went only as far as the build can tell without one."

    internal fun unbuiltReason(type: JavaType, seen: MutableSet<Class<*>> = HashSet()): String {
        val raw = type.rawClass
        return when {
            raw.isInterface -> subtypeReason(raw, seen) ?: "it is an interface"
            Modifier.isAbstract(raw.modifiers) -> subtypeReason(raw, seen) ?: "it is an abstract class"
            raw.isEnum -> "it has no constants"
            !raw.isAnnotationPresent(Metadata::class.java) ->
                "it has no constructor the build can call without arguments, and Wow's JSON reads none from {}"
            else -> unbuiltKotlinReason(type, raw)
        }
    }

    private fun subtypeReason(raw: Class<*>, seen: MutableSet<Class<*>>): String? {
        if (!seen.add(raw)) return null
        val hierarchies = WrittenHierarchies(
            StateJson.mapper._serializationContext(),
            StateJson.mapper._deserializationContext(),
        )
        val leaves = attempt { hierarchies.leavesOf(raw, null) }.orEmpty()
        val first = leaves.firstOrNull { it != raw && it !in seen } ?: return null
        val leafType = StateJson.mapper.constructType(first)
        return "none of its subtypes could be built (${first.name}: ${unbuiltReason(leafType, seen)})"
    }

    private fun unbuiltKotlinReason(type: JavaType, raw: Class<*>): String {
        val constructor = attempt { raw.kotlin.primaryConstructor }
            ?: return "it has no primary constructor, and Wow's JSON reads none from {}"
        val unsampled = constructor.parameters.firstOrNull { parameter ->
            !parameter.isOptional && !parameter.type.isMarkedNullable &&
                attempt { StateSnapshotProbe.sampleOf(parameter.type, type) } == null
        }
        return unsampled?.let { "its constructor's parameter ${it.name} (${it.type}) has no value the build can make" }
            ?: "its constructor fails on the values the build makes"
    }
}
