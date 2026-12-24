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
import { execFileSync } from 'node:child_process';
import { appendFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

// Decides whether documentation-deploy.yml must rebuild Dokka cold or can reuse
// the last cold Dokka artifact produced by a successful documentation-deploy.yml
// run on main (#8469). Reuses only a non-expired workflow artifact from a cold
// documentation-deploy.yml run on main (never an Actions cache, preserving #8464)
// and fails closed to rebuild=true on any error, missing artifact, non-push
// event, or Kotlin/Gradle/Dokka input change since that run's commit.

export const DOKKA_WORKFLOW_PATH = '.github/workflows/documentation-deploy.yml';
export const DOKKA_ARTIFACT_NAME = 'dokka';
export const MIN_ARTIFACT_REMAINING_MS = 2 * 60 * 60 * 1000;
const ALLOWED_SOURCE_EVENTS = new Set([
  'push',
  'schedule',
  'workflow_dispatch',
]);
const HEX_SHA = /^[0-9a-f]{40}$/i;
const NUMERIC_ID = /^\d+$/;
const API_TIMEOUT_MS = 15_000;
const TEST_SOURCE = /(?:^|\/)src\/(?:test|integrationTest|testFixtures)\//;

/**
 * Whether any path in `changedFiles` can affect the HTML output of
 * `./gradlew dokkaGenerateHtml`.
 */
export function needsDokkaRebuild(changedFiles) {
  return changedFiles.some(isDokkaInput);
}

/** Whether one repository-relative path can affect Dokka output. */
export function isDokkaInput(path) {
  if (!path) return false;
  if (path.endsWith('.kts')) return true;
  if (/\.(?:kt|java)$/.test(path)) return !TEST_SOURCE.test(path);
  if (path === 'gradle.properties' || path === 'gradlew') return true;
  if (path.startsWith('gradle/')) return true;
  if (path === 'documentation/docs/public/images/logo.svg') return true;
  if (path === DOKKA_WORKFLOW_PATH) return true;
  if (path.startsWith('.github/gradle/')) return true;
  return false;
}

/**
 * Picks the newest non-expired `dokka` artifact produced by a completed
 * successful `documentation-deploy.yml` run on `main` (never from a fork or
 * unexpected event), with at least `minRemainingMs` left before expiry.
 */
export async function findReusableDokkaArtifact({
  artifacts,
  getRun,
  now = Date.now(),
  minRemainingMs = MIN_ARTIFACT_REMAINING_MS,
  maxRunChecks = 20,
}) {
  const candidates = artifacts
    .filter(artifact => {
      if (!artifact || artifact.name !== DOKKA_ARTIFACT_NAME) return false;
      if (artifact.expired !== false) return false;
      if (!(Number(artifact.size_in_bytes) > 0)) return false;
      const expiresMs = Date.parse(artifact.expires_at ?? '');
      if (!Number.isFinite(expiresMs) || expiresMs - now < minRemainingMs) {
        return false;
      }
      const run = artifact.workflow_run;
      if (!run || run.head_branch !== 'main') return false;
      if (
        run.repository_id != null &&
        run.head_repository_id != null &&
        run.repository_id !== run.head_repository_id
      ) {
        return false;
      }
      if (!NUMERIC_ID.test(String(run.id ?? ''))) return false;
      if (!HEX_SHA.test(String(run.head_sha ?? ''))) return false;
      return true;
    })
    .sort((a, b) => Number(b.workflow_run.id) - Number(a.workflow_run.id));

  let checked = 0;
  for (const artifact of candidates) {
    if (checked >= maxRunChecks) break;
    checked += 1;
    const runId = String(artifact.workflow_run.id);
    const run = await getRun(runId);
    if (!run) continue;
    if (run.path !== DOKKA_WORKFLOW_PATH) continue;
    if (run.status !== 'completed' || run.conclusion !== 'success') continue;
    if (run.head_branch !== 'main') continue;
    if (!ALLOWED_SOURCE_EVENTS.has(run.event)) continue;
    if (run.head_sha !== artifact.workflow_run.head_sha) continue;
    return {
      runId,
      artifactId: String(artifact.id),
      sourceSha: run.head_sha,
      expiresAt: artifact.expires_at,
    };
  }
  return null;
}

/**
 * Computes the Dokka build plan:
 * `{ rebuild: boolean, runId: string, sourceSha: string, reason: string }`.
 */
export async function planDokka({
  eventName,
  headSha,
  listArtifacts,
  getRun,
  isAncestor,
  diffFiles,
  now = Date.now(),
  minRemainingMs = MIN_ARTIFACT_REMAINING_MS,
}) {
  const rebuild = reason => ({
    rebuild: true,
    runId: '',
    sourceSha: '',
    reason,
  });

  if (eventName !== 'push') {
    return rebuild(`event ${eventName || 'unknown'} always rebuilds Dokka`);
  }
  if (!HEX_SHA.test(String(headSha ?? ''))) {
    return rebuild('missing or invalid HEAD SHA');
  }

  let reusable;
  try {
    const artifacts = await listArtifacts();
    reusable = await findReusableDokkaArtifact({
      artifacts,
      getRun,
      now,
      minRemainingMs,
    });
  } catch (error) {
    return rebuild(
      `failed to query previous Dokka artifacts (${error instanceof Error ? error.message : String(error)})`,
    );
  }

  if (!reusable) {
    return rebuild(
      'no valid non-expired Dokka artifact from a successful main run',
    );
  }

  const shortSha = reusable.sourceSha.slice(0, 10);
  let ancestor;
  try {
    ancestor = isAncestor(reusable.sourceSha, headSha);
  } catch (error) {
    return rebuild(
      `failed to check ancestry of ${shortSha} (${error instanceof Error ? error.message : String(error)})`,
    );
  }
  if (!ancestor) {
    return rebuild(
      `previous Dokka commit ${shortSha} is not an ancestor of HEAD`,
    );
  }

  let changed;
  try {
    changed = diffFiles(reusable.sourceSha, headSha);
  } catch (error) {
    return rebuild(
      `failed to diff files since ${shortSha} (${error instanceof Error ? error.message : String(error)})`,
    );
  }
  const triggering = changed.filter(isDokkaInput);
  if (triggering.length > 0) {
    const sample = triggering.slice(0, 3).join(', ');
    const more =
      triggering.length > 3 ? ` (+${triggering.length - 3} more)` : '';
    return rebuild(`Dokka inputs changed since ${shortSha}: ${sample}${more}`);
  }

  return {
    rebuild: false,
    runId: reusable.runId,
    sourceSha: reusable.sourceSha,
    reason: `no Dokka inputs changed since ${shortSha}; reusing run ${reusable.runId}`,
  };
}

/** Formats plan values for `GITHUB_OUTPUT`, stripping control/newline chars. */
export function formatGithubOutputs(plan) {
  const clean = value =>
    String(value ?? '')
      .replace(/[\r\n]+/g, ' ')
      .trim();
  return [
    `rebuild=${plan.rebuild ? 'true' : 'false'}`,
    `run-id=${clean(plan.runId)}`,
    `source-sha=${clean(plan.sourceSha)}`,
    `reason=${clean(plan.reason)}`,
  ].join('\n');
}

async function fetchGitHubJson(url, token) {
  const response = await fetch(url, {
    headers: {
      Accept: 'application/vnd.github+json',
      Authorization: `Bearer ${token}`,
      'X-GitHub-Api-Version': '2022-11-28',
      'User-Agent': 'wow-dokka-reuse',
    },
    signal: AbortSignal.timeout(API_TIMEOUT_MS),
  });
  if (!response.ok) {
    throw new Error(`GitHub API ${response.status} for ${url}`);
  }
  return response.json();
}

function gitIsAncestor(ancestor, descendant, cwd) {
  try {
    execFileSync('git', ['merge-base', '--is-ancestor', ancestor, descendant], {
      cwd,
      stdio: 'ignore',
    });
    return true;
  } catch {
    return false;
  }
}

function gitDiffFiles(baseSha, headSha, cwd) {
  if (baseSha === headSha) return [];
  return execFileSync('git', ['diff', '--name-only', '-z', baseSha, headSha], {
    cwd,
    encoding: 'utf8',
    maxBuffer: 64 * 1024 * 1024,
  })
    .split('\0')
    .filter(Boolean);
}

async function main() {
  const eventName = process.env.GITHUB_EVENT_NAME ?? '';
  const repository = process.env.GITHUB_REPOSITORY ?? '';
  const headSha = process.env.GITHUB_SHA ?? '';
  const token = process.env.GITHUB_TOKEN ?? '';
  const apiUrl = (
    process.env.GITHUB_API_URL ?? 'https://api.github.com'
  ).replace(/\/+$/, '');
  const cwd = process.cwd();

  const plan =
    eventName === 'push' && (!repository || !token)
      ? {
          rebuild: true,
          runId: '',
          sourceSha: '',
          reason: 'missing GITHUB_REPOSITORY or GITHUB_TOKEN',
        }
      : await planDokka({
          eventName,
          headSha,
          listArtifacts: async () => {
            const url = `${apiUrl}/repos/${repository}/actions/artifacts?name=${DOKKA_ARTIFACT_NAME}&per_page=20`;
            const body = await fetchGitHubJson(url, token);
            return Array.isArray(body.artifacts) ? body.artifacts : [];
          },
          getRun: async runId => {
            const url = `${apiUrl}/repos/${repository}/actions/runs/${runId}`;
            return fetchGitHubJson(url, token);
          },
          isAncestor: (ancestor, descendant) =>
            gitIsAncestor(ancestor, descendant, cwd),
          diffFiles: (baseSha, head) => gitDiffFiles(baseSha, head, cwd),
        });

  console.log(`Dokka plan: rebuild=${plan.rebuild} (${plan.reason})`);
  if (process.env.GITHUB_OUTPUT) {
    appendFileSync(process.env.GITHUB_OUTPUT, `${formatGithubOutputs(plan)}\n`);
  }
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  await main();
}
