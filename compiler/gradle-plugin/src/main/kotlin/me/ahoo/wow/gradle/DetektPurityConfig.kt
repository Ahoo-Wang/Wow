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

package me.ahoo.wow.gradle

import org.gradle.api.GradleException
import java.io.File
import java.nio.file.FileSystems

/**
 * Pure YAML parsing, glob normalization, config rendering, and source-root reach validation helpers for [DetektPurity].
 */
internal object DetektPurityConfig {
    const val FORBIDDEN_METHOD_CALL = "ForbiddenMethodCall"
    const val FORBIDDEN_IMPORT = "ForbiddenImport"
    private const val PURITY_RULE_COUNT = 2
    private const val EXCLUDE_PROBE_FILE = "__wow_purity_probe__.kt"
    private val PURITY_RULE_HEADER =
        Regex("""^(\s*)(?:['"])?($FORBIDDEN_METHOD_CALL|$FORBIDDEN_IMPORT)(?:['"])?\s*:\s*(.*)$""")
    private val BLOCK_HEADER_TAIL = Regex("""^(?:&\S+\s*)?(?:#.*)?$""")
    private val ACTIVE_FALSE = Regex("""^\s*(?:['"])?active(?:['"])?\s*:\s*false\b(?:\s*#.*)?$""")
    private val METHODS_KEY = Regex("""^\s*(?:['"])?methods(?:['"])?\s*:.*$""")
    private val IMPORTS_KEY = Regex("""^\s*(?:['"])?imports(?:['"])?\s*:.*$""")
    private val EXCLUDES_KEY = Regex("""^\s*(?:['"])?excludes(?:['"])?\s*:.*$""")
    private val INLINE_ACTIVE_FALSE = Regex("""[{,]\s*(?:['"])?active(?:['"])?\s*:\s*false\b""")
    private val INLINE_METHODS_KEY = Regex("""[{,]\s*(?:['"])?methods(?:['"])?\s*:""")
    private val INLINE_IMPORTS_KEY = Regex("""[{,]\s*(?:['"])?imports(?:['"])?\s*:""")
    private val INLINE_EXCLUDES_KEY = Regex("""[{,]\s*(?:['"])?excludes(?:['"])?\s*:""")
    private val WINDOWS_DRIVE_PREFIX = Regex("""^[A-Za-z]:/""")

    /**
     * Summary of how a user's Detekt YAML interacts with Wow's bundled purity rules:
     * - [disabledRules]: purity rules explicitly set `active: false`;
     * - [overriddenTargetRules]: purity rules where the user defines `methods:` (`ForbiddenMethodCall`) or `imports:`
     *   (`ForbiddenImport`), replacing Wow's list on `detektMain`;
     * - [overriddenExcludeRules]: purity rules where the user defines `excludes:`, replacing Wow's excludes on
     *   `detektMain`.
     */
    internal data class UserPurityRuleOverrides(
        val disabledRules: Set<String>,
        val overriddenTargetRules: Set<String>,
        val overriddenExcludeRules: Set<String>,
    )

    /** Inspects a Detekt YAML document for user overrides on Wow's purity rules (#9833, #11543). */
    internal fun inspectUserPurityRules(yaml: String): UserPurityRuleOverrides {
        val disabled = LinkedHashSet<String>()
        val overriddenTargets = LinkedHashSet<String>()
        val overriddenExcludes = LinkedHashSet<String>()
        var currentRule: String? = null
        var ruleIndent = -1
        var propertyIndent = -1
        for (rawLine in yaml.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = leadingIndent(rawLine)
            if (currentRule != null && indent <= ruleIndent) {
                currentRule = null
                ruleIndent = -1
                propertyIndent = -1
            }
            val ruleMatch = PURITY_RULE_HEADER.matchEntire(rawLine)
            if (ruleMatch != null) {
                val rule = ruleMatch.groupValues[2]
                val tail = ruleMatch.groupValues[3].trim()
                if (BLOCK_HEADER_TAIL.matches(tail)) {
                    currentRule = rule
                    ruleIndent = ruleMatch.groupValues[1].length
                    propertyIndent = -1
                } else {
                    recordInlineRuleHeader(rule, tail, disabled, overriddenTargets, overriddenExcludes)
                }
                continue
            }
            val activeRule = currentRule ?: continue
            if (propertyIndent == -1) propertyIndent = indent
            if (indent == propertyIndent) {
                recordRuleProperty(activeRule, rawLine, disabled, overriddenTargets, overriddenExcludes)
            }
        }
        return UserPurityRuleOverrides(disabled, overriddenTargets, overriddenExcludes)
    }

    private fun leadingIndent(line: String): Int = line.takeWhile { it == ' ' || it == '\t' }.length

    private fun recordInlineRuleHeader(
        rule: String,
        tail: String,
        disabled: MutableSet<String>,
        overriddenTargets: MutableSet<String>,
        overriddenExcludes: MutableSet<String>,
    ) {
        if (!tail.startsWith("{")) {
            // Uninspectable inline YAML value (for example an alias `*shared`): fail safe by skipping exclude injection.
            overriddenTargets += rule
            return
        }
        if (INLINE_ACTIVE_FALSE.containsMatchIn(tail)) disabled += rule
        if (rule == FORBIDDEN_METHOD_CALL && INLINE_METHODS_KEY.containsMatchIn(tail)) overriddenTargets += rule
        if (rule == FORBIDDEN_IMPORT && INLINE_IMPORTS_KEY.containsMatchIn(tail)) overriddenTargets += rule
        if (INLINE_EXCLUDES_KEY.containsMatchIn(tail)) overriddenExcludes += rule
    }

    private fun recordRuleProperty(
        rule: String,
        rawLine: String,
        disabled: MutableSet<String>,
        overriddenTargets: MutableSet<String>,
        overriddenExcludes: MutableSet<String>,
    ) {
        when {
            ACTIVE_FALSE.matches(rawLine) -> disabled += rule
            rule == FORBIDDEN_METHOD_CALL && METHODS_KEY.matches(rawLine) -> overriddenTargets += rule
            rule == FORBIDDEN_IMPORT && IMPORTS_KEY.matches(rawLine) -> overriddenTargets += rule
            EXCLUDES_KEY.matches(rawLine) -> overriddenExcludes += rule
        }
    }

    /**
     * Normalizes and validates a path glob from [WowExtension.detektPurityExcludes] for Detekt's `PathFilters`
     * (which matches `FileSystem.getPathMatcher("glob:...")` against each file's absolute path).
     *
     * Rejects blank strings, control characters (including line breaks), `regex:` prefixes, and invalid glob syntax;
     * strips leading `./` prefixes; expands a Gradle-style trailing `/` to match all nested files; and anchors relative
     * globs (including those after `glob:`) with a leading double-star wildcard so project-relative patterns match
     * Detekt's absolute paths rather than silently matching nothing.
     */
    internal fun normalizeExcludePattern(raw: String): String {
        require(raw.isNotBlank() && raw.none(Char::isISOControl)) {
            val escaped = raw.replace("\n", "\\n").replace("\r", "\\r")
            "wow.detektPurityExcludes pattern must be a non-blank single-line glob, got: '$escaped'"
        }
        val syntaxPrefix = raw.substringBefore(':', missingDelimiterValue = "")
        require(syntaxPrefix != "regex") {
            "wow.detektPurityExcludes supports only glob patterns (Detekt does not support 'regex:'): '$raw'"
        }
        val explicitGlob = syntaxPrefix == "glob"
        val rawBody = if (explicitGlob) raw.removePrefix("glob:") else raw
        require(rawBody.isNotBlank()) {
            "wow.detektPurityExcludes pattern after 'glob:' must not be blank: '$raw'"
        }
        var body = rawBody
        while (body.startsWith("./")) {
            body = body.removePrefix("./")
        }
        require(body.isNotBlank()) {
            "wow.detektPurityExcludes pattern must not resolve to an empty path: '$raw'"
        }
        val withDirGlob = if (body.endsWith("/")) "$body**" else body
        val anchored = withDirGlob.startsWith("**") ||
            withDirGlob.startsWith("/") ||
            WINDOWS_DRIVE_PREFIX.containsMatchIn(withDirGlob)
        val normalizedBody = if (anchored) withDirGlob else "**/$withDirGlob"
        val normalized = if (explicitGlob) "glob:$normalizedBody" else normalizedBody
        val matcherPattern = if (explicitGlob) normalized else "glob:$normalized"
        try {
            FileSystems.getDefault().getPathMatcher(matcherPattern)
        } catch (ex: IllegalArgumentException) {
            throw IllegalArgumentException(
                "Invalid glob pattern in wow.detektPurityExcludes: '$raw' (${ex.message})",
                ex,
            )
        }
        return normalized
    }

    /**
     * Renders [template] (`detekt-purity.yml`) with normalized, deduplicated, deterministically sorted [excludes]
     * injected into each purity rule's `excludes:` list except those named in [skipRules].
     */
    internal fun renderConfig(
        template: String,
        excludes: Collection<String>,
        skipRules: Set<String> = emptySet(),
    ): String {
        val extras = excludes
            .map(::normalizeExcludePattern)
            .filterTo(LinkedHashSet()) {
                it != DetektPurity.GENERATED_SOURCES_PATTERN && it != "glob:${DetektPurity.GENERATED_SOURCES_PATTERN}"
            }
            .sorted()
        if (extras.isEmpty()) return template
        val marker = "      - ${yamlSingleQuoted(DetektPurity.GENERATED_SOURCES_PATTERN)}"
        val extraBlock = extras.joinToString("\n") { "      - ${yamlSingleQuoted(it)}" }
        var currentRule: String? = null
        var seenMarkers = 0
        val rendered = template.lineSequence().joinToString("\n") { line ->
            PURITY_RULE_HEADER.matchEntire(line)?.let { currentRule = it.groupValues[2] }
            if (line == marker) {
                seenMarkers++
                if (currentRule != null && currentRule in skipRules) line else "$line\n$extraBlock"
            } else {
                line
            }
        }
        check(seenMarkers == PURITY_RULE_COUNT) {
            "Expected $PURITY_RULE_COUNT '$marker' entries in detekt-purity.yml, found $seenMarkers."
        }
        return rendered
    }

    /**
     * Refuses any exclude pattern in [patterns] that matches a synthetic Kotlin file directly under any root in
     * [sourceRoots]. Because Detekt matches `excludes:` against each file's absolute path, a broad glob (such as
     * `infra/` when the checkout lives under `/workspace/infra/...`, or a catch-all wildcard) would otherwise silently
     * exempt every source file in the module, including aggregates (#11543).
     */
    internal fun validateExcludeReach(patterns: Collection<String>, sourceRoots: Collection<File>) {
        if (patterns.isEmpty() || sourceRoots.isEmpty()) return
        val matchers = patterns.map { raw ->
            val normalized = normalizeExcludePattern(raw)
            val matcherPattern = if (normalized.startsWith("glob:")) normalized else "glob:$normalized"
            Triple(raw, normalized, FileSystems.getDefault().getPathMatcher(matcherPattern))
        }
        for (root in sourceRoots) {
            val normalizedRoot = root.absoluteFile.toPath().normalize()
            val probe = normalizedRoot.resolve(EXCLUDE_PROBE_FILE)
            for ((raw, normalized, matcher) in matchers) {
                if (matcher.matches(probe)) {
                    throw GradleException(
                        "wow.detektPurityExcludes pattern '$raw' (normalized to '$normalized') matches source root " +
                            "'$normalizedRoot' and would disable purity checks for every file under it, including " +
                            "aggregates. Detekt matches excludes against absolute file paths; use a more specific " +
                            "package subpath (for example 'sample/adapter/') or set wow { detektPurity = false } to " +
                            "opt out of the module.",
                    )
                }
            }
        }
    }

    private fun yamlSingleQuoted(value: String): String = "'${value.replace("'", "''")}'"
}
