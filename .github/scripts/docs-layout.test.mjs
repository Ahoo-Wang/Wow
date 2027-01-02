/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import {
  cpSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  realpathSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  layoutProblems,
  limitOf,
  repositoryProblems,
  trackedFiles,
} from './docs-layout.mjs';

const allowed = [
  'README.md',
  'README.zh-CN.md',
  'CONTRIBUTING.md',
  'AGENTS.md',
  '.github/AGENTS.md',
  '.github/RULES.md',
  'typescript/wow-client/CLAUDE.md',
  'wow-core/README.zh-CN.md',
  'documentation/docs/en/guide/index.md',
  'documentation/designs/00-architecture.md',
  'documentation/designs/README.md',
  'typescript/wow-view-engine/docs/design/ui/theme.md',
  'typescript/storybook/docs/scenarios.md',
  'examples/eshop/DX-GAPS.md',
  'typescript/TODO.md',
  'RELEASING.md',
  'typescript/RELEASING.md',
  'typescript/release-notes/v9.8.0.md',
  'test/benchmarks/results/reports/v10-actions-l3-l4-rc.md',
  'skills/wow-client/references/api.md',
  '.agents/skills/release/SKILL.md',
  '.agents/skills/shadcn/rules/forms.md',
  '.claude/skills/shadcn',
  'typescript/wow-client/test/api/root.api.md',
  'typescript/wow-view-engine/THIRD_PARTY_NOTICES.md',
  '.github/ISSUE_TEMPLATE/bug_report.md',
  '.github/release-notes/prerelease.md',
  'documentation/diagrams/Event-Compensation-UserCase.puml',
  'documentation/docs/public/images/logo.svg',
  'typescript/storybook/stories/view-engine/Intro.mdx',
];

test('the canonical locations pass', () => {
  assert.deepEqual(layoutProblems(allowed), []);
});

test('nothing may be tracked under the retired trees', () => {
  const problems = layoutProblems([
    'document/design/assets/logo.svg',
    'docs/superpowers/specs/a.md',
  ]);
  assert.equal(problems.length, 2);
  assert.match(
    problems[0],
    /^document\/design\/assets\/logo\.svg: document\/ is retired/,
  );
  assert.match(
    problems[1],
    /^docs\/superpowers\/specs\/a\.md: docs\/superpowers\/ is retired/,
  );
});

test('Markdown outside the canonical locations fails', () => {
  for (const path of [
    'NOTES.md',
    'docs/plan.md',
    'typescript/docs/review.md',
    'typescript/release-notes/archive/v9.2.0.md',
    'typescript/storybook/docs/review2/r1.md',
    'platform/ops/console/design-qa.md',
    'documentation/designs/archive/old-design.md',
    'documentation/designs/notes/a.md',
    'documentation/designs/v10/decisions.md',
    'documentation/designs/decisions.md',
    'documentation/designs/2026-12-22-new-design.md',
    'documentation/designs/roadmap.md',
    'typescript/wow-client/docs/superpowers/plans/a.md',
    'wow-core/src/main/kotlin/NOTES.md',
    '.claude/skills/shadcn/SKILL.md',
  ])
    assert.match(
      layoutProblems([path]).join('\n'),
      /Markdown outside the canonical locations/,
      path,
    );
});

test('PlantUML lives only under documentation/diagrams/', () => {
  assert.deepEqual(
    layoutProblems(['documentation/diagrams/use-case.puml']),
    [],
  );
  assert.match(
    layoutProblems(['documentation/docs/public/flow.puml'])[0],
    /PlantUML belongs under documentation\/diagrams\//,
  );
});

test('a rendered SVG beside its diagram source fails', () => {
  const problems = layoutProblems([
    'documentation/diagrams/use-case.puml',
    'documentation/diagrams/use-case.svg',
    'documentation/docs/public/images/flow.mmd',
    'documentation/docs/public/images/flow.svg',
    'documentation/docs/public/images/logo.svg',
  ]);
  assert.deepEqual(problems, [
    'documentation/diagrams/use-case.svg: rendered beside its diagram source; commit only the source',
    'documentation/docs/public/images/flow.svg: rendered beside its diagram source; commit only the source',
  ]);
});

const DESIGNS = 'documentation/designs';
const AGENTS = `# Wow

## Read this first

00 the whole · 10† security.

| You change | Read first |
| --- | --- |
| \`core/kernel\`, \`package.json\` | 00; \`log\`: 10 |
| Any \`console\` | \`docs/design/theme.md\` |

## Who decides
`;

/** A repository in a temporary directory: a small sound one, with `texts` in it. */
function repository(t, texts = {}) {
  const root = mkdtempSync(join(realpathSync(tmpdir()), 'docs-layout-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  for (const [path, text] of Object.entries({
    'AGENTS.md': AGENTS,
    'package.json': '',
    'core/kernel/src/Kernel.kt': '// 00-architecture.md §1\nclass Kernel\n',
    'platform/console/index.html': '',
    'typescript/view/docs/design/theme.md': '',
    [`${DESIGNS}/00-architecture.md`]: '# 架构\n',
    ...texts,
  })) {
    mkdirSync(join(root, dirname(path)), { recursive: true });
    writeFileSync(join(root, path), text);
  }
  execFileSync('git', ['init', '-q'], { cwd: root });
  execFileSync('git', ['add', '-A'], { cwd: root });
  return root;
}

test('a link of a rule file or a design page leads somewhere', t => {
  const links = [
    '[a](CONTRIBUTING.md#who-reviews-it-now) [`b`](/CONTRIBUTING.md "title")',
    '[a](#who-decides) ![b](logo.svg?raw=true) [c](core/kernel/) [d](documentation/designs)',
    '[a](CONTRIBUTING.md#第一条事实) [b](CONTRIBUTING.md#%E7%AC%AC%E4%B8%80%E6%9D%A1%E4%BA%8B%E5%AE%9E) [c](CONTRIBUTING.md#notes-1)',
    '[a](core/kernel/src/Kernel.kt#L2) [b](https://a.b/gone.md) [c](mailto:a@b.c)',
    '`[a](gone.md)` <!-- [a](gone.md) -->',
    '```md\n[a](gone.md)\n```',
    '[a](gone.md) [b](CONTRIBUTING.md#gone) [c](contributing.md)',
    '[a]: gone.md "title"\n<a href="gone.html"> <img src="gone.svg">',
  ];
  const problems = repositoryProblems(
    repository(t, {
      'AGENTS.md': `${AGENTS}\n${links.join('\n')}\n`,
      'CONTRIBUTING.md':
        '# Contributing\n## [Who](README.md) `reviews` it, *now*?\n## 第一条　事实\n## Notes\n## Notes\n[up](../AGENTS.md)\n',
      '.github/RULES.md': '[a](../AGENTS.md) [b](AGENTS.md)',
      'logo.svg': '',
      'README.md': '[not a rule file](gone.md)',
      [`${DESIGNS}/00-architecture.md`]: '[a](01-gone.md) [b](README.md)',
      [`${DESIGNS}/README.md`]: '[a](00-architecture.md) [b](../../AGENTS.md)',
    }),
  );
  assert.deepEqual(problems, [
    '.github/RULES.md:1: the link AGENTS.md leads nowhere',
    'AGENTS.md:22: the link gone.md leads nowhere',
    'AGENTS.md:22: the link CONTRIBUTING.md#gone leads nowhere',
    'AGENTS.md:22: the link contributing.md leads nowhere',
    'AGENTS.md:23: the link gone.md leads nowhere',
    'AGENTS.md:24: the link gone.html leads nowhere',
    'AGENTS.md:24: the link gone.svg leads nowhere',
    'CONTRIBUTING.md:6: the link ../AGENTS.md leads nowhere',
    'documentation/designs/00-architecture.md:1: the link 01-gone.md leads nowhere',
  ]);
});

test('a test, script, workflow or page that is named exists', t => {
  const problems = repositoryProblems(
    repository(t, {
      '.github/AGENTS.md':
        'held by `ci.yml`, `bounds.test.ts`, `gone.test.mjs`',
      '.github/workflows/ci.yml': '',
      'typescript/client/test/bounds.test.ts': '',
      'typescript/client/src/axis.ts': 'export type AxisSpec = 1;\n',
      'typescript/client/AGENTS.md': 'built into `dist/gone.mjs`',
      'core/kernel/src/test/LogTest.kt':
        'class LogTest\nclass MongoLogTest : LogTest()\n',
      [`${DESIGNS}/00-architecture.md`]: [
        '守 `LogTest` `:kernel MongoLogTest`（每晚）`checkKotlinAbi`。遵守 `retry.timeout`，类型 `AxisSpec`',
        '守 `GoneTest`、`:kernel GoneSpec`，跑 `scripts/gone.sh` 与 `gone.yml`',
        '- 没取：`GoneTest` 的做法',
        '并入原 `2026-10-29-gone-design.md`',
      ].join('\n'),
      'core/kernel/src/Kernel.kt':
        '// v10-local-baseline.md, documentation/designs/02-write.md §3',
    }),
  );
  assert.deepEqual(
    problems.map(problem => problem.replace(/ is gone; .*/, '')),
    [
      '.github/AGENTS.md:1: gone.test.mjs',
      'documentation/designs/00-architecture.md:2: GoneTest',
      'documentation/designs/00-architecture.md:2: GoneSpec',
      'documentation/designs/00-architecture.md:2: scripts/gone.sh',
      'documentation/designs/00-architecture.md:2: gone.yml',
      'core/kernel/src/Kernel.kt:1: 02-write.md',
    ],
  );
});

test('"Read this first" sends to what exists', t => {
  const problems = (agents, texts) =>
    repositoryProblems(repository(t, { 'AGENTS.md': agents, ...texts }));
  assert.deepEqual(problems(AGENTS), []);
  assert.deepEqual(
    problems(
      AGENTS.replace('| Any', '| `core/gone`, any')
        .replace('00; ', '00, 07; ')
        .replace('theme.md', 'gone.md'),
    ),
    [
      'AGENTS.md:10: docs/design/gone.md is gone; name what says or holds this now',
      'AGENTS.md: "Read this first" sends to page 07, and documentation/designs/ has none',
      'AGENTS.md: "Read this first" has a row for core/gone, which does not exist',
    ],
  );
  assert.deepEqual(problems(AGENTS, { [`${DESIGNS}/10-security.md`]: '' }), [
    'AGENTS.md: "Read this first" marks page 10 as not written, and it is; take the † off',
  ]);
  assert.deepEqual(problems('# Wow\n'), [
    'AGENTS.md: has no section "Read this first"',
  ]);
});

test('a decision record is at most 1,000 bytes', t => {
  const record = (title, bytes) => {
    const text = `### ${title}\n\n- 没取：总线。`;
    return `${text}${'x'.repeat(bytes - Buffer.byteLength(text))}\n\n`;
  };
  const text = `${record('够短', 1000)}${record('太长', 1001)}### 不是决定\n${'x'.repeat(2000)}\n`;
  assert.deepEqual(
    repositoryProblems(
      repository(t, { [`${DESIGNS}/00-architecture.md`]: text }),
    ),
    [
      'documentation/designs/00-architecture.md: "### 太长" has more than 1,000 bytes; keep the reason and what was not taken',
    ],
  );
});

test('run as CI runs it, a problem is printed and fails the job', t => {
  const run = texts => {
    const root = repository(t, texts);
    const script = join(root, '.github/scripts/docs-layout.mjs');
    cpSync(
      fileURLToPath(new URL('./docs-layout.mjs', import.meta.url)),
      script,
    );
    return spawnSync(process.execPath, [script], { encoding: 'utf8' });
  };
  assert.equal(run().status, 0);
  const { status, stderr } = run({ 'NOTES.md': '' });
  assert.equal(status, 1);
  assert.match(stderr, /^NOTES\.md: Markdown outside the canonical locations/);
});

test('rule files and design pages stay within their byte limits', t => {
  for (const [path, bytes] of [
    ['AGENTS.md', 16 * 1024],
    ['CONTRIBUTING.md', 16 * 1024],
    ['RELEASING.md', 16 * 1024],
    ['typescript/RELEASING.md', 16 * 1024],
    ['test/benchmarks/README.md', 16 * 1024],
    ['.github/AGENTS.md', 8 * 1024],
    ['.github/RULES.md', 8 * 1024],
    [`${DESIGNS}/constitution.md`, 6 * 1024],
    [`${DESIGNS}/exceptions.md`, 4 * 1024],
    [`${DESIGNS}/principles.md`, 26 * 1024],
    [`${DESIGNS}/00-architecture.md`, 20 * 1024],
    [`${DESIGNS}/01-programming-model.md`, 15 * 1024],
    ['README.md', undefined],
    [`${DESIGNS}/README.md`, undefined],
  ])
    assert.equal(limitOf(path), bytes, path);

  // Exact byte boundary passes; one byte over fails (including multi-byte UTF-8).
  const atLimit = 'x'.repeat(8 * 1024);
  const overUtf8 = `${'中'.repeat(2730)}${'x'.repeat(3)}`; // 8190 + 3 = 8193 bytes
  assert.deepEqual(
    repositoryProblems(repository(t, { '.github/AGENTS.md': atLimit })),
    [],
  );
  assert.deepEqual(
    repositoryProblems(repository(t, { '.github/AGENTS.md': overUtf8 })),
    [
      '.github/AGENTS.md: 8193 bytes exceeds its 8192-byte limit; take out what a check already holds or another page already says',
    ],
  );
});

test('every rule file and design page has its limit matching documentation/designs/README.md', () => {
  const root = fileURLToPath(new URL('../..', import.meta.url));
  const tracked = trackedFiles(root);
  assert.deepEqual(
    tracked.filter(file => /(^|\/)AGENTS\.md$/.test(file) && !limitOf(file)),
    [],
  );
  assert.equal(limitOf('CONTRIBUTING.md'), 16384);
  assert.equal(limitOf('.github/RULES.md'), 8192);
  const readme = readFileSync(join(root, `${DESIGNS}/README.md`), 'utf8');
  const rows = readme.matchAll(/^\| (\[.*?) \|.*\| .*?(\d+) KB/gm);
  const pages = [...rows].flatMap(([, links, limit]) =>
    [...links.matchAll(/\((.*?)\)/g)].map(([, page]) => [page, Number(limit)]),
  );
  assert.ok(pages.length > 10);
  // A page the table does not name is one nobody is sent to.
  assert.deepEqual(
    pages.map(([page]) => `${DESIGNS}/${page}`).sort(),
    tracked
      .filter(
        file => file.startsWith(`${DESIGNS}/`) && !file.endsWith('/README.md'),
      )
      .sort(),
  );
  for (const [page, limit] of pages)
    assert.equal(limitOf(`${DESIGNS}/${page}`), limit * 1024, page);
  assert.equal(limitOf(`${DESIGNS}/README.md`), undefined);
});

test('the repository follows the layout', () => {
  assert.deepEqual(repositoryProblems(), []);
});
