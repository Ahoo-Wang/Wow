/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync, statSync } from 'node:fs';
import { basename, dirname, extname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  EXEMPT_CI_SCRIPTS,
  isExemptCiScript,
  jvmShards,
  readsDesignIds,
  readsQueryExamples,
  SCOPED_CI_SCRIPTS,
  scopes,
  unitPackages,
} from './ci-scope.mjs';
import { workflowJobs } from './test-support/workflow-jobs.mjs';

const ROOT = fileURLToPath(new URL('../../', import.meta.url));

const tracked = (...patterns) =>
  execFileSync('git', ['ls-files', ...patterns], {
    cwd: ROOT,
    encoding: 'utf8',
  })
    .split('\n')
    .filter(Boolean);

const read = file => readFileSync(join(ROOT, file), 'utf8');

const everyScopeOn = path =>
  Object.values(scopes([path])).every(value => value === true);

const everyScopeOff = path =>
  Object.values(scopes([path])).every(value => value === false);

test('benchmark JVM modules and applied build-stamp script run the JVM jobs (#7892)', () => {
  for (const path of [
    'test/benchmarks/search-server/build.gradle.kts',
    'test/benchmarks/search-server/src/main/kotlin/me/ahoo/wow/benchmark/search/SearchServer.kt',
    'test/benchmarks/subscriptions-server/build.gradle.kts',
    'test/benchmarks/subscriptions-server/src/main/kotlin/me/ahoo/wow/benchmark/subscriptions/SubscriptionsServer.kt',
    'test/benchmarks/build-stamp.gradle.kts',
  ]) {
    const result = scopes([path]);
    assert.equal(result.jvm, true, path);
    assert.equal(result.typescript, false, path);
    assert.equal(result.axonServer, false, path);
  }
  for (const path of [
    'test/benchmarks/README.md',
    'test/benchmarks/results/reports/v10-actions-l3-l4-rc.md',
  ])
    assert.ok(everyScopeOff(path), path);
  const axon = scopes(['test/benchmarks/axon-server/build.gradle.kts']);
  assert.equal(axon.axonServer, true);
  assert.equal(axon.jvm, false);
});

test('every Gradle module and included build in settings.gradle.kts turns on jvm and selects at least one check shard (#7892)', () => {
  const settings = readFileSync(join(ROOT, 'settings.gradle.kts'), 'utf8');
  const moduleDirs = new Map();
  for (const [, project] of settings.matchAll(/include\("(:[^"]+)"\)/g))
    moduleDirs.set(project, project.slice(1));
  for (const [, project, dir] of settings.matchAll(
    /project\("(:[^"]+)"\)\.projectDir\s*=\s*file\("([^"]+)"\)/g,
  ))
    moduleDirs.set(project, dir);
  const dirs = [
    ...[...settings.matchAll(/includeBuild\("([^"]+)"\)/g)].map(
      ([, dir]) => dir,
    ),
    ...moduleDirs.values(),
  ];
  assert.ok(
    dirs.length >= 60,
    `only ${dirs.length} Gradle module directories found; settings.gradle.kts scan broke`,
  );
  const missedJvm = dirs.filter(
    dir => !scopes([`${dir}/build.gradle.kts`]).jvm,
  );
  assert.deepEqual(missedJvm, []);
  const missedShards = dirs.filter(
    dir =>
      jvmShards([`${dir}/build.gradle.kts`]).checkShards.length === 0 ||
      jvmShards([`${dir}/src/main/kotlin/A.kt`]).checkShards.length === 0,
  );
  assert.deepEqual(missedShards, []);
});

/**
 * The jobs of ci.yml that a change of `path` starts on a pull request and whose
 * commands say one of `names`: a directory, a package or a Gradle task.
 */
function jobsNaming(path, names) {
  const { scope, ...jobs } = workflowJobs('ci.yml');
  const on = scopes([path]);
  const outputs = new Map(
    [...scope.body.matchAll(/^ {6}([\w-]+): \$\{\{(.*)\}\}/gm)].map(
      ([, output, from]) => [
        output,
        [...from.matchAll(/steps\.scope\.outputs\.(\w+)/g)].some(
          ([, key]) => on[key] === true,
        ),
      ],
    ),
  );
  const said = new RegExp(`(?<![\\w/-])(?:${names.join('|')})(?![\\w/-])`);
  return Object.entries(jobs)
    .filter(([name, { body }]) => {
      const when = /^ {4}if: (.*)$/m.exec(body)?.[1] ?? '';
      const starts =
        !when.includes("github.event_name == 'workflow_dispatch'") &&
        [...when.matchAll(/needs\.scope\.outputs\.([\w-]+) == 'true'/g)].some(
          ([, output]) => outputs.get(output),
        );
      // The unit matrix is the packages the scope gives it.
      const bodies =
        name === 'unit'
          ? unitPackages([path]).map(unit => body.replaceAll('$PACKAGE', unit))
          : [body];
      return starts && bodies.some(text => said.test(text));
    })
    .map(([name]) => name);
}

test('every member of the pnpm workspace starts a job of ci.yml that names it', () => {
  const [, list] = /^packages:\n((?: {2}- .*\n)+)/.exec(
    readFileSync(join(ROOT, 'pnpm-workspace.yaml'), 'utf8'),
  );
  const members = tracked(
    ...[...list.matchAll(/- (.*)/g)].map(
      ([, dir]) => `:(glob)${dir}/package.json`,
    ),
  ).map(dirname);
  assert.ok(members.length >= 14, `only ${members.length} members found`);
  const jobsOf = (dir, name) => jobsNaming(`${dir}/src/index.ts`, [dir, name]);
  assert.deepEqual(
    members.filter(dir => {
      const { name } = JSON.parse(
        readFileSync(join(ROOT, dir, 'package.json'), 'utf8'),
      );
      return jobsOf(dir, name).length === 0;
    }),
    [],
  );
  // One that comes in under a directory the rules know starts none by itself.
  for (const [dir, name] of [
    ['examples/other/web', 'wow-other-web'],
    ['platform/newthing/console', 'wow-newthing-console'],
    ['typescript/wow-new', '@ahoo-wang/wow-new'],
  ])
    assert.deepEqual(jobsOf(dir, name), [], dir);
});

test('every Gradle build of its own starts a job of ci.yml that names it', () => {
  // A task that builds it, by the directory; the root build has it.
  const TASKS = { 'test/publication-consumer': 'publicationConsumerCheck' };
  const root = readFileSync(join(ROOT, 'build.gradle.kts'), 'utf8');
  const settings = readFileSync(join(ROOT, 'settings.gradle.kts'), 'utf8');
  const builds = tracked('*/settings.gradle.kts').map(dirname);
  const own = builds.filter(
    dir =>
      // An included build is one of the modules above, and one inside another is built with it.
      !settings.includes(`includeBuild("${dir}")`) &&
      !builds.some(outer => dir.startsWith(`${outer}/`)),
  );
  assert.ok(own.length >= 2, `only ${own.length} builds found`);
  for (const [dir, task] of Object.entries(TASKS))
    assert.ok(own.includes(dir) && root.includes(`"${task}"`), dir);
  const jobsOf = dir =>
    jobsNaming(`${dir}/build.gradle.kts`, [dir, TASKS[dir] ?? dir]);
  assert.deepEqual(
    own.filter(dir => jobsOf(dir).length === 0),
    [],
  );
  assert.deepEqual(jobsOf('test/newthing'), []);
});

test('non-exempt paths under .github/scripts/ turn every scope on, including nested scripts and .sh scripts (#8214)', () => {
  for (const path of [
    '.github/scripts/tools/x.mjs',
    '.github/scripts/tools/new.test.mjs',
    '.github/scripts/tools/workflow-images.test.mjs',
    '.github/scripts/gradle-forget-missing.sh',
    '.github/scripts/pr-safety.sh',
    '.github/scripts/workflow-images.test.mjs',
    '.github/scripts/test-support/workflow-jobs.mjs',
    '.github/scripts/docs-samples.mjs',
    '.github/scripts/docs-layout.mjs',
    '.github/scripts/size-budget.mjs',
    '.github/scripts/symbol-index.mjs',
  ])
    assert.ok(everyScopeOn(path), path);
  for (const path of [
    '.github/ISSUE_TEMPLATE/bug_report.md',
    '.github/CODEOWNERS',
    '.github/release.yml',
  ])
    assert.ok(everyScopeOff(path), path);
});

test('every tracked file under .github/scripts/ either fails safe to every scope, is explicitly scoped, or is an exempt non-JVM script (#8214)', () => {
  const files = tracked('.github/scripts');
  assert.ok(
    files.length >= 30,
    `only ${files.length} tracked files under .github/scripts; git ls-files scan broke`,
  );
  const fileSet = new Set(files);
  const missingExempt = [...EXEMPT_CI_SCRIPTS].filter(f => !fileSet.has(f));
  assert.deepEqual(
    missingExempt,
    [],
    'EXEMPT_CI_SCRIPTS names nonexistent tracked files',
  );
  const missingScoped = [...SCOPED_CI_SCRIPTS.keys()].filter(
    f => !fileSet.has(f),
  );
  assert.deepEqual(
    missingScoped,
    [],
    'SCOPED_CI_SCRIPTS names nonexistent tracked files',
  );
  const overlap = [...SCOPED_CI_SCRIPTS.keys()].filter(f =>
    isExemptCiScript(f),
  );
  assert.deepEqual(
    overlap,
    [],
    'SCOPED_CI_SCRIPTS and EXEMPT_CI_SCRIPTS must be disjoint',
  );

  for (const file of files) {
    if (isExemptCiScript(file)) {
      const result = scopes([file]);
      assert.equal(result.jvm, false, `exempt script ${file} turned on jvm`);
      assert.equal(
        result.typescript,
        file.endsWith('.mjs'),
        `exempt script ${file} typescript scope mismatch`,
      );
      assert.equal(
        result.docs,
        true,
        `exempt script ${file} must turn on docs for source-links.test.mjs`,
      );
      assert.deepEqual(
        jvmShards([file]),
        { checkShards: [], integrationShards: [] },
        `exempt script ${file} selected JVM shards`,
      );
      assert.ok(
        !file.endsWith('.sh'),
        `shell script ${file} must not be exempt`,
      );
    } else if (SCOPED_CI_SCRIPTS.has(file)) {
      const result = scopes([file]);
      const expected = [...SCOPED_CI_SCRIPTS.get(file)];
      assert.ok(
        file.endsWith('.mjs') && !file.endsWith('.sh'),
        `scoped script ${file} must be a .mjs script`,
      );
      assert.equal(result.jvm, false, `scoped script ${file} turned on jvm`);
      assert.equal(
        result.typescript,
        true,
        `scoped script ${file} must turn on typescript for quality`,
      );
      assert.equal(
        result.docs,
        true,
        `scoped script ${file} must turn on docs for source-links.test.mjs`,
      );
      assert.deepEqual(
        Object.entries(result)
          .filter(([, value]) => value)
          .map(([key]) => key)
          .sort(),
        [...expected].sort(),
        `scoped script ${file} active scopes mismatch`,
      );
      assert.deepEqual(
        jvmShards([file]),
        { checkShards: [], integrationShards: [] },
        `scoped script ${file} selected JVM shards`,
      );
    } else {
      assert.ok(
        everyScopeOn(file),
        `non-exempt script ${file} must turn every scope on`,
      );
    }
  }
});

const REGEX_PRE_KEYWORDS = new Set([
  'return',
  'case',
  'throw',
  'in',
  'of',
  'typeof',
  'void',
  'delete',
  'await',
  'yield',
  'new',
  'else',
  'do',
]);

function canStartRegex(out) {
  let j = out.length - 1;
  while (j >= 0 && /\s/.test(out[j])) j--;
  if (j < 0) return true;
  const prev = out[j];
  if ('([,{;:!=&|?+-*%^~<>'.includes(prev)) return true;
  if (prev === '>' && j > 0 && out[j - 1] === '=') return true;
  if (/[A-Za-z0-9_$]/.test(prev)) {
    let k = j;
    while (k >= 0 && /[A-Za-z0-9_$]/.test(out[k])) k--;
    return REGEX_PRE_KEYWORDS.has(out.slice(k + 1, j + 1));
  }
  return false;
}

/**
 * Strip `#` comments line-by-line, erring on the side of keeping text when a
 * line could contain quotes. Whole-line comments are removed; a trailing `#`
 * after whitespace (or a shell separator) is stripped only when no `'` or `"`
 * precedes it on that line, so unpaired apostrophes in YAML step names, `\'`
 * in shell, and `#` inside quoted strings never hide real commands.
 */
function stripHashComments(text, isShell) {
  return text
    .split('\n')
    .map(line => {
      if (/^\s*#/.test(line)) return '';
      for (let i = 0; i < line.length; i++) {
        const ch = line[i];
        if (ch === "'" || ch === '"') return line;
        if (
          ch === '#' &&
          (i === 0 || (isShell ? /[\s;&|()]/ : /\s/).test(line[i - 1]))
        ) {
          return line.slice(0, i);
        }
      }
      return line;
    })
    .join('\n');
}

/**
 * Strip `//` and `/* ... *\/` comments while preserving strings, template
 * literals (with nested `${...}` expressions), Kotlin raw strings and nested
 * `${...}` string templates, Terraform heredocs, and JS/TS regex literals.
 * Never strips `//` preceded by `\` or `:` so regexes after `)` and URLs in
 * JSX text or heredocs stay intact.
 */
function stripCComments(
  text,
  { isKotlin = false, allowRegex = true, allowHeredoc = false } = {},
) {
  let out = '';
  let i = 0;
  // Stack entries track active `${...}` expressions inside JS template
  // literals (`kind: 'tpl'`) or Kotlin double-quoted strings (`kind: 'kt'`).
  const exprStack = [];
  const consumeTemplateBody = () => {
    while (i < text.length) {
      if (text[i] === '\\' && i + 1 < text.length) {
        out += text.slice(i, i + 2);
        i += 2;
      } else if (text[i] === '$' && text[i + 1] === '{') {
        out += '${';
        i += 2;
        exprStack.push({ kind: 'tpl', depth: 0 });
        break;
      } else if (text[i] === '`') {
        out += '`';
        i++;
        break;
      } else {
        out += text[i++];
      }
    }
  };
  const consumeKotlinStringBody = () => {
    while (i < text.length && text[i] !== '\n') {
      if (text[i] === '\\' && i + 1 < text.length) {
        out += text.slice(i, i + 2);
        i += 2;
      } else if (text[i] === '$' && text[i + 1] === '{') {
        out += '${';
        i += 2;
        exprStack.push({ kind: 'kt', depth: 0 });
        break;
      } else if (text[i] === '"') {
        out += '"';
        i++;
        break;
      } else {
        out += text[i++];
      }
    }
  };
  while (i < text.length) {
    const ch = text[i];
    const next = text[i + 1];
    if (allowHeredoc && ch === '<' && next === '<') {
      const m = /^<<-?([A-Za-z_]\w*)\n/.exec(text.slice(i));
      if (m) {
        out += m[0];
        i += m[0].length;
        const endRe = new RegExp(`^[ \\t]*${m[1]}[ \\t]*(?:\\n|$)`);
        while (i < text.length) {
          const nl = text.indexOf('\n', i);
          const end = nl === -1 ? text.length : nl + 1;
          const line = text.slice(i, end);
          out += line;
          i = end;
          if (endRe.test(line)) break;
        }
        continue;
      }
    }
    if (
      ch === '/' &&
      next === '/' &&
      (i === 0 || (text[i - 1] !== '\\' && text[i - 1] !== ':'))
    ) {
      i += 2;
      while (i < text.length && text[i] !== '\n') i++;
      continue;
    }
    if (ch === '/' && next === '*') {
      i += 2;
      let depth = 1;
      while (i < text.length && depth > 0) {
        if (isKotlin && text[i] === '/' && text[i + 1] === '*') {
          depth++;
          i += 2;
        } else if (text[i] === '*' && text[i + 1] === '/') {
          depth--;
          i += 2;
        } else {
          if (text[i] === '\n') out += '\n';
          i++;
        }
      }
      continue;
    }
    if (isKotlin && text.startsWith('"""', i)) {
      out += '"""';
      i += 3;
      while (i < text.length && !text.startsWith('"""', i)) out += text[i++];
      if (text.startsWith('"""', i)) {
        out += '"""';
        i += 3;
      }
      continue;
    }
    if (isKotlin && ch === '"') {
      out += ch;
      i++;
      consumeKotlinStringBody();
      continue;
    }
    if (ch === '"' || ch === "'") {
      const q = ch;
      out += q;
      i++;
      while (i < text.length && text[i] !== q && text[i] !== '\n') {
        if (text[i] === '\\' && i + 1 < text.length) {
          out += text.slice(i, i + 2);
          i += 2;
        } else {
          out += text[i++];
        }
      }
      if (i < text.length && text[i] === q) out += text[i++];
      continue;
    }
    if (!isKotlin && ch === '`') {
      out += ch;
      i++;
      consumeTemplateBody();
      continue;
    }
    if (exprStack.length > 0) {
      const top = exprStack[exprStack.length - 1];
      if (ch === '{') {
        top.depth++;
        out += ch;
        i++;
        continue;
      }
      if (ch === '}') {
        if (top.depth === 0) {
          exprStack.pop();
          out += '}';
          i++;
          if (top.kind === 'tpl') consumeTemplateBody();
          else consumeKotlinStringBody();
          continue;
        }
        top.depth--;
        out += ch;
        i++;
        continue;
      }
    }
    if (allowRegex && !isKotlin && ch === '/' && canStartRegex(out)) {
      out += ch;
      i++;
      let inClass = false;
      while (i < text.length && text[i] !== '\n') {
        if (text[i] === '\\' && i + 1 < text.length) {
          out += text.slice(i, i + 2);
          i += 2;
        } else if (text[i] === '[' && !inClass) {
          inClass = true;
          out += text[i++];
        } else if (text[i] === ']' && inClass) {
          inClass = false;
          out += text[i++];
        } else if (text[i] === '/' && !inClass) {
          out += text[i++];
          break;
        } else {
          out += text[i++];
        }
      }
      continue;
    }
    out += ch;
    i++;
  }
  return out;
}

function stripComments(text, file) {
  const ext = extname(file).toLowerCase();
  if (ext === '.json') return text;
  if (ext === '.sh' || ext === '.bash') return stripHashComments(text, true);
  if (
    [
      '.yml',
      '.yaml',
      '.py',
      '.toml',
      '.properties',
      '.env',
      '.known_hosts',
    ].includes(ext) ||
    /(?:^|\/)(?:[Dd]ocker|[Cc]ontainer)file|(?:^|\/)CODEOWNERS$/.test(file)
  ) {
    return stripHashComments(text, false);
  }
  if (ext === '.tf') {
    return stripCComments(stripHashComments(text, false), {
      allowRegex: false,
      allowHeredoc: true,
    });
  }
  if (ext === '.kt' || ext === '.kts' || ext === '.java') {
    return stripCComments(text, {
      isKotlin: ext !== '.java',
      allowRegex: false,
    });
  }
  if (
    [
      '.js',
      '.mjs',
      '.cjs',
      '.ts',
      '.mts',
      '.cts',
      '.jsx',
      '.tsx',
      '.css',
      '.scss',
    ].includes(ext)
  ) {
    return stripCComments(text, {
      allowRegex: ext !== '.css' && ext !== '.scss',
    });
  }
  return text;
}

/**
 * Unfold YAML folded block scalars (`>`, `>-`, `>+`) so commands split across
 * lines (e.g. `run: >-\n  pnpm --silent\n  check:docs-reference`) are scanned
 * as one command line.
 */
function foldYamlBlockScalars(text) {
  const lines = text.split('\n');
  const out = [];
  let i = 0;
  while (i < lines.length) {
    const line = lines[i];
    const header = /^([ \t]*)(?:-[ \t]+)?[\w-]+:[ \t]*>[+-]?\d*[ \t]*$/.exec(
      line,
    );
    if (!header) {
      out.push(line);
      i++;
      continue;
    }
    const headerIndent = header[1].length;
    let j = i + 1;
    while (j < lines.length && lines[j].trim() === '') j++;
    if (j >= lines.length) {
      out.push(line);
      i++;
      continue;
    }
    const blockIndent = /^([ \t]*)/.exec(lines[j])[1].length;
    if (blockIndent <= headerIndent) {
      out.push(line);
      i++;
      continue;
    }
    const prefix = line.replace(/>[+-]?\d*[ \t]*$/, '');
    const folded = [];
    while (j < lines.length) {
      if (lines[j].trim() === '') {
        j++;
        continue;
      }
      const ind = /^([ \t]*)/.exec(lines[j])[1].length;
      if (ind < blockIndent) break;
      folded.push(lines[j].trim());
      j++;
    }
    out.push(`${prefix}${folded.join(' ')}`);
    i = j;
  }
  return out.join('\n');
}

// Explicit, reasoned allowlist for basename-only mentions outside `.github/scripts/`:
// - `test/benchmarks/harness/*.sh`: manual benchmark harness run by `bench.yml`,
//   never invoked by any gated `ci.yml` job (asserted below).
// - `typescript/wow-generator/*`: references its own `scripts/bench.mjs`, never
//   `.github/scripts/bench.mjs` (explicit `.github/scripts/` paths are still caught).
const OUTSIDE_BASENAME_ALLOWLIST = new Map([
  ['test/benchmarks/harness/abba.sh', new Set(['bench-abba.mjs'])],
  ['test/benchmarks/harness/bench.sh', new Set(['bench-compare.mjs'])],
  ['test/benchmarks/harness/idle.sh', new Set(['bench-idle.mjs'])],
  ['typescript/wow-generator/package.json', new Set(['bench.mjs'])],
  ['typescript/wow-generator/scripts/bench.mjs', new Set(['bench.mjs'])],
  [
    'typescript/wow-generator/test/pipeline/benchPhases.test.ts',
    new Set(['bench.mjs']),
  ],
]);

// The paths with a wildcard or a variable after `.github/scripts/` that a file
// outside it may hold, listed one by one, so that a new one is still caught:
// - `.prettierignore`, `eslint.config.js`: patterns of files to format and
//   lint, which run none of them (`quality` runs on every exempt `.mjs`).
// - `scripts/pre-push.sh`: a developer's git hook, never invoked by any gated
//   `ci.yml` job (asserted below).
const OUTSIDE_COMPUTED_ALLOWLIST = new Map([
  [
    '.prettierignore',
    new Set(['.github/scripts/*', '.github/scripts/*.mjs', '.github/scripts/']),
  ],
  ['eslint.config.js', new Set(['.github/scripts/**/*.mjs'])],
  ['scripts/pre-push.sh', new Set(['.github/scripts/$check.mjs'])],
]);

// Root package.json lifecycle scripts run automatically by `pnpm install` /
// `npm ci` in gated jobs even without naming them explicitly.
const ROOT_INSTALL_LIFECYCLE_SCRIPTS = [
  'pnpm:devPreinstall',
  'preinstall',
  'install',
  'postinstall',
  'prepublish',
  'preprepare',
  'prepare',
  'postprepare',
];

// Bare `.github/scripts` or `.github/scripts/` directory reference (not a
// specific file under it), e.g. `node --test .github/scripts/` or
// `cd .github/scripts && ...`. Checked in gated text and outside files,
// ignoring `sparse-checkout: .github/scripts` and `eslint ... .github/scripts`.
const BARE_SCRIPTS_DIR =
  /(?:^|[^\w./-])(\.github\/scripts\/?)(?=$|[\s"'`,;)])/g;

// The root `package.json` scripts a file outside `.github/scripts/` may name
// without running them: a failed assertion tells the developer what to run.
const OUTSIDE_ROOT_SCRIPT_ALLOWLIST = new Map([
  [
    'api/manifest/src/test/kotlin/me/ahoo/wow/manifest/FrameworkErrorsTest.kt',
    new Set(['docs:reference']),
  ],
]);

const SKIPPED_OUTSIDE_EXTENSIONS =
  /\.(?:md|txt|png|jpe?g|webp|ico|woff2?|ttf|jar|zip|gz|pdf|svg|lock)$/i;

// A path under `.github/scripts/` that goes on with a wildcard or a variable:
// the scan cannot tell which files it stands for.
const COMPUTED_SCRIPT_PATH =
  /\.github\/scripts\/[\w./-]*["'`]?[*?[{$][^\s"'`,;)]*/g;
// A script's file name that ends a variable (`./${name}.mjs`, `$dir/$name.sh`).
// Read only in gated jobs and in `.github/scripts/`, whose neighbours it names.
const COMPUTED_SCRIPT_NAME =
  /\$(?:\w+|\{[^}\n]*\})[\w.-]*\.(?:mjs|cjs|js|sh)\b/g;

// What may run a root `package.json` script (`--run` is Node's), and the rest
// of its command, looked at but not consumed: a command can hold a second one.
const SCRIPT_RUNNER =
  /(?<![\w.@-])(?:pnpm|npm|--run)(?![\w./-])(?=((?:[^\n;&|]|&(?!&))*))/g;

let cachedScriptFiles = null;
let cachedOutsideFiles = null;
// What the scan finds in each file as committed, so that a scan with overrides
// reads again only the files it overrides.
const committedFindings = new Map();

function outsideFiles() {
  cachedOutsideFiles ??= tracked().filter(
    file =>
      !file.startsWith('.github/scripts/') &&
      !file.startsWith('.github/workflows/') &&
      file !== 'package.json' &&
      !SKIPPED_OUTSIDE_EXTENSIONS.test(file) &&
      statSync(join(ROOT, file)).isFile(),
  );
  return cachedOutsideFiles;
}

// Non-executable GitHub metadata files outside `.github/scripts/` that name
// CI scripts for review routing without ever invoking them.
const OUTSIDE_NON_EXECUTABLE_ORIGINS = new Set(['.github/CODEOWNERS']);

/**
 * Conservatively evaluates a job's `if:` expression on a pull request given
 * the boolean `scope` job outputs. Only `needs.scope.outputs.<k> == 'true'`
 * and `!= 'true'` combined with `&&`, `||`, and parentheses can evaluate to
 * `true`; any unknown atom (e.g. `workflow_dispatch`, shard filters, `ref`)
 * evaluates to `false`, so a job with extra guards is never falsely assumed
 * to run.
 */
function evaluateScopeCondition(when, outputs) {
  const tokens = [];
  let i = 0;
  while (i < when.length) {
    if (/\s/.test(when[i])) {
      i++;
      continue;
    }
    if (when.startsWith('&&', i) || when.startsWith('||', i)) {
      tokens.push(when.slice(i, i + 2));
      i += 2;
      continue;
    }
    if (when[i] === '(' || when[i] === ')') {
      tokens.push(when[i]);
      i++;
      continue;
    }
    const start = i;
    while (
      i < when.length &&
      when[i] !== '(' &&
      when[i] !== ')' &&
      !when.startsWith('&&', i) &&
      !when.startsWith('||', i)
    )
      i++;
    const atom = when.slice(start, i).trim();
    const match = /^needs\.scope\.outputs\.([\w-]+)\s*(==|!=)\s*'true'$/.exec(
      atom,
    );
    if (!match) {
      tokens.push(false);
    } else {
      const value = outputs.get(match[1]) === true;
      tokens.push(match[2] === '==' ? value : !value);
    }
  }
  let pos = 0;
  const parseOr = () => {
    let left = parseAnd();
    while (tokens[pos] === '||') {
      pos++;
      const right = parseAnd();
      left = left || right;
    }
    return left;
  };
  const parseAnd = () => {
    let left = parsePrimary();
    while (tokens[pos] === '&&') {
      pos++;
      const right = parsePrimary();
      left = left && right;
    }
    return left;
  };
  const parsePrimary = () => {
    if (tokens[pos] === '(') {
      pos++;
      const val = parseOr();
      if (tokens[pos] !== ')') return false;
      pos++;
      return val;
    }
    if (typeof tokens[pos] === 'boolean') return tokens[pos++];
    return false;
  };
  if (tokens.length === 0) return false;
  const result = parseOr();
  return pos === tokens.length && result;
}

/**
 * Finds the `.github/scripts/*` files that the text of the repository reaches
 * from gated `ci.yml` jobs and the workflows of this repository they call,
 * `scope`, or any non-Markdown tracked file outside `.github/scripts/`; from
 * each of these also through the root `package.json` scripts it runs.
 *
 * It errs towards too much: a mention outside a comment counts as a call, and
 * a wildcard, variable, or bare `.github/scripts` directory reference is a
 * violation by itself. It is still a static scan of text and proves nothing
 * about (1) a name that exists only at run time (held in a variable, joined
 * from parts like `join(dir, name)` or `'check:' + topic`, or read from
 * elsewhere), or (2) whole-tree readers (`git grep`, `git ls-files`) that
 * scan tracked files without naming them (for example `source-links.test.mjs`,
 * which exempt scripts cover by turning on the `docs` scope). Those stay with
 * whoever reviews the change.
 *
 * Accepts optional per-file text overrides so negative controls can inject
 * real edge forms in memory without mutating the repository.
 */
function scanCiScriptReachability(overrides = new Map()) {
  const readText = file =>
    overrides.has(file)
      ? overrides.get(file)
      : readFileSync(join(ROOT, file), 'utf8');

  cachedScriptFiles ??= tracked('.github/scripts');
  const files = cachedScriptFiles;
  const fileSet = new Set(files);
  const byBase = new Map();
  for (const file of files) {
    const base = basename(file);
    byBase.set(base, [...(byBase.get(base) ?? []), file]);
  }
  const escapeRe = value => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const baseRe = new RegExp(
    `(?<![\\w.-])(${[...byBase.keys()].map(escapeRe).join('|')})(?![\\w.-])`,
    'g',
  );

  const collectExplicitPaths = (text, targetSet, selfFile = null) => {
    for (const [, raw] of text.matchAll(
      /\.github\/scripts\/([\w./-]*[\w-])/g,
    )) {
      const target = `.github/scripts/${raw}`;
      if (target !== selfFile && fileSet.has(target)) targetSet.add(target);
    }
  };
  const collectBasenames = (text, targetSet, selfFile = null, allow = null) => {
    for (const [, base] of text.matchAll(baseRe)) {
      if (allow?.has(base)) continue;
      for (const target of byBase.get(base) ?? []) {
        if (target !== selfFile) targetSet.add(target);
      }
    }
  };

  // The root `package.json` scripts a text runs, whatever flags and quotes are
  // between the runner and the name, each with its `pre` and `post` scripts.
  // Where the command runs is not known, so a package's own script of the same
  // name counts as the root's.
  const { name: rootName, scripts: rootScripts } = JSON.parse(
    readText('package.json'),
  );
  const rootScriptRe = new RegExp(
    `(?<![\\w:./@-])(${Object.keys(rootScripts).map(escapeRe).join('|')})(?![\\w:-])`,
    'g',
  );
  // Whether the flags before a script's name keep it to packages other than the
  // root: every `--filter` names one (no path, wildcard, `!` or variable, which
  // may select the root too), and none asks for the root as well.
  const runsElsewhere = flags => {
    const filters = [
      ...flags.matchAll(
        /(?<!\S)(?:--filter(?:-prod)?|-F)[\s=]+\\?["']?([^\s"'\\]+)/g,
      ),
    ].map(([, filter]) => filter);
    return (
      filters.length > 0 &&
      !/(?<!\S)(?:-w|--(?:include-)?workspace-root)(?!\S)/.test(flags) &&
      filters.every(
        filter =>
          /^@?\w[\w./-]*(?:\^?\.{3})?$/.test(filter) &&
          !filter.startsWith(rootName),
      )
    );
  };
  const expandRootScripts = (text, allow = null) => {
    const seen = new Set();
    const texts = [text];
    // The loop also reads the scripts it adds.
    for (const chunk of texts) {
      // Join line continuations and multi-line call/array arguments (e.g.
      // Prettier-formatted `execFileSync(\n  'pnpm',\n  ['run', 'check:...']\n)`)
      // so runner + script name sit on one command line.
      const joined = chunk
        .replace(/\\\n/g, ' ')
        .replace(/([([,])[ \t]*\n[ \t]*/g, '$1 ')
        .replace(/[ \t]*\n[ \t]*([)\]])/g, ' $1');
      for (const [, command] of joined.matchAll(SCRIPT_RUNNER)) {
        for (const { 1: called, index } of command.matchAll(rootScriptRe)) {
          const flags = command.slice(0, index);
          if (allow?.has(called) || runsElsewhere(flags)) continue;
          for (const script of [`pre${called}`, called, `post${called}`]) {
            if (!(script in rootScripts) || seen.has(script)) continue;
            seen.add(script);
            texts.push(rootScripts[script]);
          }
        }
        // Evaluate pnpm regex script selectors such as `pnpm run "/^check:.*/"`.
        for (const { 1: pattern, index } of command.matchAll(
          /(?:^|[\s"'([,])\/([^/\n]+)\/(?=$|[\s"')\].,;])/g,
        )) {
          const flags = command.slice(0, index);
          if (runsElsewhere(flags)) continue;
          let re;
          try {
            re = new RegExp(pattern);
          } catch {
            continue;
          }
          for (const called of Object.keys(rootScripts)) {
            if (allow?.has(called) || !re.test(called)) continue;
            for (const script of [`pre${called}`, called, `post${called}`]) {
              if (!(script in rootScripts) || seen.has(script)) continue;
              seen.add(script);
              texts.push(rootScripts[script]);
            }
          }
        }
      }
    }
    return texts.join('\n');
  };

  // Detect bare `.github/scripts` directory uses (not checkout/lint configs).
  const collectBareDirs = (text, allow = null) => {
    const hits = [];
    for (const line of text.split('\n')) {
      if (
        /^\s*sparse-checkout:\s*\.github\/scripts\/?\s*$/.test(line) ||
        /\beslint\b[^\n;&|]*\.github\/scripts(?:\/|\s|$)/.test(line)
      )
        continue;
      for (const [, spelling] of line.matchAll(BARE_SCRIPTS_DIR)) {
        if (!allow?.has(spelling)) hits.push(spelling);
      }
    }
    return hits;
  };

  // What a comment-free text reaches: the scripts it names, itself or through
  // the root scripts it runs, and the spellings that leave the name open. The
  // allowlists hold what a file may name.
  const find = (text, patterns, { self = null, allow = {} } = {}) => {
    const expanded = expandRootScripts(text, allow.rootScripts);
    const targets = new Set();
    collectExplicitPaths(expanded, targets, self);
    collectBasenames(expanded, targets, self, allow.basenames);
    const open = new Set([
      ...patterns
        .flatMap(pattern => [...expanded.matchAll(pattern)])
        .map(([spelling]) => spelling)
        .filter(spelling => !allow.computed?.has(spelling)),
      ...collectBareDirs(expanded, allow.computed),
    ]);
    return { expanded, targets, open: [...open] };
  };
  const findInFile = (file, patterns, options, prepare = source => source) => {
    const run = () => {
      const source = prepare(stripComments(readText(file), file));
      const { targets, open } = find(source, patterns, options);
      return { targets, open };
    };
    if (overrides.has(file) || overrides.has('package.json')) return run();
    if (!committedFindings.has(file)) committedFindings.set(file, run());
    return committedFindings.get(file);
  };
  const gatedPatterns = [COMPUTED_SCRIPT_PATH, COMPUTED_SCRIPT_NAME];

  // Internal graph inside `.github/scripts/`: any non-comment path or basename
  // mention of another script/fixture is an edge, and so is a root script.
  const withoutScopeLists = source => {
    const withoutExempt = source.replace(
      /export const EXEMPT_CI_SCRIPTS = new Set\(\[[\s\S]*?\]\);/,
      'export const EXEMPT_CI_SCRIPTS = new Set();',
    );
    assert.notEqual(
      withoutExempt,
      source,
      'failed to isolate EXEMPT_CI_SCRIPTS in ci-scope.mjs',
    );
    const isolated = withoutExempt.replace(
      /export const SCOPED_CI_SCRIPTS = new Map\(\[[\s\S]*?\]\);/,
      'export const SCOPED_CI_SCRIPTS = new Map();',
    );
    assert.notEqual(
      isolated,
      withoutExempt,
      'failed to isolate SCOPED_CI_SCRIPTS in ci-scope.mjs',
    );
    return isolated;
  };
  const deps = new Map(
    files.map(file => [
      file,
      findInFile(
        file,
        gatedPatterns,
        { self: file },
        file === '.github/scripts/ci-scope.mjs' ? withoutScopeLists : undefined,
      ),
    ]),
  );

  // Seeds from every conditional `ci.yml` job (either having an `if:` or
  // depending transitively via `needs:` on a conditional job), `scope`, the
  // workflow header (workflow-level `env:`), and root install lifecycle hooks.
  // Always-on jobs (`ci-scripts`, `docs-layout`) run on every PR regardless of scope.
  const parseJobs = text =>
    Object.fromEntries(
      [
        ...text
          .slice(text.indexOf('\njobs:\n'))
          .matchAll(
            /^ {2}([\w-]+):[ \t]*(?:#.*)?\n((?:(?: {4}.*| *#.*)?\n)+)/gm,
          ),
      ].map(([, name, lines]) => {
        const body = lines.replace(/^ *#.*\n/gm, '');
        const needs =
          /^ {4}needs:(?:\s*\[([^\]]*)\]|[ \t]*([\w-]+)[ \t]*$|[ \t]*\n((?: {6}- .*\n)+))/m.exec(
            body,
          );
        return [
          name,
          {
            body,
            needs: needs
              ? (needs[1] ?? needs[2] ?? needs[3].replace(/^ {6}- /gm, ','))
                  .split(/[,\n]/)
                  .map(need => need.trim())
                  .filter(Boolean)
              : [],
          },
        ];
      }),
    );
  const ciRaw = readText('.github/workflows/ci.yml');
  const ciJobs = overrides.has('.github/workflows/ci.yml')
    ? parseJobs(ciRaw)
    : workflowJobs('ci.yml');

  // A job without `if:` is always-on only if every job it transitively `needs`
  // is also always-on (GitHub Actions skips jobs whose `needs` were skipped).
  const alwaysOn = new Set();
  let changed = true;
  while (changed) {
    changed = false;
    for (const [name, { body, needs }] of Object.entries(ciJobs)) {
      if (alwaysOn.has(name) || /^ {4}if:/m.test(body)) continue;
      if (needs.every(need => alwaysOn.has(need))) {
        alwaysOn.add(name);
        changed = true;
      }
    }
  }

  const seeds = new Set();
  const openNames = [];
  const addSeeds = (where, { targets, open }) => {
    for (const target of targets) seeds.add(target);
    openNames.push(...open.map(spelling => `${where}: ${spelling}`));
  };
  // By job name, workflow header, lifecycle hooks, then by called workflow file.
  const gatedTexts = new Map();
  const ciHeaderIndex = ciRaw.indexOf('\njobs:\n');
  if (ciHeaderIndex > 0) {
    gatedTexts.set(
      'ci.yml workflow header',
      foldYamlBlockScalars(
        stripComments(
          ciRaw.slice(0, ciHeaderIndex),
          '.github/workflows/ci.yml',
        ),
      ),
    );
  }
  for (const hook of ROOT_INSTALL_LIFECYCLE_SCRIPTS) {
    if (hook in rootScripts) {
      gatedTexts.set(`package.json ${hook}`, rootScripts[hook]);
    }
  }
  for (const [name, { body }] of Object.entries(ciJobs)) {
    if (alwaysOn.has(name) && name !== 'scope') continue;
    gatedTexts.set(
      `ci.yml job ${name}`,
      foldYamlBlockScalars(stripComments(body, '.github/workflows/ci.yml')),
    );
  }
  const originsByScript = new Map();
  const recordOrigin = (origin, initialTargets) => {
    const seen = new Set();
    const q = [...initialTargets];
    while (q.length > 0) {
      const cur = q.shift();
      if (seen.has(cur)) continue;
      seen.add(cur);
      if (!originsByScript.has(cur)) originsByScript.set(cur, new Set());
      originsByScript.get(cur).add(origin);
      const { targets } = deps.get(cur);
      q.push(...targets);
    }
  };

  const gatedJobTexts = [];
  for (const [origin, initialText] of gatedTexts) {
    const originSeeds = new Set();
    const visitedWorkflows = new Set();
    const pending = [[origin, initialText]];
    while (pending.length > 0) {
      const [where, text] = pending.shift();
      const found = find(text, gatedPatterns);
      gatedJobTexts.push(found.expanded);
      addSeeds(where, found);
      for (const target of found.targets) originSeeds.add(target);
      for (const [, file] of text.matchAll(
        /\buses:\s*["']?\.\/(\.github\/workflows\/[\w.-]+)/g,
      )) {
        if (visitedWorkflows.has(file)) continue;
        visitedWorkflows.add(file);
        pending.push([
          file,
          foldYamlBlockScalars(stripComments(readText(file), file)),
        ]);
      }
    }
    recordOrigin(origin, originSeeds);
  }

  // Seeds from every non-Markdown, non-binary tracked file outside
  // `.github/scripts/` (excluding `.github/workflows/`, whose files count where
  // a gated job calls them, and root `package.json`, whose scripts count where
  // a text runs them).
  for (const file of outsideFiles()) {
    const found = findInFile(file, [COMPUTED_SCRIPT_PATH], {
      allow: {
        basenames: OUTSIDE_BASENAME_ALLOWLIST.get(file),
        computed: OUTSIDE_COMPUTED_ALLOWLIST.get(file),
        rootScripts: OUTSIDE_ROOT_SCRIPT_ALLOWLIST.get(file),
      },
    });
    addSeeds(file, found);
    recordOrigin(file, found.targets);
  }

  const reachable = new Set();
  const queue = [...seeds];
  while (queue.length > 0) {
    const cur = queue.shift();
    if (reachable.has(cur)) continue;
    reachable.add(cur);
    const { targets, open } = deps.get(cur);
    openNames.push(...open.map(spelling => `${cur}: ${spelling}`));
    queue.push(...targets);
  }

  const violations = [
    ...files.filter(file => isExemptCiScript(file) && reachable.has(file)),
    ...openNames,
  ];

  // For each explicitly scoped script in SCOPED_CI_SCRIPTS, every ci.yml job
  // (or other origin) that reaches it must be a conditional ci.yml job that
  // scopes([script]) actually turns on for pull requests.
  const scopeBody = ciJobs.scope?.body ?? '';
  const scopeOutputsFor = on =>
    new Map(
      [...scopeBody.matchAll(/^ {6}([\w-]+): \$\{\{(.*)\}\}/gm)].map(
        ([, output, from]) => [
          output,
          [...from.matchAll(/steps\.scope\.outputs\.(\w+)/g)].some(
            ([, key]) => on[key] === true,
          ),
        ],
      ),
    );
  const jobStartsOnPr = (jobName, outputs, visiting = new Set()) => {
    if (jobName === 'scope' || alwaysOn.has(jobName)) return true;
    if (visiting.has(jobName)) return false;
    const job = ciJobs[jobName];
    if (!job) return false;
    visiting.add(jobName);
    const depsReady = job.needs.every(need =>
      jobStartsOnPr(need, outputs, visiting),
    );
    visiting.delete(jobName);
    if (!depsReady) return false;
    const folded = foldYamlBlockScalars(
      stripComments(job.body, '.github/workflows/ci.yml'),
    );
    const when = /^ {4}if:\s*(.*)$/m.exec(folded)?.[1]?.trim();
    if (!when) return true;
    return evaluateScopeCondition(when, outputs);
  };
  const scopedViolations = [];
  for (const script of SCOPED_CI_SCRIPTS.keys()) {
    const outputs = scopeOutputsFor(scopes([script]));
    const origins = originsByScript.get(script) ?? new Set();
    let conditionalJobCount = 0;
    for (const origin of origins) {
      if (OUTSIDE_NON_EXECUTABLE_ORIGINS.has(origin)) continue;
      const jobMatch = /^ci\.yml job ([\w-]+)$/.exec(origin);
      if (!jobMatch || jobMatch[1] === 'scope') {
        scopedViolations.push(`${script} reached by ${origin}`);
        continue;
      }
      conditionalJobCount++;
      if (!jobStartsOnPr(jobMatch[1], outputs)) {
        scopedViolations.push(`${script} reached by uncovered ${origin}`);
      }
    }
    if (conditionalJobCount === 0) {
      scopedViolations.push(`${script} reached by no conditional ci.yml job`);
    }
  }

  return {
    files,
    reachable,
    violations,
    gatedJobTexts,
    originsByScript,
    scopedViolations,
  };
}

test('no exempt .github/scripts file is reachable from a gated ci.yml job, scope, or repo code', () => {
  const { reachable, violations, gatedJobTexts } = scanCiScriptReachability();

  // Prove the comment stripper preserved ci-scope.mjs code across `// templates/**`.
  const strippedCiScope = stripComments(
    read('.github/scripts/ci-scope.mjs'),
    '.github/scripts/ci-scope.mjs',
  );
  assert.match(strippedCiScope, /export const EXEMPT_CI_SCRIPTS = new Set\(/);
  assert.match(strippedCiScope, /export const SCOPED_CI_SCRIPTS = new Map\(/);
  assert.match(strippedCiScope, /export function jvmShards\(/);

  // Back up the allowlists of the benchmark harness and the git hook: no gated
  // ci.yml job invokes them.
  for (const manual of ['test/benchmarks/harness/', 'scripts/pre-push.sh'])
    assert.equal(
      gatedJobTexts.some(text => text.includes(manual)),
      false,
      `gated ci.yml job unexpectedly references ${manual}`,
    );

  // Controls: confirm the reachability scan catches real gated dependencies.
  for (const control of [
    '.github/scripts/ci-scope.mjs',
    '.github/scripts/integration-shards.mjs',
    '.github/scripts/workflow-images.test.mjs',
    '.github/scripts/test-support/workflow-jobs.mjs',
    '.github/scripts/docs-samples.mjs',
    '.github/scripts/docs-layout.mjs',
    '.github/scripts/size-budget.mjs',
    '.github/scripts/symbol-index.mjs',
  ]) {
    assert.ok(
      reachable.has(control),
      `reachability scan control missed ${control}`,
    );
  }

  assert.deepEqual(
    violations,
    [],
    'exempt .github/scripts files must never be reachable from gated ci.yml jobs or repo code',
  );
});

test('every ci.yml job reaching an explicitly scoped CI script is turned on by its scope', () => {
  const { originsByScript, scopedViolations } = scanCiScriptReachability();
  const pkgOrigins = originsByScript.get('.github/scripts/package-check.mjs');
  assert.ok(
    pkgOrigins?.has('ci.yml job package') &&
      pkgOrigins?.has('ci.yml job fetcher-floor'),
    `expected package-check.mjs to be reached by package and fetcher-floor, got ${JSON.stringify([...(pkgOrigins ?? [])])}`,
  );
  assert.deepEqual(
    scopedViolations,
    [],
    'every ci.yml job or origin reaching a scoped CI script must be covered by its scope',
  );

  // Negative controls: if a JVM job, a Helm job, an outside file, or the scope
  // job itself starts referencing package-check.mjs, the guard must fail.
  const CI = '.github/workflows/ci.yml';
  const ciYml = read(CI);
  const patchedCheck = ciYml.replace(
    'run: ./gradlew publicationCheck publicationConsumerCheck --stacktrace',
    'run: ./gradlew publicationCheck publicationConsumerCheck --stacktrace && node .github/scripts/package-check.mjs --only static',
  );
  assert.notEqual(patchedCheck, ciYml, 'failed to patch check job in ci.yml');
  assert.ok(
    scanCiScriptReachability(
      new Map([[CI, patchedCheck]]),
    ).scopedViolations.includes(
      '.github/scripts/package-check.mjs reached by uncovered ci.yml job check',
    ),
    'JVM check job referencing package-check.mjs must be caught',
  );

  const patchedHelm = ciYml.replace(
    'run: .github/helm/chart.sh smoke',
    'run: .github/helm/chart.sh smoke && node .github/scripts/package-check.mjs --only static',
  );
  assert.notEqual(
    patchedHelm,
    ciYml,
    'failed to patch helm-kind job in ci.yml',
  );
  assert.ok(
    scanCiScriptReachability(
      new Map([[CI, patchedHelm]]),
    ).scopedViolations.includes(
      '.github/scripts/package-check.mjs reached by uncovered ci.yml job helm-kind',
    ),
    'Helm job referencing package-check.mjs must be caught',
  );

  const patchedOutside = read('typescript/wow-client/package.json').replace(
    '"scripts": {',
    '"scripts": { "probe": "node ../../.github/scripts/package-check.mjs",',
  );
  assert.ok(
    scanCiScriptReachability(
      new Map([['typescript/wow-client/package.json', patchedOutside]]),
    ).scopedViolations.includes(
      '.github/scripts/package-check.mjs reached by typescript/wow-client/package.json',
    ),
    'outside file referencing package-check.mjs must be caught',
  );

  const patchedScope = `${read('.github/scripts/ci-scope.mjs')}\nimport './package-check.mjs';\n`;
  assert.ok(
    scanCiScriptReachability(
      new Map([['.github/scripts/ci-scope.mjs', patchedScope]]),
    ).scopedViolations.includes(
      '.github/scripts/package-check.mjs reached by ci.yml job scope',
    ),
    'scope job importing package-check.mjs must be caught',
  );
});

/** Holds that the scan reports `expected` once `overrides` are in place. */
function expectCaught(label, overrides, expected) {
  const { violations } = scanCiScriptReachability(overrides);
  assert.ok(
    violations.includes(expected),
    `${label}: expected ${expected} in violations, got ${JSON.stringify(violations)}`,
  );
}

test('reachability guard negative controls catch dynamic imports, multi-line URLs, shell calls, npm scripts, and outside files', () => {
  // (1) Static import in a gated script
  expectCaught(
    'static import',
    new Map([
      [
        '.github/scripts/package-check.mjs',
        `${read('.github/scripts/package-check.mjs')}\nimport { x } from './bench-common.mjs';\n`,
      ],
    ]),
    '.github/scripts/bench-common.mjs',
  );

  // (2) Dynamic import()
  expectCaught(
    'dynamic import',
    new Map([
      [
        '.github/scripts/package-check.mjs',
        `${read('.github/scripts/package-check.mjs')}\nawait import('./bench-common.mjs');\n`,
      ],
    ]),
    '.github/scripts/bench-common.mjs',
  );

  // (3) Re-export
  expectCaught(
    're-export',
    new Map([
      [
        '.github/scripts/package-check.mjs',
        `${read('.github/scripts/package-check.mjs')}\nexport * from './bench-common.mjs';\n`,
      ],
    ]),
    '.github/scripts/bench-common.mjs',
  );

  // (4) Prettier-style multi-line new URL(...) to a fixture
  expectCaught(
    'multi-line new URL',
    new Map([
      [
        '.github/scripts/package-check.mjs',
        `${read('.github/scripts/package-check.mjs')}\nnew URL(\n  './fixtures/l3-equal-rounds.json',\n  import.meta.url,\n);\n`,
      ],
    ]),
    '.github/scripts/fixtures/l3-equal-rounds.json',
  );

  // (5) join(import.meta.dirname, ...) in a repo-imported helper
  expectCaught(
    'join(import.meta.dirname, ...)',
    new Map([
      [
        '.github/scripts/size-budget.mjs',
        `${read('.github/scripts/size-budget.mjs')}\njoin(import.meta.dirname, 'docs-reference.mjs');\n`,
      ],
    ]),
    '.github/scripts/docs-reference.mjs',
  );

  // (6) Static import placed after a `// ... /**` line comment
  expectCaught(
    'import after line comment containing /**',
    new Map([
      [
        '.github/scripts/size-budget.mjs',
        `// Budgets of dist/** files.\nimport { x } from './bench-common.mjs';\n${read('.github/scripts/size-budget.mjs')}`,
      ],
    ]),
    '.github/scripts/bench-common.mjs',
  );

  // (7) Shell dirname "${BASH_SOURCE[0]}" idiom in a gated .sh script
  expectCaught(
    'shell dirname BASH_SOURCE invocation',
    new Map([
      [
        '.github/scripts/fetcher-floor-check.sh',
        `${read('.github/scripts/fetcher-floor-check.sh')}\nnode "$(dirname "\${BASH_SOURCE[0]}")/docs-reference.mjs"\n`,
      ],
    ]),
    '.github/scripts/docs-reference.mjs',
  );

  // (8) Gated ci.yml job calling an exempt script via root package.json npm script
  const ciYml = read('.github/workflows/ci.yml');
  const patchedCi = ciYml.replace(
    'run: pnpm --filter documentation docs:build',
    'run: pnpm --filter documentation docs:build && pnpm check:docs-reference',
  );
  assert.notEqual(patchedCi, ciYml, 'failed to patch gated docs job in ci.yml');
  expectCaught(
    'gated ci.yml job invoking pnpm script',
    new Map([['.github/workflows/ci.yml', patchedCi]]),
    '.github/scripts/docs-reference.mjs',
  );

  // (9) Outside shell script under .github/helm/ invoking an exempt script relatively
  expectCaught(
    '.github/helm/chart.sh relative script call',
    new Map([
      [
        '.github/helm/chart.sh',
        `${read('.github/helm/chart.sh')}\nnode "$(dirname "\${BASH_SOURCE[0]}")/../scripts/docs-reference.mjs"\n`,
      ],
    ]),
    '.github/scripts/docs-reference.mjs',
  );

  // (10) Nested package.json calling an exempt script
  expectCaught(
    'nested package.json script call',
    new Map([
      [
        'typescript/wow-client/package.json',
        read('typescript/wow-client/package.json').replace(
          '"scripts": {',
          '"scripts": { "probe": "node ../../.github/scripts/docs-reference.mjs",',
        ),
      ],
    ]),
    '.github/scripts/docs-reference.mjs',
  );

  // (11) Explicit `.github/scripts/bench.mjs` in wow-generator/package.json is NOT hidden by the basename-only allowlist
  expectCaught(
    'explicit .github/scripts/ path bypasses basename allowlist',
    new Map([
      [
        'typescript/wow-generator/package.json',
        read('typescript/wow-generator/package.json').replace(
          '"scripts": {',
          '"scripts": { "probe": "node ../../.github/scripts/bench.mjs",',
        ),
      ],
    ]),
    '.github/scripts/bench.mjs',
  );

  // Positive control: a comment-only mention in a gated script does not trigger.
  const commentOnly = scanCiScriptReachability(
    new Map([
      [
        '.github/scripts/package-check.mjs',
        `${read('.github/scripts/package-check.mjs')}\n// see bench-common.mjs for comparison\n`,
      ],
    ]),
  );
  assert.deepEqual(commentOnly.violations, []);
});

test('reachability guard negative controls catch root scripts run from anywhere, computed names, YAML hashes, and called workflows', () => {
  const CI = '.github/workflows/ci.yml';
  const REFERENCE = '.github/scripts/docs-reference.mjs';
  const appended = (file, text) =>
    new Map([[file, `${read(file)}\n${text}\n`]]);
  // The gated docs job of ci.yml with `command` in place of one of its own.
  const docsJob = command => {
    const ciYml = read(CI);
    const patched = ciYml.replace(
      'run: pnpm --filter documentation docs:build',
      () => `run: ${command}`,
    );
    assert.notEqual(patched, ciYml, 'failed to patch gated docs job in ci.yml');
    return new Map([[CI, patched]]);
  };
  // ci.yml with one more gated job, which calls a workflow of this repository.
  const callingJob = file =>
    new Map([
      [
        CI,
        read(CI).replace(
          '\njobs:\n',
          `\njobs:\n  probe:\n    if: needs.scope.outputs.docs == 'true'\n    uses: ./.github/workflows/${file}\n`,
        ),
      ],
    ]);

  // (1) A root script run by a gated script, also over a continued line
  for (const command of [
    'pnpm check:docs-consistency',
    'pnpm --silent \\\n  check:docs-consistency',
  ])
    expectCaught(
      `gated script running ${command}`,
      appended('.github/scripts/fetcher-floor-check.sh', command),
      '.github/scripts/docs-consistency.mjs',
    );

  // (2) A root script run by a package's own script
  expectCaught(
    'nested package.json running a root script',
    new Map([
      [
        'typescript/wow-client/package.json',
        read('typescript/wow-client/package.json').replace(
          '"scripts": {',
          '"scripts": { "prebuild": "pnpm -w run check:docs-reference",',
        ),
      ],
    ]),
    REFERENCE,
  );

  // (3) Flags and quotes between the runner and the name of the root script
  for (const command of [
    'pnpm --dir . check:docs-reference',
    'pnpm run "check:docs-reference"',
    'pnpm -w run check:docs-reference',
    'pnpm --filter wow-workspace check:docs-reference',
    'pnpm --filter documentation -w check:docs-reference',
    'pnpm --filter documentation build & pnpm check:docs-reference',
    'npm run --silent check:docs-reference',
    'node --run check:docs-reference',
    'node --run=check:docs-reference',
  ])
    expectCaught(`gated job running ${command}`, docsJob(command), REFERENCE);
  // Also as the `pre` script of one that a gated job runs.
  expectCaught(
    'pre script of a root script a gated job runs',
    new Map([
      [
        'package.json',
        read('package.json').replace(
          '"scripts": {',
          '"scripts": { "prelint": "pnpm check:docs-reference",',
        ),
      ],
    ]),
    REFERENCE,
  );

  // (4) A root script that hands Node a glob
  expectCaught(
    'gated job running a root script with a glob',
    docsJob('pnpm test:ci-scripts'),
    'ci.yml job docs: .github/scripts/*.test.mjs',
  );

  // (5) A script's name that a variable holds, in a job, a file and an import
  const loop =
    'for c in docs-reference; do node ".github/scripts/$c.mjs"; done';
  expectCaught(
    'gated job looping over script names',
    docsJob(loop),
    'ci.yml job docs: .github/scripts/$c.mjs',
  );
  expectCaught(
    'outside file looping over script names',
    appended('.github/helm/chart.sh', loop),
    '.github/helm/chart.sh: .github/scripts/$c.mjs',
  );
  expectCaught(
    'template literal in a dynamic import',
    appended(
      '.github/scripts/package-check.mjs',
      "for (const n of ['bench-common']) await import(`./${n}.mjs`);",
    ),
    '.github/scripts/package-check.mjs: ${n}.mjs',
  );

  // (6) A `#` that starts no YAML comment
  expectCaught(
    'command after ${E#*:} in ci.yml',
    docsJob('app=${E#*:} && node .github/scripts/docs-reference.mjs'),
    REFERENCE,
  );

  // (7) A workflow a gated job calls, itself or through another one
  const NIGHTLY = '.github/scripts/nightly-issues.mjs';
  expectCaught(
    'gated job calling a workflow',
    callingJob('nightly-issues.yml'),
    NIGHTLY,
  );
  const between = '.github/workflows/chart-deploy.yml';
  const through = job =>
    new Map([
      ...callingJob('chart-deploy.yml'),
      [between, `on: workflow_call\njobs:\n  probe:\n    ${job}\n`],
    ]);
  expectCaught(
    'gated job calling a workflow through another',
    through("uses: './.github/workflows/nightly-issues.yml'"),
    NIGHTLY,
  );
  expectCaught(
    'called workflow running a root script',
    through('steps: [{ run: pnpm check:hygiene }]'),
    '.github/scripts/repo-hygiene.mjs',
  );
  expectCaught(
    'called workflow running a computed name',
    through('steps: [{ run: node .github/scripts/$c.mjs }]'),
    `${between}: .github/scripts/$c.mjs`,
  );

  // (8) Root package.json lifecycle hooks (`postinstall`, `prepare`) run by `pnpm install`
  for (const hook of ['postinstall', 'prepare'])
    expectCaught(
      `root package.json ${hook} lifecycle hook`,
      new Map([
        [
          'package.json',
          read('package.json').replace(
            '"scripts": {',
            `"scripts": { "${hook}": "node .github/scripts/docs-reference.mjs",`,
          ),
        ],
      ]),
      REFERENCE,
    );

  // (9) Multiline JS/TS call, YAML folded scalar (`>-`), and pnpm regex selector
  expectCaught(
    'Prettier multiline execFileSync pnpm call',
    appended(
      '.github/scripts/package-check.mjs',
      "execFileSync(\n  'pnpm',\n  ['run', 'check:docs-reference'],\n  { stdio: 'inherit' },\n);",
    ),
    REFERENCE,
  );
  expectCaught(
    'YAML folded block scalar run: >-',
    docsJob('>-\n          pnpm --silent\n          check:docs-reference'),
    REFERENCE,
  );
  expectCaught(
    'pnpm regex script selector',
    docsJob('pnpm run "/^check:docs-ref.*/"'),
    REFERENCE,
  );

  // (10) Job gated solely through `needs:` (no `if:` of its own)
  expectCaught(
    'job gated only through needs',
    new Map([
      [
        CI,
        read(CI).replace(
          '\njobs:\n',
          '\njobs:\n  probe:\n    needs: quality\n    runs-on: ubuntu-latest\n    steps:\n      - run: node .github/scripts/docs-reference.mjs\n',
        ),
      ],
    ]),
    REFERENCE,
  );

  // (11) Unpaired apostrophe in YAML step name, shell `\'`, and JS regex after `)`
  const ciHelmPatched = read(CI).replace(
    'run: .github/helm/chart.sh smoke',
    "run: |\n          grep -c 'x # y' f && node .github/scripts/docs-reference.mjs",
  );
  assert.notEqual(
    ciHelmPatched,
    read(CI),
    'failed to patch helm-kind step in ci.yml',
  );
  expectCaught(
    'command after apostrophe in helm-kind step name',
    new Map([[CI, ciHelmPatched]]),
    REFERENCE,
  );
  expectCaught(
    "shell escaped quote \\' before quoted hash and script call",
    appended(
      '.github/helm/chart.sh',
      "echo it\\'s\ngrep -c 'x # y' f && node .github/scripts/docs-reference.mjs",
    ),
    REFERENCE,
  );
  expectCaught(
    'JS regex literal after closing parenthesis',
    appended(
      '.github/scripts/package-check.mjs',
      "if (ok) /https?:\\/\\//.test(u) && run('docs-reference.mjs');",
    ),
    REFERENCE,
  );

  // (12) Bare `.github/scripts` directory uses and workflow-level `env:`
  expectCaught(
    'bare .github/scripts/ directory in node --test',
    docsJob('node --test .github/scripts/'),
    'ci.yml job docs: .github/scripts/',
  );
  expectCaught(
    'bare .github/scripts directory with cd',
    docsJob('cd .github/scripts && node --test *.test.mjs'),
    'ci.yml job docs: .github/scripts',
  );
  expectCaught(
    'workflow-level env before jobs:',
    new Map([
      [
        CI,
        read(CI).replace(
          '\njobs:\n',
          '\nenv:\n  NODE_OPTIONS: --import ./.github/scripts/docs-reference.mjs\njobs:\n',
        ),
      ],
    ]),
    REFERENCE,
  );

  // Positive controls: another package's script of the same name, a comment,
  // and a workflow that reaches no exempt script.
  for (const [label, overrides] of [
    [
      'filtered package script',
      docsJob('pnpm --filter documentation check:docs-reference'),
    ],
    [
      'filtered package script with its dependencies',
      docsJob('pnpm --filter "@ahoo-wang/wow-client..." check:docs-reference'),
    ],
    ['YAML comment', docsJob('pnpm lint # not pnpm check:docs-reference')],
    ['called workflow', through('steps: [{ run: pnpm lint }]')],
  ])
    assert.deepEqual(scanCiScriptReachability(overrides).violations, [], label);
});

// The standalone architecture job is off while the JVM jobs run, so whatever
// it would read must select the check shard of the test that reads it.
test('every README and user page selects the shards of the tests that read it when the JVM jobs run', () => {
  // A module's own test resource selects that module's check shard alone.
  const shardOf = dir => {
    const { checkShards } = jvmShards([`${dir}/src/test/resources/a.txt`]);
    assert.equal(checkShards.length, 1, dir);
    return checkShards[0];
  };
  const architecture = shardOf('test/architecture');
  const http = shardOf('edge/http');
  // A JVM change that selects neither shard by itself.
  const service = 'platform/analytics/catalog/server';
  assert.ok(![architecture, http].includes(shardOf(service)));
  const other = `${service}/src/test/resources/a.txt`;

  const pages = tracked().filter(
    path =>
      /(?:^|\/)README\.md$/.test(path) ||
      /^(?:documentation\/docs|skills)\/.+\.md$/.test(path),
  );
  const missed = [];
  const checked = { alone: 0, paired: 0 };
  for (const path of pages) {
    const expected = [
      ...(readsDesignIds(path) ? [architecture] : []),
      ...(readsQueryExamples(path) ? [http] : []),
    ];
    if (expected.length === 0) continue;
    const alone = scopes([path]).jvm;
    checked[alone ? 'alone' : 'paired']++;
    for (const paths of alone ? [[path], [path, other]] : [[path, other]]) {
      const { checkShards } = jvmShards(paths);
      if (!expected.every(shard => checkShards.includes(shard)))
        missed.push(`${paths.join(' + ')}: ${checkShards.join(', ')}`);
    }
  }
  assert.ok(
    checked.alone >= 10 && checked.paired >= 100,
    `only ${JSON.stringify(checked)} pages checked; the scan broke`,
  );
  assert.deepEqual(missed, []);
});

// `:architecture:test` declares every subproject's src/main and every Kotlin
// and Java source, the tests' included, as its inputs
// (test/architecture/build.gradle.kts, `moduleSources` and `switchSources`),
// whatever the module graph says of the module.
test("every source of a Gradle module the architecture rules read selects those rules' check shard", () => {
  const [architecture, ...others] = jvmShards([
    'test/architecture/src/test/kotlin/A.kt',
  ]).checkShards;
  assert.equal(architecture, 'rest');
  assert.deepEqual(others, []);
  const settings = read('settings.gradle.kts');
  const moduleDirs = new Map();
  for (const [, project] of settings.matchAll(/include\("(:[^"]+)"\)/g))
    moduleDirs.set(project, project.slice(1));
  for (const [, project, dir] of settings.matchAll(
    /project\("(:[^"]+)"\)\.projectDir\s*=\s*file\("([^"]+)"\)/g,
  ))
    moduleDirs.set(project, dir);
  const roots = [...moduleDirs.values()].map(dir => `${dir}/src/`);
  const sources = tracked().filter(path =>
    roots.some(root => path.startsWith(root)),
  );
  for (const [read, atLeast] of [
    [/\/src\/main\//, 2000],
    [/\/src\/test\/.+\.(?:kt|java)$/, 3000],
    [/\/src\/integrationTest\/.+\.(?:kt|java)$/, 400],
    // The other source sets as well: test fixtures, the soak's, ….
    [/\.(?:kt|java)$/, 6000],
  ]) {
    const paths = sources.filter(path => read.test(path));
    assert.ok(
      paths.length >= atLeast,
      `only ${paths.length} sources of ${read} checked; the scan broke`,
    );
    const missed = paths.filter(
      path => !jvmShards([path]).checkShards.includes(architecture),
    );
    assert.deepEqual(missed, [], String(read));
  }
});

// The test inputs of other modules `:architecture:test` declares by name
// (`configurationMaps` and `spiConsumerTests` in its build script).
test("the test inputs the architecture rules read in other modules select those rules' check shard", () => {
  const build = read('test/architecture/build.gradle.kts');
  const maps = 'host/spring-boot/src/test/resources/configuration-maps.json';
  const consumer = 'test/spi-consumer/src/test';
  for (const input of [maps, consumer])
    assert.ok(build.includes(`"${input}"`), `${input} is no input any more`);

  // Beside the shards of the module that owns the file, not instead of them.
  const own = jvmShards(['host/spring-boot/src/test/resources/other.json']);
  assert.deepEqual(own.checkShards, ['host']);
  assert.ok(own.integrationShards.length > 0);
  assert.deepEqual(jvmShards([maps]), {
    checkShards: ['host', 'rest'],
    integrationShards: own.integrationShards,
  });
  for (const file of ['kotlin/A.kt', 'resources/a.json']) {
    const path = `${consumer}/${file}`;
    assert.ok(jvmShards([path]).checkShards.includes('rest'), path);
  }
});
