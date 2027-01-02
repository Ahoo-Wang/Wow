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
import { isCode, patrol, RAISED, results, RESULTS } from './patrol.mjs';
import { isFix, PATROL } from './release-admission.mjs';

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
/** What a patrol leaves behind. */
const DONE = {
  title: 'Patrol since x',
  body: PATROL.questions.map(q => `## ${q}\n\nYes.\n`).join('\n'),
  state: 'CLOSED',
  stateReason: 'COMPLETED',
};
const file = (path, additions = 1) => ({ path, additions, deletions: 0 });
/** A file as GitHub's REST API gives it, one line of it changed. */
const modified = (filename, was, now) => ({
  filename,
  status: 'modified',
  additions: 1,
  deletions: 1,
  patch: `@@ -1 +1 @@\n-${was}\n+${now}`,
});
const PIN = modified(
  '.github/workflows/ci.yml',
  `      - uses: actions/checkout@${'a'.repeat(40)} # v7.0.0`,
  `      - uses: actions/checkout@${'b'.repeat(40)} # v7.0.1`,
);

/** The issue that a patrol opens, or undefined; `asked` collects the questions. */
function opened({
  patrols = [],
  pulls = FIXES,
  files = {},
  runs = '',
  issues = [],
  asked = [],
}) {
  let issue;
  const gh = (command, verb, ...args) => {
    const question = [command, verb, ...args].join(' ');
    asked.push(question);
    if (question.startsWith('issue list --label'))
      return JSON.stringify(patrols);
    if (question.startsWith('issue list --state open'))
      return JSON.stringify(issues.filter(({ open }) => open));
    if (question.startsWith('issue list --state closed --search closed:>='))
      return JSON.stringify(issues.filter(({ open }) => !open));
    if (question.startsWith('pr list')) return JSON.stringify(pulls);
    if (question.includes('/runs?')) return runs;
    if (command === 'api') {
      const all = files[/\/pulls\/(\d+)\//.exec(question)[1]];
      return JSON.stringify([all.slice(0, 1), all.slice(1)]);
    }
    if (command === 'issue') issue = { title: args[5], body: args[7], args };
    return '';
  };
  patrol({ gh, now: NOW, version: '10.0.0-rc.32', log: () => {} });
  return issue;
}

test('a patrol is due 7 days and 100 fixes after the last one was closed as completed', () => {
  const closed = (closedAt, stateReason = 'COMPLETED') => ({
    ...DONE,
    number: 1,
    stateReason,
    createdAt: closedAt,
    closedAt,
  });
  for (const [what, about, since] of [
    ['the first one', {}, '2026-12-22'],
    [
      '99 fixes, and an update of a dependency',
      {
        patrols: [closed('2027-01-02T00:00:00Z')],
        pulls: [...FIXES.slice(1), pull(1, { title: 'fix(deps): x' })],
      },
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
      { patrols: [{ ...DONE, number: 2, state: 'OPEN', stateReason: '' }] },
    ],
    [
      'one that left a question open is none',
      {
        patrols: [
          {
            ...closed('2027-01-15T00:00:00Z'),
            body: `${DONE.body}\n${PATROL.unanswered}`,
          },
          { ...closed('2027-01-16T00:00:00Z'), body: '' },
          { ...closed('2027-01-17T00:00:00Z'), title: 'Rule: x' },
          closed('2027-01-02T00:00:00Z'),
        ],
      },
      '2027-01-02',
    ],
    [
      'another open issue with the label holds up none',
      {
        patrols: [
          { ...DONE, number: 2, title: 'Rule: x', state: 'OPEN' },
          closed('2027-01-02T00:00:00Z'),
        ],
      },
      '2027-01-02',
    ],
    [
      '99 fixes in 27 days',
      { patrols: [closed('2026-12-24T06:30:00Z')], pulls: FIXES.slice(1) },
    ],
    [
      '99 fixes in 28 days',
      { patrols: [closed('2026-12-23T06:30:00Z')], pulls: FIXES.slice(1) },
      '2026-12-23',
    ],
  ])
    assert.equal(opened(about)?.title, since && `Patrol since ${since}`, what);
  assert.deepEqual(opened({}).args.slice(0, 4), [
    '--label',
    'patrol',
    // Whoever has it assigned is told; a bot opened it.
    '--assignee',
    'Ahoo-Wang',
  ]);
});

test('the issue lists what the patrol reads, by number', () => {
  const source = lines => [file('typescript/wow-react/src/a.ts', lines)];
  const asked = [];
  const { body } = opened({
    asked,
    pulls: [
      ...FIXES,
      pull(1, {
        files: [file('test/tck/src/test/kotlin/Log.kt')],
        body: '<!-- x -->\nReview: none only a move',
      }),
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
      pull(10, { files: [file('skills/wow-develop/SKILL.md')] }),
      pull(11, { files: [file('typescript/AGENTS.md')] }),
      pull(12, { files: [file('skills/wow-develop/references/reads.md')] }),
      pull(13, {
        files: source(400),
        body: 'Review: deep abcdef1 2 https://github.com/a/b/pull/13#x',
      }),
      // Merged before the line had to carry the link: the largest all the same.
      pull(16, { files: source(500), body: 'Review: deep abcdef1 1' }),
      pull(17, { files: [file('RELEASING.md')] }),
      pull(18, { files: [file('.github/RULES.md')] }),
      pull(14, {
        files: [
          file(
            'test/architecture/src/signatureTest/resources/archunit_store/stored.rules',
          ),
        ],
      }),
      pull(15, { files: [file('.github/scripts/ci-scope.mjs')] }),
      pull(19, { files: [file('.github/workflows/soak.yml')] }),
      pull(20, { files: [file('core/runtime/build.gradle.kts')] }),
      // It holds the ceilings of the files over 600 code lines.
      pull(26, { files: [file('platform/ops/console/eslint.config.js')] }),
    ],
    issues: [
      { number: 21, title: 'Rule: AGENTS.md, a heavy command', open: true },
      { number: 22, title: '[Decision] a header more', open: true },
      { number: 23, title: '[Skill] wow-client: x', open: false },
      // GitHub's search for a word of a title finds these too.
      { number: 24, title: 'The Rule: x', open: true },
      { number: 25, title: 'Rules of a page', open: true },
    ],
    files: {
      // The list of `gh pr list` does not say that it came out of the SPI.
      1: [
        {
          filename: 'test/tck/src/test/kotlin/Log.kt',
          previous_filename:
            'core/spi/src/main/kotlin/me/ahoo/wow/spi/log/Log.kt',
          additions: 1,
          deletions: 1,
        },
      ],
      8: [{ filename: 'codecov.yml', additions: 1, deletions: 1 }],
      9: [PIN],
    },
  });
  const sections = body
    .split('\n## ')
    .slice(1)
    .map(text => [text.split('\n')[0], text]);
  const numbers = Object.fromEntries(
    sections
      .slice(-7)
      .map(([heading, text]) => [heading, text.match(/#\d+/g) ?? []]),
  );
  assert.deepEqual(numbers, {
    'Issues about a rule, a Skill or a decision, open or closed since': [
      '#21',
      '#22',
      '#23',
    ],
    'Reviews that found something of medium or above': ['#13', '#16'],
    'New, changed or deleted rules and Skills': ['#10', '#11', '#17', '#18'],
    'Lowered review levels': ['#1'],
    'The largest that asked for a deep, a quick and no review': [
      '#16',
      '#3',
      '#4',
    ],
    'Breaking changes that touched no design page': ['#5'],
    'Changes of CI, a build, a limit or an exception list': [
      '#7',
      '#8',
      '#14',
      '#15',
      '#19',
      '#20',
      '#26',
    ],
  });
  assert.match(body, /\n- #16: deep\n- #3: quick\n- #4: none\n/);
  // Each question waits for its answer, and nothing else says that it does:
  // an issue that holds the word does not count as a patrol.
  const asks = sections.filter(([heading]) => heading.endsWith('?'));
  assert.deepEqual(
    asks.map(([heading]) => heading),
    PATROL.questions,
  );
  for (const [heading, text] of asks)
    assert.ok(text.trimEnd().endsWith(`\n\n${PATROL.unanswered}`), heading);
  assert.equal(body.split(PATROL.unanswered).length - 1, asks.length);
  assert.match(body, /^121 pull requests merged .* 100 of them are fixes/);
  assert.ok(
    asked.some(question => question.includes('/pulls/8/files')),
    'gh gives 100 files of a pull request, and the rest is asked for',
  );
  assert.ok(
    asked.some(question => question.includes('/pulls/9/files')),
    'gh gives no patch, which tells the pins of a bot',
  );
});

test("a dependency bot's pull request is listed unless it only moves pins, a fork's of that name always", () => {
  const lowered = 'Lowered review levels';
  const largest = 'The largest that asked for a deep, a quick and no review';
  const checks = 'Changes of CI, a build, a limit or an exception list';
  const command = modified(PIN.filename, '      - run: a', '      - run: b');
  const limit = modified('renovate.json', '  "a": 1', '  "a": 2');
  const lockfile = modified('pnpm-lock.yaml', '  a: 1.0.0', '  a: 1.0.1');
  const comments = { body: 'Review: none only comments' };
  const fork = { isCrossRepository: true };
  for (const [what, files, about, expected] of [
    ['a pin', [PIN], {}, []],
    ['a command', [command], comments, [lowered, checks]],
    ['a pin and a limit', [PIN, limit], {}, [largest, checks]],
    ['a lockfile', [lockfile], {}, [largest]],
    ["a fork's pin", [PIN], fork, [largest, checks]],
  ])
    for (const headRefName of ['renovate/x', 'dependabot/x']) {
      const { body } = opened({
        pulls: [
          pull(1, {
            headRefName,
            files: files.map(({ filename }) => file(filename)),
            ...about,
          }),
          ...FIXES,
        ],
        files: { 1: files },
      });
      assert.deepEqual(
        body
          .split('\n## ')
          .slice(-7)
          .filter(text => /^- #1\b/m.test(text))
          .map(text => text.split('\n')[0]),
        expected,
        `${what} on ${headRefName}`,
      );
    }
});

// As GitHub answers: one row a run, with the conclusion of its last attempt.
const RUNS = [
  ['a', '1', 'success', '2'],
  ['a', '2', 'success', '1'],
  ['b', '3', 'cancelled', '1'],
  ['c', '4', 'success', '1'],
  ['e', '6', 'timed_out', '1'],
  ['not-merged', '5', 'failure', '1'],
];

test('the results are counted over the changes of code, the lines over all', () => {
  const code = (headRefName, findings, title = 'fix(kernel): x') => ({
    headRefName,
    findings,
    title,
    grown: 0,
    pages: 0,
  });
  assert.equal(
    results(
      '2027-01-01T00:00:00Z',
      [
        code('a', 3),
        code('b', 0, 'refactor!: x'),
        code('c', undefined, 'feat(api): x'),
        { ...code('d'), grown: 1300, pages: -8 },
        { ...code('e'), grown: -65 },
        { ...code('docs', 97, 'docs: x'), grown: 0, pages: -3 },
      ],
      RUNS,
    ),
    // a was run again after a failure, and has two commits; d has no run. The
    // lines are those of every change, documents too.
    '| 2027-01-01 | 5 | 40% | 1.50 | 25% | 50% | +1,235 | -11 |',
  );
  // A row that a column more was not given breaks the table for good.
  for (const row of [...RESULTS.head, RESULTS.first])
    assert.equal(row.split('|').length, 10, row);
  assert.equal(
    results('2027-01-01T00:00:00Z', [], RUNS),
    '| 2027-01-01 | 0 | - | - | - | - | 0 | 0 |',
  );
  for (const title of ['feat: x', 'perf(http)!: x', 'refactor(a, b): x'])
    assert.ok(isCode(title), title);
  for (const title of ['docs: x', 'fix(deps): x', 'ci: x', 'feature: x'])
    assert.ok(!isCode(title), title);
});

test('each patrol puts its row under those of the patrols before', () => {
  const rows = ({ body }) => body.match(/^\| \d{4}-.*$/gm);
  const asked = [];
  const read = { headRefName: 'read', title: 'feat: x' };
  const first = opened({
    asked,
    runs: 'x\tabc\tsuccess\t2\nread\tdef\tsuccess\t1\n',
    pulls: [
      ...FIXES,
      // PR Safety takes the review line in these forms, and the last one stands.
      pull(1, {
        ...read,
        body: 'Review: none x\r\n- **Review: deep abcdef1 3**',
      }),
      pull(2, { ...read, body: '<!--\nReview: quick abcdef1 9\n-->' }),
      pull(4, {
        headRefName: 'grows',
        title: 'docs: x',
        files: [
          { path: 'a/page.md', additions: 9, deletions: 2 },
          { path: 'a/test/api/root.api.md', additions: 50, deletions: 0 },
          {
            path: 'core/spi/src/main/kotlin/A.kt',
            additions: 30,
            deletions: 10,
          },
          {
            path: 'core/spi/src/test/kotlin/ATest.kt',
            additions: 99,
            deletions: 0,
          },
        ],
      }),
      pull(3, { headRefName: 'renovate/x', title: 'feat: x' }),
    ],
    files: { 3: [PIN] },
  });
  assert.deepEqual(rows(first), [
    RESULTS.first,
    '| 2026-12-22 | 102 | 1% | 3.00 | 0% | 50% | +20 | +109 |',
  ]);
  const days = asked.filter(question => question.includes('/runs?'));
  assert.equal(
    days.length,
    30,
    'GitHub answers 1,000 runs at most: one day each',
  );
  assert.equal(
    days.at(-1),
    'api --paginate repos/{owner}/{repo}/actions/workflows/ci.yml/runs?event=pull_request&per_page=100&created=2027-01-20 --jq .workflow_runs[] | [.head_branch, .head_sha, .conclusion, .run_attempt] | @tsv',
  );

  const done = (number, createdAt, closedAt, body) => ({
    ...DONE,
    number,
    createdAt,
    closedAt,
    body,
  });
  const second = opened({
    patrols: [
      done(
        9,
        '2027-01-04T00:00:00Z',
        '2027-01-06T00:00:00Z',
        DONE.body, // somebody took the table out
      ),
      done(
        8,
        '2026-12-29T00:00:00Z',
        '2026-12-30T00:00:00Z',
        `| 2020-01-01 | no row of the table |\n${first.body.replaceAll(PATROL.unanswered, 'Answered.')}`,
      ),
    ],
  });
  assert.deepEqual(rows(second), [
    ...rows(first),
    // From the day the last one was opened: what merged until it was done counts.
    '| 2027-01-04 | 100 | 0% | - | - | - | 0 | +100 |',
  ]);
  assert.match(second.body, /the two patrols before this one #8 #9: /);
});

test('what sends somebody to raise an issue gives it a title the patrol looks for', () => {
  const read = path =>
    readFileSync(new URL(`../../${path}`, import.meta.url), 'utf8');
  const [rule, decision, skill] = RAISED;
  assert.ok(read('AGENTS.md').includes(`\`${rule}<`));
  // Blank issues are off, so without a form the web has no way in.
  for (const [form, start] of [
    ['rule', rule],
    ['owner_decision', decision],
    ['skill', skill],
  ])
    assert.match(
      read(`.github/ISSUE_TEMPLATE/${form}.md`),
      new RegExp(`^title: ['"]${start.replace(/[[\]]/g, '\\$&')}['"]$`, 'm'),
    );
  const skills = JSON.parse(read('skills/plugins.json')).plugins.flatMap(
    ({ skills: some }) => some.include ?? some,
  );
  assert.ok(skills.length >= 7);
  for (const name of skills)
    assert.ok(
      read(`skills/${name}/SKILL.md`).includes(`\`${skill}${name}: <`),
      name,
    );
  for (const path of [
    'documentation/docs/en/start/skills.md',
    'documentation/docs/zh/start/skills.md',
  ])
    assert.ok(read(path).includes(`\`${skill}<`), path);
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
  'issue list --label'*) printf '%s' '${JSON.stringify(patrols)}' ;;
  'issue list'*) echo '[]' ;;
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
  const last = { ...DONE, number: 1, createdAt: closedAt };
  const { asked } = script({
    patrols: [{ ...last, closedAt }],
    pulls: FIXES,
  });
  for (const command of [
    'issue list --label patrol --state all --limit 1000 --json ',
    // Without a limit, gh gives 30.
    `pr list --state merged --base main --search merged:>=${closedAt} --limit 1000 --json `,
    `issue list --state closed --search closed:>=${closedAt} --limit 1000 --json `,
    'issue create --label patrol --assignee Ahoo-Wang --title Patrol since 2026-01-01 --body 100 pull requests merged',
  ])
    assert.ok(`\n${asked}`.includes(`\n${command}`), command);
});

test('the script prints the issue in a dry run, due or not', () => {
  const { output, asked } = script({}, '--dry-run');
  assert.match(output, /^Patrol since 2026-12-22$/m);
  assert.match(output, /^0 pull requests merged/m);
  assert.doesNotMatch(asked, /issue create/);
});
