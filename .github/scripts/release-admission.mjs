/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { testedInFull } from './ci-run.mjs';
import { workflowCheckShards, workflowShards } from './integration-shards.mjs';
import {
  compareVersions,
  parseVersion,
  readProjectVersion,
  ROOT,
} from './project-version.mjs';
import { publishedNames } from './publish-npm.mjs';

// Admits a release of the commit checked out at HEAD, the commit of a v* tag, or
// refuses it with every reason it finds (RELEASING.md, "What a version must have
// passed"). 1 to 3 and 9 bind every version, 4 and 8 a stable one, 5 a candidate
// and an x.Y.0, 6 and 7 an x.Y.0 alone, and 2 asks more of a patch and an x.Y.0.
//
//   GITHUB_REPOSITORY=<owner/repo> node .github/scripts/release-admission.mjs --dry-run [<version>]
//
// answers for HEAD, as if it were tagged with that version, and starts nothing.
//
// The rules that only read refuse before any run is started, since what they ask
// for takes a new commit or a person. What GitHub does not answer refuses too.
// Of what others wrote only the titles of commits are printed.
//
// 1. The commit is on main or on a maintenance branch (release-x.y), so a tag
//    cannot ship a commit that no pull request brought in. The 9.x line
//    releases from v9, with its own copy of this script.
// 2. ci.yml has a completed full run on exactly this commit, and its gate job
//    and every JVM test job passed in it; so has each of LONG_RUNS for an
//    x.Y.0, and for a patch those that run what it changed. Only manual
//    dispatch runs count: a dispatch run has no base to diff against, so its
//    scope job turns every job on, whereas a push run tests only what that push
//    changed. One with inputs of its own, or that took new screenshot
//    baselines, left something out (ci-run.mjs). Evaluating ci.yml's gate and
//    required jobs directly (rather than the run's overall conclusion) keeps
//    advisory jobs outside ci-gate, such as coverage-trend, from blocking a
//    release (#8814). Admission starts the runs the commit lacks on the release
//    tag and waits WAIT_MINUTES for them; the longest, migration-rehearsal.yml,
//    may take 155 minutes.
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
//    BREAKING CHANGE footer.
// 5. The patrol is not overdue (.github/RULES.md). Its record is the issue
//    labelled `patrol`, closed as completed with every question answered.
// 6. The nightly has finished on main within two days of a commit that merged,
//    and the read-through is on record: an issue titled `Read-through:
//    <version>` and labelled `read-through`, closed as completed.
// 7. No open issue carries `violates-principles`, but for those an exception
//    of exceptions.md names that has not ended; nor is the one open that stands
//    for the violations only private advisories describe. During a pre-tag
//    `--dry-run` (under a `gh` login with private advisory access), an x.Y.0
//    also queries GitHub's live private security advisories (`state=triage`
//    then `state=draft`, plus a `state=closed` positive control proving private
//    advisory visibility, failing closed with sanitized errors and reporting
//    only aggregate counts and severities, never GHSA IDs or details);
//    exceptions on #9899 do not waive this dry-run check, and the tag workflow
//    checks #9899 alone so it requires no extra token permission. No exception
//    has ended, and principles.md marks no check as wanted by this version
//    (缺). That it names a test for every article of the constitution is a test
//    of ours, so the full ci.yml run holds it.
// 8. The milestone of the version, `10.0.1`, or `10.1` or `10.1.0` for 10.1.0,
//    has no open issue: what a stable version freezes cannot be put right after
//    it. An x.Y.0 has one; a patch without one is only told so.
// 9. npm knows every package in PUBLISHED (publish-npm.mjs): a package that
//    does not exist at npm yet stops npm-deploy once Maven Central already has
//    the version (typescript/RELEASING.md, "The first version of a new
//    package").
//
// ci.yml is the one CI workflow; its dispatch run turns every scope on, the
// JVM jobs included, with their tests on JDK 25 and, as the floor, on JDK 21.
// It is the release's test gate: the release workflow's preflight runs no
// tests of its own, only the build, signing and check of what is published
// (publicationCheck) and the npm packages'. So beside `ci-gate`, which also
// passes a job its scope skipped, admission requires that run's JVM test jobs
// by name (jvmTestJobs): every check and integration shard of the run's
// ci.yml, on each JDK of TEST_JDKS, plus `Check (runtime-springdoc)` on JDK 25
// (which runs `:runtime:testOnSpringdocJackson` in parallel with `Check (runtime)`),
// ran and passed. Together the shards are `./gradlew :check :integrationTest`
// (integration-shards.mjs holds them to build.gradle.kts).

/** Workflows that must pass in full on the commit of every release, with their gate job. */
export const REQUIRED = [{ workflow: 'ci.yml', gate: 'ci-gate' }];

/**
 * The long runs an x.Y.0 needs, each with the directories that only some of the
 * four run. A patch needs those whose directories it changed, and all of them
 * for a change of `WOW`. Where a directory reaches further than its run, a run
 * too many costs a machine half an hour; one too few goes out unseen.
 */
export const LONG_RUNS = {
  'soak.yml': /^examples\/eshop\//,
  'mongo-cluster.yml': /^test\/(?:mongo-cluster|tck|tck-containers)\//,
  'ga-e2e.yml': /^(?:\.github\/ga-e2e|deploy|examples\/eshop|platform)\//,
  'migration-rehearsal.yml':
    /^(?:deploy\/migrate-data|migration|platform\/view-store|test\/migration-rehearsal)\//,
};

/**
 * How long admission waits for the runs it needs: longer than the longest of
 * them may take. The job that runs it has ten minutes more (package-deploy.yml).
 */
export const WAIT_MINUTES = 180;

/** What all four run: the modules of Wow and what they are built with. */
const WOW =
  /^(?:api|backends|bom|build-logic|compiler|core|edge|extensions|gradle|host|query)\/|^[^/]+\.(?:kts|properties)$/;

/** What none of them runs. */
const NOT_RUN = /\.md$|\/src\/(?:test|integrationTest)\//;

/** The LONG_RUNS that run what a patch changed. */
export function longRunsFor(paths) {
  const ran = paths.filter(path => !NOT_RUN.test(path));
  return Object.keys(LONG_RUNS).filter(workflow =>
    ran.some(path => WOW.test(path) || LONG_RUNS[workflow].test(path)),
  );
}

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
 * Reads all JSON pages of `path` via `exec` (`gh api --paginate --slurp`), retrying
 * transient HTTP 5xx errors with exponential backoff up to `maxAttempts` (#8296).
 */
export async function fetchPages(path, { exec, ...retry }) {
  return retryOnServerError(path, exec, retry);
}

/**
 * Reads one JSON payload from `path` via `exec` (`gh api`), retrying transient
 * HTTP 5xx errors with exponential backoff up to `maxAttempts`.
 */
export async function fetchJson(path, { exec, ...retry }) {
  return retryOnServerError(path, exec, retry);
}

/**
 * Returns the numbers of merged pull requests carrying `breaking-change` updated
 * on or after `since` (YYYY-MM-DD or ISO-8601 timestamp). Uses the uncapped REST
 * issues endpoint rather than the Search API (which caps at 1,000 results).
 */
export async function fetchBreakingPullRequests(repo, since, { pages }) {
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
export async function fetchReleaseNotes(repo, tag, { json, pages }) {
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

/**
 * Unresolved repository security advisory states checked before tagging an
 * x.Y.0 release. Queried in `triage` -> `draft` order so an advisory promoted
 * between requests cannot slip past both queries.
 */
export const SECURITY_ADVISORY_STATES = ['triage', 'draft'];

const DISPLAY_ADVISORY_STATES = ['draft', 'triage'];
const OPEN_ADVISORY_STATES = new Set(SECURITY_ADVISORY_STATES);
const RESOLVED_ADVISORY_STATES = new Set(['published', 'closed', 'withdrawn']);
const SECURITY_SEVERITIES = ['critical', 'high', 'medium', 'low'];
const ALLOWED_SEVERITIES = new Set(SECURITY_SEVERITIES);

/**
 * Strips raw payload fragments and stderr details from security-advisory API
 * errors so malformed JSON (`SyntaxError`) or `gh` stderr can never leak GHSA
 * IDs or vulnerability text. Never attaches `cause`.
 */
function sanitizeAdvisoryError(state, error) {
  if (error instanceof SyntaxError)
    return new Error(`${state}: invalid JSON response`);
  const detail = [error?.stderr, error?.message]
    .filter(value => value != null)
    .map(value =>
      Buffer.isBuffer(value) ? value.toString('utf8') : String(value),
    )
    .join('\n');
  const http = /\bHTTP ([45]\d{2})\b/.exec(detail);
  if (http) return new Error(`${state}: HTTP ${http[1]}`);
  if (
    detail === `${state}: unexpected response shape` ||
    detail === `${state}: unexpected advisory entry` ||
    detail === `${state}: unexpected advisory state`
  )
    return new Error(detail);
  return new Error(`${state}: unreadable answer`);
}

/**
 * Reads all pages of one unresolved security advisory state (`triage` or
 * `draft`) from GitHub's paginated REST endpoint. Returns `{ state, severity }`
 * summaries only (stripping GHSA IDs, URLs, titles and descriptions). Fails
 * closed with sanitized fixed-text errors on API, JSON or shape failures.
 */
export async function fetchSecurityAdvisoriesForState(repo, state, { pages }) {
  let result;
  try {
    result = await pages(
      `repos/${repo}/security-advisories?state=${state}&per_page=100`,
    );
  } catch (error) {
    throw sanitizeAdvisoryError(state, error);
  }
  if (
    !Array.isArray(result) ||
    result.length === 0 ||
    !result.every(Array.isArray)
  )
    throw new Error(`${state}: unexpected response shape`);
  const seenIds = new Set();
  const entries = [];
  for (const advisory of result.flat()) {
    if (!advisory || typeof advisory !== 'object' || Array.isArray(advisory))
      throw new Error(`${state}: unexpected advisory entry`);
    if (typeof advisory.state !== 'string')
      throw new Error(`${state}: unexpected advisory state`);
    const itemState = advisory.state.trim().toLowerCase();
    if (itemState !== state) {
      if (
        RESOLVED_ADVISORY_STATES.has(itemState) ||
        OPEN_ADVISORY_STATES.has(itemState)
      )
        continue;
      throw new Error(`${state}: unexpected advisory state`);
    }
    const ghsaId =
      typeof advisory.ghsa_id === 'string' && advisory.ghsa_id.trim()
        ? advisory.ghsa_id.trim()
        : undefined;
    if (ghsaId !== undefined) {
      if (seenIds.has(ghsaId)) continue;
      seenIds.add(ghsaId);
    }
    const rawSeverity =
      typeof advisory.severity === 'string'
        ? advisory.severity.trim().toLowerCase()
        : '';
    const severity = ALLOWED_SEVERITIES.has(rawSeverity)
      ? rawSeverity
      : 'unknown';
    entries.push({ state, severity });
  }
  return entries;
}

/**
 * Reads all open private repository security advisories in `triage` and `draft`
 * states from GitHub's paginated REST endpoint. Returns `{ draft, triage }`
 * containing only `{ state, severity }` summaries. Fails closed with sanitized
 * errors on API, JSON or shape failures.
 */
export async function fetchOpenSecurityAdvisories(repo, { pages }) {
  const byState = {};
  for (const state of SECURITY_ADVISORY_STATES)
    byState[state] = await fetchSecurityAdvisoriesForState(repo, state, {
      pages,
    });
  return byState;
}

/**
 * Positive control proving the caller's `gh` login can read unpublished
 * private security advisories on `repo`. GitHub returns HTTP 200 `[]` (not
 * 403) to logins without advisory access; requiring at least one `closed`
 * advisory catches silent empty responses before accepting a zero count.
 */
export async function requirePrivateAdvisoryAccess(repo, { json }) {
  let result;
  try {
    result = await json(
      `repos/${repo}/security-advisories?state=closed&per_page=1`,
    );
  } catch (error) {
    throw sanitizeAdvisoryError('closed', error);
  }
  if (!Array.isArray(result))
    throw new Error('closed: unexpected response shape');
  for (const advisory of result) {
    if (!advisory || typeof advisory !== 'object' || Array.isArray(advisory))
      throw new Error('closed: unexpected advisory entry');
    if (
      typeof advisory.state !== 'string' ||
      advisory.state.trim().toLowerCase() !== 'closed'
    )
      throw new Error('closed: unexpected advisory state');
  }
  assert.ok(
    result.length > 0,
    'this gh login cannot be shown to read private security advisories (state=closed returned none); run --dry-run under a login with repository security advisory access',
  );
}

/**
 * Refuses an x.Y.0 pre-tag dry run while any private security advisory in
 * `draft` or `triage` remains open. Reports ONLY aggregate counts and
 * severities (principles.md, "发布"), never GHSA IDs, URLs, titles or details.
 */
export function requireNoOpenSecurityAdvisories(advisoriesByState) {
  assert.ok(
    advisoriesByState &&
      typeof advisoriesByState === 'object' &&
      !Array.isArray(advisoriesByState),
    'security advisories must be grouped by state',
  );
  const parts = [];
  let total = 0;
  for (const state of DISPLAY_ADVISORY_STATES) {
    const list = advisoriesByState[state];
    assert.ok(
      Array.isArray(list),
      `${state} security advisories must be an array`,
    );
    if (list.length === 0) continue;
    total += list.length;
    const counts = new Map();
    for (const advisory of list) {
      const raw =
        typeof advisory?.severity === 'string'
          ? advisory.severity.trim().toLowerCase()
          : '';
      const severity = ALLOWED_SEVERITIES.has(raw) ? raw : 'unknown';
      counts.set(severity, (counts.get(severity) ?? 0) + 1);
    }
    const breakdown = [...SECURITY_SEVERITIES, 'unknown']
      .filter(severity => counts.has(severity))
      .map(severity => `${counts.get(severity)} ${severity}`)
      .join(', ');
    parts.push(`${state}: ${breakdown}`);
  }
  if (total === 0) return;
  assert.fail(
    `${total} open private security advisory(ies) remain (${parts.join('; ')}). Never publish an advisory early to clear this gate; fix and close each private advisory (reopening after release if disclosure is pending), or confirm disposition with the owner before tagging an x.Y.0 release (exceptions on #${SECURITY_ISSUE} do not waive this check)`,
  );
}

/** Remote branches a release commit may come from. */
const RELEASE_BRANCH = /^origin\/(?:main|release-\d+\.\d+)$/;

/** Some remote branch containing the commit is main or a release-x.y line. */
export function requireReleaseBranch(branches, sha) {
  assert.ok(
    branches.some(branch => RELEASE_BRANCH.test(branch.trim())),
    `${sha} is on neither main nor a release-x.y branch (found: ${branches.join(', ') || 'none'}); tag a commit that a pull request brought there`,
  );
}

/** Every published npm package already exists on the registry. */
export function requirePublishedPackages(packages, npm) {
  const missing = [];
  for (const name of packages) {
    try {
      if (npm('view', name, 'name').trim() === '') missing.push(name);
    } catch (error) {
      if (/\bE404\b/.test(`${error?.stderr ?? ''}${error?.message ?? ''}`))
        missing.push(name);
      else throw error;
    }
  }
  assert.ok(
    missing.length === 0,
    `npm does not know ${missing.join(', ')}: publish 0.0.0 and configure trusted publishing first (typescript/RELEASING.md, "The first version of a new package"), then re-run this job`,
  );
}

/**
 * The newest manual dispatch run of a workflow for exactly this commit that
 * tested everything (ci-run.mjs).
 */
export function latestRun(runs, sha) {
  return runs
    .filter(
      run =>
        run.head_sha === sha &&
        run.event === 'workflow_dispatch' &&
        testedInFull(run),
    )
    .sort((a, b) => b.id - a.id)[0];
}

export function requireCompletedRun(run, sha, workflow = REQUIRED[0].workflow) {
  assert.ok(
    run && run.status === 'completed',
    `${workflow}: the latest workflow_dispatch run for ${sha} must complete ` +
      (run
        ? `(run ${run.html_url ?? run.id} is ${run.conclusion ?? run.status}); once it has, re-run this job, which takes that run`
        : `(none is known); start one with \`gh workflow run ${workflow} --ref <a tag or branch at that commit>\`, and re-run this job once it has`),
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
 * and integration jobs of each shard, on each of TEST_JDKS, plus any dedicated
 * parallel runtime springdoc job (`Check (runtime-springdoc)`), by the names
 * ci.yml gives them (`Check (host)`, `Check (runtime-springdoc)`,
 * `Integration Test (eshop) / JDK 21`).
 */
export function jvmTestJobs(workflow) {
  const legs = job => shard =>
    TEST_JDKS.map(
      java => `${job} (${shard})${java === '25' ? '' : ` / JDK ${java}`}`,
    );
  const springdocJob = workflow
    .split(/^ {2}check-runtime-springdoc:$/m)[1]
    ?.split(/^ {2}\S/m)[0];
  const springdocName = /^\s+name:\s*(.+)$/m
    .exec(springdocJob ?? '')?.[1]
    ?.trim();
  if (
    workflow.includes('-x :runtime:testOnSpringdocJackson') &&
    !springdocName
  ) {
    throw new Error(
      'ci.yml excludes :runtime:testOnSpringdocJackson from check without a named check-runtime-springdoc job',
    );
  }
  return [
    ...workflowCheckShards(workflow).flatMap(legs('Check')),
    ...(springdocName ? [springdocName] : []),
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

/** Markdown as its page shows it: without its HTML comments. */
const withoutComments = text => text.replace(/<!--[\s\S]*?(?:-->|$)/g, '');

/**
 * The breaking commits the release notes do not name: a commit's pull request
 * number (`#123`), or its short SHA when it has none, must appear in `notes`
 * outside an HTML comment, which the release page does not show.
 */
export function missingFromNotes(breaking, rawNotes) {
  const notes = withoutComments(rawNotes);
  return breaking.filter(commit => {
    const pr = pullRequestOf(commit.message);
    return pr === undefined
      ? !notes.includes(commit.sha.slice(0, 9))
      : !new RegExp(`#${pr}(?!\\d)`).test(notes);
  });
}

/**
 * What typescript/RELEASE_NOTES_TEMPLATE.md leaves to be filled in, by how each
 * begins, so that one whose hint was edited counts as well, a type or another
 * placeholder in it included (`<who: users of List<String>>`). Its end only
 * tells how much of it to name: one that has none, or whose types nest deeper
 * than is read here, is named by its beginning (`<who`). All are in lower case
 * but `<PR>`, which a type's parameters (`List<String>`, `Map<K, V>`) are not,
 * and which right after a name (`List<PR>`) is one; a test holds that the
 * template has no other.
 */
const NOTES_PLACEHOLDER =
  /<(?:(?:what|who|step|feat\/fix|#PR)\b(?:(?:[^<>]|<(?:[^<>]|<[^<>]*>)*>)*>)?|(?:(?:old|new) usage|package|(?<!\w<)PR|version|previous|major|minor|page|change)>)/g;

/**
 * Every stable release (`x.y.z`, no pre-release suffix) must already have
 * non-empty release notes on GitHub (draft or published), with nothing of their
 * templates left to fill in, before publishing.
 */
export function requireStableReleaseNotes(version, rawNotes) {
  assert.ok(
    rawNotes !== undefined,
    `${version}: stable releases require a GitHub release (draft or published) with release notes before publishing; create a draft release from typescript/RELEASE_NOTES_TEMPLATE.md first`,
  );
  const visible = withoutComments(rawNotes).trim();
  assert.ok(
    visible.length > 0,
    `${version}: the GitHub release notes are empty (only comments or whitespace); fill in the release notes before publishing`,
  );
  const placeholderHeading = /(?:^|\n)##\s+What is in it\s*$/;
  assert.ok(
    !placeholderHeading.test(visible),
    `${version}: the GitHub release notes still contain the unedited placeholder section "## What is in it"; replace it with actual release notes before publishing`,
  );
  const left = [...new Set(visible.match(NOTES_PLACEHOLDER))];
  assert.ok(
    left.length === 0,
    `${version}: the GitHub release notes still contain ${left.length} placeholder(s) of typescript/RELEASE_NOTES_TEMPLATE.md: ${left.join(', ')}; fill in or delete each before publishing`,
  );
}

/** Every breaking change of an x.Y.0 is named in its release notes; those that do not exist yet name none. */
export function requireBreakingChangesInNotes(version, breaking, notes) {
  const missing = missingFromNotes(breaking, notes ?? '');
  assert.ok(
    missing.length === 0,
    `${version}: the release notes do not name these breaking changes; list each under "Breaking", or on its "Pre-release changes" line (typescript/RELEASE_NOTES_TEMPLATE.md), then re-run:\n${missing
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
function commitsSince(git, previous, { firstParent = false } = {}) {
  return git(
    'log',
    firstParent ? '--first-parent' : '--no-merges',
    '--format=%H%x00%B%x1e',
    `${previous}..HEAD`,
  )
    .split('\x1e')
    .map(record => record.replace(/^\n/, ''))
    .filter(Boolean)
    .map(record => {
      const [sha, message] = record.split('\0');
      return { sha, message: message.trim().replaceAll('\r', '') };
    });
}

/** `x.Y.0`, `patch`, `pre-release` for an `-alpha.n` or a `-beta.n`, and `candidate` for anything else. */
export function releaseKind(version) {
  const parsed = parseVersion(version);
  assert.ok(parsed, `not a version: ${version}`);
  if (parsed.prerelease === undefined)
    return parsed.patch === 0 ? 'x.Y.0' : 'patch';
  return /^(?:alpha|beta)\.\d+$/.test(parsed.prerelease)
    ? 'pre-release'
    : 'candidate';
}

const DAY = 24 * 3_600_000;

/** When a patrol is due and refuses once it is 7 days late; the first one counts from the day the rule came in. */
export const PATROL = {
  label: 'patrol',
  days: 7,
  fixes: 100,
  // Then it is due however few fixes there were.
  atMost: 28,
  since: '2026-12-22T00:00:00Z',
  title: 'Patrol since ',
  // What stands under a question of its issue until somebody answers it.
  unanswered: '_unanswered_',
  questions: [
    'What becomes of each issue listed below?',
    'Did the two kinds corrected last time come back?',
    'Which two kinds of mistakes weigh most now?',
    'Did the rules and Skills changed before do what was promised?',
    'Are we nearer the goal?',
    'Did the rulers hold?',
  ],
};

/**
 * The letters, numbers and emoji of a text, all that can answer; whatever
 * stands between them, a quote's `>` included, is one space.
 */
const words = text => text.replace(/[^\p{L}\p{N}\p{So}]+/gu, ' ');

/**
 * What patrol.mjs writes under a question: the mark that nobody has answered
 * it, and how it is answered. Neither answers it, however its lines are broken
 * or quoted, so each is looked for by its words. `…` stands for what differs
 * from one patrol to the next. A test holds them to what patrol.mjs writes.
 */
const PATROL_GUIDANCE = [
  PATROL.unanswered,
  'Say why the rule or the Skill failed: missing, wrong, not worth its cost, never read, or read and broken. Each asks for another repair. When nobody raised a `Rule: ` issue since the last patrol, ask the owner what had to be said twice.',
  'Run the search that was written down for each.',
  'Count the fixes and the reviews below by kind. Open a `Rule: <kind>` issue for each of the two, with the search that finds it. What a text scan can hold, and what concerns stored formats, isolation, permissions or contracts of several backends, has had its check the first time.',
  'Count the fixes by kind. Open a `Rule: <kind>` issue for each of the two, with the search that finds it. What a text scan can hold, and what concerns stored formats, isolation, permissions or contracts of several backends, has had its check the first time.',
  'Look at the two patrols before this one…: what each change listed there promised, and whether the table shows it; for a Skill, its evals and the `[Skill]` issues. For a rule that went: did its mistake come back?',
  "What users report: `gh issue list --state all --search 'created:>=… -author:Ahoo-Wang -author:app/github-actions'`. The copies of the real services on `main`, never their own checkouts, their tests with the outside network closed: built, failed, or not measured (ask the owner for access before you write that), and how much of their code is not business. If our own main code or pages grew: by what, and what can go?",
  'Was each level below right, and does the largest `deep` have its report? Was a limit loosened, and why? Is a decision missing?',
  'Was a limit loosened, and why? Is a decision missing?',
].map(
  line =>
    new RegExp(
      line
        .split('…')
        .map(part => words(part).trim())
        .join('.*?'),
      'g',
    ),
);

/** The words somebody wrote under `heading` of a patrol's issue, up to the next `## `, its guidance left out. */
function answerUnder(heading, lines) {
  const at = lines.indexOf(heading);
  if (at < 0) return '';
  const under = lines.slice(at + 1);
  const next = under.findIndex(line => line.startsWith('## '));
  return PATROL_GUIDANCE.reduce(
    (left, guidance) => left.replace(guidance, ' '),
    words(under.slice(0, next < 0 ? undefined : next).join(' ')),
  ).trim();
}

/**
 * Whether an issue with the patrol's label is the patrol's own, and answers
 * every question: each has its heading, and text under it that patrol.mjs did
 * not write there. Taking the marks out answers nothing.
 */
export const isAnswered = ({ title, body }) => {
  const trimmed = text => text.split(/\r?\n/).map(line => line.trim());
  const lines = trimmed(withoutComments(body ?? ''));
  return (
    title.startsWith(PATROL.title) &&
    !trimmed(body ?? '').includes(PATROL.unanswered) &&
    PATROL.questions.every(
      question => answerUnder(`## ${question}`, lines) !== '',
    )
  );
};

/** A merged fix, by its title; an update of a dependency (`fix(deps)`) mends nothing of ours. */
export const isFix = subject => /^fix(?:\((?!deps\))[^)]*\))?!?:/.test(subject);

/** Whether an issue is the record of something done: closed, and not as "not planned". GitHub gives a pull request no reason. */
const isRecord = issue => issue.state_reason === 'completed';

/**
 * The patrol is less than 7 days overdue, and one that left a question open is
 * none: `patrols` are the issues with its label, `commits` those of main (`sha`, `date`, `subject`), the newest first.
 */
export function requirePatrol(patrols, commits, now) {
  const done = patrols
    .filter(issue => isRecord(issue) && isAnswered(issue))
    .sort((a, b) => a.closed_at.localeCompare(b.closed_at))
    .at(-1);
  const last = done?.closed_at ?? PATROL.since;
  // As the patrol counts: what merged while the last one was done is the next one's.
  const from = done?.created_at ?? last;
  const aWeekAgo = now - 7 * DAY;
  const fixes = commits.filter(
    ({ date, subject }) =>
      isFix(subject) &&
      Date.parse(date) > Date.parse(from) &&
      Date.parse(date) <= aWeekAgo,
  );
  assert.ok(
    Date.parse(last) + PATROL.days * DAY > aWeekAgo ||
      (fixes.length < PATROL.fixes &&
        Date.parse(last) + PATROL.atMost * DAY > aWeekAgo),
    `the patrol is overdue by 7 days: none has closed since ${last.slice(0, 10)} with every question answered. Do it as .github/RULES.md says and close its issue (label \`${PATROL.label}\`) as completed, then re-run this job`,
  );
}

/** Actor login of the workflow runs that nightly.yml dispatches on main. */
export const NIGHTLY_ACTOR = 'github-actions[bot]';

/**
 * Keeps only runs dispatched by `nightly.yml` (`github-actions[bot]`).
 * Filtered client-side because GitHub's `actor=github-actions[bot]` query
 * parameter intermittently drops days of recent runs from its index.
 */
export const nightlyRuns = runs =>
  runs.filter(run => run?.actor?.login === NIGHTLY_ACTOR);

/**
 * No commit of main has waited two days for a nightly run to finish. Whether
 * that run passed is not asked here. `runs` are those nightly.yml started on
 * main, the newest first, as are `commits`.
 */
export function requireNightly(runs, commits, now) {
  const last = runs.find(run => run.conclusion !== 'cancelled');
  const at = commits.findIndex(commit => commit.sha === last?.head_sha);
  const waiting = commits.slice(0, at < 0 ? undefined : at).at(-1);
  assert.ok(
    !waiting || Date.parse(waiting.date) > now - 2 * DAY,
    `main has moved, and no nightly run has finished on it for two days (the last: ${last?.created_at ?? 'none'}): mend what stopped them, start them with \`gh workflow run nightly.yml --ref main\`, and re-run this job when one has finished`,
  );
}

/** The public issue that stands for the violations only private advisories describe. */
const SECURITY_ISSUE = 9899;
const EXCEPTIONS = 'documentation/designs/exceptions.md';
const PRINCIPLES = 'documentation/designs/principles.md';

/**
 * The exceptions as `version` finds them. Each is a heading that ends with
 * `（到 <x.y.z>）` and names its issue, `#<number>`, if it has one. An end
 * without a digit is an event, which only a reader can tell has come; one that
 * cannot be read counts as past.
 */
export function readExceptions(text, version) {
  return [...text.matchAll(/^## (.*)$/gm)].map(([, heading]) => {
    const end = /（到 ?([^（）]+)）\s*$/.exec(heading)?.[1];
    const until = parseVersion(end);
    return {
      number: heading.split('.')[0],
      issues: [...heading.matchAll(/#(\d+)/g)].map(([, issue]) =>
        Number(issue),
      ),
      ended: until
        ? compareVersions(parseVersion(version), until) >= 0
        : !end || /\d/.test(end),
    };
  });
}

/** How many checks the principles still want by `version`: those marked ▲ by 10.0.0, all from 10.1.0 on. */
export const checksWanted = (principles, version) =>
  (principles.match(version === '10.0.0' ? /缺▲ /g : /缺▲? /g) ?? []).length;

/**
 * Admits `version` at `sha`, or throws what refuses it. The rules are at the
 * head of this file; `git`, `gh`, `npm` and `read` are how it asks, and a dry
 * run starts nothing and does not wait.
 */
export async function admit({
  version,
  sha,
  ref,
  repo,
  dryRun = false,
  git,
  gh,
  npm,
  read,
  now = Date.now,
  sleep = ms => new Promise(resolve => setTimeout(resolve, ms)),
  log = console.log,
}) {
  const kind = releaseKind(version);
  const json = path =>
    fetchJson(path, { exec: asked => gh('api', asked), sleep, log });
  const pages = path =>
    fetchPages(path, {
      exec: asked => gh('api', '--paginate', '--slurp', asked),
      sleep,
      log,
    });
  const issues = async query =>
    (await pages(`repos/${repo}/issues?${query}&per_page=100`)).flat();

  const reasons = [];
  /** Asks one rule. What it asserts is a reason, and so is that it had no answer. */
  const ask = async (what, rule) => {
    try {
      await rule();
    } catch (error) {
      const said = `${error?.stderr || error?.message || error}`.trim();
      reasons.push(
        error instanceof assert.AssertionError
          ? error.message
          : `no answer about ${what} (${said.split('\n')[0]}); re-run this job once there is one`,
      );
    }
  };
  const refuseIfAny = () => {
    if (reasons.length > 0)
      throw new Error(
        `${version} is not admitted at ${sha}:\n${reasons.map(reason => `- ${reason}`).join('\n')}`,
      );
  };

  await ask('the branches of the commit', () =>
    requireReleaseBranch(
      git(
        'branch',
        '--remotes',
        '--contains',
        'HEAD',
        '--format=%(refname:short)',
      )
        .split('\n')
        .filter(Boolean),
      sha,
    ),
  );

  await ask('the npm packages', () =>
    requirePublishedPackages(publishedNames(), npm),
  );

  let notes;
  if (kind === 'patch' || kind === 'x.Y.0') {
    await ask('the release notes', async () => {
      notes = await fetchReleaseNotes(repo, ref.slice('refs/tags/'.length), {
        json,
        pages,
      });
      requireStableReleaseNotes(version, notes);
    });
    await ask('the milestone', async () => {
      const names = [version, version.replace(/\.0$/, '')];
      const milestones = (
        await pages(`repos/${repo}/milestones?state=all&per_page=100`)
      )
        .flat()
        .filter(({ title }) => names.includes(title));
      if (milestones.length === 0) {
        const none = `no milestone is titled ${[...new Set(names)].join(' or ')}`;
        assert.ok(
          kind === 'patch',
          `${none}, so nothing says what this version still lacks: give its milestone that title`,
        );
        log(`${none}: whether ${version} lacks something is left to you`);
      }
      for (const { number, title } of milestones) {
        const open = (await issues(`state=open&milestone=${number}`))
          .filter(issue => !issue.pull_request)
          .map(issue => `#${issue.number}`);
        assert.ok(
          open.length === 0,
          `the milestone ${title} has ${open.length} open issue(s): ${open.join(', ')}. Close each, or move it out of the milestone and say why in it`,
        );
      }
    });
  }
  const previous = previousReleaseTag(
    git('tag', '--merged', 'HEAD', '--list', 'v*').split('\n').filter(Boolean),
    version,
  );
  // main holds v9.9.0, so a clone without an earlier tag is a shallow one.
  assert.ok(
    previous,
    `no v* tag below ${version} in the history here, so nothing tells what broke since: run this in a clone with the whole history and its tags`,
  );
  await ask('the breaking changes', async () => {
    // Merged pull requests labelled breaking-change since the previous
    // release; a squash commit names its pull request in its subject.
    const released = git('log', '-1', '--format=%cI', previous).trim();
    const since = `${new Date(released).toISOString().slice(0, 10)}T00:00:00Z`;
    const labelled = await fetchBreakingPullRequests(repo, since, { pages });
    const breaking = requireBreakingChangesInMinor(
      version,
      commitsSince(git, previous),
      labelled,
    );
    log(`${version}: ${breaking.length} breaking commit(s) since ${previous}`);
    if (kind === 'x.Y.0')
      requireBreakingChangesInNotes(
        version,
        commitsSince(git, previous, { firstParent: true }).filter(commit =>
          isBreakingCommit(commit, labelled),
        ),
        notes,
      );
  });

  // Whichever branch is released, the patrol and the nightly look at main.
  const commitsOfMain = () =>
    git('log', '--first-parent', '--format=%H%x09%cI%x09%s', 'origin/main')
      .split('\n')
      .filter(Boolean)
      .map(line => {
        const [commit, date, subject] = line.split('\t');
        return { sha: commit, date, subject };
      });
  if (kind === 'candidate' || kind === 'x.Y.0')
    await ask('the patrols', async () =>
      requirePatrol(
        await issues(`state=closed&labels=${PATROL.label}`),
        commitsOfMain(),
        now(),
      ),
    );

  if (kind === 'x.Y.0') {
    await ask('the nightly', async () => {
      const asked = async () => {
        // Omit `&actor=github-actions[bot]` from the query and filter client-side:
        // GitHub's server-side actor index intermittently stalls days behind.
        const { workflow_runs: runs } = await json(
          `repos/${repo}/actions/runs?branch=main&event=workflow_dispatch&status=completed&per_page=100`,
        );
        requireNightly(nightlyRuns(runs), commitsOfMain(), now());
      };
      // GitHub's first answer now and then lacks the runs of the last days.
      await asked().catch(() => sleep(30_000).then(asked));
    });
    await ask('the read-through', async () => {
      const title = `Read-through: ${version}`;
      const done = await issues('state=closed&labels=read-through');
      assert.ok(
        done.some(issue => isRecord(issue) && issue.title.trim() === title),
        `no read-through of ${version} is on record: have it done as .github/RULES.md says, then close as completed an issue titled "${title}" with the label \`read-through\``,
      );
    });
    const exceptions = readExceptions(read(EXCEPTIONS), version);
    await ask('the exceptions', () => {
      const ended = exceptions.filter(exception => exception.ended);
      assert.ok(
        ended.length === 0,
        `exception ${ended.map(({ number }) => number).join(', ')} of ${EXCEPTIONS} ended by ${version}, or does not say when it ends as \`（到 <x.y.z>）\`: mend what it excuses and delete it, or ask the owner to extend it`,
      );
    });
    await ask('the known violations', async () => {
      const labelled = await issues('state=all&labels=violates-principles');
      // One at least has carried it, so none means that the label is gone.
      assert.ok(
        labelled.length > 0,
        'no issue carries the label `violates-principles`: put it back on the known violations',
      );
      const security = await json(`repos/${repo}/issues/${SECURITY_ISSUE}`);
      const excused = exceptions
        .filter(exception => !exception.ended)
        .flatMap(exception => exception.issues);
      const open = [...labelled, security]
        .filter(issue => issue.state === 'open' && !issue.pull_request)
        .map(issue => issue.number)
        .filter(number => !excused.includes(number));
      assert.ok(
        open.length === 0,
        `known violations of the principles are open: ${[...new Set(open)].map(number => `#${number}`).join(', ')}. Fix each, refuse the case or declare it unsupported, and close its issue; or ask the owner for an exception whose heading names it`,
      );
    });
    if (dryRun) {
      const openByState = { draft: [], triage: [] };
      for (const state of SECURITY_ADVISORY_STATES) {
        await ask(`the private security advisories in ${state}`, async () => {
          openByState[state] = await fetchSecurityAdvisoriesForState(
            repo,
            state,
            { pages },
          );
        });
      }
      await ask('private security advisory access', () =>
        requirePrivateAdvisoryAccess(repo, { json }),
      );
      await ask('the private security advisories', () =>
        requireNoOpenSecurityAdvisories(openByState),
      );
    }
    await ask('the checks the principles want', () => {
      const wanted = checksWanted(read(PRINCIPLES), version);
      assert.ok(
        wanted === 0,
        `${PRINCIPLES} wants ${wanted} check(s) by ${version} that are not built (缺): build each and name it there (守)`,
      );
    });
    log(
      'Left to you: whether an exception that ends with an event has ended, whether an issue that still holds lost the label `violates-principles` or was closed as not planned, whether the rounds of the read-through count (.github/RULES.md), and going up and back between this version and the minor before it (from 10.1.0 on)',
    );
  }

  const required = REQUIRED.map(({ workflow }) => workflow);
  if (kind === 'x.Y.0') required.push(...Object.keys(LONG_RUNS));
  else if (kind === 'patch')
    required.push(
      ...longRunsFor(
        git(
          'diff',
          '--no-renames',
          '--numstat',
          '-z',
          // Every release moves the version of the build and of the chart.
          '-I^(version=|version:|appVersion:)',
          `${previous}..HEAD`,
        )
          .split('\0')
          .map(line => line.replace(/^\S+\t\S+\t/, '')),
      ),
    );
  log(`${version} (${kind}) needs a full run of ${required.join(', ')}`);

  // Every half minute one question for all runs of the commit. A run that is
  // there is taken, whoever started it. A reason found so far, a red run
  // included, refuses before another is started.
  const runsOfCommit = async () =>
    (
      await pages(
        `repos/${repo}/actions/runs?head_sha=${sha}&event=workflow_dispatch&per_page=100`,
      )
    ).flatMap(page => page.workflow_runs);
  const requirePassed = async (workflow, run) => {
    // Every job of a long run counts, so its conclusion does.
    if (workflow in LONG_RUNS)
      return assert.ok(
        run.conclusion === 'success',
        `${workflow}: every job must pass in run ${run.html_url ?? run.id}; re-run its failed jobs, then re-run this job`,
      );
    const jobs = await pages(
      `repos/${repo}/actions/runs/${run.id}/jobs?per_page=${JOBS_PER_PAGE}`,
    );
    return requireAdmittedRun(
      run,
      jobs.flatMap(page => page.jobs),
      {
        sha,
        // The release's test gate: the preflight runs no tests of its own.
        requiredJobs: jvmTestJobs(read('.github/workflows/ci.yml')),
      },
    );
  };
  const deadline = now() + (dryRun ? 0 : WAIT_MINUTES * 60_000);
  const started = new Set();
  let waiting = required;
  for (;;) {
    // One question without an answer costs half a minute, not the release.
    const runs = await runsOfCommit().catch(error => {
      log(`GitHub does not say which runs there are: ${error.message}`);
    });
    const newest = workflow =>
      latestRun(
        (runs ?? []).filter(run =>
          run.path.startsWith(`.github/workflows/${workflow}`),
        ),
        sha,
      );
    const done = waiting.filter(
      workflow => newest(workflow)?.status === 'completed',
    );
    for (const workflow of done)
      await ask(`the jobs of ${workflow}`, () =>
        requirePassed(workflow, newest(workflow)),
      );
    waiting = waiting.filter(workflow => !done.includes(workflow));
    if (now() >= deadline)
      for (const workflow of waiting)
        await ask(workflow, () =>
          requireCompletedRun(newest(workflow), sha, workflow),
        );
    refuseIfAny();
    if (waiting.length === 0) break;
    for (const workflow of waiting) {
      if (!runs || newest(workflow) || started.has(workflow)) continue;
      await ask(`the start of ${workflow}`, () =>
        fetchJson(`repos/${repo}/actions/workflows/${workflow}/dispatches`, {
          // GitHub answers with nothing.
          exec: path =>
            gh('api', '--method', 'POST', path, '-f', `ref=${ref}`) || 'null',
          sleep,
          log,
        }),
      );
      started.add(workflow);
    }
    refuseIfAny();
    log(`waiting for ${waiting.join(', ')} on ${sha}`);
    await sleep(30_000);
  }
  log(
    dryRun
      ? `Nothing refuses ${version} at ${sha}`
      : `Release admitted for ${sha}`,
  );
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const [flag, asked] = process.argv.slice(2);
  const dryRun = flag === '--dry-run';
  const version = (dryRun && asked) || readProjectVersion();
  const program =
    name =>
    (...args) =>
      execFileSync(name, args, {
        cwd: ROOT,
        encoding: 'utf8',
        maxBuffer: 64 * 1024 * 1024,
        stdio: ['ignore', 'pipe', 'pipe'],
        timeout: 120_000,
      });
  const git = program('git');
  const sha = git('rev-parse', 'HEAD').trim();
  const repo = process.env.GITHUB_REPOSITORY;
  // The ref a missing run is dispatched on: the release tag.
  const ref = dryRun ? `refs/tags/v${version}` : process.env.ADMISSION_REF;
  assert.match(repo ?? '', /^[\w.-]+\/[\w.-]+$/);
  assert.match(ref ?? '', /^refs\/tags\/v/, 'ADMISSION_REF must be a v* tag');
  // A refusal is thrown, and nothing here catches it: the process fails.
  await admit({
    version,
    sha,
    ref,
    repo,
    dryRun,
    git,
    gh: program('gh'),
    npm: program('npm'),
    read: path => readFileSync(join(ROOT, path), 'utf8'),
  });
}
