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

package me.ahoo.wow.compiler.model.subscription

import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import me.ahoo.wow.api.annotation.Retry
import me.ahoo.wow.compiler.model.KotlinNames
import me.ahoo.wow.compiler.model.symbol.AnnotationArguments
import me.ahoo.wow.compiler.model.symbol.AnnotationSet
import me.ahoo.wow.compiler.model.symbol.allSuperTypesExpanded
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.isOf
import me.ahoo.wow.compiler.model.symbol.resolveExpanded
import me.ahoo.wow.manifest.RetryManifest
import kotlin.time.Duration

/**
 * A subscription handler's in-process retry budget as `@Retry` declares it: each setting null when it
 * is not given; a [timeout] of zero asks for none, as the kernel's `HandlerRetry.of` reads it. A handler's settings
 * are its own `@Retry`'s, each one it does not give its processor's ([over]). [recoverable], [unrecoverable] and
 * [systemic] are the qualified names of the exception classes it classifies itself.
 */
internal data class RetryBinding(
    val maxAttempts: Int? = null,
    val initialBackoff: Duration? = null,
    val maxBackoff: Duration? = null,
    val timeout: Duration? = null,
    val recoverable: List<String>? = null,
    val unrecoverable: List<String>? = null,
    val multiplier: Double? = null,
    val systemic: List<String>? = null,
) {
    /** Whether no setting is given. */
    val isEmpty: Boolean get() = this == RetryBinding()

    /** These settings, each one not given being [base]'s. */
    fun over(base: RetryBinding?): RetryBinding = if (base == null) {
        this
    } else {
        RetryBinding(
            maxAttempts ?: base.maxAttempts,
            initialBackoff ?: base.initialBackoff,
            maxBackoff ?: base.maxBackoff,
            timeout ?: base.timeout,
            recoverable ?: base.recoverable,
            unrecoverable ?: base.unrecoverable,
            multiplier ?: base.multiplier,
            systemic ?: base.systemic,
        )
    }

    /** The kernel's `HandlerRetry` of these settings, as the generated binding writes it. */
    fun source(): String {
        val settings = "${maxAttempts ?: 0}, \"${iso(initialBackoff)}\", \"${iso(maxBackoff)}\", \"${iso(timeout)}\""
        val multiplier = multiplier?.let { ", multiplier = $it" }.orEmpty()
        if (recoverable == null && unrecoverable == null && systemic == null) {
            return "me.ahoo.wow.kernel.HandlerRetry.of($settings$multiplier)"
        }
        val systemic = systemic?.let { ", systemic = ${classes(it)}" }.orEmpty()
        return "me.ahoo.wow.kernel.HandlerRetry.of($settings, ${classes(recoverable)}, ${classes(unrecoverable)}" +
            "$multiplier$systemic)"
    }

    /** These settings as the Manifest's subscription entry records them, durations in ISO-8601. */
    fun manifest(): RetryManifest = RetryManifest(
        maxAttempts = maxAttempts,
        initialBackoff = initialBackoff?.toIsoString(),
        maxBackoff = maxBackoff?.toIsoString(),
        timeout = timeout?.toIsoString(),
        recoverable = recoverable,
        unrecoverable = unrecoverable,
        multiplier = multiplier,
        systemic = systemic,
    )

    private fun iso(duration: Duration?): String = duration?.toIsoString().orEmpty()

    private fun classes(names: List<String>?): String =
        // The Manifest records the qualified names; the source quotes them.
        names.orEmpty().joinToString(prefix = "listOf(", postfix = ")") { "${KotlinNames.qualified(it)}::class.java" }
}

/**
 * Reads `@Retry` off a processor class or a handler function, and checks it: [MAX_ATTEMPTS] is at least
 * 1, or 0 for not given; each duration is blank (not given) or a Kotlin (`500ms`, `2s`) or ISO-8601 (`PT2S`) duration,
 * never negative, a timeout of zero (`0`, `0s`) asking for none; an attribute only 9.x's `@Retry` has is an error.
 * The exception classes of [RECOVERABLE], [UNRECOVERABLE] and [SYSTEMIC] are taken by their qualified names, an empty
 * list being not given.
 */
internal object RetryResolver {
    private val RETRY = Retry::class.java.name
    private const val MAX_ATTEMPTS = "maxAttempts"
    private const val INITIAL_BACKOFF = "initialBackoff"
    private const val MAX_BACKOFF = "maxBackoff"
    private const val TIMEOUT = "timeout"
    private const val MULTIPLIER = "multiplier"
    private const val RECOVERABLE = "recoverable"
    private const val UNRECOVERABLE = "unrecoverable"
    private const val SYSTEMIC = "systemic"
    private val SETTINGS =
        setOf(MAX_ATTEMPTS, INITIAL_BACKOFF, MAX_BACKOFF, MULTIPLIER, TIMEOUT, RECOVERABLE, UNRECOVERABLE, SYSTEMIC)

    /**
     * The budget of the processor [processor], described as [where]: the `@Retry` on its class, else on its nearest
     * superclass that carries one, taken whole: a class-level `@Retry` is inherited, as a handler inherits its
     * overridden function's. An interface it implements carries none: its `@Retry` is one of [problems].
     */
    fun inherited(processor: KSClassDeclaration, where: String, problems: MutableList<String>): RetryBinding? {
        processor.allSuperTypesExpanded().map { it.declaration }.filterIsInstance<KSClassDeclaration>()
            .filter { it.classKind == ClassKind.INTERFACE && it.carriesRetry() }.forEach {
                problems += "$where implements ${it.qualifiedName?.asString()}, which is annotated @Retry: a " +
                    "processor's budget is its class's or a superclass's, not an interface's"
            }
        val carrier = generateSequence(processor) { it.superclass() }.firstOrNull { it.carriesRetry() } ?: return null
        val described = if (carrier == processor) where else "$where's superclass ${carrier.simpleName.asString()}"
        return read(carrier, described, problems)
    }

    private fun KSClassDeclaration.superclass(): KSClassDeclaration? = superTypes
        .map { it.resolveExpanded().declaration }
        .filterIsInstance<KSClassDeclaration>()
        .firstOrNull { it.classKind == ClassKind.CLASS }

    private fun KSAnnotated.carriesRetry(): Boolean = annotations.any { it.isOf(RETRY) }

    /**
     * The settings of the `@Retry` on [annotated], described as [where]; null without one, when it gives none, or,
     * one of [problems], when a setting has no value ([argumentsOf]).
     */
    fun read(annotated: KSAnnotated, where: String, problems: MutableList<String>): RetryBinding? {
        val annotation = annotated.annotations.firstOrNull { it.isOf(RETRY) } ?: return null
        annotation.arguments.mapNotNull { it.name?.asString() }.filterNot { it in SETTINGS }.sorted().forEach {
            problems += "$where is annotated @Retry($it), a 9.x setting Wow 10 does not have: its @Retry takes " +
                "${SETTINGS.joinToString()}; ${AnnotationSet.MIGRATION}"
        }
        val arguments = annotated.argumentsOf(Retry::class, problems) ?: return null
        val maxAttempts = arguments.int(MAX_ATTEMPTS)
        if (maxAttempts < 0) {
            problems += "$where is annotated @Retry(maxAttempts = $maxAttempts): a call is attempted at least once, " +
                "or 0 for not given"
        }
        val multiplier = arguments.double(MULTIPLIER)
        if (!multiplier.isFinite() || (multiplier != 0.0 && multiplier < 1.0)) {
            problems += "$where is annotated @Retry(multiplier = $multiplier): a backoff never shrinks, so it is a " +
                "finite number at least 1, or 0 for not given"
        }
        return RetryBinding(
            maxAttempts = maxAttempts.takeIf { it > 0 },
            initialBackoff = duration(where, INITIAL_BACKOFF, arguments, problems),
            maxBackoff = duration(where, MAX_BACKOFF, arguments, problems),
            timeout = duration(where, TIMEOUT, arguments, problems),
            recoverable = classes(arguments.types(RECOVERABLE)),
            unrecoverable = classes(arguments.types(UNRECOVERABLE)),
            multiplier = multiplier.takeIf { it.isFinite() && it >= 1.0 },
            systemic = classes(arguments.types(SYSTEMIC)),
        ).takeUnless { it.isEmpty }
    }

    private fun classes(types: List<KSType>): List<String>? =
        types.mapNotNull { it.declaration.unaliased().qualifiedName?.asString() }
            .distinct()
            .takeUnless { it.isEmpty() }

    private fun duration(
        where: String,
        setting: String,
        arguments: AnnotationArguments,
        problems: MutableList<String>,
    ): Duration? {
        val text = arguments.string(setting)
        if (text.isBlank()) {
            return null
        }
        // A timeout of a bare 0, which Kotlin's durations do not parse, is zero: none, as the configuration's `0`.
        val trimmed = text.trim()
        val duration = if (setting == TIMEOUT && trimmed == "0") Duration.ZERO else Duration.parseOrNull(trimmed)
        val problem = when {
            duration == null -> "is a duration such as 500ms, 2s or PT2S"
            duration.isNegative() -> "is never negative"
            else -> return duration
        }
        problems += "$where is annotated @Retry($setting = \"$text\"): it $problem"
        return null
    }

    /** The class a type alias (`kotlin.IllegalArgumentException`) stands for, or this declaration. */
    private fun KSDeclaration.unaliased(): KSDeclaration =
        generateSequence(this) { (it as? KSTypeAlias)?.type?.resolve()?.declaration }.last()
}
