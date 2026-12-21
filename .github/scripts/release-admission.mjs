/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import { tookNewBaselines } from './ci-run.mjs';
import { workflowCheckShards, workflowShards } from './integration-shards.mjs';
import {
  compareVersions,
  parseVersion,
  readProjectVersion,
} from './project-version.mjs';

// Admits a release of the commit checked out at HEAD, the commit of a v* tag:
//
// 1. The commit is on main or on a maintenance branch (release-x.y), so a tag
//    cannot ship a commit that no pull request brought in. The 9.x line
//    releases from v9, with its own copy of this script.
// 2. Every workflow in REQUIRED has a completed full run on exactly this
//    commit, and its gate job (plus every JVM test job for ci.yml) passed in
//    it. Only manual dispatch runs count: a dispatch run has no base to diff
//    against, so its scope job turns every job on, whereas a push run tests
//    only what that push changed. Evaluating the gate and required jobs
//    directly (rather than the run's overall conclusion) keeps advisory jobs
//    outside ci-gate, such as coverage-trend, from blocking a release (#8814).
//    When the commit has no dispatch run yet, other than one that took new
//    screenshot baselines (which compares none), admission dispatches one on
//    the release tag and waits for it.
// 3. Breaking changes ship only in x.Y.0: when any commit since the previous
//    v* tag is a breaking conventional commit, or its pull request carries the
//    `breaking-change` label, the release must be x.Y.0. The label catches
//    what a title does not say: pr-labeler adds it for a `!` title, a
//    BREAKING CHANGE footer, the PR template's breaking box or a
//    `## Breaking` section in the description (breaking-label.mjs), and a
//    reviewer adds it by hand to a break the author did not mark.
// 4. An x.Y.0 release names every breaking change in its notes: each
//    breaking pull request's `#number` appears in the body of the GitHub
//    release of the tag (published or draft, outside HTML comments), so none
//    is left out of "Breaking" and a GA release can stay a draft until
//    release-notes publishes it after admission and all checks pass (#8814).
//    Only the commits on main itself count (first parent), not
//    history imported through a merge. A commit is tied to its pull request
//    by the `(#N)` a squash merge appends to the subject: a rebase merge, or
//    a subject whose `(#N)` was edited away, is caught only by its own `!` or
//    BREAKING CHANGE footer (typescript/RELEASING.md「发版准入」).
//
// ci.yml is the one CI workflow; its dispatch run turns every scope on, the
// JVM jobs included, with their tests on JDK 25 and, as the floor, on JDK 21.
// It is the release's test gate: the release workflow's preflight runs no
// tests of its own, only the build, signing and check of what is published
// (publicationCheck) and the npm packages'. So beside `ci-gate`, which also
// passes a job its scope skipped, admission requires that run's JVM test jobs
// by name (jvmTestJobs): every check and integration shard of the run's
// ci.yml, on each JDK of TEST_JDKS, ran and passed. Together the shards are
// `./gradlew :check :integrationTest` (integration-shards.mjs holds them to
// build.gradle.kts).

/** Workflows that must pass in full on the release commit, with their gate job. */
export const REQUIRED = [{ workflow: 'ci.yml', gate: 'ci-gate' }];

/**
 * Page size for `actions/runs/<id>/jobs`: `per_page=100` straddles GitHub's ~10s
 * API gateway timeout on 66-job CI runs and intermittently fails with HTTP 502;
 * `per_page=30` stays well within it (#8296).
 */
export const JOBS_PER_PAGE = 30;

const TRANSIENT_HTTP_5XX = /\bHTTP 5\d{2}\b/;

/** Whether a `gh api` failure reports a transient GitHub API HTTP 5xx error. */
export function isTransientServerError(error) {
  const detail = [error?.stderr, error?.message]
    .filter(value => value != null)
    .map(value =>
      Buffer.isBuffer(value) ? value.toString('utf8') : String(value),
    )
    .join('\n');
  return TRANSIENT_HTTP_5XX.test(detail);
}

const defaultExecPages = path =>
  execFileSync('gh', ['api', '--paginate', '--slurp', path], {
    encoding: 'utf8',
    maxBuffer: 20 * 1024 * 1024,
    stdio: ['ignore', 'pipe', 'pipe'],
  });

const defaultExecJson = path =>
  execFileSync('gh', ['api', path], {
    encoding: 'utf8',
    maxBuffer: 20 * 1024 * 1024,
    stdio: ['ignore', 'pipe', 'pipe'],
  });

async function retryOnServerError(
  path,
  run,
  {
    sleep = ms => new Promise(resolve => setTimeout(resolve, ms)),
    maxAttempts = 4,
    baseDelayMs = 1000,
    log = message => console.warn(message),
  } = {},
) {
  for (let attempt = 1; ; attempt++) {
    try {
      return JSON.parse(run(path));
    } catch (error) {
      if (!isTransientServerError(error) || attempt >= maxAttempts) throw error;
      const delayMs = baseDelayMs * 2 ** (attempt - 1);
      log(
        `gh api ${path} failed with transient 5xx (attempt ${attempt}/${maxAttempts}); retrying in ${delayMs}ms`,
      );
      await sleep(delayMs);
    }
  }
}

/**
 * Reads all JSON pages of `path` via `gh api --paginate --slurp`, retrying
 * transient HTTP 5xx errors with exponential backoff up to `maxAttempts` (#8296).
 */
export async function fetchPages(
  path,
  { exec = defaultExecPages, ...retry } = {},
) {
  return retryOnServerError(path, exec, retry);
}

/**
 * Reads one JSON payload from `path` via `gh api`, retrying transient HTTP 5xx
 * errors with exponential backoff up to `maxAttempts`.
 */
export async function fetchJson(
  path,
  { exec = defaultExecJson, ...retry } = {},
) {
  return retryOnServerError(path, exec, retry);
}

/**
 * Returns the numbers of merged pull requests carrying `breaking-change` updated
 * on or after `since` (YYYY-MM-DD or ISO-8601 timestamp). Uses the uncapped REST
 * issues endpoint rather than the Search API (which caps at 1,000 results).
 */
export async function fetchBreakingPullRequests(
  repo,
  since,
  { pages = fetchPages } = {},
) {
  const sinceIso = since.includes('T') ? since : `${since}T00:00:00Z`;
  const path =
    `repos/${repo}/issues?state=closed&labels=breaking-change` +
    `&since=${encodeURIComponent(sinceIso)}&per_page=100`;
  const all = (await pages(path)).flat();
  return new Set(
    all
      .filter(item => Boolean(item.pull_request?.merged_at))
      .map(item => item.number),
  );
}

/**
 * Reads the release notes body for `tag` from a published GitHub release, or
 * falls back to a draft release targeting `tag` (#8814). Returns `undefined`
 * when neither exists.
 */
export async function fetchReleaseNotes(
  repo,
  tag,
  { json = fetchJson, pages = fetchPages } = {},
) {
  try {
    return (await json(`repos/${repo}/releases/tags/${tag}`)).body ?? '';
  } catch (error) {
    if (!/\b404\b|Not Found/.test(`${error?.stderr ?? error?.message ?? ''}`))
      throw error;
  }
  const releases = (await pages(`repos/${repo}/releases?per_page=100`)).flat();
  const match = releases
    .filter(release => release.tag_name === tag)
    .sort(
      (a, b) =>
        Number(Boolean(a.draft)) - Number(Boolean(b.draft)) ||
        (b.id ?? 0) - (a.id ?? 0),
    )[0];
  return match ? (match.body ?? '') : undefined;
}

/** Remote branches a release commit may come from. */
const RELEASE_BRANCH = /^origin\/(?:main|release-\d+\.\d+)$/;

/** Some remote branch containing the commit is main or a release-x.y line. */
export function requireReleaseBranch(branches, sha) {
  assert.ok(
    branches.some(branch => RELEASE_BRANCH.test(branch.trim())),
    `${sha} is on neither main nor a release-x.y branch (found: ${branches.join(', ') || 'none'})`,
  );
}

/**
 * The newest manual dispatch run of a workflow for exactly this commit that
 * ran its tests whole: one that took new screenshot baselines compared none.
 */
export function latestRun(runs, sha) {
  return runs
    .filter(
      run =>
        run.head_sha === sha &&
        run.event === 'workflow_dispatch' &&
        !tookNewBaselines(run),
    )
    .sort((a, b) => b.id - a.id)[0];
}

export function requireCompletedRun(run, sha, workflow = REQUIRED[0].workflow) {
  assert.ok(
    run && run.status === 'completed',
    `${workflow}: the latest workflow_dispatch run for ${sha} must complete` +
      (run
        ? ` (run ${run.html_url ?? run.id} is ${run.conclusion ?? run.status})`
        : ''),
  );
}

export function requireSuccessfulJob(jobs, name = REQUIRED[0].gate, run) {
  const latest = jobs
    .filter(job => job.name === name)
    .sort((a, b) => b.id - a.id)[0];
  const hint = run
    ? ` (run ${run.html_url ?? run.id}; re-run its failed jobs, then re-run this release)`
    : '';
  assert.ok(
    latest && latest.status === 'completed' && latest.conclusion === 'success',
    `${name}: must pass in that run${hint}`,
  );
}

/**
 * Admits a workflow_dispatch run by checking that the run completed and that
 * its gate job and every required job passed, without failing on advisory jobs
 * outside the gate (such as ci.yml's coverage-trend, #8814).
 */
export function requireAdmittedRun(
  run,
  jobs,
  {
    sha,
    workflow = REQUIRED[0].workflow,
    gate = REQUIRED[0].gate,
    requiredJobs = [],
  } = {},
) {
  requireCompletedRun(run, sha, workflow);
  requireSuccessfulJob(jobs, gate, run);
  for (const name of requiredJobs) requireSuccessfulJob(jobs, name, run);
}

/** The JDKs a full ci.yml run tests the JVM on: 25, as Wow runs (D368), and 21, the floor (D29). */
export const TEST_JDKS = ['25', '21'];

/**
 * The JVM test jobs of a full run of `workflow` (ci.yml's text): the check
 * and integration jobs of each shard, on each of TEST_JDKS, by the names
 * ci.yml gives them (`Check (host)`, `Integration Test (eshop) / JDK 21`).
 */
export function jvmTestJobs(workflow) {
  const legs = job => shard =>
    TEST_JDKS.map(
      java => `${job} (${shard})${java === '25' ? '' : ` / JDK ${java}`}`,
    );
  return [
    ...workflowCheckShards(workflow).flatMap(legs('Check')),
    ...workflowShards(workflow)
      .map(({ shard }) => shard)
      .flatMap(legs('Integration Test')),
  ];
}

const BREAKING_SUBJECT = /^[a-z]+(?:\([^)]*\))?!:/i;
const BREAKING_FOOTER = /^BREAKING[ -]CHANGE:/m;

/** A conventional commit marked breaking by `!` or by a BREAKING CHANGE footer. */
export function isBreaking(message) {
  const [subject = '', ...body] = message.split('\n');
  return (
    BREAKING_SUBJECT.test(subject) || BREAKING_FOOTER.test(body.join('\n'))
  );
}

/** The highest v* tag below the release version, ignoring tags that are not x.y.z. */
export function previousReleaseTag(tags, version) {
  const release = parseVersion(version);
  return tags
    .map(tag => ({ tag, version: parseVersion(tag) }))
    .filter(
      ({ tag, version: parsed }) =>
        tag.startsWith('v') &&
        parsed &&
        parsed.prerelease === undefined &&
        compareVersions(parsed, release) < 0,
    )
    .sort((a, b) => compareVersions(b.version, a.version))[0]?.tag;
}

/** The pull request a squash commit came from: the last `(#123)` of its subject. */
export function pullRequestOf(message) {
  const match = /\(#(\d+)\)\s*$/.exec(message.split('\n')[0]);
  return match ? Number(match[1]) : undefined;
}

/**
 * A commit is breaking when it says so (`!`, BREAKING CHANGE footer) or its
 * pull request is in `labelled`, the pull requests carrying `breaking-change`.
 */
export function isBreakingCommit(commit, labelled = new Set()) {
  const pr = pullRequestOf(commit.message);
  return isBreaking(commit.message) || (pr !== undefined && labelled.has(pr));
}

/**
 * Breaking commits may only ship in x.Y.0. Returns the offending commit
 * subjects so the failure names them.
 */
export function requireBreakingChangesInMinor(
  version,
  commits,
  labelled = new Set(),
) {
  const breaking = commits.filter(commit => isBreakingCommit(commit, labelled));
  const parsed = parseVersion(version);
  assert.ok(parsed, `not a version: ${version}`);
  assert.ok(
    breaking.length === 0 || parsed.patch === 0,
    `${version}: breaking changes since the previous release ship only in x.Y.0; bump to ${parsed.major}.${parsed.minor + 1}.0:\n${breaking
      .map(
        commit =>
          `  ${commit.sha.slice(0, 9)} ${commit.message.split('\n')[0]}`,
      )
      .join('\n')}`,
  );
  return breaking;
}

/**
 * The breaking commits the release notes do not name: a commit's pull request
 * number (`#123`), or its short SHA when it has none, must appear in `notes`
 * outside an HTML comment, which the release page does not show.
 */
export function missingFromNotes(breaking, rawNotes) {
  const notes = rawNotes.replace(/<!--[\s\S]*?(?:-->|$)/g, '');
  return breaking.filter(commit => {
    const pr = pullRequestOf(commit.message);
    return pr === undefined
      ? !notes.includes(commit.sha.slice(0, 9))
      : !new RegExp(`#${pr}(?!\\d)`).test(notes);
  });
}

/**
 * Every stable release (`x.y.z`, no pre-release suffix) must already have
 * non-empty, non-placeholder release notes on GitHub (draft or published)
 * before publishing — including the first stable release of a new major line
 * where `previousReleaseTag` is `undefined` (such as `10.0.0` GA).
 */
export function requireStableReleaseNotes(version, rawNotes) {
  assert.ok(
    rawNotes !== undefined,
    `${version}: stable releases require a GitHub release (draft or published) with release notes before publishing; create a draft release from typescript/RELEASE_NOTES_TEMPLATE.md first`,
  );
  const visible = rawNotes.replace(/<!--[\s\S]*?(?:-->|$)/g, '').trim();
  assert.ok(
    visible.length > 0,
    `${version}: the GitHub release notes are empty (only comments or whitespace); fill in the release notes before publishing`,
  );
  const placeholderHeading = /(?:^|\n)##\s+What is in it\s*$/;
  assert.ok(
    !placeholderHeading.test(visible),
    `${version}: the GitHub release notes still contain the unedited placeholder section "## What is in it"; replace it with actual release notes before publishing`,
  );
}

/** Every breaking change of an x.Y.0 is named in its release notes. */
export function requireBreakingChangesInNotes(version, breaking, notes) {
  const missing = missingFromNotes(breaking, notes ?? '');
  assert.ok(
    notes !== undefined || breaking.length === 0,
    `${version}: ${breaking.length} breaking change(s) since the previous release, and the tag has no GitHub release with notes; create a draft GitHub release from typescript/RELEASE_NOTES_TEMPLATE.md first`,
  );
  assert.ok(
    missing.length === 0,
    `${version}: the release notes do not name these breaking changes; list each under "Breaking", or on its "Pre-release changes" line (typescript/RELEASING.md「发布说明」), then re-run:\n${missing
      .map(
        commit =>
          `  ${commit.sha.slice(0, 9)} ${commit.message.split('\n')[0]}`,
      )
      .join('\n')}`,
  );
}

/**
 * Commits in previous..HEAD, excluding merge commits themselves; with
 * `firstParent`, only the commits on the release branch itself.
 */
function commitsSince(previous, { firstParent = false } = {}) {
  const log = execFileSync(
    'git',
    [
      'log',
      firstParent ? '--first-parent' : '--no-merges',
      '--format=%H%x00%B%x1e',
      `${previous}..HEAD`,
    ],
    { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 },
  );
  return log
    .split('\x1e')
    .map(record => record.replace(/^\n/, ''))
    .filter(Boolean)
    .map(record => {
      const [sha, message] = record.split('\0');
      return { sha, message: message.trim() };
    });
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const sha = execFileSync('git', ['rev-parse', 'HEAD'], {
    encoding: 'utf8',
  }).trim();
  const repo = process.env.GITHUB_REPOSITORY;
  // The ref a missing run is dispatched on: the release tag.
  const ref = process.env.ADMISSION_REF;
  assert.match(sha, /^[a-f0-9]{40}$/);
  assert.match(repo ?? '', /^[\w.-]+\/[\w.-]+$/);
  assert.match(ref ?? '', /^refs\/tags\/v/, 'ADMISSION_REF must be a v* tag');
  const version = readProjectVersion();

  requireReleaseBranch(
    execFileSync(
      'git',
      [
        'branch',
        '--remotes',
        '--contains',
        'HEAD',
        '--format=%(refname:short)',
      ],
      { encoding: 'utf8' },
    )
      .split('\n')
      .filter(Boolean),
    sha,
  );
  console.log(`${sha} is on main or a release-x.y branch`);

  const pages = path => fetchPages(path);
  const runOf = async workflow =>
    latestRun(
      (
        await pages(
          `repos/${repo}/actions/workflows/${workflow}/runs?head_sha=${sha}&event=workflow_dispatch&per_page=100`,
        )
      ).flatMap(page => page.workflow_runs),
      sha,
    );

  // Dispatch the full runs this commit lacks; a run that exists (a maintainer
  // dispatched it before tagging, or an earlier attempt of this release did)
  // is reused, whatever its state.
  for (const { workflow } of REQUIRED) {
    if (await runOf(workflow)) continue;
    execFileSync(
      'gh',
      [
        'api',
        '--method',
        'POST',
        `repos/${repo}/actions/workflows/${workflow}/dispatches`,
        '-f',
        `ref=${ref}`,
      ],
      { stdio: 'inherit' },
    );
    console.log(`${workflow}: dispatched a full run on ${ref}`);
  }

  // A full contract and Storybook run takes a while: wait for all of them.
  const waitSeconds = Number(process.env.ADMISSION_WAIT_SECONDS ?? 5400);
  const deadline = Date.now() + waitSeconds * 1000;
  const runs = new Map();
  for (;;) {
    for (const { workflow } of REQUIRED)
      runs.set(workflow, await runOf(workflow));
    const pending = REQUIRED.filter(
      ({ workflow }) => runs.get(workflow)?.status !== 'completed',
    );
    if (pending.length === 0 || Date.now() >= deadline) break;
    console.log(
      pending
        .map(({ workflow }) => {
          const run = runs.get(workflow);
          return `${workflow}: ${run ? `run ${run.id} is ${run.status}` : 'no run yet'}`;
        })
        .join('; ') + `; waiting for ${sha}`,
    );
    await new Promise(resolve => setTimeout(resolve, 30_000));
  }
  for (const { workflow, gate } of REQUIRED) {
    const run = runs.get(workflow);
    requireCompletedRun(run, sha, workflow);
    const jobs = (
      await pages(
        `repos/${repo}/actions/runs/${run.id}/jobs?per_page=${JOBS_PER_PAGE}`,
      )
    ).flatMap(page => page.jobs);
    // The release's test gate: the preflight runs no tests of its own.
    const requiredJobs =
      workflow === 'ci.yml'
        ? jvmTestJobs(readFileSync('.github/workflows/ci.yml', 'utf8'))
        : [];
    requireAdmittedRun(run, jobs, { sha, workflow, gate, requiredJobs });
    const advisory =
      run.conclusion === 'success'
        ? ''
        : ` (run conclusion was ${run.conclusion}; advisory jobs outside ${gate} do not block release)`;
    console.log(
      `${workflow}: run ${run.id} and ${gate} passed for ${sha}${advisory}`,
    );
    if (requiredJobs.length > 0) {
      console.log(
        `${workflow}: run ${run.id} ran and passed its ${requiredJobs.length} JVM test jobs (${requiredJobs.join(', ')})`,
      );
    }
  }

  const isStable = parseVersion(version).prerelease === undefined;
  const tag = ref.slice('refs/tags/'.length);
  const notes = isStable
    ? await fetchReleaseNotes(repo, tag, { json: fetchJson, pages })
    : undefined;
  if (isStable) {
    requireStableReleaseNotes(version, notes);
    console.log(`${version}: non-empty stable release notes verified`);
  }

  const tags = execFileSync(
    'git',
    ['tag', '--merged', 'HEAD', '--list', 'v*'],
    {
      encoding: 'utf8',
    },
  )
    .split('\n')
    .filter(Boolean);
  const previous = previousReleaseTag(tags, version);
  if (previous) {
    // Merged pull requests labelled breaking-change since the previous
    // release; a squash commit names its pull request in its subject.
    const previousCommitDate = execFileSync(
      'git',
      ['log', '-1', '--format=%cI', previous],
      { encoding: 'utf8' },
    ).trim();
    const since = `${new Date(previousCommitDate).toISOString().slice(0, 10)}T00:00:00Z`;
    const labelled = await fetchBreakingPullRequests(repo, since, { pages });
    const breaking = requireBreakingChangesInMinor(
      version,
      commitsSince(previous),
      labelled,
    );
    console.log(
      `${version}: ${breaking.length} breaking commit(s) since ${previous}`,
    );
    if (isStable) {
      const onMain = commitsSince(previous, { firstParent: true }).filter(
        commit => isBreakingCommit(commit, labelled),
      );
      requireBreakingChangesInNotes(version, onMain, notes);
      console.log(
        `${version}: the release notes name all ${onMain.length} breaking pull request(s)`,
      );
    }
  } else {
    console.log(`${version}: no earlier v* tag; breaking-change rule skipped`);
  }
  console.log(`Release admitted for ${sha}`);
}
