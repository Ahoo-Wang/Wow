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
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import {
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { ROOT } from './project-version.mjs';
import { scopes } from './ci-scope.mjs';
import { workflowJobs } from './test-support/workflow-jobs.mjs';

const WORKFLOWS = readdirSync(join(ROOT, '.github/workflows'))
  .filter(file => /\.ya?ml$/.test(file))
  .sort();

const INIT_SCRIPT = '.github/gradle/ci-mirror.init.gradle.kts';
const MIRROR_URL =
  'https://maven-central.storage-download.googleapis.com/maven2';

test('CI Gradle mirror init script prepends Google mirror, keeps fallbacks, and stays CI-only', () => {
  const script = readFileSync(join(ROOT, INIT_SCRIPT), 'utf8');
  assert.ok(script.includes(MIRROR_URL), 'missing Google Maven Central mirror');
  assert.match(script, /gradle\.settingsEvaluated\s*\{/);
  assert.match(script, /pluginManagement\.repositories/);
  assert.match(script, /dependencyResolutionManagement\.repositories/);
  assert.match(script, /gradle\.beforeProject\s*\{/);
  assert.match(script, /gradle\.afterProject\s*\{/);
  assert.match(script, /gradlePluginPortal\(\)/);
  assert.match(script, /mavenCentral\(\)/);

  // Local developer build files must never hardcode the CI mirror.
  for (const file of [
    'settings.gradle.kts',
    'build.gradle.kts',
    'gradle.properties',
    'build-logic/wow-gradle-plugin/settings.gradle.kts',
  ]) {
    const content = readFileSync(join(ROOT, file), 'utf8');
    assert.ok(
      !content.includes('storage-download.googleapis.com'),
      `${file} must not reference the CI-only mirror`,
    );
  }

  // #8627 retry properties stay in gradle.properties.
  const props = readFileSync(join(ROOT, 'gradle.properties'), 'utf8');
  assert.match(
    props,
    /^systemProp\.org\.gradle\.internal\.network\.retry\.max\.attempts=6$/m,
  );
  assert.match(
    props,
    /^systemProp\.org\.gradle\.internal\.network\.retry\.initial\.backOff=4000$/m,
  );

  // Editing the init script triggers JVM CI jobs.
  assert.equal(scopes([INIT_SCRIPT]).jvm, true);
});

test('every Gradle CI job installs the CI Maven Central mirror init script in init.d', () => {
  for (const file of WORKFLOWS) {
    const jobs = workflowJobs(file);
    for (const [name, { steps }] of Object.entries(jobs)) {
      const setupIndex = steps.findIndex(step =>
        /gradle\/actions\/setup-gradle@/.test(step),
      );
      const submitIndex = steps.findIndex(step =>
        /gradle\/actions\/dependency-submission@/.test(step),
      );
      if (setupIndex < 0 && submitIndex < 0) continue;

      const mirrorIndex = steps.findIndex(
        step =>
          step.includes(INIT_SCRIPT) &&
          step.includes('${GRADLE_USER_HOME:-$HOME/.gradle}/init.d'),
      );
      assert.ok(
        mirrorIndex >= 0,
        `${file}:${name} runs Gradle without installing ${INIT_SCRIPT}`,
      );
      if (setupIndex >= 0) {
        assert.ok(
          mirrorIndex > setupIndex,
          `${file}:${name} must install ${INIT_SCRIPT} after setup-gradle`,
        );
      }
      if (submitIndex >= 0) {
        assert.ok(
          mirrorIndex < submitIndex,
          `${file}:${name} must install ${INIT_SCRIPT} before dependency-submission`,
        );
      }
    }
  }
});

test('ci.yml shares GRADLE_RO_DEP_CACHE across check and integration shards, and release workflows never use it', () => {
  const ci = workflowJobs('ci.yml');
  for (const [name, publisherShard] of [
    ['check', 'apps'],
    ['integration', 'platform'],
  ]) {
    const { body, steps } = ci[name];
    const restore = steps.find(step => /actions\/cache\/restore@/.test(step));
    const enable = steps.find(step =>
      /Enable shared Gradle read-only dependency cache/.test(step),
    );
    const save = steps.find(step => /actions\/cache\/save@/.test(step));
    assert.ok(restore, `ci.yml:${name} does not restore GRADLE_RO_DEP_CACHE`);
    assert.ok(enable, `ci.yml:${name} does not enable GRADLE_RO_DEP_CACHE`);
    assert.ok(save, `ci.yml:${name} does not save GRADLE_RO_DEP_CACHE`);
    assert.match(
      restore,
      /path: \$\{\{ runner\.temp \}\}\/gradle-ro-dep-cache\/modules-2/,
      `ci.yml:${name} restore path`,
    );
    assert.match(
      save,
      /path: \$\{\{ runner\.temp \}\}\/gradle-ro-dep-cache\/modules-2/,
      `ci.yml:${name} save path`,
    );
    assert.match(
      restore,
      /hashFiles\('gradle\/libs\.versions\.toml'/,
      `ci.yml:${name} cache key must hash gradle/libs.versions.toml`,
    );
    // gradle-plugin sets its own GRADLE_RO_DEP_CACHE (~/.gradle/caches) for
    // TestKit --offline (#8509), so check must not use RUNNER_TEMP RO cache on it.
    if (name === 'check') {
      assert.match(
        restore,
        /matrix\.shard != 'gradle-plugin'/,
        'ci.yml:check restore must skip gradle-plugin shard',
      );
      assert.match(
        enable,
        /matrix\.shard != 'gradle-plugin'/,
        'ci.yml:check enable must skip gradle-plugin shard',
      );
    }
    const publisherMiss = `github\\.ref == 'refs/heads/main' && matrix\\.java == '25' && matrix\\.shard == '${publisherShard}' && steps\\.gradle-ro-cache\\.outputs\\.cache-hit != 'true'`;
    // Publisher leg must not export GRADLE_RO_DEP_CACHE on a cache miss, so
    // ~/.gradle/caches/modules-2 stays self-contained before Stage/Save.
    assert.match(
      enable,
      new RegExp(`!\\(${publisherMiss}\\)`),
      `ci.yml:${name} enable must skip publisher leg on cache miss`,
    );
    // Only main JDK 25 publisher leg saves the shared read-only cache, on miss.
    assert.match(save, new RegExp(publisherMiss), `ci.yml:${name} save guard`);
    assert.match(
      body,
      /echo "GRADLE_RO_DEP_CACHE=\$\{RUNNER_TEMP\}\/gradle-ro-dep-cache" >> "\$GITHUB_ENV"/,
      `ci.yml:${name} exports GRADLE_RO_DEP_CACHE`,
    );
  }

  for (const file of [
    'image-deploy.yml',
    'package-deploy.yml',
    'documentation-deploy.yml',
    'dependency-submission.yml',
  ]) {
    const text = readFileSync(join(ROOT, '.github/workflows', file), 'utf8');
    assert.doesNotMatch(
      text,
      /GRADLE_RO_DEP_CACHE|gradle-ro-dep/,
      `${file} must not use GRADLE_RO_DEP_CACHE`,
    );
  }
});

test('every playwright install --with-deps step falls back without --with-deps on apt failures', () => {
  for (const file of WORKFLOWS) {
    const jobs = workflowJobs(file);
    for (const [name, { steps }] of Object.entries(jobs)) {
      for (const step of steps) {
        if (!/playwright install --with-deps/.test(step)) continue;
        assert.match(
          step,
          /::warning::/,
          `${file}:${name} playwright --with-deps fallback must emit ::warning::`,
        );
        assert.match(
          step,
          /playwright install (?:chromium|"\$BROWSER")/,
          `${file}:${name} playwright --with-deps must fall back to playwright install without --with-deps`,
        );
      }
    }
  }
});

test('GA e2e OTel agent download prefers Google Maven Central mirror with Central fallback and rc-drill probes retry (#8792)', () => {
  const cluster = readFileSync(join(ROOT, '.github/ga-e2e/cluster.sh'), 'utf8');
  const agentFn = /agent\(\)\s*\{[\s\S]*?\n\}/.exec(cluster)?.[0] ?? '';
  assert.ok(agentFn, '.github/ga-e2e/cluster.sh has no agent() function');
  const mirrorPos = agentFn.indexOf(MIRROR_URL);
  const centralPos = agentFn.indexOf('https://repo1.maven.org/maven2');
  assert.ok(mirrorPos >= 0, 'agent() must try Google Maven Central mirror');
  assert.ok(
    centralPos > mirrorPos,
    'agent() must fall back to repo1.maven.org after the mirror',
  );
  assert.match(
    agentFn,
    /sha256sum -c -/,
    'agent() must keep SHA-256 verification',
  );

  const releaseLib = readFileSync(
    join(ROOT, 'test/rc-drill/lib/release.sh'),
    'utf8',
  );
  assert.match(
    releaseLib,
    /curl\s+-fsS\s+--retry\s+\d+[^\n]*https:\/\/repo1\.maven\.org\/maven2\/me\/ahoo\/wow\/\$pom/,
    'rc-drill Maven Central probe must retry transient 429/5xx responses',
  );
});

test('GA e2e pulls each base image with a few tries before it builds, and the build itself after (#10071)', () => {
  const cluster = readFileSync(join(ROOT, '.github/ga-e2e/cluster.sh'), 'utf8');
  const pullBases = /pull_bases\(\)\s*\{[\s\S]*?\n\}/.exec(cluster)?.[0] ?? '';
  assert.ok(
    pullBases,
    '.github/ga-e2e/cluster.sh has no pull_bases() function',
  );
  const imagesFn = /images\(\)\s*\{[\s\S]*?\n\}/.exec(cluster)?.[0] ?? '';
  assert.ok(
    imagesFn.indexOf('pull_bases') >= 0 &&
      imagesFn.indexOf('pull_bases') < imagesFn.indexOf('docker build'),
    'images() pulls the bases before it builds',
  );
  const dir = mkdtempSync(join(tmpdir(), 'pull-bases-'));
  try {
    writeFileSync(
      join(dir, 'Dockerfile'),
      [
        'ARG BASE=registry.example/jdk:25@sha256:def',
        'ARG OTHER="registry.example/tool:2" NONE',
        'ARG GONE=registry.example/gone:1',
        'ARG GONE',
        'FROM registry.example/base:1@sha256:abc AS base',
        'FROM base AS build',
        'FROM --platform=$BUILDPLATFORM ${BASE}',
        'FROM $OTHER',
        'FROM ${NONE}',
        'FROM ${GONE}',
        'ARG LATE=registry.example/late:1',
        'FROM ${LATE}',
        'FROM scratch',
        'FROM eclipse-temurin:25',
        '',
      ].join('\n'),
    );
    // A docker that fails the first `failures` pulls, and records each.
    writeFileSync(
      join(dir, 'docker'),
      '#!/bin/bash\nn=$(cat "$DIR/count" 2>/dev/null || echo 0); echo $((n + 1)) > "$DIR/count"\n' +
        'echo "$*" >> "$DIR/pulls"\n[ "$n" -ge "$FAILURES" ]\n',
      { mode: 0o755 },
    );
    const run = (failures, files = ['$DIR/Dockerfile'], path = dir) => {
      rmSync(join(dir, 'count'), { force: true });
      rmSync(join(dir, 'pulls'), { force: true });
      const result = spawnSync(
        'bash',
        [
          '-c',
          `set -euo pipefail\nlog() { echo "$*"; }\n${pullBases}\n` +
            files.map(file => `pull_bases "${file}"`).join('\n'),
        ],
        {
          env: {
            ...process.env,
            PATH: `${path}:${process.env.PATH}`,
            DIR: dir,
            FAILURES: String(failures),
            PULL_RETRY_SECONDS: '0',
          },
          encoding: 'utf8',
        },
      );
      return {
        status: result.status,
        pulls: existsSync(join(dir, 'pulls'))
          ? readFileSync(join(dir, 'pulls'), 'utf8').trim().split('\n')
          : [],
        log: result.stdout,
      };
    };
    // Two resets, then each real base once. A reference made of a global ARG (one before the first FROM) is its
    // default, which is what the build uses (no --build-arg is passed); a stage name, an ARG with no default (or
    // declared again without one), one declared after a FROM (not global) and scratch are left to the build.
    const twice = run(2);
    assert.deepEqual(
      { status: twice.status, pulls: twice.pulls },
      {
        status: 0,
        pulls: [
          'pull -q registry.example/base:1@sha256:abc',
          'pull -q registry.example/base:1@sha256:abc',
          'pull -q registry.example/base:1@sha256:abc',
          'pull -q registry.example/jdk:25@sha256:def',
          'pull -q registry.example/tool:2',
          'pull -q eclipse-temurin:25',
        ],
      },
    );
    // The eShop images build FROM ${BASE_IMAGE}: their base is pulled too, and before any of them is built.
    const eshop = readFileSync(
      join(ROOT, 'deploy/eshop-catalog/Dockerfile'),
      'utf8',
    );
    const eshopBase = /^ARG BASE_IMAGE=(\S+)$/m.exec(eshop)?.[1];
    assert.ok(
      eshopBase,
      'deploy/eshop-catalog/Dockerfile has an ARG BASE_IMAGE default',
    );
    assert.deepEqual(
      run(0, [join(ROOT, 'deploy/eshop-catalog/Dockerfile')]).pulls,
      [`pull -q ${eshopBase}`],
    );
    // Three: the build is not tried on a base that never came, and the log names it.
    const failed = run(3);
    assert.equal(failed.status, 1);
    assert.match(
      failed.log,
      /pull registry\.example\/base:1@sha256:abc failed 3 times/,
    );
    // An awk that cannot read the Dockerfile fails the step: it does not turn the pre-pull off in silence.
    const broken = join(dir, 'broken');
    mkdirSync(broken);
    writeFileSync(join(broken, 'awk'), '#!/bin/sh\nexit 2\n', { mode: 0o755 });
    writeFileSync(join(broken, 'docker'), readFileSync(join(dir, 'docker')), {
      mode: 0o755,
    });
    const unread = run(0, undefined, broken);
    assert.deepEqual(
      { failed: unread.status !== 0, pulls: unread.pulls },
      { failed: true, pulls: [] },
    );
    // Each reference once in a run, over every Dockerfile IMAGES builds: the eight images share one base, and a pull
    // of a local image still asks the registry.
    const dockerfiles = [
      ...cluster.matchAll(/^ {2}"[^|"]+\|([^|"]+)\|([^|"]*)"$/gm),
    ].map(([, context, dockerfile]) =>
      join(ROOT, dockerfile || `${context}/Dockerfile`),
    );
    assert.equal(dockerfiles.length, 8, 'cluster.sh builds eight images');
    assert.deepEqual(run(0, dockerfiles).pulls, [`pull -q ${eshopBase}`]);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('nightly/dispatch Gradle runs disable test retries and every retry block keeps failOnPassedAfterRetry = true', () => {
  const build = readFileSync(join(ROOT, 'build.gradle.kts'), 'utf8');
  assert.match(
    build,
    /val testRetryEnabled = isInCI &&\s+providers\.gradleProperty\("wow\.test\.retry"\)\.orNull\?\.lowercase\(\) != "false" &&\s+providers\.environmentVariable\("WOW_TEST_NO_RETRY"\)\.orNull\?\.lowercase\(\) !in setOf\("true", "1"\)/,
    'build.gradle.kts must disable retries when -Pwow.test.retry=false or WOW_TEST_NO_RETRY=true|1',
  );
  const retryBlocks = [...build.matchAll(/^ {8}retry \{[\s\S]*?^ {8}\}/gm)].map(
    ([block]) => block,
  );
  assert.equal(
    build.match(/\bretry\s*\{/g)?.length ?? 0,
    retryBlocks.length,
    'every retry block in build.gradle.kts must be matched and checked',
  );
  assert.equal(
    retryBlocks.length,
    2,
    'build.gradle.kts configures retry on unit and integration Test tasks',
  );
  for (const block of retryBlocks) {
    assert.match(
      block,
      /if \(testRetryEnabled\) \{\s+maxRetries = 2\s+maxFailures = 20\s+\} else \{\s+maxRetries = 0\s+\}\s+failOnPassedAfterRetry = true/,
      'retry block must enable retries only when testRetryEnabled is true, set maxRetries = 0 otherwise, and keep failOnPassedAfterRetry = true',
    );
  }

  const listed = spawnSync('git', ['ls-files', '*.gradle.kts'], {
    cwd: ROOT,
    encoding: 'utf8',
  });
  assert.equal(listed.status, 0, listed.stderr);
  const otherRetryFiles = listed.stdout
    .split('\n')
    .filter(
      file =>
        file && file !== 'build.gradle.kts' && !file.startsWith('skills/'),
    )
    .filter(file =>
      /\bretry\s*\{/.test(readFileSync(join(ROOT, file), 'utf8')),
    );
  assert.deepEqual(
    otherRetryFiles,
    [],
    'no other tracked Gradle script may define an ungated retry block',
  );

  const ci = readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8');
  assert.equal(
    ci.match(/WOW_TEST_NO_RETRY/g)?.length ?? 0,
    1,
    'ci.yml must declare WOW_TEST_NO_RETRY once at workflow level without job overrides',
  );
  assert.match(
    ci,
    /^ {2}WOW_TEST_NO_RETRY: \$\{\{ github\.event_name == 'workflow_dispatch' \}\}$/m,
    'ci.yml must disable Gradle test retries on workflow_dispatch (nightly / release admission) full runs',
  );

  const mongoCluster = readFileSync(
    join(ROOT, '.github/workflows/mongo-cluster.yml'),
    'utf8',
  );
  assert.equal(
    mongoCluster.match(/WOW_TEST_NO_RETRY/g)?.length ?? 0,
    1,
    'mongo-cluster.yml must declare WOW_TEST_NO_RETRY once at workflow level without job overrides',
  );
  assert.match(
    mongoCluster,
    /^ {2}WOW_TEST_NO_RETRY: 'true'$/m,
    'mongo-cluster.yml must disable Gradle test retries on nightly/dispatched runs',
  );
});

test('Helm chart validate caches schemas per Kubernetes version and retries only transient download errors', () => {
  const chartScript = readFileSync(join(ROOT, '.github/helm/chart.sh'), 'utf8');
  const validateFn =
    /validate\(\)\s*\{[\s\S]*?\n\}/.exec(chartScript)?.[0] ?? '';
  assert.ok(validateFn, '.github/helm/chart.sh has no validate() function');
  const dir = mkdtempSync(join(tmpdir(), 'helm-validate-'));
  try {
    const bin = join(dir, 'helm-tools');
    mkdirSync(bin);
    writeFileSync(
      join(bin, 'kubeconform'),
      [
        '#!/usr/bin/env bash',
        'set -euo pipefail',
        'n=$(cat "$DIR/count" 2>/dev/null || echo 0)',
        'n=$((n + 1))',
        'echo "$n" > "$DIR/count"',
        'echo "$*" >> "$DIR/calls"',
        'case "$MODE" in',
        '  transient)',
        '    if [ "$n" -le "$FAILURES" ]; then',
        '      echo "stdin - Service s failed validation: failed downloading schema at https://raw.githubusercontent.com/example: giving up after 3 attempt(s)"',
        '      echo "Summary: 12 resources found parsing stdin - Valid: 11, Invalid: 0, Errors: 1, Skipped: 0"',
        '      exit 1',
        '    fi',
        '    echo "Summary: 12 resources found parsing stdin - Valid: 12, Invalid: 0, Errors: 0, Skipped: 0"',
        '    ;;',
        '  invalid1)',
        '    echo "stdin - Deployment bad failed validation: failed downloading schema"',
        '    echo "Summary: 2 resources found parsing stdin - Valid: 0, Invalid: 1, Errors: 1, Skipped: 0"',
        '    exit 1',
        '    ;;',
        '  invalid10)',
        '    echo "stdin - Deployment bad failed validation: failed downloading schema"',
        '    echo "Summary: 11 resources found parsing stdin - Valid: 0, Invalid: 10, Errors: 1, Skipped: 0"',
        '    exit 1',
        '    ;;',
        '  nondownload)',
        '    echo "stdin - CustomThing x failed validation: could not find schema for CustomThing"',
        '    echo "Summary: 1 resources found parsing stdin - Valid: 0, Invalid: 0, Errors: 1, Skipped: 0"',
        '    exit 1',
        '    ;;',
        '  *) exit 2 ;;',
        'esac',
        '',
      ].join('\n'),
      { mode: 0o755 },
    );

    const run = (mode, failures = 0, versions = '1.27.16', invocations = 1) => {
      rmSync(join(dir, 'count'), { force: true });
      rmSync(join(dir, 'calls'), { force: true });
      const invoke = Array.from(
        { length: invocations },
        () => 'printf "kind: Service\\n" | validate',
      ).join('\n');
      const result = spawnSync(
        'bash',
        [
          '-c',
          `set -euo pipefail\nbin="${bin}"\nKUBERNETES_VERSIONS="${versions}"\nCRDS_CATALOG=testsha\nlog() { echo "[chart] $*"; }\n${validateFn}\n${invoke}`,
        ],
        {
          env: {
            ...process.env,
            DIR: dir,
            MODE: mode,
            FAILURES: String(failures),
            KUBECONFORM_RETRY_SECONDS: '0',
          },
          encoding: 'utf8',
        },
      );
      return {
        status: result.status,
        stdout: result.stdout,
        stderr: result.stderr,
        calls: existsSync(join(dir, 'calls'))
          ? readFileSync(join(dir, 'calls'), 'utf8').trim().split('\n')
          : [],
      };
    };

    // (1) One transient download failure recovers on attempt 2.
    const recovered = run('transient', 1);
    assert.equal(recovered.status, 0);
    assert.equal(recovered.calls.length, 2);
    assert.match(recovered.stdout, /Valid: 12, Invalid: 0, Errors: 0/);

    // (2) Five transient download failures fail non-zero and emit kubeconform output on stderr.
    const exhausted = run('transient', 5);
    assert.notEqual(exhausted.status, 0);
    assert.equal(exhausted.calls.length, 5);
    assert.match(exhausted.stderr, /failed downloading schema/);

    // (3) Real schema rejections (Invalid: 1 and Invalid: 10) fail immediately on attempt 1 even alongside download errors.
    for (const mode of ['invalid1', 'invalid10']) {
      const invalid = run(mode);
      assert.notEqual(invalid.status, 0);
      assert.equal(
        invalid.calls.length,
        1,
        `${mode} must fail immediately without retrying`,
      );
      assert.match(invalid.stderr, /Invalid: (?:1|10)/);
    }

    // (4) Non-download errors fail immediately on attempt 1.
    const nonDownload = run('nondownload');
    assert.notEqual(nonDownload.status, 0);
    assert.equal(nonDownload.calls.length, 1);
    assert.match(nonDownload.stderr, /could not find schema/);

    // (5) Each Kubernetes version gets its own -cache directory, reused across consecutive renders.
    const multi = run('transient', 0, '1.27.16 1.37.0', 2);
    assert.equal(multi.status, 0);
    assert.equal(multi.calls.length, 4);
    const cacheOf = call => /-cache (\S+)/.exec(call)?.[1];
    const cache127a = cacheOf(multi.calls[0]);
    const cache137a = cacheOf(multi.calls[1]);
    const cache127b = cacheOf(multi.calls[2]);
    const cache137b = cacheOf(multi.calls[3]);
    assert.equal(cache127a, join(bin, 'schemas/1.27.16'));
    assert.equal(cache137a, join(bin, 'schemas/1.37.0'));
    assert.notEqual(cache127a, cache137a);
    assert.equal(cache127b, cache127a);
    assert.equal(cache137b, cache137a);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('gcp-cache-warm.yml does not cancel in-progress cache warms', () => {
  const warm = readFileSync(
    join(ROOT, '.github/workflows/gcp-cache-warm.yml'),
    'utf8',
  );
  assert.match(
    warm,
    /^concurrency:\n(?: {2}#.*\n)* {2}group: \$\{\{ github\.workflow \}\}-\$\{\{ github\.ref \}\}\n {2}cancel-in-progress: false$/m,
    'gcp-cache-warm.yml must set cancel-in-progress: false to avoid wasting booted cache-writer VMs',
  );
});

test('ci.yml runs :runtime:testOnSpringdocJackson in parallel on JDK 25 without skipping JDK 21 or other modules', () => {
  const ci = workflowJobs('ci.yml');
  const springdoc = ci['check-runtime-springdoc'];
  assert.ok(springdoc, 'ci.yml has no check-runtime-springdoc job');
  assert.match(
    springdoc.body,
    /^ {4}name: Check \(runtime-springdoc\)$/m,
    'check-runtime-springdoc job name',
  );
  assert.match(
    springdoc.body,
    /^ {4}runs-on: ubuntu-latest$/m,
    'check-runtime-springdoc must run on free ubuntu-latest',
  );
  assert.match(
    springdoc.body,
    /contains\(fromJSON\(needs\.scope\.outputs\.check-shards\), 'runtime'\)/,
    'check-runtime-springdoc must trigger whenever runtime is in check-shards',
  );
  assert.match(
    springdoc.body,
    /cache-read-only: true/,
    'check-runtime-springdoc must keep Gradle cache read-only',
  );
  assert.match(
    springdoc.body,
    /\.\/gradlew :runtime:testOnSpringdocJackson "-Pwow\.test\.java=25"[\s\S]*JAVA_HOME_25_X64/,
    'check-runtime-springdoc must run :runtime:testOnSpringdocJackson on JDK 25',
  );
  assert.ok(
    ci['ci-gate'].needs.includes('check-runtime-springdoc'),
    'ci-gate must require check-runtime-springdoc',
  );

  // Check (runtime) excludes :runtime:testOnSpringdocJackson ONLY for the runtime shard on JDK 25.
  const jdk25Step = ci.check.steps.find(step =>
    step.includes("if: matrix.java == '25'"),
  );
  const jdk21Step = ci.check.steps.find(step =>
    step.includes("if: matrix.java == '21'"),
  );
  assert.ok(jdk25Step && jdk21Step);
  assert.match(
    jdk25Step,
    /if \[ "\$SHARD" = runtime \]; then\n\s+extra\+=\(-x :runtime:testOnSpringdocJackson\)\n\s+fi/,
    'JDK 25 check step must exclude :runtime:testOnSpringdocJackson only when SHARD is runtime',
  );
  assert.doesNotMatch(
    jdk21Step,
    /testOnSpringdocJackson/,
    'JDK 21 check step must still run :runtime:testOnSpringdocJackson',
  );

  // Confirm build.gradle.kts disables JaCoCo on testOnSpringdocJackson (zero Codecov impact),
  // and check-runtime-springdoc's job timeout exceeds the check-shard Gradle task timeout (#10317, #11630).
  const build = readFileSync(join(ROOT, 'build.gradle.kts'), 'utf8');
  assert.match(
    build,
    /tasks\.register<Test>\(SPRINGDOC_JACKSON_TEST\)[\s\S]*?extensions\.configure<JacocoTaskExtension>\s*\{\s*isEnabled = false\s*\}/,
  );
  const jobTimeout = Number(
    /^ {4}timeout-minutes:\s*(\d+)$/m.exec(springdoc.body)?.[1],
  );
  const taskTimeout = Number(
    /configure\(moduleProjects \+ checkedTools\)[\s\S]*?else \{\s*Duration\.ofMinutes\((\d+)\)\s*\}/.exec(
      build,
    )?.[1],
  );
  assert.ok(
    Number.isFinite(jobTimeout) &&
      Number.isFinite(taskTimeout) &&
      jobTimeout > taskTimeout,
    `check-runtime-springdoc timeout-minutes (${jobTimeout}) must exceed check-shard Gradle test timeout (${taskTimeout}m)`,
  );
});

test('ci.yml wires wow.runtime.test.maxParallelForks for runtime unit tests without touching wow.test.maxParallelForks', () => {
  const ci = workflowJobs('ci.yml');
  const springdoc = ci['check-runtime-springdoc'];
  assert.ok(springdoc, 'ci.yml has no check-runtime-springdoc job');
  assert.match(
    springdoc.body,
    /\.\/gradlew :runtime:testOnSpringdocJackson[\s\S]*?-Pwow\.runtime\.test\.maxParallelForks=4\b/,
    'check-runtime-springdoc must pass -Pwow.runtime.test.maxParallelForks=4',
  );
  assert.doesNotMatch(
    springdoc.body,
    /-Pwow\.test\.maxParallelForks=/,
    'check-runtime-springdoc must not override wow.test.maxParallelForks',
  );

  const jdk25Step = ci.check.steps.find(step =>
    step.includes("if: matrix.java == '25'"),
  );
  assert.ok(jdk25Step, 'ci.yml check job has no JDK 25 step');
  assert.match(
    jdk25Step,
    /\.\/gradlew :check :code-coverage-report:coverageReport[\s\S]*?-Pwow\.runtime\.test\.maxParallelForks=8\b/,
    'JDK 25 check step must pass -Pwow.runtime.test.maxParallelForks=8',
  );
  assert.doesNotMatch(
    jdk25Step,
    /-Pwow\.test\.maxParallelForks=/,
    'JDK 25 check step must not override wow.test.maxParallelForks',
  );
});

/** The jobs that keep their Gradle build outputs, each with the prefix of its cache keys. */
const BUILD_OUTPUTS = {
  check: 'gradle-build-v1-${{ runner.os }}-check-${{ matrix.shard }}-',
  integration:
    'gradle-build-v1-${{ runner.os }}-integration-${{ matrix.shard }}-',
  'check-runtime-springdoc': 'gradle-build-v1-${{ runner.os }}-springdoc-',
};

test('each Gradle job of main saves its build outputs, and every run but a dispatch restores them', () => {
  const ci = workflowJobs('ci.yml');
  const onMain =
    "github.event_name == 'push' && github.ref == 'refs/heads/main'";
  for (const [name, prefix] of Object.entries(BUILD_OUTPUTS)) {
    const { steps } = ci[name];
    const at = text => steps.findIndex(step => step.includes(text));
    const enable = at(
      'name: Enable shared Gradle read-only dependency cache\n',
    );
    const restore = at('name: Restore the build outputs\n');
    const mark = at('gradle-build-outputs.sh mark\n');
    const firstBuild = at('./gradlew :');
    const lastBuild = steps.findLastIndex(step =>
      /\.\/gradlew (?!--stop)/.test(step),
    );
    const stage = at('gradle-build-outputs.sh stage\n');
    const save = at('name: Save the build outputs\n');
    const order = { enable, restore, mark, firstBuild, lastBuild, stage, save };
    // A job that builds once has one step as its first build and its last.
    assert.ok(
      enable >= 0 &&
        enable < restore &&
        restore < mark &&
        mark < firstBuild &&
        firstBuild <= lastBuild &&
        lastBuild < stage &&
        stage < save,
      `ci.yml:${name} steps are out of order: ${JSON.stringify(order)}`,
    );
    // The dependency cache is staged from the same Gradle home, before the outputs are pruned.
    if (name !== 'check-runtime-springdoc') {
      const roSave = at(
        'name: Save shared Gradle read-only dependency cache\n',
      );
      assert.ok(
        roSave >= 0 && roSave < stage,
        `ci.yml:${name} must save the dependency cache (${roSave}) before it stages the build outputs (${stage})`,
      );
    }

    // A dispatch retries no test, which is no input of a test task: a pass restored there would hide a flaky test.
    assert.ok(
      steps[restore].includes(
        "\n        if: github.event_name != 'workflow_dispatch'\n",
      ),
      `ci.yml:${name} must restore the build outputs in every run but a dispatch`,
    );
    assert.ok(
      steps[restore].includes('\n        id: build-outputs\n'),
      `ci.yml:${name} build outputs id`,
    );
    assert.ok(
      steps[restore].includes(
        ` key: ${prefix}\${{ github.sha }}-\${{ github.run_attempt }}\n`,
      ),
      `ci.yml:${name} build outputs key`,
    );
    const restoreKeys = /^ {10}restore-keys: \|\n((?: {12}.*\n)+)/m.exec(
      steps[restore],
    )?.[1];
    assert.deepEqual(
      restoreKeys?.trim().split(/\n\s*/),
      name === 'check-runtime-springdoc'
        ? [prefix, 'gradle-build-v1-${{ runner.os }}-check-runtime-']
        : [prefix],
      `ci.yml:${name} build outputs restore-keys`,
    );
    for (const step of [steps[restore], steps[save]])
      assert.match(
        step,
        /^ {10}path: ~\/\.gradle\/caches\/build-cache-1$/m,
        `ci.yml:${name} build outputs path`,
      );
    assert.ok(
      steps[save].includes(
        ' key: ${{ steps.build-outputs.outputs.cache-primary-key }}\n',
      ),
      `ci.yml:${name} must save under the key it asked for`,
    );

    // Only main writes, a failed job too: its outputs are the next run's start.
    assert.ok(
      steps[mark].includes(` if: ${onMain}\n`),
      `ci.yml:${name} mark guard`,
    );
    // Without a checkout there is no script to run.
    assert.ok(
      steps[stage].includes(
        ` if: \${{ !cancelled() && ${onMain} && hashFiles('gradlew') != '' }}\n`,
      ),
      `ci.yml:${name} stage guard`,
    );
    for (const line of [
      '        id: staged-outputs',
      '        env:',
      '          JOB_STATUS: ${{ job.status }}',
      '          RESTORED_KEY: ${{ steps.build-outputs.outputs.cache-matched-key }}',
    ])
      assert.ok(
        steps[stage].includes(`\n${line}\n`),
        `ci.yml:${name} stage step lacks "${line.trim()}"`,
      );
    assert.ok(
      steps[save].includes(
        " if: ${{ !cancelled() && steps.staged-outputs.outputs.changed == 'true' }}\n",
      ),
      `ci.yml:${name} save guard`,
    );
  }
});

test("no job's build output prefix starts another's", () => {
  // A restore key takes the newest entry whose key it starts, so such a job would restore another's outputs.
  const ci = readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8');
  const lists = [...ci.matchAll(/^ +# all-shards: \[([^\]]+)\]$/gm)];
  assert.equal(lists.length, 2, 'the shards of check, then of integration');
  const [check, integration] = lists.map(([, list]) => list.split(', '));
  const prefixes = [
    ...check.map(shard =>
      BUILD_OUTPUTS.check.replace('${{ matrix.shard }}', shard),
    ),
    ...integration.map(shard =>
      BUILD_OUTPUTS.integration.replace('${{ matrix.shard }}', shard),
    ),
    BUILD_OUTPUTS['check-runtime-springdoc'],
  ];
  assert.equal(prefixes.length, 13);
  for (const [i, a] of prefixes.entries())
    for (const [j, b] of prefixes.entries())
      assert.ok(i === j || !a.startsWith(b), `${b} starts ${a}`);
});

test('a newer push does not cancel the run that saves the caches', () => {
  const ci = readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8');
  assert.match(
    ci,
    /^ {2}cancel-in-progress: \$\{\{ github\.event_name == 'pull_request' \}\}$/m,
    'ci.yml must cancel only the older runs of a pull request',
  );
});

/** The jobs that only read the build outputs, each with the check shard whose outputs it takes. */
const BUILD_OUTPUT_READERS = {
  architecture: 'host',
  'view-store-contract': 'apps',
  'eshop-web-e2e': 'apps',
  'ops-console-e2e': 'apps',
  'catalog-console-e2e': 'apps',
  'migrate-data-image': 'apps',
  'helm-kind': 'apps',
  'migration-hostile': 'apps',
};

test('the jobs that save the Gradle home leave the build outputs out of it', () => {
  const ci = workflowJobs('ci.yml');
  const setupGradle = name =>
    ci[name].steps.find(step =>
      step.startsWith('uses: gradle/actions/setup-gradle@'),
    );
  const writer =
    /^ {10}cache-read-only: \$\{\{ github\.ref != 'refs\/heads\/main' \}\}$/m;
  for (const name of [
    'check',
    'integration',
    'view-store-contract',
    'eshop-web-e2e',
  ]) {
    assert.match(
      setupGradle(name),
      writer,
      `ci.yml:${name} must save the Gradle home on main`,
    );
    assert.match(
      setupGradle(name),
      /^ {10}gradle-home-cache-excludes: \|\n {12}caches\/build-cache-1$/m,
      `ci.yml:${name} must leave caches/build-cache-1 out of the Gradle home`,
    );
  }

  // A Gradle build of its own: no gradle-build-v1 cache holds its outputs, so its Gradle home keeps them.
  assert.match(setupGradle('axon-server'), writer);
  assert.doesNotMatch(
    setupGradle('axon-server'),
    /gradle-home-cache-excludes/,
    'ci.yml:axon-server must keep its build outputs in its Gradle home',
  );
  assert.doesNotMatch(
    ci['axon-server'].body,
    /Restore the build outputs|gradle-build-outputs\.sh/,
    "ci.yml:axon-server must not take the repository build's outputs",
  );
});

test("each secondary Gradle job reads a check shard's build outputs, but in a dispatch, and saves none", () => {
  const ci = workflowJobs('ci.yml');
  for (const [name, shard] of Object.entries(BUILD_OUTPUT_READERS)) {
    const { body, steps } = ci[name];
    const at = text => steps.findIndex(step => step.includes(text));
    const enable = at(
      'name: Enable shared Gradle read-only dependency cache\n',
    );
    const restore = at('name: Restore the build outputs\n');
    const firstBuild = steps.findIndex(step =>
      /\.\/gradlew |test\/migration-rehearsal\/rehearsal\/hostile\.sh/.test(
        step,
      ),
    );
    const order = { enable, restore, firstBuild };
    assert.ok(
      enable >= 0 && enable < restore && restore < firstBuild,
      `ci.yml:${name} steps are out of order: ${JSON.stringify(order)}`,
    );

    const prefix = `gradle-build-v1-\${{ runner.os }}-check-${shard}-`;
    for (const line of [
      // As in the jobs that save them: a pass restored in a dispatch would hide a flaky test.
      "        if: github.event_name != 'workflow_dispatch'",
      '          path: ~/.gradle/caches/build-cache-1',
      `          key: ${prefix}\${{ github.sha }}-\${{ github.run_attempt }}`,
    ])
      assert.ok(
        steps[restore].includes(`\n${line}\n`),
        `ci.yml:${name} build outputs step lacks "${line.trim()}"`,
      );
    const restoreKeys = /^ {10}restore-keys: \|\n((?: {12}.*\n)+)/m.exec(
      steps[restore],
    )?.[1];
    assert.deepEqual(
      restoreKeys?.trim().split(/\n\s*/),
      [prefix],
      `ci.yml:${name} build outputs restore-keys`,
    );

    assert.doesNotMatch(
      body,
      /gradle-build-outputs\.sh|name: Save the build outputs/,
      `ci.yml:${name} must only read the build outputs`,
    );
  }
});

test('the build outputs are restored with the same pinned action as the dependency cache', () => {
  const dependencyPins = new Set();
  const outputPins = {};
  for (const [name, { steps }] of Object.entries(workflowJobs('ci.yml')))
    for (const step of steps) {
      const title = /^name: (.*)$/m.exec(step)?.[1];
      const pin = /^ {8}uses: actions\/cache\/restore@(\S+)/m.exec(step)?.[1];
      if (title === 'Restore shared Gradle read-only dependency cache')
        dependencyPins.add(pin);
      if (title === 'Restore the build outputs') outputPins[name] = pin;
    }
  assert.equal(dependencyPins.size, 1, 'one commit restores the dependencies');
  const [sha] = dependencyPins;
  assert.match(sha, /^[0-9a-f]{40}$/);
  const jobs = { ...BUILD_OUTPUTS, ...BUILD_OUTPUT_READERS };
  assert.deepEqual(Object.keys(outputPins).sort(), Object.keys(jobs).sort());
  for (const [name, pin] of Object.entries(outputPins))
    assert.equal(pin, sha, `ci.yml:${name} build outputs restore commit`);
});

test('all check-shard Test tasks bound hangs with JUnit timeouts, thread dumps, and task timeouts below their CI job timeouts (#11630)', () => {
  const build = readFileSync(join(ROOT, 'build.gradle.kts'), 'utf8');
  assert.match(
    build,
    /val AUDIT_TEST_TASKS = setOf\(AUDIT_TEST, AUDIT_SPRINGDOC_JACKSON_TEST\)/,
    'build.gradle.kts must define AUDIT_TEST_TASKS with auditTest and auditTestOnSpringdocJackson',
  );
  assert.doesNotMatch(
    build,
    /configure\(checkShards\.getValue\("runtime"\)\)/,
    'check-shard test timeout guard must not be narrowed to the runtime check shard',
  );

  const exclusionsMatch = /^val NON_CHECK_TEST_TASKS = setOf\(([^)]+)\)/m.exec(
    build,
  );
  assert.ok(
    exclusionsMatch,
    'build.gradle.kts must declare NON_CHECK_TEST_TASKS for non-check long-running suites',
  );
  const excludedTaskNames = new Set(
    exclusionsMatch[1]
      .split(',')
      .map(part => part.trim())
      .map(part =>
        part === 'WowTestLayer.INTEGRATION.taskName'
          ? 'integrationTest'
          : part.replace(/^"|"$/g, ''),
      ),
  );
  assert.deepEqual(
    [...excludedTaskNames].sort(),
    ['clusterTest', 'integrationTest', 'soakTest'],
    'only integrationTest, soakTest, and clusterTest may be excluded from check-shard test timeouts',
  );

  const block =
    /^configure\(moduleProjects \+ checkedTools\) \{[\s\S]*?^\}/m.exec(
      build,
    )?.[0] ?? '';
  assert.ok(
    block,
    'build.gradle.kts must configure check-shard timeout guards across moduleProjects + checkedTools',
  );
  assert.match(
    block,
    /tasks\.withType<Test>\(\)\.configureEach \{/,
    'timeout guard must configure all Test tasks lazily via configureEach',
  );
  assert.match(
    block,
    /if \(name in NON_CHECK_TEST_TASKS\) return@configureEach/,
    'timeout guard must cover every check-shard Test task (including signatureTest and clusterUnitTest) by excluding only NON_CHECK_TEST_TASKS',
  );
  for (const [prop, value] of [
    ['junit.jupiter.execution.timeout.default', '5 m'],
    ['junit.jupiter.execution.timeout.mode', 'disabled_on_debug'],
    ['junit.jupiter.execution.timeout.thread.mode.default', 'SEPARATE_THREAD'],
    ['junit.jupiter.execution.timeout.threaddump.enabled', 'true'],
  ]) {
    assert.ok(
      block.includes(`systemProperty("${prop}", "${value}")`),
      `check-shard timeout block must set ${prop}=${value}`,
    );
  }
  assert.match(
    block,
    /addTestOutputListener[\s\S]*?" will be interrupted\."[\s\S]*?logger\.lifecycle/,
    'check-shard timeout block must forward JUnit thread-dump output to the build log',
  );

  // Every Test task wired into `check` across tracked build scripts must NOT be in NON_CHECK_TEST_TASKS.
  const listed = spawnSync('git', ['ls-files', '*build.gradle.kts'], {
    cwd: ROOT,
    encoding: 'utf8',
  });
  assert.equal(listed.status, 0, listed.stderr);
  const checkWiredTasks = [];
  for (const file of listed.stdout
    .split('\n')
    .filter(f => f && !f.startsWith('skills/'))) {
    const content = readFileSync(join(ROOT, file), 'utf8');
    for (const [, varName, taskName] of content.matchAll(
      /val\s+(\w+)\s*=\s*tasks\.register<Test>\("([^"]+)"\)/g,
    )) {
      if (
        new RegExp(
          `tasks\\.named\\((?:LifecycleBasePlugin\\.CHECK_TASK_NAME|"check")\\)\\s*\\{[\\s\\S]*?dependsOn\\([^)]*\\b${varName}\\b`,
        ).test(content)
      ) {
        checkWiredTasks.push(`${file}:${taskName}`);
        assert.ok(
          !excludedTaskNames.has(taskName),
          `check-wired Test task ${file}:${taskName} must not be excluded by NON_CHECK_TEST_TASKS`,
        );
      }
    }
  }
  assert.ok(
    checkWiredTasks.includes(
      'test/architecture/build.gradle.kts:signatureTest',
    ) &&
      checkWiredTasks.includes(
        'examples/eshop/e2e/build.gradle.kts:clusterUnitTest',
      ),
    `control check: expected signatureTest and clusterUnitTest in check-wired Test tasks, saw ${JSON.stringify(checkWiredTasks)}`,
  );

  const timeoutMatch =
    /timeout = if \(name in AUDIT_TEST_TASKS \|\| project\.path == ":architecture"\) \{\s*Duration\.ofMinutes\((\d+)\)\s*\} else \{\s*Duration\.ofMinutes\((\d+)\)\s*\}/.exec(
      block,
    );
  assert.ok(
    timeoutMatch,
    'check-shard timeout block must configure distinct Gradle Test task timeouts for architecture/audit tasks and general check tasks',
  );
  const archAuditTimeout = Number(timeoutMatch[1]);
  const defaultTaskTimeout = Number(timeoutMatch[2]);
  assert.ok(
    Number.isFinite(archAuditTimeout) &&
      archAuditTimeout > 0 &&
      Number.isFinite(defaultTaskTimeout) &&
      defaultTaskTimeout > 0,
    'check-shard Gradle Test task timeouts must be positive minutes',
  );

  const ci = workflowJobs('ci.yml');
  for (const [jobName, expectedMaxTaskTimeout] of [
    ['check', defaultTaskTimeout],
    ['check-runtime-springdoc', defaultTaskTimeout],
    ['architecture', archAuditTimeout],
  ]) {
    const jobTimeout = Number(
      /^ {4}timeout-minutes:\s*(\d+)$/m.exec(ci[jobName].body)?.[1],
    );
    assert.ok(
      Number.isFinite(jobTimeout) && jobTimeout > expectedMaxTaskTimeout,
      `ci.yml:${jobName} timeout-minutes (${jobTimeout}) must exceed its Gradle test task timeout (${expectedMaxTaskTimeout}m)`,
    );
  }
});

test('ci.yml aborts stalled git HTTP fetches before job timeouts via top-level GIT_HTTP_LOW_SPEED_* env vars (#11653)', () => {
  const ci = readFileSync(join(ROOT, '.github/workflows/ci.yml'), 'utf8');
  const topEnv = /^env:\n([\s\S]*?)^jobs:/m.exec(ci)?.[1] ?? '';
  assert.ok(topEnv, 'ci.yml must declare a top-level env block before jobs');

  assert.equal(
    ci.match(/^\s+GIT_HTTP_LOW_SPEED_LIMIT:/gm)?.length ?? 0,
    1,
    'ci.yml must declare GIT_HTTP_LOW_SPEED_LIMIT once at workflow level without job overrides',
  );
  assert.equal(
    ci.match(/^\s+GIT_HTTP_LOW_SPEED_TIME:/gm)?.length ?? 0,
    1,
    'ci.yml must declare GIT_HTTP_LOW_SPEED_TIME once at workflow level without job overrides',
  );
  assert.match(
    topEnv,
    /^ {2}GIT_HTTP_LOW_SPEED_LIMIT: '1000'$/m,
    "ci.yml top-level env must set GIT_HTTP_LOW_SPEED_LIMIT: '1000'",
  );
  const lowSpeedTimeMatch = /^ {2}GIT_HTTP_LOW_SPEED_TIME: '(\d+)'$/m.exec(
    topEnv,
  );
  assert.ok(
    lowSpeedTimeMatch,
    'ci.yml top-level env must set GIT_HTTP_LOW_SPEED_TIME to a quoted integer number of seconds',
  );
  const lowSpeedTimeSeconds = Number(lowSpeedTimeMatch[1]);
  assert.equal(
    lowSpeedTimeSeconds,
    30,
    "ci.yml top-level env must set GIT_HTTP_LOW_SPEED_TIME: '30'",
  );

  const docsLayout = workflowJobs('ci.yml')['docs-layout'];
  assert.ok(docsLayout, 'ci.yml must define docs-layout job');
  const docsLayoutTimeoutMinutes = Number(
    /^ {4}timeout-minutes:\s*(\d+)$/m.exec(docsLayout.body)?.[1],
  );
  // Three checkout attempts at lowSpeedTimeSeconds plus backoff headroom must fit inside docs-layout's job timeout.
  assert.ok(
    Number.isFinite(docsLayoutTimeoutMinutes) &&
      docsLayoutTimeoutMinutes * 60 > lowSpeedTimeSeconds * 3 + 30,
    `docs-layout timeout (${docsLayoutTimeoutMinutes}m) must leave room for three ${lowSpeedTimeSeconds}s git HTTP low-speed retries plus backoff`,
  );
});

test('nightly.yml runs minimum-supported PostgreSQL and MongoDB integration tests matching MIN_VERSION constants', () => {
  const postgresMin = /const val MIN_VERSION: String = "([^"]+)"/.exec(
    readFileSync(
      join(
        ROOT,
        'backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/PostgresServerVersion.kt',
      ),
      'utf8',
    ),
  )?.[1];
  const mongoMin = /const val MIN_VERSION: String = "([^"]+)"/.exec(
    readFileSync(
      join(
        ROOT,
        'backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/MongoServerVersion.kt',
      ),
      'utf8',
    ),
  )?.[1];
  assert.equal(postgresMin, '15');
  assert.equal(mongoMin, '7.0');

  const nightlyJobs = workflowJobs('nightly.yml');
  const minDb = nightlyJobs['minimum-databases'];
  assert.ok(minDb, 'nightly.yml must define a minimum-databases job');
  assert.match(minDb.body, /WOW_TEST_NO_RETRY:\s*'true'/);
  // Each module runs on its own database: the image stands right below the module in the matrix, but for the comment
  // Renovate reads, which workflowJobs leaves out.
  const images = {
    postgres: `postgres:${postgresMin}\\.\\d+-alpine@sha256:[0-9a-f]{64}`,
    mongo: `mongo:${mongoMin.replace('.', '\\.')}\\.\\d+@sha256:[0-9a-f]{64}`,
  };
  for (const [module, image] of Object.entries(images))
    assert.match(
      minDb.body,
      new RegExp(`^ +module: ${module}\\n +image: ${image}$`, 'm'),
      `${module} runs on its own minimum image`,
    );
  for (const field of ['database', 'module', 'image'])
    assert.equal(
      minDb.body.match(new RegExp(`^ +(?:- )?${field}: `, 'gm')).length,
      Object.keys(images).length,
      `one ${field} for each entry of the matrix`,
    );
  // One step takes both from the matrix and runs the tests on them: an `env` of another step reaches no command here.
  const [step, ...others] = minDb.steps.filter(text =>
    text.includes('":$MODULE:integrationTest"'),
  );
  assert.ok(step, 'a step of minimum-databases runs the integration tests');
  assert.deepEqual(others, [], 'and no other does');
  assert.match(step, /^ +MODULE: \$\{\{ matrix\.module \}\}$/m);
  assert.match(step, /^ +IMAGE: \$\{\{ matrix\.image \}\}$/m);
  // The words behind `./gradlew`, up to a comment or the next command.
  const command =
    /^ +(?:run: )?\.\/gradlew((?: +(?!#)(?:"[^"\n]*"|'[^'\n]*'|[^\s"';&|])+)+)/m;
  const word = /(?:"[^"]*"|'[^']*'|[^\s"'])+/g;
  const gradleArguments = text => {
    const words = command.exec(text.replace(/ *\\\n */g, ' '))?.[1];
    return words?.match(word) ?? [];
  };
  const image = '"-Dwow-test.$MODULE.image=${IMAGE%%:*}@${IMAGE##*@}"';
  for (const argument of ['":$MODULE:integrationTest"', image])
    assert.ok(
      gradleArguments(step).includes(argument),
      `./gradlew takes ${argument}`,
    );
  for (const before of ['# ', '; echo ', '&& echo ', '| echo ']) {
    const text = step.replace(image, () => `${before}${image}`);
    assert.ok(!gradleArguments(text).includes(image), `behind ${before}`);
  }
});

test('soak.yml fails a soak that passed without a report that shows every invariant kept, and only that one', () => {
  const { steps } = workflowJobs('soak.yml').soak;
  const stepNamed = name =>
    steps.find(step => step.startsWith(`name: ${name}\n`));
  const summarize = stepNamed('Summarize the report');
  assert.match(stepNamed('Soak'), /^ {8}id: soak$/m);
  assert.match(summarize, /^ {10}SOAK: \$\{\{ steps\.soak\.outcome \}\}$/m);
  for (const step of [
    summarize,
    stepNamed('Upload the report, the logs and the thread dumps'),
  ])
    assert.match(step, /^ {8}if: always\(\)$/m);
  const script = /^ {8}run: \|\n((?: {10}.*\n|\n)+)/m
    .exec(summarize)[1]
    .replace(/^ {10}/gm, '');

  const kept = { name: 'orders-settle', ok: true, checked: 12, violations: 0 };
  const reportOf = (violations, ...invariants) =>
    JSON.stringify({ violations, invariants });
  /** Runs the step after a soak that ended `soak` and wrote `written`, or no report when null. */
  const run = (soak, written) => {
    const dir = mkdtempSync(join(tmpdir(), 'soak-summary-'));
    try {
      const reports = join(dir, 'examples/eshop/e2e/build/eshop-soak');
      mkdirSync(reports, { recursive: true });
      if (written !== null)
        writeFileSync(join(reports, 'report-20261231-010203.json'), written);
      const summary = join(dir, 'summary.md');
      // As GitHub runs a `run:` that names no shell.
      const { status, stdout, stderr } = spawnSync(
        'bash',
        ['-e', '-c', script],
        {
          cwd: dir,
          env: { ...process.env, SOAK: soak, GITHUB_STEP_SUMMARY: summary },
          encoding: 'utf8',
        },
      );
      return { status, stdout, stderr, summary: readFileSync(summary, 'utf8') };
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  };

  const unchecked = run('success', null);
  assert.equal(unchecked.status, 1, unchecked.stderr);
  assert.match(unchecked.stdout, /^::error::.*no report-\*\.json/m);
  assert.match(unchecked.summary, /^No soak report was written/);
  // The Soak step has already failed the job, or never ran: its own log says why.
  for (const soak of ['failure', 'cancelled', 'skipped']) {
    const { status, stdout, summary } = run(soak, null);
    assert.equal(status, 0, soak);
    assert.doesNotMatch(stdout, /::error::/, soak);
    assert.match(summary, /^No soak report was written/, soak);
  }
  // One invariant that had nothing to check does not undo the others.
  const idle = { ...kept, name: 'parked-empty', checked: 0 };
  for (const soak of ['success', 'failure']) {
    const { status, stderr, summary } = run(soak, reportOf(0, kept, idle));
    assert.equal(status, 0, `${soak}: ${stderr}`);
    assert.match(summary, /^### eShop soak: 0 violations$/m, soak);
    assert.match(summary, /^\| `orders-settle` \| true \| 12 \| 0 \|$/m, soak);
  }
  // A report that shows no invariant checked is no report of a pass.
  for (const malformed of [
    '',
    '{"violations":0,',
    '{"violations":0}',
    reportOf(0),
    reportOf(0, {}),
    reportOf(0, kept, {}),
    reportOf(0, kept, null),
    reportOf('0', kept),
    reportOf(-1, kept),
    reportOf(0, { ...kept, name: '' }),
    reportOf(0, { ...kept, ok: 'true' }),
    reportOf(0, { ...kept, checked: '12' }),
    reportOf(0, kept, { ...kept, checked: -1 }),
    reportOf(0, { ...kept, violations: null }),
    reportOf(0, { ...kept, checked: 0 }),
    reportOf(0, idle, idle),
  ]) {
    const passed = run('success', malformed);
    assert.equal(passed.status, 1, `${malformed}: ${passed.stderr}`);
    assert.match(passed.stdout, /^::error::.*malformed/m, malformed);
    assert.match(passed.summary, /^The soak report .* is malformed/, malformed);
    // Of a soak that did not pass, the step still lets the upload keep what it wrote.
    for (const soak of ['failure', 'cancelled', 'skipped']) {
      const { status, stdout, summary } = run(soak, malformed);
      assert.equal(status, 0, `${soak}: ${malformed}`);
      assert.doesNotMatch(stdout, /::error::/, `${soak}: ${malformed}`);
      assert.match(summary, /^The soak report .* is malformed/, malformed);
    }
  }
  // Two reports in one file are none, though each is well-formed and the last,
  // for which alone `jq -e` would answer, shows a pass.
  const failing = reportOf(1, { ...kept, ok: false, violations: 1 });
  const passing = reportOf(0, kept);
  for (const both of [`${failing}\n${passing}\n`, `${passing}${passing}`]) {
    const passed = run('success', both);
    assert.equal(passed.status, 1, `${both}: ${passed.stderr}`);
    assert.match(passed.stdout, /^::error::.*malformed/m, both);
    assert.match(passed.summary, /^The soak report .* is malformed/, both);
    const failed = run('failure', both);
    assert.equal(failed.status, 0, `${both}: ${failed.stderr}`);
    assert.doesNotMatch(failed.stdout, /::error::/, both);
    assert.match(failed.summary, /^The soak report .* is malformed/, both);
  }
  // A report that contradicts the pass fails it, and its table still shows where.
  for (const [violated, row] of [
    [
      reportOf(1, { ...kept, ok: false, checked: 5, violations: 1 }),
      '| `orders-settle` | false | 5 | 1 |',
    ],
    [reportOf(1, kept), '| `orders-settle` | true | 12 | 0 |'],
    [
      reportOf(0, kept, { ...idle, ok: false }),
      '| `parked-empty` | false | 0 | 0 |',
    ],
    [
      reportOf(0, { ...kept, violations: 1 }),
      '| `orders-settle` | true | 12 | 1 |',
    ],
  ]) {
    const passed = run('success', violated);
    assert.equal(passed.status, 1, `${violated}: ${passed.stderr}`);
    assert.match(passed.stdout, /^::error::.*shows a violation/m, violated);
    assert.ok(passed.summary.includes(row), passed.summary);
    const failed = run('failure', violated);
    assert.equal(failed.status, 0, `${violated}: ${failed.stderr}`);
    assert.doesNotMatch(failed.stdout, /::error::/, violated);
    assert.ok(failed.summary.includes(row), failed.summary);
  }
});
