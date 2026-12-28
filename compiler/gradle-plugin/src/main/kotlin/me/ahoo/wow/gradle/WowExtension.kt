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

import org.gradle.api.Action
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.ModuleDependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.dsl.DependencyFactory
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Nested
import javax.inject.Inject

/**
 * The `wow { }` block of a module that applies `me.ahoo.wow`, or `me.ahoo.wow.service`, which builds its own sources
 * as a domain module does: its models and contract.
 *
 * ```kotlin
 * wow {
 *     context = "shop"
 *     contractPackage = "com.example.shop.api"
 *     service = "shop-service"
 *     schemaOverrides.put("sample.Money", """{"type":"string"}""")
 *     queryLeaves.add("sample.Audience")
 * }
 * ```
 *
 * It also names the contract of an api module, for a module that uses the code generated from it:
 * `implementation(wow.contract(project(":ordering-api")))` ([contract]).
 */
abstract class WowExtension {
    /** Creates the dependencies [contract] names by coordinates. */
    @get:Inject
    protected abstract val dependencyFactory: DependencyFactory

    /**
     * The contract of the api module [dependency] names: `project(":ordering-api")`, its coordinates
     * `"group:name[:version]"`, or an external module dependency without artifacts of its own. It is the module with
     * its feature `contract` (capability `<group>:<name>-contract`) required: `META-INF/wow/contract.json` and the code
     * generated from it, `<Context>Contract` and `<State>View`, with the api's types. A module that uses that code
     * declares it, `implementation(wow.contract(project(":ordering-api")))`; a service sees every api's contract without
     * it, and a domain's tests those of the build's api modules. A version catalog's accessor takes the other form
     * ([contract] of a provider).
     *
     * @throws IllegalArgumentException when [dependency] names no module: a classifier or an extension names an
     * artifact, not a contract, and anything else is no module at all.
     */
    fun contract(dependency: Any): ModuleDependency {
        val module = when (dependency) {
            is ProjectDependency -> dependency.copy()
            is ExternalModuleDependency -> external(dependency)
            is CharSequence -> coordinates(dependency.toString())
            else -> throw IllegalArgumentException(usage("not $dependency"))
        }
        module.capabilities { it.requireFeature(ContractRole.FEATURE) }
        return module
    }

    /**
     * The contract of the api module a version catalog names, `implementation(wow.contract(libs.ordering.api))`, as
     * [contract] of the dependency: a provider, as `implementation(...)` takes one.
     */
    fun contract(dependency: Provider<out ExternalModuleDependency>): Provider<ModuleDependency> =
        dependency.map { contract(it) }

    private fun external(dependency: ExternalModuleDependency): ModuleDependency {
        require(dependency.artifacts.isEmpty()) {
            usage("not ${dependency.group}:${dependency.name}, which names an artifact of a classifier or an extension")
        }
        return dependency.copy()
    }

    private fun coordinates(notation: String): ModuleDependency {
        val parts = COORDINATES.matchEntire(notation)?.groupValues
            ?: throw IllegalArgumentException(usage("not \"$notation\", which is no plain group:name[:version]"))
        return dependencyFactory.create(parts[1], parts[2], parts[3].ifEmpty { null })
    }

    private fun usage(what: String): String =
        "wow.contract(...) takes an api module, project(\":ordering-api\"), its coordinates " +
            "\"group:name[:version]\" or a version catalog's libs.ordering.api, $what"

    private companion object {
        /** `group:name` or `group:name:version`, none holding a classifier (`:`) or an extension (`@`). */
        val COORDINATES = Regex("""([^:@\s]+):([^:@\s]+)(?::([^:@\s]+))?""")
    }

    /**
     * The bounded context this module's aggregates and subscriptions belong to (the KSP option `wow.context`).
     * Unset, the module's one `@BoundedContext` names it.
     */
    abstract val context: Property<String>

    /**
     * The package of the code the api module generates for the module's contexts, `<Context>Contract` (and a view of
     * a state whose aggregate's classes share no package): the package other services import it from, so it is set
     * once and then kept, whatever aggregates the module gains. Required once the module has a context:
     * `generateWowContract` fails without it, naming the line to add. A Java package name; a segment that is a Kotlin
     * keyword is quoted in the generated code.
     */
    abstract val contractPackage: Property<String>

    /**
     * The service that hosts the module's contexts, as it names itself (`spring.application.name`): the module's
     * contract names it, so a peer that depends on the api module finds the service by this name, and the service
     * refuses to start under another. The service module merging the contexts takes its name from the contracts
     * (its own included), which must agree; unset everywhere, the contract names no service, a peer reaches it at
     * `wow.peers.<context>.url` alone, and the service is named after the project path of its module.
     */
    abstract val service: Property<String>

    /**
     * JSON Schemas (2020-12, as JSON text) that replace the introspected schema of a class, by its JVM binary name, or
     * of a property, by the binary name of the class that declares the accessor Jackson writes it by, `#` and the
     * property's declared name (`sample.Order#id`). Introspection follows Jackson's annotations, naming and Kotlin
     * module, but cannot see inside a custom serializer: a class or a property written by one declares its schema
     * here, and the build stops for one until it does, printing the line to add. A class or a property declared here is
     * a query leaf too ([queryLeaves]).
     */
    abstract val schemaOverrides: MapProperty<String, String>

    /**
     * The classes and properties no query path of a state's generated `<State>Properties` continues into or below,
     * keyed as [schemaOverrides] keys them: a class by its JVM binary name (`sample.Audience`), a property by the binary
     * name of the class that declares it, `#` and its declared name (`sample.Order#extra`). Each keeps its own constant
     * (`STATE__AUDIENCE`), and none names a path inside it. It changes nothing Wow's JSON writes: it is the way out
     * when the compiler takes for a plain bean a class that Jackson writes otherwise (a module's serializer, a shape the
     * compiler cannot see), which the build reports, naming the line to add. The compiler gets them, with the keys of
     * [schemaOverrides], as the KSP option `wow.query.leaves`.
     */
    abstract val queryLeaves: SetProperty<String>

    /**
     * Whether the plugin aligns Jackson 3 (`tools.jackson.*`) on every JVM class path of this module to the version
     * managed by its Spring Boot BOM (`true` by default).
     *
     * When a Gradle build imports `org.springframework.boot:spring-boot-dependencies` with `platform(...)` (directly,
     * through a platform project such as `:dependencies`, or through `wow-spring-boot`) beside a library that asks for
     * a later Jackson 3 minor (such as `springdoc 3.2`'s `swagger-core 3`), Gradle lifts Jackson above Spring Boot's
     * version unless Jackson's BOM is enforced in a non-published dependency scope. Keeping this enabled enforces
     * `tools.jackson:jackson-bom` at Spring Boot's version on the module's resolvable class paths alone, so published
     * POMs and Gradle Module Metadata carry no enforced platform.
     *
     * Does nothing when the module brings no Spring Boot BOM, when `io.spring.dependency-management` is applied, or
     * when the module explicitly declares `tools.jackson:jackson-bom` or a versioned `tools.jackson.core:jackson-databind`.
     * Set to `false` to leave Jackson resolution entirely to the build.
     */
    abstract val alignJackson: Property<Boolean>

    /**
     * Whether the plugin automatically enforces Wow's aggregate `decide`- and state-purity detekt rules
     * (`ForbiddenMethodCall` and `ForbiddenImport` for non-deterministic clock, random, default time zone, and default
     * locale reads) when the Detekt Gradle plugin (`io.gitlab.arturbosch.detekt`) is applied to this module (`true` by
     * default).
     *
     * Does nothing when Detekt is not applied (the plugin never adds a Detekt dependency). When Detekt is applied, the
     * plugin registers a dedicated `wowDetektPurity` task (running only Wow's purity rules with type resolution, so
     * unrelated detekt rules do not start failing `check`) and wires it into `check`, while also layering the purity
     * config before the project's own `detekt { config }` files on `detektMain`. Both tasks exclude
     * `<buildDir>/generated` (such as KSP-generated `*Model.kt` and `*StateProperties.kt`) without replacing user
     * exclusions. On split `me.ahoo.wow.service` modules that declare no aggregates of their own, `wowDetektPurity`
     * skips automatically. Non-aggregate adapters in a domain module (such as `@ServiceRoute` handlers or
     * infrastructure helpers) that legitimately read a clock, random source, or JVM default can be excluded via
     * [detektPurityExcludes] or annotated locally with `@Suppress("ForbiddenMethodCall")` /
     * `@file:Suppress("ForbiddenImport")`. Set to `false` to opt out of the purity rules completely.
     */
    abstract val detektPurity: Property<Boolean>

    /**
     * Path glob patterns excluded from Wow's aggregate `decide`- and state-purity detekt rules
     * (`ForbiddenMethodCall` and `ForbiddenImport`) on both `wowDetektPurity` and `detektMain` (empty by default).
     *
     * ```kotlin
     * wow {
     *     detektPurityExcludes.add("sample/adapter/")
     *     detektPurityExcludes.add("sample/infra/ClockHelper.kt")
     * }
     * ```
     *
     * Patterns are injected into Wow's purity rule `excludes:` lists in the generated purity config rather than
     * removing files from `detektMain`, so the project's own detekt rules continue checking excluded adapters on
     * `detektMain` while aggregate `decide` and state files stay strictly checked. On `detektMain`, if the project's
     * own detekt config defines custom `methods:` under `ForbiddenMethodCall` or `imports:` under `ForbiddenImport`,
     * Wow does not inject `detektPurityExcludes` into that rule so user-defined entries still run on excluded
     * adapters; if the project's own detekt config defines `excludes:` on a purity rule, Detekt's config layering
     * gives the project's `excludes:` precedence on `detektMain` (repeat excluded paths there if needed). Non-aggregate
     * exclusions are explicit (never inferred by scanning source text for `@ServiceRoute`) so a file sharing a
     * `@ServiceRoute` with aggregate state or helper logic cannot silently bypass purity checks.
     *
     * Accepts Detekt and Gradle path globs (double-star directory globs, `glob:` patterns, or relative paths such as
     * `sample/adapter/` and `ClockAdapter.kt`). Leading `./` prefixes are stripped, a trailing `/` matches all files
     * under that directory (a directory pattern needs a trailing `/`), a leading `/` denotes an absolute filesystem
     * path, and relative patterns (including after `glob:`) are anchored so they match Detekt's absolute file paths.
     * Because Detekt evaluates `excludes:` against absolute paths, any pattern that matches an entire main source root
     * (for example `infra/` when the checkout lies under `/workspace/infra/...`, or a catch-all wildcard) fails the
     * build instead of silently exempting aggregates; use a specific package subpath (such as `sample/infra/`) or set
     * [detektPurity] to `false`. Blank, multiline, `regex:`, or syntactically invalid glob patterns also fail the build.
     */
    abstract val detektPurityExcludes: SetProperty<String>
}

/**
 * The `wow { }` block of a module that applies `me.ahoo.wow.api`: schema overrides packaged with the api module's
 * types in `META-INF/wow/schema-overrides.json`, discovered automatically by downstream domain and service modules
 * that depend on it.
 *
 * ```kotlin
 * wow {
 *     schemaOverrides.put("sample.Money", """{"type":"string"}""")
 * }
 * ```
 */
abstract class WowApiExtension {
    /**
     * JSON Schemas (2020-12, as JSON text) that replace the introspected schema of a class, by its JVM binary name, or
     * of a property, by the binary name of the class that declares the accessor Jackson writes it by, `#` and the
     * property's declared name (`sample.Order#id`). Validated at build time and packaged into
     * `META-INF/wow/schema-overrides.json` of this api module's jar so downstream consumer modules do not have to
     * repeat them; an explicit entry in a downstream module's `wow { schemaOverrides }` takes precedence.
     */
    abstract val schemaOverrides: MapProperty<String, String>
}

/**
 * The `wow { }` block of a module that applies `me.ahoo.wow.service`: a domain module's, and the baseline of the
 * service's Manifest. The service's name comes from the contracts of the contexts it hosts ([WowExtension.service]),
 * its version from the project's.
 *
 * ```kotlin
 * wow {
 *     manifestBaseline = layout.projectDirectory.file("manifest/baseline.json")
 * }
 * ```
 */
abstract class WowServiceExtension : WowExtension() {
    /**
     * The committed Manifest `checkWowManifest` compares the merged Manifest with and `updateWowManifestBaseline`
     * rewrites; `manifest/baseline.json` of the project by default. Commit it.
     */
    abstract val manifestBaseline: RegularFileProperty

    /**
     * Whether `checkWowManifest` writes the initial [manifestBaseline] when no baseline file exists yet (`true` by
     * default).
     *
     * Auto-initialization applies only in non-CI environments (when the `CI` environment variable is unset, blank, or
     * `"false"`). The build that writes the missing file still fails, naming the file's full path and telling the
     * author to review it, commit it, and run again; a second run in the same workspace finds the file and passes. An
     * existing baseline file is never overwritten by `checkWowManifest`. In CI environments, or when set to `false`,
     * a missing baseline fails without writing the file.
     */
    abstract val autoInitializeBaseline: Property<Boolean>

    /** The service's Kubernetes manifests, rendered from the `wow-service` chart ([WowKubernetesExtension]). */
    @get:Nested
    abstract val kubernetes: WowKubernetesExtension

    /** Configures the service's Kubernetes manifests ([kubernetes]). */
    fun kubernetes(action: Action<in WowKubernetesExtension>) {
        action.execute(kubernetes)
    }

    /** The service's container Dockerfile, generated from its build metadata ([WowDockerExtension]). */
    @get:Nested
    abstract val docker: WowDockerExtension

    /** Configures the service's Dockerfile ([docker]). */
    fun docker(action: Action<in WowDockerExtension>) {
        action.execute(docker)
    }
}
