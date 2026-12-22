/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { isCode, isFix, patrol, results, RESULTS } from './patrol.mjs';

const NOW = Date.parse('2027-01-20T06:30:00Z');

const pull = (number, overrides = {}) => ({
  number,
  title: 'feat: x',
  body: '',
  labels: [],
  files: [{ path: 'documentation/docs/en/a.md', additions: 1, deletions: 0 }],
  headRefName: 'x',
  isCrossRepository: false,
  ...overrides,
});
const FIXES = Array.from({ length: 100 }, (_, n) =>
  pull(n + 1000, { title: 'fix(kernel): x' }),
);
const file = (path, additions = 1) => ({ path, additions, deletions: 0 });

/** The issue that a patrol opens, or undefined; `asked` collects the questions. */
function opened({
  patrols = [],
  pulls = FIXES,
  files = [],
  runs = '',
  asked = [],
}) {
  let issue;
  const gh = (command, verb, ...args) => {
    const question = [command, verb, ...args].join(' ');
    asked.push(question);
    if (question.startsWith('issue list')) return JSON.stringify(patrols);
    if (question.startsWith('pr list')) return JSON.stringify(pulls);
    if (question.includes('/runs?')) return runs;
    if (command === 'api') return JSON.stringify([files.slice(0, 1), files]);
    if (command === 'issue') issue = { title: args[3], body: args[5], args };
    return '';
  };
  patrol({ gh, now: NOW, version: '10.0.0-rc.32', log: () => {} });
  return issue;
}

test('a patrol is due 7 days and 100 fixes after the last one was closed as completed', () => {
  const closed = (closedAt, stateReason = 'COMPLETED') => ({
    number: 1,
    state: 'CLOSED',
    stateReason,
    closedAt,
  });
  for (const [what, about, since] of [
    ['the first one', {}, '2026-12-22'],
    [
      '99 fixes, and an update of a dependency',
      { pulls: [...FIXES.slice(1), pull(1, { title: 'fix(deps): x' })] },
    ],
    [
      'the last one of three',
      {
        patrols: [
          closed('2027-01-13T06:30:00Z'),
          closed('2027-01-05T00:00:00Z'),
        ],
      },
      '2027-01-13',
    ],
    ['6 days', { patrols: [closed('2027-01-13T06:31:00Z')] }],
    [
      'one closed as not planned is none',
      {
        patrols: [
          closed('2027-01-19T00:00:00Z', 'NOT_PLANNED'),
          closed('2027-01-02T00:00:00Z'),
        ],
      },
      '2027-01-02',
    ],
    [
      'one is open',
      { patrols: [{ number: 2, state: 'OPEN', stateReason: '' }] },
    ],
  ])
    assert.equal(opened(about)?.title, since && `Patrol since ${since}`, what);
  assert.deepEqual(opened({}).args.slice(0, 2), ['--label', 'patrol']);
});

test('the issue lists what the patrol reads, by number', () => {
  const source = lines => [file('typescript/wow-react/src/a.ts', lines)];
  const asked = [];
  const { body } = opened({
    asked,
    pulls: [
      ...FIXES,
      pull(1, { files: source(200), body: 'Review: none only a move' }),
      pull(2, { files: source(150), body: 'Review: quick abcdef1 0' }),
      pull(3, { files: source(160), body: 'Review: quick abcdef1 0' }),
      pull(4, { files: source(60) }),
      pull(5, { labels: [{ name: 'breaking-change' }] }),
      pull(6, {
        labels: [{ name: 'breaking-change' }],
        files: [file('documentation/designs/03-log-and-snapshot.md')],
      }),
      // Its exception list grew under a name that no list of names had (#10311).
      pull(7, {
        files: [
          file(
            'test/architecture/src/test/kotlin/me/ahoo/wow/architecture/RequestContextRules.kt',
          ),
        ],
      }),
      pull(8, { files: Array(100).fill(file('a/b.md')) }),
      pull(9, {
        headRefName: 'renovate/x',
        files: [file('.github/workflows/ci.yml')],
      }),
    ],
    files: [{ filename: 'codecov.yml', additions: 1, deletions: 1 }],
  });
  const lists = body
    .split('\n## ')
    .slice(2)
    .map(text => text.match(/#\d+/g) ?? []);
  assert.deepEqual(lists, [['#1'], ['#3'], ['#4'], ['#5'], ['#7', '#8']]);
  assert.match(body, /^109 pull requests merged .* 100 of them are fixes/);
  assert.ok(
    asked.some(question => question.includes('/pulls/8/files')),
    'gh gives 100 files of a pull request, and the rest is asked for',
  );
});

const RUNS = [
  ['a', '1', 'failure'],
  ['a', '1', 'success'],
  ['a', '2', 'success'],
  ['b', '3', 'cancelled'],
  ['c', '4', 'success'],
  ['not-merged', '5', 'failure'],
];

test('the results are counted over the changes of code alone', () => {
  const code = (headRefName, body = '', title = 'fix(kernel): x') =>
    pull(1, { headRefName, body, title });
  assert.equal(
    results(
      '2027-01-01T00:00:00Z',
      [
        code('a', 'Review: deep abcdef1 3'),
        code('b', 'x\nReview: quick abcdef1 0\ny', 'refactor!: x'),
        code('c', 'Review: none only a move', 'feat(api): x'),
        code('d'),
        code('renovate/x', 'Review: deep abcdef1 9', 'fix(deps): x'),
        code('docs', 'Review: deep abcdef1 97', 'docs: x'),
      ],
      RUNS,
    ),
    // a was red once although its re-run passed, and has two commits; d has no run.
    '| 2027-01-01 | 4 | 50% | 1.50 | 33% | 33% |',
  );
  assert.equal(
    results('2027-01-01T00:00:00Z', [], RUNS),
    '| 2027-01-01 | 0 | - | - | - | - |',
  );
  for (const title of ['feat: x', 'perf(http)!: x', 'refactor(a, b): x'])
    assert.ok(isCode(title), title);
  for (const title of ['docs: x', 'fix(deps): x', 'ci: x', 'feature: x'])
    assert.ok(!isCode(title), title);
});

test('each patrol puts its row under those of the patrols before', () => {
  const rows = ({ body }) => body.match(/^\| \d{4}-.*$/gm);
  const asked = [];
  const first = opened({ asked, runs: 'x\tabc\tfailure\n' });
  assert.deepEqual(rows(first), [
    RESULTS.first,
    '| 2026-12-22 | 100 | 0% | - | 0% | 100% |',
  ]);
  const days = asked.filter(question => question.includes('/runs?'));
  assert.equal(
    days.length,
    30,
    'GitHub answers 1,000 runs at most: one day each',
  );
  assert.match(days.at(-1), /created=2027-01-20 /);

  const second = opened({
    patrols: [
      {
        number: 1,
        state: 'CLOSED',
        stateReason: 'COMPLETED',
        closedAt: '2027-01-05T00:00:00Z',
        body: first.body,
      },
    ],
  });
  assert.deepEqual(rows(second), [
    ...rows(first),
    '| 2027-01-05 | 100 | 0% | - | - | - |',
  ]);
});

test('a fix is told by its title', () => {
  for (const title of ['fix: x', 'fix(kernel)!: x', 'fix(spi, runtime): x'])
    assert.ok(isFix(title), title);
  for (const title of ['fix(deps): x', 'feat: fix x', 'fixes: x', 'Fix x'])
    assert.ok(!isFix(title), title);
});

/** Runs the script against a `gh` with these answers: what it printed, and what it asked. */
function script({ patrols = [], pulls = [] }, ...args) {
  const bin = mkdtempSync(join(tmpdir(), 'patrol-'));
  const asked = join(bin, 'asked');
  writeFileSync(
    join(bin, 'gh'),
    `#!/bin/sh
echo "$*" >> '${asked}'
case "$*" in
  'issue list'*) echo '${JSON.stringify(patrols)}' ;;
  'pr list'*) echo '${JSON.stringify(pulls)}' ;;
esac
`,
    { mode: 0o755 },
  );
  try {
    const output = execFileSync(
      process.execPath,
      [fileURLToPath(new URL('./patrol.mjs', import.meta.url)), ...args],
      {
        encoding: 'utf8',
        env: { ...process.env, PATH: `${bin}:${process.env.PATH}` },
      },
    );
    return { output, asked: readFileSync(asked, 'utf8') };
  } finally {
    rmSync(bin, { recursive: true, force: true });
  }
}

test('the script opens the issue, and asks for every pull request since the last patrol', () => {
  const closedAt = '2026-01-01T00:00:00Z';
  const last = { number: 1, state: 'CLOSED', stateReason: 'COMPLETED' };
  const { asked } = script({
    patrols: [{ ...last, closedAt }],
    pulls: FIXES,
  });
  for (const command of [
    'issue list --label patrol --state all --json ',
    // Without a limit, gh gives 30.
    `pr list --state merged --base main --search merged:>=${closedAt} --limit 1000 --json `,
    'issue create --label patrol --title Patrol since 2026-01-01 --body 100 pull requests merged',
  ])
    assert.ok(`\n${asked}`.includes(`\n${command}`), command);
});

test('the script prints the issue in a dry run, due or not', () => {
  const { output, asked } = script({}, '--dry-run');
  assert.match(output, /^Patrol since 2026-12-22$/m);
  assert.match(output, /^0 pull requests merged/m);
  assert.doesNotMatch(asked, /issue create/);
});
