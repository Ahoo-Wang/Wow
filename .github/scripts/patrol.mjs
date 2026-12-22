/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { pathToFileURL } from 'node:url';
import { cli } from './nightly-issues.mjs';
import { PATHS, review } from './pr-rules.mjs';
import { readProjectVersion } from './project-version.mjs';

// Opens the patrol's issue when one is due, with the pull requests it has to
// read (CONTRIBUTING.md, "How the rules correct themselves"). Which paths hold
// a check or a limit, and which review a change asks for, only pr-rules.mjs
// says. The issue names pull requests by number alone: their titles are text
// that others wrote. Its table says what came of the changes since the last
// patrol, under the rows of the patrols before.
//
//   [GH_REPO=<owner/repo>] node .github/scripts/patrol.mjs [--dry-run]
//
// nightly-issues.yml runs it after each sweep. `--dry-run` prints the issue,
// due or not, and opens none.

/** When a patrol is due, after the last one was closed as completed; the first counts from the day the rule came in. */
export const PATROL = {
  label: 'patrol',
  days: 7,
  fixes: 100,
  since: '2026-12-22T00:00:00Z',
};

/** What the rules are judged by. The first row was counted once, over the three days before the constitution (#10305). */
export const RESULTS = {
  heading: 'What came of it',
  head: [
    '| Merged since | Changes of code | Read by somebody else | Findings of medium or above in each of those | Pushed again after opening | CI red before the merge |',
    '|---|---|---|---|---|---|',
  ],
  first: '| 2026-12-19 | 211 | 58% | 1.84 | 65% | 25% |',
};

/** A merged fix, by its title; an update of a dependency (`fix(deps)`) mends nothing of ours. */
export const isFix = title => /^fix(?:\((?!deps\))[^)]*\))?!?:/.test(title);

/** A change of code, by its title: what the results are counted over. */
export const isCode = title =>
  isFix(title) || /^(?:feat|perf|refactor)(?:\([^)]*\))?!?:/.test(title);

/**
 * The row of these pull requests in the table of results. `runs` are the runs
 * of ci.yml for pull requests, each `[branch, commit, conclusion]`.
 */
export function results(since, pulls, runs) {
  const code = pulls.filter(({ title }) => isCode(title));
  const read = code.flatMap(
    ({ body }) =>
      body?.match(/^Review: (?:quick|deep) \S+ (\d+)\s*$/m)?.slice(1) ?? [],
  );
  const heads = new Map(
    code.map(({ headRefName }) => [headRefName, new Map()]),
  );
  for (const [branch, commit, conclusion] of runs)
    heads
      .get(branch)
      ?.set(commit, heads.get(branch).get(commit) || conclusion === 'failure');
  const seen = [...heads.values()].filter(({ size }) => size);
  const share = (some, all) =>
    all.length ? `${Math.round((100 * some.length) / all.length)}%` : '-';
  const mean = read.length
    ? (read.reduce((sum, n) => sum + Number(n), 0) / read.length).toFixed(2)
    : '-';
  return `| ${[
    since.slice(0, 10),
    code.length,
    share(read, code),
    mean,
    share(
      seen.filter(({ size }) => size > 1),
      seen,
    ),
    share(
      seen.filter(commits => [...commits.values()].includes(true)),
      seen,
    ),
  ].join(' | ')} |`;
}

export function patrol({
  gh = cli,
  now = Date.now(),
  version = readProjectVersion(),
  dryRun = false,
  log = console.log,
} = {}) {
  const { label } = PATROL;
  const ask = command => JSON.parse(gh(...command.split(' ')));

  const patrols = ask(
    `issue list --label ${label} --state all --json number,state,stateReason,closedAt,body`,
  );
  const open = patrols.find(({ state }) => state === 'OPEN');
  const last = patrols
    .filter(({ stateReason }) => stateReason === 'COMPLETED')
    .sort((a, b) => a.closedAt.localeCompare(b.closedAt))
    .at(-1);
  const since = last?.closedAt ?? PATROL.since;
  const days = Math.floor((now - Date.parse(since)) / (24 * 3_600_000));
  log(open ? `#${open.number} is open` : `${days} days since ${since}`);
  if (!dryRun && (open || days < PATROL.days)) return;

  const merged = `merged:>=${since}`;
  const pulls = ask(
    `pr list --state merged --base main --search ${merged} --limit 1000 ` +
      '--json number,title,body,labels,files,headRefName,isCrossRepository',
  );
  const fixes = pulls.filter(({ title }) => isFix(title)).length;
  log(`${fixes} fixes since then`);
  if (!dryRun && fixes < PATROL.fixes) return;

  const changes = pulls
    // Nobody reviews what a dependency bot updates; pr-rules.mjs knows one so.
    .filter(
      ({ headRefName, isCrossRepository }) =>
        isCrossRepository || !/^(renovate|dependabot)\//.test(headRefName),
    )
    .map(({ number, body, labels, files: some }) => {
      // That list stops at 100 files.
      const files =
        some.length < 100
          ? some.map(file => ({ ...file, filename: file.path }))
          : ask(
              `api --paginate --slurp repos/{owner}/{repo}/pulls/${number}/files?per_page=100`,
            ).flat();
      return {
        number,
        ...review({ files, body, bot: false }, version),
        breaking: labels.some(({ name }) => name === 'breaking-change'),
        touches: pattern => files.some(file => pattern.test(file.filename)),
      };
    });
  const list = (heading, found) =>
    `\n## ${heading}\n\n${found.map(({ number }) => `- #${number}`).join('\n') || 'None.'}`;
  const largest = asked =>
    changes
      .filter(({ level, verdict }) => level === asked && verdict === 'pass')
      .sort((a, b) => b.lines - a.lines)
      .slice(0, 1);

  // GitHub gives at most 1,000 runs to one question, so each day is asked for.
  const runs = [];
  for (let day = Date.parse(since.slice(0, 10)); day <= now; day += 86_400_000)
    runs.push(
      ...gh(
        'api',
        '--paginate',
        `repos/{owner}/{repo}/actions/workflows/ci.yml/runs?event=pull_request&per_page=100&created=${new Date(day).toISOString().slice(0, 10)}`,
        '--jq',
        '.workflow_runs[] | [.head_branch, .head_sha, .conclusion] | @tsv',
      )
        .split('\n')
        .filter(Boolean)
        .map(line => line.split('\t')),
    );
  const before = last?.body?.match(/^\| \d{4}-\d\d-\d\d \|.*\|$/gm) ?? [
    RESULTS.first,
  ];

  const title = `Patrol since ${since.slice(0, 10)}`;
  const body = [
    `${pulls.length} pull requests merged since ${since}, and ${fixes} of them are fixes (GitHub's search gives 1,000 at most). To list the fixes:\n`,
    '```bash',
    `gh pr list --state merged --base main --limit 1000 --search '${merged} fix in:title'`,
    '```\n',
    'What to do with them is in CONTRIBUTING.md, "How the rules correct themselves". Then close this as completed: it is the record, and the next patrol counts from it.',
    `\n## ${RESULTS.heading}\n`,
    ...RESULTS.head,
    ...before,
    results(since, pulls, runs),
    list(
      'Lowered review levels',
      changes.filter(({ verdict }) => verdict === 'lowered'),
    ),
    list('The largest that asked for a `quick` review', largest('quick')),
    list('The largest that asked for none', largest('none')),
    list(
      'Breaking changes that touched no design page: is a decision missing?',
      changes.filter(
        ({ breaking, touches }) =>
          breaking && !touches(/^documentation\/designs\//),
      ),
    ),
    list(
      'Changes of CI, a check, a limit or an exception list: was one loosened, and why?',
      changes.filter(({ touches }) => PATHS.ci.some(touches)),
    ),
  ].join('\n');
  if (dryRun) {
    log(`${title}\n\n${body}`);
    return;
  }
  gh('label', 'create', label, '--force', '--color', '5319e7');
  log(
    gh('issue', 'create', '--label', label, '--title', title, '--body', body),
  );
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  patrol({ dryRun: process.argv.includes('--dry-run') });
}
