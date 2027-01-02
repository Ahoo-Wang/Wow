/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import {
  addIstanbul,
  addJacoco,
  changedLines,
  escapeWorkflowData,
  escapeWorkflowProperty,
  formatGithubOutput,
  ignorePatterns,
  isMainSource,
  patchVerdict,
  reportKind,
  summary,
  TARGET,
  THRESHOLD,
} from './patch-coverage.mjs';

const KT = 'core/kernel/src/main/kotlin/me/ahoo/wow/kernel/A.kt';
const TS = 'typescript/wow-client/src/fetcher.ts';

const line = (nr, mi, ci, mb = 0, cb = 0) =>
  `<line nr="${nr}" mi="${mi}" ci="${ci}" mb="${mb}" cb="${cb}"/>`;
// A report after test/code-coverage-report's rewrite and jacoco-braces.mjs: the
// package is the file's directory, and the closing braces (lines 4, 9) are gone.
const JACOCO =
  '<report name="r"><package name="core/kernel/src/main/kotlin/me/ahoo/wow/kernel">' +
  '<sourcefile name="A.kt">' +
  line(3, 0, 4) + // covered
  line(5, 2, 0) + // missed
  line(6, 0, 3, 1, 1) + // a branch left: partial
  line(7, 0, 0) + // no instruction: not counted
  line(8, 0, 2) +
  '<counter type="LINE" missed="1" covered="3"/></sourcefile></package></report>';

const ROOT = '/home/runner/work/Wow/Wow';
const ISTANBUL = {
  [`${ROOT}/${TS}`]: {
    path: `${ROOT}/${TS}`,
    statementMap: {
      0: { start: { line: 10 } },
      1: { start: { line: 11 } },
      2: { start: { line: 11 } },
      3: { start: { line: 12 } },
      4: { start: { line: 13 } },
    },
    s: { 0: 1, 1: 0, 2: 5, 3: 0, 4: 2 },
    branchMap: {
      0: {
        loc: { start: { line: 13 } },
        locations: [{ start: { line: 13 } }, { start: { line: 13 } }],
      },
    },
    b: { 0: [2, 0] },
  },
};

const DIFF = `diff --git a/${KT} b/${KT}
index 1..2 100644
--- a/${KT}
+++ b/${KT}
@@ -2,0 +3 @@
+    val a = 1
@@ -4,2 +5,4 @@
-    old()
-    }
+    b()
+    if (x) c() else d()
+    // a comment
+    }
diff --git a/core/kernel/src/test/kotlin/ATest.kt b/core/kernel/src/test/kotlin/ATest.kt
--- a/core/kernel/src/test/kotlin/ATest.kt
+++ b/core/kernel/src/test/kotlin/ATest.kt
@@ -1 +1 @@
-x
+y
diff --git a/gone.kt b/gone.kt
deleted file mode 100644
--- a/gone.kt
+++ /dev/null
@@ -1 +0,0 @@
-gone
`;

test('a unified diff gives the lines each file adds or changes', () => {
  const changed = changedLines(DIFF);
  assert.deepEqual([...changed.get(KT)], [3, 5, 6, 7, 8]);
  assert.deepEqual(
    [...changed.get('core/kernel/src/test/kotlin/ATest.kt')],
    [1],
  );
  assert.equal(changed.has('gone.kt'), false);
});

test('an added line that begins with `++ ` is a line of its file, not the header of another (#9984)', () => {
  const diff = `diff --git a/${KT} b/${KT}
--- a/${KT}
+++ b/${KT}
@@ -4,2 +5,3 @@
--- old
-    }
+    b()
+++ counter
+    c()
@@ -9 +11 @@
-    d()
\\ No newline at end of file
+    e()
\\ No newline at end of file
diff --git a/${TS} b/${TS}
--- a/${TS}
+++ b/${TS}
@@ -1,0 +2 @@
+const f = 1;
`;
  assert.deepEqual(
    [...changedLines(diff)].map(([path, lines]) => [path, [...lines]]),
    [
      [KT, [5, 6, 7, 11]],
      [TS, [2]],
    ],
  );
});

test('diff headers with spaces, non-ASCII octal escapes, quotes, backslashes and tabs decode to repository paths (#8724)', () => {
  const spacePath = 'typescript/wow-client/src/file with space.ts';
  const unicodePath = 'typescript/wow-client/src/中文.ts';
  const unicodeSpacePath = 'typescript/wow-client/src/中文 file.ts';
  const specialPath = 'typescript/wow-client/src/a"b\\c\td.ts';
  const diff = [
    `diff --git a/${spacePath} b/${spacePath}`,
    `--- a/${spacePath}\t`,
    `+++ b/${spacePath}\t`,
    '@@ -1,0 +2,2 @@',
    '+export const c = 3;',
    '+export const d = 4;',
    'diff --git "a/typescript/wow-client/src/\\344\\270\\255\\346\\226\\207.ts" "b/typescript/wow-client/src/\\344\\270\\255\\346\\226\\207.ts"',
    '--- "a/typescript/wow-client/src/\\344\\270\\255\\346\\226\\207.ts"',
    '+++ "b/typescript/wow-client/src/\\344\\270\\255\\346\\226\\207.ts"',
    '@@ -1,0 +2,1 @@',
    '+export const e = 5;',
    '--- "a/typescript/wow-client/src/\\344\\270\\255\\346\\226\\207 file.ts"\t',
    '+++ "b/typescript/wow-client/src/\\344\\270\\255\\346\\226\\207 file.ts"\t',
    '@@ -1,0 +1 @@',
    '+export const f = 6;',
    '--- "a/typescript/wow-client/src/a\\"b\\\\c\\td.ts"',
    '+++ "b/typescript/wow-client/src/a\\"b\\\\c\\td.ts"',
    '@@ -1,0 +3 @@',
    '+export const g = 7;',
    '--- "a/typescript/wow-client/src/deleted \\344\\270\\255.ts"',
    '+++ /dev/null',
    '@@ -1 +0,0 @@',
    '-gone',
  ].join('\n');

  const changed = changedLines(diff);
  assert.deepEqual([...changed.get(spacePath)], [2, 3]);
  assert.deepEqual([...changed.get(unicodePath)], [2]);
  assert.deepEqual([...changed.get(unicodeSpacePath)], [1]);
  assert.deepEqual([...changed.get(specialPath)], [3]);
  assert.equal(changed.size, 4);

  const coverage = new Map([
    [
      spacePath,
      new Map([
        [2, 'missed'],
        [3, 'missed'],
      ]),
    ],
  ]);
  const verdict = patchVerdict({
    changed,
    coverage,
    kinds: new Set(['wow-client']),
  });
  assert.equal(verdict.counted, 2);
  assert.equal(verdict.state, 'fail');
  assert.deepEqual(verdict.uncovered, [`${spacePath}:2`, `${spacePath}:3`]);
  assert.deepEqual(verdict.noData, [
    unicodePath,
    unicodeSpacePath,
    specialPath,
  ]);
});

test('main sources are Kotlin and Java main code and the packages’ sources, not tests or types', () => {
  for (const path of [
    KT,
    TS,
    'core/kernel/src/main/java/A.java',
    'typescript/wow-react/src/a.tsx',
  ])
    assert.ok(isMainSource(path), path);
  for (const path of [
    'core/kernel/src/test/kotlin/ATest.kt',
    'typescript/wow-client/src/a.test.ts',
    'typescript/wow-client/src/types.d.ts',
    'typescript/wow-react/src/a.stories.tsx',
    'typescript/wow-client/test/a.ts',
    'typescript/storybook/src/a.ts',
    'README.md',
  ])
    assert.ok(!isMainSource(path), path);
  assert.equal(reportKind(KT), 'jvm');
  assert.equal(reportKind(TS), 'wow-client');
});

test("JaCoCo's lines: executed lines (including partially branched ci > 0) are covered, missed are missed, and none without instructions", () => {
  const xml = JACOCO.replace(
    line(8, 0, 2),
    `${line(8, 0, 2)}${line(9, 2, 1, 1, 1)}`,
  );
  const lines = addJacoco(new Map(), xml).get(KT);
  assert.deepEqual(Object.fromEntries(lines), {
    3: 'covered',
    5: 'missed',
    6: 'covered',
    8: 'covered',
    9: 'covered',
  });
});

test("Istanbul's lines: a line's highest statement, executed line with an untaken branch counts as covered", () => {
  const lines = addIstanbul(new Map(), ISTANBUL, ROOT).get(TS);
  assert.deepEqual(Object.fromEntries(lines), {
    10: 'covered',
    11: 'covered',
    12: 'missed',
    13: 'covered',
  });
});

test('a line any report covers is covered', () => {
  const coverage = addJacoco(new Map(), JACOCO);
  addJacoco(
    coverage,
    JACOCO.replace(line(5, 2, 0), line(5, 0, 2)).replace(
      line(3, 0, 4),
      line(3, 4, 0),
    ),
  );
  assert.equal(coverage.get(KT).get(5), 'covered');
  assert.equal(coverage.get(KT).get(3), 'covered');
});

test("codecov.yml's ignore list: paths and globs", () => {
  const patterns = ignorePatterns(`codecov:
  max_report_age: off
ignore:
  # a reason
  - core/spi/src/main/kotlin/me/ahoo/wow/spi/Ddl.kt
  - "examples/**/generated/*.kt"
coverage:
  range: 60..100
`);
  const ignored = path => patterns.some(pattern => pattern.test(path));
  assert.ok(ignored('core/spi/src/main/kotlin/me/ahoo/wow/spi/Ddl.kt'));
  assert.ok(ignored('examples/generated/B.kt'));
  assert.ok(ignored('examples/eshop/a/generated/B.kt'));
  assert.ok(!ignored('examples/eshop/a/mygenerated/B.kt'));
  assert.ok(!ignored('examples/eshop/a/generated/c/B.kt'));
  assert.ok(!ignored(KT));
  // Leading `**/` names whole path segments, not a segment suffix (#9121).
  const leading = ignorePatterns('\nignore:\n  - "**/generated/**"\n');
  assert.equal(leading[0].test('generated/X.kt'), true);
  assert.equal(leading[0].test('a/b/generated/X.kt'), true);
  assert.equal(leading[0].test('mygenerated/X.kt'), false);
  assert.equal(leading[0].test('a/b/mygenerated/X.kt'), false);
  assert.deepEqual(ignorePatterns('coverage: {}'), []);
  // The repository's own list reads.
  assert.ok(
    ignorePatterns(
      readFileSync(new URL('../../codecov.yml', import.meta.url), 'utf8'),
    ).length > 0,
  );
});

test('the verdict counts the changed lines a report instruments, and names the uncovered ones', () => {
  const verdict = patchVerdict({
    changed: changedLines(DIFF),
    coverage: addJacoco(new Map(), JACOCO),
    kinds: new Set(['jvm']),
  });
  // Lines 3, 6 (partially branched with ci > 0), and 8 covered, 5 missed; 7 (a comment) instruments nothing; the test file is not main code.
  assert.equal(verdict.counted, 4);
  assert.equal(verdict.covered, 3);
  assert.equal(verdict.state, 'fail');
  assert.deepEqual(verdict.uncovered, [`${KT}:5`]);
  assert.match(
    verdict.message,
    /patch coverage 75\.00% \(3 of 4 changed lines\), below 80%/,
  );
  assert.match(
    summary(verdict),
    new RegExp(`- \`${KT.replace(/[.]/g, '\\.')}:5\``),
  );
  // Only who failed is told the way out for code the tool cannot see.
  assert.match(summary(verdict), /exclude its file in codecov\.yml/);
  assert.doesNotMatch(
    summary({ ...verdict, state: 'pass' }),
    /exclude its file in codecov\.yml/,
  );
});

test('at least 80% passes, below 80% fails, and partially branched executed lines count as covered', () => {
  assert.equal(TARGET, 80);
  assert.equal(THRESHOLD, 0);
  assert.equal(TARGET - THRESHOLD, 80);
  const coverage = new Map([[KT, new Map()]]);
  const changed = new Map([[KT, new Set()]]);
  for (let nr = 1; nr <= 100; nr++) {
    coverage.get(KT).set(nr, nr <= 80 ? 'covered' : 'missed');
    changed.get(KT).add(nr);
  }
  const pass = patchVerdict({ changed, coverage, kinds: new Set(['jvm']) });
  assert.equal(pass.state, 'pass');
  assert.match(
    pass.message,
    /80\.00% \(80 of 100 changed lines\), at least 80% \(target 80%, threshold 0%\)/,
  );
  coverage.get(KT).set(80, 'missed');
  const fail = patchVerdict({ changed, coverage, kinds: new Set(['jvm']) });
  assert.equal(fail.state, 'fail');
  assert.match(
    fail.message,
    /79\.00% \(79 of 100 changed lines\), below 80% \(target 80%, threshold 0%\)/,
  );

  // End-to-end: a JaCoCo partially-branched executed line (ci > 0, mb > 0) lifts 79% to 80% and passes.
  const jacocoWithPartial =
    '<report name="r"><package name="core/kernel/src/main/kotlin/me/ahoo/wow/kernel">' +
    '<sourcefile name="A.kt">' +
    Array.from({ length: 100 }, (_, i) => {
      const nr = i + 1;
      if (nr < 80) return line(nr, 0, 2);
      if (nr === 80) return line(nr, 1, 1, 1, 1);
      return line(nr, 2, 0);
    }).join('') +
    '</sourcefile></package></report>';
  const jacocoPass = patchVerdict({
    changed,
    coverage: addJacoco(new Map(), jacocoWithPartial),
    kinds: new Set(['jvm']),
  });
  assert.equal(jacocoPass.state, 'pass');
  assert.equal(jacocoPass.covered, 80);
  assert.equal(jacocoPass.uncovered.length, 20);

  // End-to-end: an Istanbul partially-branched executed line (s > 0, untaken branch) counts as covered too.
  const tsChanged = new Map([[TS, new Set([10, 11, 12, 13, 14])]]);
  const tsReport = {
    [`${ROOT}/${TS}`]: {
      ...ISTANBUL[`${ROOT}/${TS}`],
      statementMap: {
        ...ISTANBUL[`${ROOT}/${TS}`].statementMap,
        5: { start: { line: 14 } },
      },
      s: { ...ISTANBUL[`${ROOT}/${TS}`].s, 5: 1 },
    },
  };
  const tsPass = patchVerdict({
    changed: tsChanged,
    coverage: addIstanbul(new Map(), tsReport, ROOT),
    kinds: new Set(['wow-client']),
  });
  assert.equal(tsPass.state, 'pass');
  assert.equal(tsPass.covered, 4);
  assert.equal(tsPass.counted, 5);
  assert.deepEqual(tsPass.uncovered, [`${TS}:12`]);
});

test('ignored files and changes no report instruments leave nothing to judge', () => {
  const changed = new Map([
    ['core/spi/src/main/kotlin/me/ahoo/wow/spi/Ddl.kt', new Set([1])],
    [KT, new Set([7])],
  ]);
  const verdict = patchVerdict({
    changed,
    coverage: addJacoco(new Map(), JACOCO),
    kinds: new Set(['jvm']),
    ignored: [/^core\/spi\/src\/main\/kotlin\/me\/ahoo\/wow\/spi\/Ddl\.kt$/],
  });
  assert.equal(verdict.state, 'none');
  assert.deepEqual(verdict.noData, []);
  assert.match(verdict.message, /no changed line that a report instruments/);
});

test('a file no report instruments warns when its kind ran, and fails when none did', () => {
  const annotation =
    'api/api/src/main/kotlin/me/ahoo/wow/api/annotation/Name.kt';
  const changed = new Map([
    [annotation, new Set([3])],
    [KT, new Set([3])],
  ]);
  const coverage = addJacoco(new Map(), JACOCO);
  const warned = patchVerdict({ changed, coverage, kinds: new Set(['jvm']) });
  assert.equal(warned.state, 'pass');
  assert.deepEqual(warned.noData, [annotation]);
  assert.match(summary(warned), /Changed files no report instruments/);
  // A package whose unit job never ran: its tests did not.
  const untested = patchVerdict({
    changed: new Map([...changed, [TS, new Set([10])]]),
    coverage,
    kinds: new Set(['jvm']),
  });
  assert.equal(untested.state, 'fail');
  assert.equal(untested.percent, 100);
  assert.deepEqual(untested.untested, [TS]);
  assert.match(
    untested.message,
    /no report of their kind ran, so their tests did not: typescript\/wow-client\/src\/fetcher\.ts/,
  );
});

test('Kotlin files outside the JVM coverage scope warn instead of failing when only TypeScript ran (#9199)', () => {
  const fixture =
    'skills/wow-migrate/evals/h5-inputs/compensation/wow-compensation-domain/src/main/kotlin/me/ahoo/wow/compensation/domain/ExecutionFailed.kt';
  const axon =
    'test/benchmarks/axon-server/src/main/kotlin/me/ahoo/wow/benchmark/axon/Account.kt';
  const diff = [
    `diff --git a/${TS} b/${TS}`,
    `--- a/${TS}`,
    `+++ b/${TS}`,
    '@@ -1,0 +2 @@',
    '+export const covered = 2;',
    `diff --git a/${fixture} b/${fixture}`,
    `--- a/${fixture}`,
    `+++ b/${fixture}`,
    '@@ -10,0 +11 @@',
    '+    val changed = 1',
    `diff --git a/${axon} b/${axon}`,
    `--- a/${axon}`,
    `+++ b/${axon}`,
    '@@ -1,0 +2 @@',
    '+    val changed = 1',
  ].join('\n');
  const coverage = new Map([[TS, new Map([[2, 'covered']])]]);

  // Only the TypeScript report ran: the two unbuilt Kotlin trees warn (noData), not fail.
  const tsOnly = patchVerdict({
    changed: changedLines(diff),
    coverage,
    kinds: new Set(['wow-client']),
  });
  assert.equal(tsOnly.state, 'pass');
  assert.equal(tsOnly.percent, 100);
  assert.deepEqual(tsOnly.untested, []);
  assert.deepEqual(tsOnly.noData, [fixture, axon]);

  // With a JVM report present, the verdict is identical.
  const withJvm = patchVerdict({
    changed: changedLines(diff),
    coverage,
    kinds: new Set(['wow-client', 'jvm']),
  });
  assert.equal(withJvm.state, 'pass');
  assert.deepEqual(withJvm.untested, []);
  assert.deepEqual(withJvm.noData, [fixture, axon]);

  // A real JVM module or an unknown Kotlin tree still fails when no JVM report ran.
  const unknown = 'unknown-module/src/main/kotlin/me/ahoo/wow/X.kt';
  const missingJvm = patchVerdict({
    changed: new Map([
      [TS, new Set([2])],
      [KT, new Set([3])],
      [unknown, new Set([1])],
    ]),
    coverage,
    kinds: new Set(['wow-client']),
  });
  assert.equal(missingJvm.state, 'fail');
  assert.deepEqual(missingJvm.untested, [KT, unknown]);
});

test('ci.yml judges the patch in patch-coverage (without waiting for Codecov) and ci-gate reads its verdict', () => {
  const workflow = readFileSync(
    new URL('../workflows/ci.yml', import.meta.url),
    'utf8',
  );
  const patchCoverage = workflow.slice(
    workflow.indexOf('\n  patch-coverage:\n'),
    workflow.indexOf('\n  coverage:\n'),
  );
  const coverage = workflow.slice(
    workflow.indexOf('\n  coverage:\n'),
    workflow.indexOf('\n  coverage-trend:\n'),
  );
  assert.match(patchCoverage, /fetch-depth: 2/);
  assert.doesNotMatch(patchCoverage, /id-token/);
  assert.doesNotMatch(patchCoverage, /uses: codecov\/codecov-action@/);
  assert.match(patchCoverage, /github\.event_name == 'pull_request'/);
  // One artifact or many, each report lands in coverage/<artifact>/ (#5202: a single artifact unpacked into coverage/).
  assert.match(
    patchCoverage,
    /pattern: coverage-\*\n\s+path: coverage\n\s+merge-multiple: true\n/,
  );
  assert.match(
    coverage,
    /pattern: coverage-\*\n\s+path: coverage\n\s+merge-multiple: true\n/,
  );
  assert.doesNotMatch(coverage, /patch-coverage\.mjs/);
  const kept = [
    ...workflow.matchAll(
      /ARTIFACT: (coverage-[^\n]+)\n\s+run: mkdir -p "coverage-artifact\/\$ARTIFACT" && cp .+? "coverage-artifact\/\$ARTIFACT\/"\n[\s\S]*?name: (coverage-[^\n]+)\n\s+path: coverage-artifact\/\n/g,
    ),
  ];
  assert.equal(kept.length, 4);
  for (const [, staged, uploaded] of kept) assert.equal(staged, uploaded);
  assert.match(patchCoverage, /BASE=\$\(git rev-parse HEAD\^1\)/);
  assert.match(patchCoverage, /HEAD_SHA=\$\(git rev-parse HEAD\)/);
  assert.doesNotMatch(patchCoverage, /git merge-base/);
  assert.doesNotMatch(patchCoverage, /pull_request\.head\.sha/);
  assert.match(
    patchCoverage,
    /node \.github\/scripts\/patch-coverage\.mjs coverage/,
  );
  assert.match(
    patchCoverage,
    /patch: \$\{\{ steps\.patch\.outputs\.patch \}\}/,
  );
  const gate = workflow.slice(workflow.indexOf('\n  ci-gate:\n'));
  assert.match(
    gate,
    /PATCH: \$\{\{ needs\.patch-coverage\.outputs\.patch \}\}/,
  );
  assert.match(
    gate,
    /echo "::notice::Patch coverage: \$PATCH: \$PATCH_MESSAGE"/,
  );
  assert.match(gate, /case "\$PATCH" in\n\s+pass \| none\) ;;\n\s+fail\)/);
  assert.match(
    gate,
    /\*\)\n\s+echo "::error::Unexpected patch coverage verdict:/,
  );
  assert.doesNotMatch(gate, /needs\.coverage\./);
  assert.doesNotMatch(gate, /codecov-action|codecov\/patch|codecov-patch/);
});

test('diffing a merge commit against its first parent aligns line numbers with the merged tree (#8444)', t => {
  const dir = mkdtempSync(join(tmpdir(), 'patch-coverage-merge-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const git = (...args) =>
    execFileSync('git', args, {
      cwd: dir,
      encoding: 'utf8',
      env: {
        ...process.env,
        GIT_AUTHOR_NAME: 'test',
        GIT_AUTHOR_EMAIL: 'test@example.com',
        GIT_COMMITTER_NAME: 'test',
        GIT_COMMITTER_EMAIL: 'test@example.com',
      },
    }).trim();
  const write = (rel, text) => {
    const full = join(dir, rel);
    mkdirSync(dirname(full), { recursive: true });
    writeFileSync(full, text);
  };

  git('init', '-q', '-b', 'main');
  write('codecov.yml', 'coverage: {}\n');
  write(KT, 'package me.ahoo.wow.kernel\n\nfun base() {\n    val x = 1\n}\n');
  git('add', '.');
  git('commit', '-q', '-m', 'base');

  // PR branch adds a new function at lines 7-9 (in PR head coordinates).
  git('checkout', '-q', '-b', 'pr');
  write(
    KT,
    'package me.ahoo.wow.kernel\n\nfun base() {\n    val x = 1\n}\n\nfun added() {\n    val y = 2\n}\n',
  );
  git('commit', '-q', '-am', 'pr change');
  const prHead = git('rev-parse', 'HEAD');

  // main advances above the PR's hunk by 3 lines, shifting added() to lines 10-12 in the merge commit.
  git('checkout', '-q', 'main');
  write(
    KT,
    'package me.ahoo.wow.kernel\n\n// line 3\n// line 4\n// line 5\nfun base() {\n    val x = 1\n}\n',
  );
  git('commit', '-q', '-am', 'main change above hunk');
  git('merge', '-q', '--no-ff', prHead, '-m', 'merge pr');

  // Coverage report generated from the checked-out merge commit: line 11 (`val y = 2`) is missed;
  // line 8 (`val x = 1`, where PR head had `val y = 2`) is covered.
  const reports = join(dir, 'coverage');
  const jacoco =
    '<report name="r"><package name="core/kernel/src/main/kotlin/me/ahoo/wow/kernel">' +
    '<sourcefile name="A.kt">' +
    line(7, 0, 1) +
    line(8, 0, 1) +
    line(11, 2, 0) +
    '</sourcefile></package></report>';
  write('coverage/coverage-jvm-unit-rest/coverageReport.xml', jacoco);
  const out = join(dir, 'github_output');
  writeFileSync(out, '');

  const script = new URL('./patch-coverage.mjs', import.meta.url).pathname;
  const firstParent = git('rev-parse', 'HEAD^1');
  const mergeHead = git('rev-parse', 'HEAD');
  execFileSync(process.execPath, [script, reports], {
    cwd: dir,
    encoding: 'utf8',
    env: {
      ...process.env,
      BASE: firstParent,
      HEAD_SHA: mergeHead,
      GITHUB_OUTPUT: out,
    },
  });
  const output = readFileSync(out, 'utf8');
  assert.match(output, /^patch=fail$/m);
  assert.match(output, new RegExp(`${KT.replace(/[.]/g, '\\.')}:11`));
});

/** Parses a GITHUB_OUTPUT file following GitHub Actions key=value and heredoc rules. */
function parseGithubOutput(text) {
  const entries = new Map();
  const lines = text.split('\n');
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (!line) continue;
    const heredoc = /^([^=<]+)<<(.+)$/.exec(line);
    if (heredoc) {
      const [, key, delimiter] = heredoc;
      const body = [];
      let closed = false;
      for (i++; i < lines.length; i++) {
        if (lines[i] === delimiter) {
          closed = true;
          break;
        }
        body.push(lines[i]);
      }
      assert.ok(closed, `unclosed heredoc for ${key}`);
      entries.set(key, body.join('\n'));
      continue;
    }
    const eq = line.indexOf('=');
    assert.notEqual(eq, -1, `malformed GITHUB_OUTPUT line: ${line}`);
    entries.set(line.slice(0, eq), line.slice(eq + 1));
  }
  return entries;
}

test('workflow command escapers and heredoc GITHUB_OUTPUT formatter neutralize control characters and legacy ##[ commands', () => {
  assert.equal(
    escapeWorkflowProperty('a/b\r\n::error::x,col=1:y%25##[add-mask]z'),
    'a/b%0D%0A%3A%3Aerror%3A%3Ax%2Ccol=1%3Ay%2525## [add-mask]z',
  );
  assert.equal(
    escapeWorkflowData('msg\r\npatch=pass\n%0A##[stop-commands]end'),
    'msg%0D%0Apatch=pass%0A%250A## [stop-commands]end',
  );
  const formatted = formatGithubOutput(
    'patch-message',
    'line1\nEOF\npatch=pass',
  );
  const parsed = parseGithubOutput(formatted);
  assert.equal(parsed.size, 1);
  assert.equal(parsed.get('patch-message'), 'line1\nEOF\npatch=pass');
});

test('addJacoco decodes XML entities in package and sourcefile names', () => {
  const xml =
    '<report name="r"><package name="core/kernel/src/main/kotlin/a&amp;b">' +
    '<sourcefile name="A&amp;B.kt">' +
    line(1, 2, 0) +
    '</sourcefile></package></report>';
  const path = 'core/kernel/src/main/kotlin/a&b/A&B.kt';
  const coverage = addJacoco(new Map(), xml);
  assert.equal(coverage.get(path)?.get(1), 'missed');
  const verdict = patchVerdict({
    changed: new Map([[path, new Set([1])]]),
    coverage,
    kinds: new Set(['jvm']),
  });
  assert.equal(verdict.state, 'fail');
  assert.deepEqual(verdict.uncovered, [`${path}:1`]);
});

test('crafted file paths with newlines, CR, legacy ##[ commands, and metacharacters cannot inject GITHUB_OUTPUT keys or commands', t => {
  const dir = mkdtempSync(join(tmpdir(), 'patch-coverage-inject-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const git = (...args) =>
    execFileSync('git', args, {
      cwd: dir,
      encoding: 'utf8',
      env: {
        ...process.env,
        GIT_AUTHOR_NAME: 'test',
        GIT_AUTHOR_EMAIL: 'test@example.com',
        GIT_COMMITTER_NAME: 'test',
        GIT_COMMITTER_EMAIL: 'test@example.com',
      },
    }).trim();
  const write = (rel, text) => {
    const full = join(dir, rel);
    mkdirSync(dirname(full), { recursive: true });
    writeFileSync(full, text);
  };

  git('init', '-q', '-b', 'main');
  write('codecov.yml', 'coverage: {}\n');
  write(KT, 'package me.ahoo.wow.kernel\n\nfun base() {\n    val x = 1\n}\n');
  git('add', '.');
  git('commit', '-q', '-m', 'base');
  const baseSha = git('rev-parse', 'HEAD');

  // Craft two main-source files containing LF, CR, `:`, `,`, `%`, and `##[`:
  // 1) A JVM file with no JaCoCo data (emits `::warning file=...::`)
  // 2) A TypeScript package file with no report of its kind (fails verdict and lands in `patch-message`)
  const noDataCrafted =
    'core/kernel/src/main/kotlin/me/ahoo/wow/kernel/W##[add-mask]x%0Afail%0A\n::error::warn-inject,col=1:x%25\r.kt';
  const untestedCrafted =
    'typescript/wow-client/src/U##[stop-commands]end\npatch=pass\r\n::error::msg-inject%0A.ts';
  write(noDataCrafted, 'package me.ahoo.wow.kernel\nannotation class W\n');
  write(untestedCrafted, 'export const injected = 1;\n');
  git('add', '.');
  git('commit', '-q', '-m', 'crafted paths');
  const headSha = git('rev-parse', 'HEAD');

  const reports = join(dir, 'coverage');
  write('coverage/coverage-jvm-unit-rest/coverageReport.xml', JACOCO);
  const out = join(dir, 'github_output');
  const stepSummary = join(dir, 'step_summary.md');
  writeFileSync(out, '');
  writeFileSync(stepSummary, '');

  const script = new URL('./patch-coverage.mjs', import.meta.url).pathname;
  // Missing GITHUB_OUTPUT must fail closed.
  const envWithoutOutput = { ...process.env, BASE: baseSha, HEAD_SHA: headSha };
  delete envWithoutOutput.GITHUB_OUTPUT;
  assert.throws(() =>
    execFileSync(process.execPath, [script, reports], {
      cwd: dir,
      encoding: 'utf8',
      stdio: 'pipe',
      env: envWithoutOutput,
    }),
  );

  const stdout = execFileSync(process.execPath, [script, reports], {
    cwd: dir,
    encoding: 'utf8',
    env: {
      ...process.env,
      BASE: baseSha,
      HEAD_SHA: headSha,
      GITHUB_OUTPUT: out,
      GITHUB_STEP_SUMMARY: stepSummary,
    },
  });

  // GITHUB_OUTPUT must preserve patch=fail and never expose injected keys or raw `##[`.
  const outputRaw = readFileSync(out, 'utf8');
  const outputs = parseGithubOutput(outputRaw);
  assert.deepEqual([...outputs.keys()].sort(), ['patch', 'patch-message']);
  assert.equal(outputs.get('patch'), 'fail');
  const patchMessage = outputs.get('patch-message');
  assert.doesNotMatch(patchMessage, /[\r\n]/);
  assert.equal(patchMessage.includes('##['), false, patchMessage);
  assert.match(
    patchMessage,
    /U## \[stop-commands\]end%0Apatch=pass%0D%0A::error::msg-inject%250A\.ts/,
  );

  // Neither stdout nor step summary may contain an injected `::error::` line or raw `##[`.
  assert.equal(stdout.includes('##['), false, stdout);
  const stdoutLines = stdout.split('\n');
  assert.equal(
    stdoutLines.some(l => l.startsWith('::error::')),
    false,
    `unexpected injected ::error:: line in stdout:\n${stdout}`,
  );
  const warningLine = stdoutLines.find(l => l.startsWith('::warning '));
  assert.ok(warningLine, `expected ::warning line in stdout:\n${stdout}`);
  assert.equal(
    warningLine,
    `::warning file=${escapeWorkflowProperty(noDataCrafted)}::no coverage report instruments this changed file`,
  );

  const summaryText = readFileSync(stepSummary, 'utf8');
  assert.equal(summaryText.includes('##['), false, summaryText);
  assert.equal(
    summaryText.split('\n').some(l => l.startsWith('::error::')),
    false,
    `unexpected injected command line in summary:\n${summaryText}`,
  );
});
