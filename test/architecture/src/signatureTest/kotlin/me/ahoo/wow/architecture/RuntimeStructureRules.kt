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

package me.ahoo.wow.architecture

import com.tngtech.archunit.ArchConfiguration
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchCondition
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.ConditionEvents
import com.tngtech.archunit.lang.SimpleConditionEvent
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import com.tngtech.archunit.library.dependencies.Slice
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition
import com.tngtech.archunit.library.freeze.FreezingArchRule
import java.io.File

/**
 * ArchUnit structural rules for `core/runtime`, frozen with ArchUnit's [FreezingArchRule].
 */
object RuntimeStructureRules {
    private const val RUNTIME = "me.ahoo.wow.runtime"

    fun importRuntimeClasses(repositoryRoot: File): JavaClasses {
        val (kotlin, java) = listOf("kotlin", "java").map {
            File(repositoryRoot, "core/runtime/build/classes/$it/main")
        }
        check(kotlin.isDirectory) { "$kotlin does not exist: run ./gradlew :runtime:compileKotlin first." }
        return ClassFileImporter().importPaths(listOf(kotlin, java).filter { it.isDirectory }.map { it.toPath() })
    }

    fun packageCyclesRule(pattern: String = "$RUNTIME.(*).."): ArchRule =
        SlicesRuleDefinition.slices()
            .matching(pattern)
            .should(noCyclicSliceDependencies())
            .`as`("PACKAGE_CYCLES: runtime top-level feature packages must be free of dependency cycles")

    fun nodeIsCompositionRootRule(): ArchRule =
        classes()
            .that().resideInAPackage("$RUNTIME..")
            .and().resideOutsideOfPackage("$RUNTIME.node..")
            .should(noDependencyOnNode())
            .`as`("NODE_IS_COMPOSITION_ROOT: runtime packages outside node must not depend on $RUNTIME.node..")

    fun admissionDoesNotReferenceScheduleJobsRule(): ArchRule =
        noClasses()
            .that().resideInAPackage("$RUNTIME.admission..")
            .should().dependOnClassesThat().haveNameMatching(".*\\.(ScheduleJobs|ShardedJobs|ScheduleJobModel)(\\$.*)?")
            .`as`("ADMISSION_NO_SCHEDULE_JOBS: $RUNTIME.admission.. must not reference ScheduleJobs or ShardedJobs")

    fun frozenRules(): List<ArchRule> = listOf(packageCyclesRule(), nodeIsCompositionRootRule())

    private fun noCyclicSliceDependencies(): ArchCondition<Slice> =
        object : ArchCondition<Slice>("have no dependency that is part of a cycle") {
            private var targetsBySlice: Map<Slice, Set<Slice>> = emptyMap()

            override fun init(allObjectsToTest: Collection<Slice>) {
                val ownerOf = allObjectsToTest.flatMap { slice -> slice.map { it to slice } }.toMap()
                targetsBySlice = allObjectsToTest.associateWith { slice ->
                    slice.dependenciesFromSelf.mapNotNull { ownerOf[it.targetClass] }.filter { it != slice }.toSet()
                }
            }

            override fun check(item: Slice, events: ConditionEvents) {
                targetsBySlice.getValue(item)
                    .filter { target -> reaches(target, item) }
                    .sortedBy { it.description }
                    .forEach { target ->
                        val edge = "${item.description} -> ${target.description}"
                        events.add(SimpleConditionEvent.violated(item, "$edge participates in a package cycle"))
                    }
            }

            private fun reaches(from: Slice, to: Slice): Boolean {
                val seen = mutableSetOf(from)
                val pending = ArrayDeque(seen)
                while (pending.isNotEmpty()) {
                    val slice = pending.removeFirst()
                    if (slice == to) return true
                    targetsBySlice.getValue(slice).filterTo(pending) { seen.add(it) }
                }
                return false
            }
        }

    private fun noDependencyOnNode(): ArchCondition<JavaClass> =
        object : ArchCondition<JavaClass>("not depend on $RUNTIME.node..") {
            private val emitted = mutableSetOf<String>()

            override fun init(allObjectsToTest: Collection<JavaClass>) {
                emitted.clear()
            }

            override fun check(item: JavaClass, events: ConditionEvents) {
                val origin = item.name.substringBefore('$')
                item.directDependenciesFromSelf
                    .map { it.targetClass }
                    .filter { it.packageName == "$RUNTIME.node" || it.packageName.startsWith("$RUNTIME.node.") }
                    .map { it.name.substringBefore('$') }
                    .distinct()
                    .sorted()
                    .forEach { target ->
                        val message = "$origin -> $target depends on $RUNTIME.node.."
                        if (emitted.add(message)) events.add(SimpleConditionEvent.violated(item, message))
                    }
            }
        }
}

/** `:architecture:freezeRuntimeStructure`: removes resolved violations from the ArchUnit store. */
fun main(args: Array<String>) {
    ArchConfiguration.get().setProperty("freeze.store.default.allowStoreUpdate", "true")
    val classes = RuntimeStructureRules.importRuntimeClasses(File(args.single()))
    RuntimeStructureRules.frozenRules().forEach { FreezingArchRule.freeze(it).check(classes) }
}
