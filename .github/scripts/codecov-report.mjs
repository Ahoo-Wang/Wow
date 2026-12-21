/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */

// What Codecov holds of a commit, for the nightly coverage trend
// (coverage-trend.mjs): its sessions per flag, whether every flag has the
// sessions codecov.yml's after_n_builds asks for, and its totals. Codecov is
// informational (codecov.yml): nothing here gates a pull request.
//
// A commit's report is complete when each flag has its after_n_builds
// distinct sessions merged into Codecov's totals (uploaded in `merged` state,
// or carried forward in `complete`/`merged` state) and `/totals/` reports at
// least that many sessions. A main commit pushed while its parent's shards were
// still uploading carries forward only those already in (96dadfe, 2026-10-28:
// 2 of `integration`'s 4), and an upload still `pending`, `processing`, or
// `complete` is not yet merged into `/totals/` (#8261), so a report is read
// only once it is complete.
//
// Codecov's API answers a 5xx now and then (a 503 on one flag's totals failed
// the 2026-12-12 nightly, #8776), and the same URL answers a moment later:
// `retrying` tries such a read again, at most three times in all.

/**
 * The flags whose statuses wait for a number of sessions: codecov.yml's
 * `after_n_builds` (the test holds the two to each other).
 */
export const AFTER_N_BUILDS = {
  'jvm-unit': 7,
  integration: 5,
  'typescript-wow-ai-tools': 1,
  'typescript-wow-client': 1,
  'typescript-wow-generator': 1,
  'typescript-wow-react': 1,
  'typescript-wow-view-engine': 1,
  'typescript-wow-view-store': 1,
};

/**
 * The `after_n_builds` of each flag a codecov.yml (`text`) counts sessions for.
 * Each count must follow its flag's `- name:` line: a count written another way
 * (a quoted name, a comment or a key between them) throws, rather than leave
 * its flag out of what a complete report holds. So does an `after_n_builds`
 * Codecov reads elsewhere (`comment:`, `codecov.notify:`): one there must be
 * told apart here first.
 */
export function afterNBuilds(text) {
  const counts = [
    ...text.matchAll(/- name: ([\w-]+)\n\s+after_n_builds: (\d+)/g),
  ].map(([, flag, builds]) => [flag, Number(builds)]);
  const named = text
    .split('\n')
    .filter(line => /^\s*after_n_builds:/.test(line)).length;
  if (named !== counts.length)
    throw new Error(
      `codecov.yml names ${named} after_n_builds, ${counts.length} of them right after a flag's name`,
    );
  return Object.fromEntries(counts);
}

/** A session's name without Codecov's carry-forward prefix (`CF[2] - `). */
function sessionName(upload) {
  return (upload.name ?? '').replace(/^CF\[\d+\] - /, '');
}

/**
 * Whether an upload has been merged into Codecov's commit totals: `uploaded`
 * sessions are ready only once `merged`; `carriedforward` sessions are ready in
 * `complete` or `merged`.
 */
function uploadReady(upload) {
  if (upload.upload_type === 'carriedforward') {
    return upload.state === 'complete' || upload.state === 'merged';
  }
  return upload.state === 'merged';
}

/**
 * The distinct ready sessions of each counted flag in a commit's uploads
 * (Codecov's API: `flags`, `upload_type`, `state`, `name`), uploaded and
 * carried forward apart.
 */
export function flagSessions(uploads, builds = AFTER_N_BUILDS) {
  const sessions = Object.fromEntries(
    Object.keys(builds).map(flag => [
      flag,
      { uploaded: new Set(), carried: new Set() },
    ]),
  );
  for (const upload of uploads) {
    if (!uploadReady(upload)) continue;
    for (const flag of upload.flags ?? []) {
      const of = sessions[flag];
      if (!of) continue;
      const kind =
        upload.upload_type === 'carriedforward' ? 'carried' : 'uploaded';
      of[kind].add(sessionName(upload));
    }
  }
  return sessions;
}

/** Whether every counted flag of a commit has its sessions. */
export function flagsComplete(uploads, builds = AFTER_N_BUILDS) {
  return Object.entries(flagSessions(uploads, builds)).every(
    ([flag, { uploaded, carried }]) =>
      new Set([...uploaded, ...carried]).size >= builds[flag],
  );
}

/**
 * How far Codecov holds a commit's complete, merged report: `complete` when
 * every counted flag has its `after_n_builds` merged/complete uploads and,
 * when totals are read (`totalsWithSessionsOf`, or numeric `totalsOf`), each
 * flag whose totals Codecov answered reports a non-null coverage total with
 * at least `after_n_builds` merged sessions. `unanswered` names the flags of
 * a report otherwise complete whose totals read failed retryably (`retryable`),
 * so their totals could not be checked; any other failure is thrown.
 */
export async function reportState({
  sha,
  uploadsOf,
  totalsWithSessionsOf,
  totalsOf,
  builds = AFTER_N_BUILDS,
}) {
  const uploads = await uploadsOf(sha);
  if (!flagsComplete(uploads, builds))
    return { complete: false, unanswered: [] };
  const readTotals = totalsWithSessionsOf ?? totalsOf;
  if (!readTotals) return { complete: true, unanswered: [] };
  const failed = new Set();
  const results = await Promise.all(
    Object.entries(builds).map(async ([flag, expected]) => {
      try {
        return { expected, total: await readTotals(sha, flag) };
      } catch (error) {
        if (!retryable(error)) throw error;
        failed.add(flag);
        return null;
      }
    }),
  );
  const complete = results.every(result => {
    if (result == null) return true;
    const { expected, total } = result;
    if (total == null) return false;
    if (typeof total === 'number') return true;
    return total.coverage != null && (total.sessions ?? 0) >= expected;
  });
  return {
    complete,
    unanswered: complete
      ? Object.keys(builds).filter(flag => failed.has(flag))
      : [],
  };
}

/**
 * Whether Codecov holds a commit's complete, merged report, every flag's
 * totals answered and checked (`reportState`).
 */
export async function reportComplete(options) {
  const { complete, unanswered } = await reportState(options);
  return complete && unanswered.length === 0;
}

/** The waits between the three tries of a read (`retrying`). */
export const RETRY_DELAYS_MS = [2_000, 4_000];

/** Per-try timeout for GitHub and Codecov HTTP reads (`codecovClients`). */
export const REQUEST_TIMEOUT_MS = 20_000;

/**
 * Whether a failed Codecov read may answer if tried again: a 5xx, a 429, or no
 * usable answer at all (`unanswered`: a network error, the read's timeout, a
 * 2xx body that is not JSON). Any other 4xx will answer the same, and an error
 * of the script's own is no answer of Codecov's, so neither is tried again.
 */
export function retryable(error) {
  if (error?.unanswered === true) return true;
  const status = error?.status;
  return status === 429 || status >= 500;
}

/**
 * `read` tried again after each `delays` wait while it fails retryably, so at
 * most `delays.length + 1` times; then its last error is thrown. `sleep(ms)`
 * waits (injected, so tests do not sleep).
 */
export function retrying(
  read,
  { delays = RETRY_DELAYS_MS, sleep, log = () => {} },
) {
  return async (...args) => {
    for (let attempt = 0; ; attempt++) {
      try {
        return await read(...args);
      } catch (error) {
        if (attempt >= delays.length || !retryable(error)) throw error;
        log(`${error.message}; trying again in ${delays[attempt] / 1000} s`);
        await sleep(delays[attempt]);
      }
    }
  };
}

/**
 * The GitHub and Codecov readers: `api(url)` reads GitHub's REST API,
 * `uploadsOf(sha)` a commit's uploads and `totalsOf(sha, flag)` its coverage
 * (overall without a flag), both from Codecov's public API. Every read carries
 * a per-try timeout (`REQUEST_TIMEOUT_MS`): one answered with another status
 * than a 2xx throws an error carrying the `status`; one not answered, timed
 * out, or answered with a body that is not JSON throws an error marked
 * `unanswered`.
 */
export function codecovClients({
  repository,
  token,
  fetch = globalThis.fetch,
}) {
  const unanswered = (url, cause) =>
    Object.assign(new Error(`${url}: ${cause.message}`, { cause }), {
      unanswered: true,
    });
  const readJson = async (url, { headers, includeBody = false } = {}) => {
    let response;
    try {
      response = await fetch(url, {
        ...(headers ? { headers } : {}),
        signal: AbortSignal.timeout(REQUEST_TIMEOUT_MS),
      });
    } catch (error) {
      throw unanswered(url, error);
    }
    if (!response.ok) {
      const body = includeBody ? await response.text().catch(() => '') : '';
      throw Object.assign(
        new Error(`${url}: ${response.status}${body ? ` ${body}` : ''}`),
        { status: response.status },
      );
    }
    try {
      return await response.json();
    } catch (error) {
      throw unanswered(url, error);
    }
  };
  const api = url =>
    readJson(url, {
      headers: {
        accept: 'application/vnd.github+json',
        authorization: `Bearer ${token}`,
        'x-github-api-version': '2022-11-28',
      },
      includeBody: true,
    });
  const [owner, repo] = repository.split('/');
  const codecov = `https://api.codecov.io/api/v2/github/${owner}/repos/${repo}`;
  const read = url => readJson(url);
  const uploadsOf = async sha => {
    const uploads = [];
    let next = `${codecov}/commits/${sha}/uploads/?page_size=100`;
    while (next) {
      const page = await read(next);
      uploads.push(...page.results);
      next = page.next;
    }
    return uploads;
  };
  const totalsWithSessionsOf = async (sha, flag) => {
    const query = flag ? `&flag=${encodeURIComponent(flag)}` : '';
    const { totals } = await read(`${codecov}/totals/?sha=${sha}${query}`);
    return {
      coverage: totals?.coverage ?? null,
      sessions: totals?.sessions ?? null,
      lines: totals?.lines ?? null,
      hits: totals?.hits ?? null,
    };
  };
  const totalsOf = async (sha, flag) =>
    (await totalsWithSessionsOf(sha, flag)).coverage;
  return { api, uploadsOf, totalsOf, totalsWithSessionsOf };
}
