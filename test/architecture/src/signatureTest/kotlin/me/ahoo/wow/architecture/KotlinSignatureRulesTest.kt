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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class KotlinSignatureRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })
            .canonicalFile

    @Test
    fun `the public API should name no type that is not public itself, in Kotlin's signatures either`() {
        KotlinSignatureRules.closureViolations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `stable public declarations should expose no @WowSpi type`() {
        KotlinSignatureRules.stableSpiExposures(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `stable public declarations should expose no @ExperimentalWowApi type`() {
        KotlinSignatureRules.stableExperimentalExposures(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `the SPI exposure rule should catch supertypes, constructors, generics, suspend returns, and properties`(
        @TempDir root: File,
    ) {
        val dump = writeFixtureDump(
            root,
            """
            public abstract interface class $FIXTURE/SpiPort {
            }

            public final class $FIXTURE/SpiPort${'$'}Nested {
                public fun <init> ()V
                public final fun back ()L$FIXTURE/SpiPort;
            }

            public final class $FIXTURE/StableExposingSpi : $FIXTURE/SpiPort {
                public fun <init> (L$FIXTURE/SpiPort;)V
                public final fun bounded (L$FIXTURE/SpiPort;)L$FIXTURE/SpiPort;
                public final fun experimentalMethod ()L$FIXTURE/SpiPort;
                public final fun getCtorArg ()L$FIXTURE/SpiPort;
                public final fun getGetterMarkedProp ()L$FIXTURE/SpiPort;
                public final fun getLeakedFieldProp ()L$FIXTURE/SpiPort;
                public final fun getLeakedSetterProp ()L$FIXTURE/SpiPort;
                public final fun setLeakedSetterProp (L$FIXTURE/SpiPort;)V
                public final fun getMarkedProp ()L$FIXTURE/SpiPort;
                public final fun getUnmarkedProp ()L$FIXTURE/SpiPort;
                public final fun genericSpi ()Ljava/util/List;
                public final fun markedMethod ()L$FIXTURE/SpiPort;
                public final fun suspendSpi (Lkotlin/coroutines/Continuation;)Ljava/lang/Object;
            }

            public final class $FIXTURE/ExperimentalHolder {
                public fun <init> ()V
                public final fun usesSpi ()L$FIXTURE/SpiPort;
            }

            public final class $FIXTURE/Missing {
            }
            """.trimIndent(),
        )
        KotlinSignatureRules.stableSpiExposures(root, emptyMap(), fixtureBytes, FIXTURE_SPI, FIXTURE_EXP).assert()
            .containsExactlyInAnyOrder(
                "$dump: $FIXTURE/Missing: no compiled class; build the module first",
                "$dump: $FIXTURE/StableExposingSpi.<class>: $FIXTURE/SpiPort",
                "$dump: $FIXTURE/StableExposingSpi.<init>(L$FIXTURE/SpiPort;)V: $FIXTURE/SpiPort",
                "$dump: $FIXTURE/StableExposingSpi.bounded: $FIXTURE/SpiPort",
                "$dump: $FIXTURE/StableExposingSpi.ctorArg: $FIXTURE/SpiPort",
                "$dump: $FIXTURE/StableExposingSpi.leakedFieldProp: $FIXTURE/SpiPort",
                "$dump: $FIXTURE/StableExposingSpi.leakedSetterProp: $FIXTURE/SpiPort",
                "$dump: $FIXTURE/StableExposingSpi.unmarkedProp: $FIXTURE/SpiPort",
                "$dump: $FIXTURE/StableExposingSpi.genericSpi: $FIXTURE/SpiPort${'$'}Nested",
                "$dump: $FIXTURE/StableExposingSpi.suspendSpi: $FIXTURE/SpiPort",
            )
        val allowed = mapOf(
            "$FIXTURE/StableExposingSpi.<class>: $FIXTURE/SpiPort" to "allowed supertype",
            "$FIXTURE/StableExposingSpi.gone: $FIXTURE/SpiPort" to "stale",
        )
        KotlinSignatureRules.stableSpiExposures(root, allowed, fixtureBytes, FIXTURE_SPI, FIXTURE_EXP).assert()
            .contains("stale entry: $FIXTURE/StableExposingSpi.gone: $FIXTURE/SpiPort")
            .noneMatch { "<class>" in it }
    }

    @Test
    fun `the SPI exposure rule should catch companion JvmFields, companion members, and file facades`(
        @TempDir root: File,
    ) {
        val dump = writeFixtureDump(
            root,
            """
            public abstract interface class $FIXTURE/SpiPort {
            }

            public final class $FIXTURE/CompanionOwner {
                public static final field Companion L$FIXTURE/CompanionOwner${'$'}Companion;
                public static final field MARKED_FIELD Ljava/util/List;
                public static final field UNMARKED_FIELD Ljava/util/List;
                public fun <init> (I)V
            }

            public final class $FIXTURE/CompanionOwner${'$'}Companion {
                public final fun companionSpi ()L$FIXTURE/SpiPort;
            }

            public final class $FIXTURE/SignatureFixturesKt {
                public static final fun extReceiver (L$FIXTURE/SpiPort;)I
                public static final fun topLevelMixed ()I
                public static final fun topLevelMixed (L$FIXTURE/SpiPort;)I
                public static final fun topLevelOverload ()I
                public static final fun topLevelOverload (L$FIXTURE/SpiPort;)I
                public static final fun topLevelSpi ()L$FIXTURE/SpiPort;
            }
            """.trimIndent(),
        )
        KotlinSignatureRules.stableSpiExposures(root, emptyMap(), fixtureBytes, FIXTURE_SPI, FIXTURE_EXP).assert()
            .containsExactlyInAnyOrder(
                "$dump: $FIXTURE/CompanionOwner.UNMARKED_FIELD: $FIXTURE/SpiPort",
                "$dump: $FIXTURE/CompanionOwner${'$'}Companion.companionSpi: $FIXTURE/SpiPort",
                "$dump: $FIXTURE/SignatureFixturesKt.extReceiver: $FIXTURE/SpiPort",
                "$dump: $FIXTURE/SignatureFixturesKt.topLevelMixed: $FIXTURE/SpiPort",
                "$dump: $FIXTURE/SignatureFixturesKt.topLevelSpi: $FIXTURE/SpiPort",
            )
    }

    @Test
    fun `the experimental exposure rule should catch supertypes, constructors, erased types, and properties`(
        @TempDir root: File,
    ) {
        val dump = writeFixtureDump(
            root,
            """
            public abstract interface class $FIXTURE/TrialPort {
            }

            public final class $FIXTURE/TrialPort${'$'}Nested {
                public fun <init> ()V
                public final fun back ()L$FIXTURE/TrialPort;
            }

            public final class $FIXTURE/StableExposingTrial : $FIXTURE/TrialPort {
                public fun <init> (L$FIXTURE/TrialPort;)V
                public final fun bounded (L$FIXTURE/TrialPort;)L$FIXTURE/TrialPort;
                public final fun genericTrial ()Ljava/util/List;
                public final fun getCtorArg ()L$FIXTURE/TrialPort;
                public final fun getMarkedProp ()L$FIXTURE/TrialPort;
                public final fun getUnmarkedProp ()L$FIXTURE/TrialPort;
                public final fun markedMethod ()L$FIXTURE/TrialPort;
                public final fun spiMethod ()L$FIXTURE/TrialPort;
                public final fun suspendTrial (Lkotlin/coroutines/Continuation;)Ljava/lang/Object;
            }

            public final class $FIXTURE/Missing {
            }
            """.trimIndent(),
        )
        experimentalExposures(root).assert().containsExactlyInAnyOrder(
            "$dump: $FIXTURE/Missing: no compiled class; build the module first",
            "$dump: $FIXTURE/StableExposingTrial.<class>: $FIXTURE/TrialPort",
            "$dump: $FIXTURE/StableExposingTrial.<init>(L$FIXTURE/TrialPort;)V: $FIXTURE/TrialPort",
            "$dump: $FIXTURE/StableExposingTrial.bounded: $FIXTURE/TrialPort",
            "$dump: $FIXTURE/StableExposingTrial.ctorArg: $FIXTURE/TrialPort",
            "$dump: $FIXTURE/StableExposingTrial.genericTrial: $FIXTURE/TrialPort${'$'}Nested",
            "$dump: $FIXTURE/StableExposingTrial.suspendTrial: $FIXTURE/TrialPort",
            "$dump: $FIXTURE/StableExposingTrial.unmarkedProp: $FIXTURE/TrialPort",
        )
        // An allowed exposure is no violation; an allowed one no declaration makes any more is a stale entry.
        val allowed = mapOf(
            "$FIXTURE/StableExposingTrial.<class>: $FIXTURE/TrialPort" to "allowed supertype",
            "$FIXTURE/StableExposingTrial.gone: $FIXTURE/TrialPort" to "stale",
        )
        experimentalExposures(root, allowed).assert()
            .contains("stale entry: $FIXTURE/StableExposingTrial.gone: $FIXTURE/TrialPort")
            .noneMatch { "<class>" in it }
    }

    @Test
    fun `the experimental exposure rule should catch companions and file facades, and pass marked owners and SPI types`(
        @TempDir root: File,
    ) {
        val dump = writeFixtureDump(
            root,
            """
            public abstract interface class $FIXTURE/TrialPort {
            }

            public abstract interface class $FIXTURE/SpiPort {
            }

            public final class $FIXTURE/TrialCompanionOwner {
                public static final field Companion L$FIXTURE/TrialCompanionOwner${'$'}Companion;
                public static final field MARKED_FIELD Ljava/util/List;
                public static final field UNMARKED_FIELD Ljava/util/List;
                public fun <init> (I)V
            }

            public final class $FIXTURE/TrialCompanionOwner${'$'}Companion {
                public final fun companionTrial ()L$FIXTURE/TrialPort;
            }

            public final class $FIXTURE/SignatureFixturesKt {
                public static final fun topLevelMarkedTrial ()L$FIXTURE/TrialPort;
                public static final fun topLevelSpi ()L$FIXTURE/SpiPort;
                public static final fun topLevelTrial ()L$FIXTURE/TrialPort;
                public static final fun trialReceiver (L$FIXTURE/TrialPort;)I
            }

            public final class $FIXTURE/ExperimentalHolder {
                public fun <init> ()V
                public final fun usesTrial ()L$FIXTURE/TrialPort;
            }

            public final class $FIXTURE/SpiHolder {
                public fun <init> ()V
                public final fun usesTrial ()L$FIXTURE/TrialPort;
            }
            """.trimIndent(),
        )
        experimentalExposures(root).assert().containsExactlyInAnyOrder(
            "$dump: $FIXTURE/TrialCompanionOwner.UNMARKED_FIELD: $FIXTURE/TrialPort",
            "$dump: $FIXTURE/TrialCompanionOwner${'$'}Companion.companionTrial: $FIXTURE/TrialPort",
            "$dump: $FIXTURE/SignatureFixturesKt.topLevelTrial: $FIXTURE/TrialPort",
            "$dump: $FIXTURE/SignatureFixturesKt.trialReceiver: $FIXTURE/TrialPort",
        )
    }

    @Test
    fun `the rule should see a type a suspend result, generic argument, or companion JvmField names`(
        @TempDir root: File,
    ) {
        val dump = writeFixtureDump(
            root,
            """
            public final class $FIXTURE/Exposed {
                public fun <init> ()V
                public final fun hiddenLater (Lkotlin/coroutines/Continuation;)Ljava/lang/Object;
                public final fun hiddenList ()Ljava/util/List;
                public final fun shownList ()Ljava/util/List;
            }

            public final class $FIXTURE/CompanionOwner {
                public static final field Companion L$FIXTURE/CompanionOwner${'$'}Companion;
                public static final field HIDDEN_FIELD Ljava/util/List;
                public fun <init> (I)V
            }

            public final class $FIXTURE/CompanionOwner${'$'}Companion {
            }

            public final class $FIXTURE/Shown {
                public fun <init> ()V
            }

            public final class $FIXTURE/Missing {
            }
            """.trimIndent(),
        )
        KotlinSignatureRules.closureViolations(root, classBytes = fixtureBytes).assert().containsExactlyInAnyOrder(
            "$dump: $FIXTURE/Exposed.hiddenLater: $FIXTURE/Hidden",
            "$dump: $FIXTURE/Exposed.hiddenList: $FIXTURE/Hidden",
            "$dump: $FIXTURE/CompanionOwner.HIDDEN_FIELD: $FIXTURE/Hidden",
            "$dump: $FIXTURE/Missing: no compiled class; build the module first",
        )
        // An allowed leak is no violation; an allowed type no member names any more is a stale entry.
        val allowed = mapOf("$FIXTURE/Hidden" to "a fix", "$FIXTURE/Gone" to "a fix")
        KotlinSignatureRules.closureViolations(root, allowed, fixtureBytes).assert().containsExactlyInAnyOrder(
            "$dump: $FIXTURE/Missing: no compiled class; build the module first",
            "stale entry: $FIXTURE/Gone",
        )
    }

    private fun experimentalExposures(root: File, allowed: Map<String, String> = emptyMap()): List<String> =
        KotlinSignatureRules.stableExperimentalExposures(root, allowed, fixtureBytes, FIXTURE_SPI, FIXTURE_EXP)

    private fun writeFixtureDump(root: File, content: String): String {
        val module = ArchitectureRules.KERNEL
        val dump = "${module.dir}/api/${module.name}.api"
        File(root, "${module.dir}/api").mkdirs()
        File(root, dump).writeText(content)
        return dump
    }

    private val fixtureBytes: ClassBytes = { _, name ->
        javaClass.classLoader.getResourceAsStream("$name.class")?.use { it.readBytes() }
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
        const val FIXTURE = "me/ahoo/wow/architecture/fixture"
        const val FIXTURE_SPI = "L$FIXTURE/FixtureSpi;"
        const val FIXTURE_EXP = "L$FIXTURE/FixtureExperimental;"
    }
}
