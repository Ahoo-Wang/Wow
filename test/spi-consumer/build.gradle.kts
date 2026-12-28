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

description = "Wow SPI consumer: a third-party store on the public SPI alone, run through StoreTck"

// A store as a backend outside Wow writes it, in a project that opts in to nothing (`userProjects`): if the store
// SPI it implements or the query facet it gives reached an internal or experimental type, this would not compile.
// Its Store holds snapshots only (so StoreTck's log specs skip here by design, not as a gap); AcmeLogCompileTest.kt
// also compiles a minimal EventLog and an `EventLog by` wrapper against `@WowSpi` alone to verify public type closure.
// Never published; outside the ABI checks.
dependencies {
    implementation(project(":spi"))
    implementation(project(":query"))
    testImplementation(project(":tck"))
    testImplementation(project(":query-tck"))
}

// AcmeQueryBackendTck runs QueryBackendSpec, whose ReferenceRoundingTable reads the query language reference.
tasks.named<Test>("test") {
    inputs.files(rootProject.fileTree("documentation/docs") { include("*/reference/query-language.md") })
        .withPropertyName("queryLanguageReference")
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .ignoreEmptyDirectories()
}
