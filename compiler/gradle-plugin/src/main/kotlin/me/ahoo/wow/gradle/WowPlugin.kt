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
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.attributes.Attribute
import org.gradle.util.GradleVersion
import java.util.Properties

/**
 * `me.ahoo.wow`: builds a domain module ([DomainRole.domain]). It needs the Kotlin JVM plugin (`kotlin("jvm")`), also
 * for a module of Java sources only: KSP processes the module's Java sources within the Kotlin compilation, and the
 * models it generates are Kotlin. A module that applies this plugin without it fails to configure, naming the fix,
 * instead of building without models. It
 *
 * - adds `platform("me.ahoo.wow:wow-bom:<plugin version>")` and `me.ahoo.wow:wow-kernel` to `implementation`, the
 *   kernel unless the module declares it itself, so the module's other Wow dependencies take no version;
 * - applies KSP with `wow-compiler` of the plugin's version (unless `ksp` declares `wow-compiler` itself) in `generate`
 *   mode, so the module's aggregates compile into models and its Manifest fragment
 *   (`META-INF/wow/manifest/<module>.json`, the module named by its project path, [fragmentName]);
 * - registers [GENERATE_FRAGMENT_TASK] ([GenerateManifestFragment]), which completes the fragment with the
 *   schemas Jackson introspection gives; the completed fragment is part of the module's resources in
 *   place of the compiler's. A module whose compiler writes no fragment (no model, no processor) contributes nothing;
 * - registers [GENERATE_CONTRACT_TASK] ([GenerateContract]), which filters the completed fragment down to the peer
 *   contract of the module's contexts, offered as the variant [CONTRACT_ELEMENTS] (empty for a module of no fragment),
 *   which an api module declares in [CONTRACT_CONFIGURATION] (`me.ahoo.wow.api`, [WowApiPlugin]); the task fails,
 *   naming the line to add, when the classes of a context are in a project that does not pair with the module, and
 *   when the module has a context and no [WowExtension.contractPackage], the package of its generated code.
 *
 * It needs Gradle [MIN_GRADLE] or later and the Kotlin Gradle plugin [minKotlin] or later, and fails naming both
 * versions otherwise. A failure names the projects and modules involved, not their build directories. No plugin
 * configures another project: a domain module and its api module each configure themselves, so the build may use
 * Gradle's isolated projects; the configuration cache is supported.
 *
 * Every task that reads or writes a Manifest runs its work over [TOOLS_CONFIGURATION], never on the build script's
 * class path: the plugin's jar depends on nothing, so it brings no Wow module, Jackson, victools or Kotlin
 * reflection to the build script, and a build of Wow itself can include it to apply it. [GenerateManifestFragment]
 * loads the module's compiled classes, so its worker is a process on the module's Java toolchain (a module that
 * compiles for a JDK newer than the one that runs Gradle builds); the others read Manifests and contracts as files, and
 * run in a worker with an isolated class loader in Gradle's JVM. It applies KSP by its id and
 * refers to none of its classes: the markers of `me.ahoo.wow` and `me.ahoo.wow.service` bring the KSP Gradle plugin,
 * `me.ahoo.wow.api`'s does not, so the api plugin on a root build's class path leaves a 9.x module of a staged
 * migration free to apply KSP of its own version.
 */
class WowPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        requireGradle(project.path, GradleVersion.current())
        val extension = project.extensions.create(EXTENSION, WowExtension::class.java)
        SourceRoots.track(project)
        DomainRole.domain(project, extension, ID)
    }

    companion object {
        /** The id of the domain module's plugin. */
        const val ID = "me.ahoo.wow"

        /** The id of the api module's plugin ([WowApiPlugin]). */
        const val API_ID = "me.ahoo.wow.api"

        /** The id of the service module's plugin ([WowServicePlugin]). */
        const val SERVICE_ID = "me.ahoo.wow.service"
        internal const val KOTLIN_JVM = "org.jetbrains.kotlin.jvm"

        /** The test suite of the container-backed tests the service plugin registers ([WowServicePlugin]). */
        internal const val INTEGRATION_TEST: String = "integrationTest"

        internal const val EXTENSION = "wow"
        internal const val GENERATE_FRAGMENT_TASK = "generateWowManifestFragment"
        internal const val MERGE_TASK = "mergeWowManifest"
        internal const val OPENAPI_TASK = "generateWowOpenApi"

        /** The service module's task that writes the values of the `wow-service` Helm chart ([GenerateHelmValues]). */
        internal const val HELM_VALUES_TASK = "generateWowHelmValues"

        /** The service module's task that renders its Kubernetes manifests from the chart ([GenerateKubernetes]). */
        internal const val KUBERNETES_TASK = "generateWowKubernetes"

        /** The service module's task that writes its container Dockerfile ([GenerateDockerfile]). */
        internal const val DOCKERFILE_TASK = "generateWowDockerfile"
        internal const val TOOLS_CONFIGURATION = "wowTools"
        internal const val GENERATE_SCHEMA_OVERRIDES_TASK = "generateWowSchemaOverrides"
        internal const val GENERATE_CONTRACT_TASK = "generateWowContract"
        internal const val CONTRACT_ELEMENTS = "wowContractElements"
        internal const val ASSEMBLE_CONTRACT_TASK = "assembleWowContract"

        /** The api module's declarable configuration of its domain modules: `wowContract(project(":shop-domain"))`. */
        internal const val CONTRACT_CONFIGURATION = "wowContract"

        /** The resolvable configuration of the contracts of [CONTRACT_CONFIGURATION]'s domain modules. */
        internal const val CONTRACTS_CONFIGURATION = "wowContracts"
        internal const val GENERATE_CONTRACT_SOURCES_TASK = "generateWowContractSources"
        internal const val CONTRACT_SOURCE_SET = "wowContract"

        /** The api module's jar of its contract and the code generated from it ([ContractRole]). */
        internal const val CONTRACT_JAR_TASK = "wowContractJar"
        internal const val CHECK_TASK = "checkWowManifest"

        /** The Jackson gate of a domain or service module, part of `check` ([CheckJackson]). */
        internal const val JACKSON_CHECK_TASK = "checkWowJackson"

        /** The non-published dependency scope aligning Jackson 3 to Spring Boot's BOM ([AlignJackson]). */
        internal const val JACKSON_PLATFORM_CONFIGURATION = "wowJacksonPlatform"
        internal const val UPDATE_BASELINE_TASK = "updateWowManifestBaseline"

        /**
         * The attribute of an api module's own variants, the types, naming the feature that holds its contract
         * (`contract`): set on the variants of an api module that declares `wowContract`, published with them, read by
         * a service to find every api's contract among its dependencies ([ContractDerivation]). No consumer asks for
         * it, so it takes part in no variant selection.
         */
        internal val CONTRACT_ATTRIBUTE: Attribute<String> = Attribute.of("me.ahoo.wow.contract", String::class.java)

        /**
         * The Gradle property that lets [UPDATE_BASELINE_TASK] record a breaking change within the baseline's
         * compatibility line: `-Pwow.manifest.allowBreaking`, on any version, a release's as a pre-release's.
         */
        internal const val ALLOW_BREAKING_PROPERTY = "wow.manifest.allowBreaking"

        /**
         * The Gradle property that lets [UPDATE_BASELINE_TASK] record a change that leaves the service's own stored
         * history unreadable, on any version: `-Pwow.manifest.discardHistory`, the person's word that
         * that history is given up. It does not stand for [ALLOW_BREAKING_PROPERTY], nor that one for it (#8431).
         */
        internal const val DISCARD_HISTORY_PROPERTY = "wow.manifest.discardHistory"

        /** Where the Manifest baseline lives in the project by default. */
        internal const val BASELINE_FILE = "manifest/baseline.json"

        /** The docs type of the peer contract's variant. */
        internal const val CONTRACT_DOCS_TYPE = "wow-contract"

        /** The oldest Gradle the plugin runs on: the first whose Kotlin DSL reads the plugin's Kotlin 2 metadata. */
        internal val MIN_GRADLE: GradleVersion = GradleVersion.version("9.0")

        /** The oldest Kotlin Gradle plugin the plugin works with: [minimumKotlin] of the Kotlin Wow is built with. */
        internal val minKotlin: String by lazy { minimumKotlin(properties.getProperty("kotlinVersion")) }

        /**
         * The oldest Kotlin that reads the metadata of libraries built with [kotlinVersion]: one minor version before it,
         * whose compiler reads the next minor's metadata. At an x.0 there is no rule from the version alone (the last
         * minor of the major before is not known here), so it is that version itself (#6879). A pre-release suffix
         * (`2.5.0-Beta1`) is read past.
         */
        internal fun minimumKotlin(kotlinVersion: String): String {
            val (major, minor) = kotlinVersion.split('.').take(2).map { it.takeWhile(Char::isDigit).toInt() }
            return if (minor == 0) "$major.0" else "$major.${minor - 1}"
        }

        /**
         * The name of the module at the project [path], which names its Manifest fragment
         * (`META-INF/wow/manifest/<name>.json`): the path's segments as directories (`:eshop:ordering-domain` is
         * `eshop/ordering-domain`), and [ROOT_FRAGMENT] for the root project, a name no project can take. Two paths are
         * two names, since a project's name holds no `/` and starts with no `.` (`:a-b` is `a-b`, `:a:b` is `a/b`); it
         * holds no root project's name, which defaults to the checkout's directory. Two builds of one path give one name,
         * which the merge refuses ([MERGE_TASK]).
         */
        internal fun fragmentName(path: String): String =
            if (path == ":") ROOT_FRAGMENT else path.removePrefix(":").replace(':', '/')

        /** The fragment name of the root project: a project name never starts with a `.`. */
        internal const val ROOT_FRAGMENT = ".root"

        /**
         * The name of the service the module at the project [path] merges, unless its contracts name one: the path's
         * segments joined by `-` (`:eshop:ordering-server` is `eshop-ordering-server`), the root project's [rootName]
         * for the root.
         */
        internal fun defaultServiceName(path: String, rootName: String): String =
            if (path == ":") rootName else path.removePrefix(":").replace(':', '-')

        /** Fails a project at [path] built by a Gradle older than [MIN_GRADLE]. */
        internal fun requireGradle(path: String, gradle: GradleVersion) {
            if (gradle.baseVersion < MIN_GRADLE) {
                throw GradleException(
                    "Project '$path' applies the Wow plugin ($version), which needs Gradle ${MIN_GRADLE.version} or " +
                        "later; this build runs Gradle ${gradle.version}. Upgrade the Gradle wrapper: " +
                        "./gradlew wrapper --gradle-version <version>.",
                )
            }
        }

        /** Fails a project at [path] whose Kotlin Gradle plugin, of version [kotlin], is older than [minKotlin]. */
        internal fun requireKotlin(path: String, kotlin: String) {
            val (major, minor) = kotlin.split('.').take(2).map { it.takeWhile(Char::isDigit).toInt() }
            val (minMajor, minMinor) = minKotlin.split('.').map(String::toInt)
            if (major < minMajor || major == minMajor && minor < minMinor) {
                throw GradleException(
                    "Project '$path' applies the Wow plugin ($version) with the Kotlin Gradle plugin $kotlin; it " +
                        "needs Kotlin $minKotlin or later, whose compiler reads Wow's libraries. Raise kotlin(\"jvm\") " +
                        "to $minKotlin or later.",
                )
            }
        }

        /** Why a module that applies the plugin [id] without the Kotlin JVM plugin fails. */
        internal fun missingKotlinJvm(path: String, id: String = ID): String =
            "Project '$path' applies the Wow plugin ($id) without the Kotlin JVM plugin " +
                "(org.jetbrains.kotlin.jvm), so it would compile no Wow models: the Wow compiler runs as a KSP " +
                "processor of the Kotlin compilation. Apply kotlin(\"jvm\") in the module as well; a module of " +
                "Java sources only needs it too, and its Java sources are then processed."

        /** The version of KSP the markers of the domain and service plugins bring, which [missingKsp] names. */
        internal val kspVersion: String by lazy { properties.getProperty("kspVersion") }

        /** The coordinates of the Spring Boot BOM (`group:artifact:version`) that `wow-spring-boot` imports. */
        internal val springBootBom: String by lazy { properties.getProperty("springBootBom") }

        /**
         * Why a module at [path] that applies the plugin [id] fails when its class path holds no KSP: it came from a
         * parent build script that declares `me.ahoo.wow.api` alone, or a convention plugin on the plugin's jar,
         * neither of which brings KSP as the domain and service plugins' markers do.
         */
        internal fun missingKsp(path: String, id: String): String =
            "Project '$path' applies the Wow plugin ($id) from a class path without the KSP Gradle plugin, which runs " +
                "the Wow compiler. The plugin's marker brings it, but this class path came from elsewhere: a parent " +
                "build script that declares only $API_ID (id(\"$API_ID\") apply false), or a convention plugin that " +
                "depends on wow-gradle-plugin. Add id(\"com.google.devtools.ksp\") version \"$kspVersion\" to the " +
                "module's plugins, or depend on com.google.devtools.ksp:symbol-processing-gradle-plugin:$kspVersion " +
                "beside wow-gradle-plugin."

        private val properties: Properties by lazy {
            Properties().apply {
                WowPlugin::class.java.getResourceAsStream("/META-INF/wow-gradle-plugin.properties")!!.use(::load)
            }
        }

        /** The plugin's version, which is also the version of the Wow modules it adds. */
        internal val version: String by lazy { properties.getProperty("version") }
    }
}

/**
 * `me.ahoo.wow.api`: builds a context's api module ([ApiRole.api]), the commands, events and value classes another
 * service depends on, with the peer contract and the code generated from it. The module declares the domain modules
 * whose contracts it carries, `dependencies { wowContract(project(":shop-domain")) }`, and
 *
 * - becomes a `java-library`, with `api(platform("me.ahoo.wow:wow-bom:<plugin version>"))` and
 *   `api("me.ahoo.wow:wow-api")`, the latter unless it declares `wow-api` itself;
 * - holds its types alone in its own variants and jar, which every module compiles against: its domain modules
 *   compile without waiting for their contract, and another context's domain without waiting for this one's;
 * - assembles `META-INF/wow/contract.json` ([AssembleContract]): the contexts of those contracts whose command and
 *   event classes are all its own; a declared domain module of no contract fails it, naming the module;
 * - with the Kotlin JVM plugin, compiles `<package>.<Context>Contract` per context and `<State>View` per published
 *   state from that contract ([GenerateContractSources], source set [WowPlugin.CONTRACT_SOURCE_SET]);
 * - offers both in its contract jar ([WowPlugin.CONTRACT_JAR_TASK]), its feature `contract` (capability
 *   `<group>:<name>-contract`, [ContractRole]): a module that uses the generated code asks for it with
 *   `wow.contract(...)`, and a service, and the tests, see every api's contract;
 * - validates and packages any `wow { schemaOverrides }` into `META-INF/wow/schema-overrides.json`
 *   ([GenerateSchemaOverrides]) inside its types jar, so downstream domain and service modules discover them
 *   automatically from the classpath;
 * - tells the domain modules it declares, in-build, that it pairs with them (`wowPairingElements`).
 *
 * An api module of no declared domain module is a library of types: it offers no contract and generates nothing beyond
 * its own `META-INF/wow/schema-overrides.json` when declared.
 */
class WowApiPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        WowPlugin.requireGradle(project.path, GradleVersion.current())
        val extension = project.extensions.create(WowPlugin.EXTENSION, WowApiExtension::class.java)
        SourceRoots.track(project)
        ApiRole.api(project, extension)
    }
}

/**
 * `me.ahoo.wow.service`: builds a service module ([ServiceRole.service]): the domain role of `me.ahoo.wow` on its own
 * sources (the processors, routes and models it declares; nothing when it declares none), and the service's
 * Manifest:
 *
 * - [WowPlugin.MERGE_TASK] ([MergeManifest]) merges every fragment on the runtime class path into
 *   `build/wow/manifest.json`, failing on two fragments of one name; the service is the one the contracts of its
 *   contexts name, its own `wow { service }` included, which must agree, else it is named after the project path; its
 *   version is the project's;
 * - [WowPlugin.OPENAPI_TASK] ([GenerateOpenApi]) writes the OpenAPI document of that Manifest's routes into
 *   `build/wow/openapi.json`;
 * - [WowPlugin.HELM_VALUES_TASK] ([GenerateHelmValues]) writes the values of the `wow-service` Helm chart the build
 *   knows into `build/wow/helm/values.yaml`: the service's name, the peers whose contracts are on its runtime class
 *   path, and the route of its Manifest; the deployment's own values go in a file passed after it;
 * - [WowPlugin.DOCKERFILE_TASK] ([GenerateDockerfile]) writes a multi-stage non-root JVM Dockerfile into
 *   `build/wow/docker/Dockerfile` from the service's name, Gradle distribution name, chart `ports` values and any
 *   `wow { docker { … } }` overrides;
 * - [WowPlugin.CHECK_TASK] ([CheckManifestCompatibility]), part of `check`, compares the merged Manifest with the
 *   committed baseline (`manifest/baseline.json`, [WowServiceExtension.manifestBaseline]) and fails, naming
 *   [WowPlugin.UPDATE_BASELINE_TASK], when there is none, on a breaking change within the baseline's compatibility
 *   line (the service's major; a later major, or a pre-release of a major's first version, may break it), and when the
 *   baseline does not record this build's Manifest; [WowPlugin.UPDATE_BASELINE_TASK] ([UpdateManifestBaseline])
 *   records the merged Manifest, without its version, on the line of its major, refusing a break within the line
 *   unless [WowPlugin.ALLOW_BREAKING_PROPERTY] is given with no value or `true` (`=false` refuses), and a change that
 *   leaves the service's own stored history unreadable, on any line and version, unless
 *   [WowPlugin.DISCARD_HISTORY_PROPERTY] is given alike, logging each one it records. [WowPlugin.CHECK_TASK] refuses
 *   such a change on every line and version. The service publishes no Manifest: its contract is the committed
 *   baseline;
 * - registers the test suite [WowPlugin.INTEGRATION_TEST] for the tests that run on containers, outside `check`, unless
 *   the build set up a suite or a source set of that name before.
 *
 * A single-module project, the quickstart's, applies this plugin alone: the module is its domain and its service. It
 * has no api role: a service whose peers compile against its contract splits its commands and events into an api
 * module (`me.ahoo.wow.api`).
 */
class WowServicePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        WowPlugin.requireGradle(project.path, GradleVersion.current())
        val extension = project.extensions.create(WowPlugin.EXTENSION, WowServiceExtension::class.java)
        SourceRoots.track(project)
        DomainRole.domain(project, extension, WowPlugin.SERVICE_ID)
        ServiceRole.service(project, extension)
    }
}
