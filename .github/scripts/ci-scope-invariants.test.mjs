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

test('every tracked file under .github/scripts/ either fails safe to every scope or is an exempt non-JVM script (#8214)', () => {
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

  for (const file of files) {
    if (isExemptCiScript(file)) {
      const result = scopes([file]);
      assert.equal(result.jvm, false, `exempt script ${file} turned on jvm`);
      assert.equal(
        result.typescript,
        file.endsWith('.mjs'),
        `exempt script ${file} typescript scope mismatch`,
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
 * Strip `#` comments outside quoted strings (and Python triple-quoted strings).
 * In shell scripts, `#` starts a comment only after start-of-line, whitespace,
 * or shell command separators so `${#var}` and `$#` remain intact.
 */
function stripHashComments(text, isShell) {
  let out = '';
  let i = 0;
  let quote = null;
  while (i < text.length) {
    const ch = text[i];
    if (quote) {
      if (quote.length === 3) {
        if (text.startsWith(quote, i)) {
          out += quote;
          i += 3;
          quote = null;
          continue;
        }
        if (ch === '\\' && i + 1 < text.length) {
          out += text.slice(i, i + 2);
          i += 2;
          continue;
        }
        out += ch;
        i++;
        continue;
      }
      if (ch === '\\' && !(isShell && quote === "'") && i + 1 < text.length) {
        out += text.slice(i, i + 2);
        i += 2;
        continue;
      }
      out += ch;
      if (ch === quote) quote = null;
      i++;
      continue;
    }
    if (!isShell && (text.startsWith('"""', i) || text.startsWith("'''", i))) {
      quote = text.slice(i, i + 3);
      out += quote;
      i += 3;
      continue;
    }
    if (ch === "'" || ch === '"') {
      quote = ch;
      out += ch;
      i++;
      continue;
    }
    if (ch === '#' && (!isShell || i === 0 || /[\s;&|()]/.test(text[i - 1]))) {
      while (i < text.length && text[i] !== '\n') i++;
      continue;
    }
    out += ch;
    i++;
  }
  return out;
}

/**
 * Strip `//` and `/* ... *\/` comments while preserving strings, template
 * literals (with nested `${...}` expressions), Kotlin raw strings, and JS/TS
 * regex literals so comment-like tokens inside strings/regexes or `/**` inside
 * line comments never eat real code.
 */
function stripCComments(text, { isKotlin = false, allowRegex = true } = {}) {
  let out = '';
  let i = 0;
  const tplBraceStack = [];
  const consumeTemplateBody = () => {
    while (i < text.length) {
      if (text[i] === '\\' && i + 1 < text.length) {
        out += text.slice(i, i + 2);
        i += 2;
      } else if (text[i] === '$' && text[i + 1] === '{') {
        out += '${';
        i += 2;
        tplBraceStack.push(0);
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
  while (i < text.length) {
    const ch = text[i];
    const next = text[i + 1];
    if (ch === '/' && next === '/') {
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
    if (tplBraceStack.length > 0) {
      if (ch === '{') {
        tplBraceStack[tplBraceStack.length - 1]++;
        out += ch;
        i++;
        continue;
      }
      if (ch === '}') {
        if (tplBraceStack[tplBraceStack.length - 1] === 0) {
          tplBraceStack.pop();
          out += '}';
          i++;
          consumeTemplateBody();
          continue;
        }
        tplBraceStack[tplBraceStack.length - 1]--;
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

const SKIPPED_OUTSIDE_EXTENSIONS =
  /\.(?:md|txt|png|jpe?g|webp|ico|woff2?|ttf|jar|zip|gz|pdf|svg|lock)$/i;

let cachedOutsideStripped = null;

function baselineOutsideStripped() {
  if (cachedOutsideStripped) return cachedOutsideStripped;
  const map = new Map();
  for (const file of tracked()) {
    if (
      file.startsWith('.github/scripts/') ||
      file.startsWith('.github/workflows/') ||
      file === 'package.json' ||
      SKIPPED_OUTSIDE_EXTENSIONS.test(file)
    )
      continue;
    if (!statSync(join(ROOT, file)).isFile()) continue;
    map.set(file, stripComments(readFileSync(join(ROOT, file), 'utf8'), file));
  }
  cachedOutsideStripped = map;
  return map;
}

/**
 * Fail-closed reachability scan: finds every `.github/scripts/*` file reachable
 * from gated `ci.yml` jobs (including transitive root `package.json` scripts),
 * `scope`, or any non-Markdown tracked file outside `.github/scripts/`.
 * Accepts optional per-file text overrides so negative controls can inject
 * real edge forms in memory without mutating the repository.
 */
function scanCiScriptReachability(overrides = new Map()) {
  const readText = file =>
    overrides.has(file)
      ? overrides.get(file)
      : readFileSync(join(ROOT, file), 'utf8');

  const files = tracked('.github/scripts');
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

  // Internal graph inside `.github/scripts/`: fail closed by treating any
  // non-comment path or basename mention of another script/fixture as an edge.
  const deps = new Map();
  let strippedCiScope = '';
  for (const file of files) {
    let source = stripComments(readText(file), file);
    if (file === '.github/scripts/ci-scope.mjs') {
      strippedCiScope = source;
      const before = source;
      source = source.replace(
        /export const EXEMPT_CI_SCRIPTS = new Set\(\[[\s\S]*?\]\);/,
        'export const EXEMPT_CI_SCRIPTS = new Set();',
      );
      assert.notEqual(
        source,
        before,
        'failed to isolate EXEMPT_CI_SCRIPTS in ci-scope.mjs',
      );
    }
    const next = new Set();
    collectExplicitPaths(source, next, file);
    collectBasenames(source, next, file);
    deps.set(file, [...next]);
  }

  // Resolve `pnpm [run] <script>` / `npm run <script>` invocations through root
  // `package.json` transitively so gated jobs cannot reach exempt scripts via npm scripts.
  const rootScripts = JSON.parse(readText('package.json')).scripts ?? {};
  const expandRootScripts = text => {
    const seen = new Set();
    const queue = [];
    const collect = chunk => {
      for (const [, scriptName] of chunk.matchAll(
        /\b(?:pnpm|npm)(?:\s+(?:run|--silent|-s|--if-present|-w|--workspace-root))*\s+([\w:-]+)/g,
      )) {
        if (scriptName in rootScripts && !seen.has(scriptName)) {
          seen.add(scriptName);
          queue.push(rootScripts[scriptName]);
        }
      }
    };
    collect(text);
    const expanded = [text];
    while (queue.length > 0) {
      const cmd = queue.shift();
      expanded.push(cmd);
      collect(cmd);
    }
    return expanded.join('\n');
  };

  // Seeds from every conditional `ci.yml` job (`if:`) plus `scope`.
  // Always-on jobs (`ci-scripts`, `docs-layout`) run on every PR regardless of scope.
  const ciJobs = overrides.has('.github/workflows/ci.yml')
    ? Object.fromEntries(
        [
          ...overrides
            .get('.github/workflows/ci.yml')
            .slice(
              overrides.get('.github/workflows/ci.yml').indexOf('\njobs:\n'),
            )
            .matchAll(
              /^ {2}([\w-]+):[ \t]*(?:#.*)?\n((?:(?: {4}.*| *#.*)?\n)+)/gm,
            ),
        ].map(([, name, lines]) => [
          name,
          { body: lines.replace(/^ *#.*\n/gm, '') },
        ]),
      )
    : workflowJobs('ci.yml');
  const seeds = new Set();
  const gatedJobTexts = [];
  for (const [name, { body }] of Object.entries(ciJobs)) {
    const hasIf = /^ {4}if:/m.test(body);
    if (!hasIf && name !== 'scope') continue;
    const expanded = expandRootScripts(
      stripComments(body, '.github/workflows/ci.yml'),
    );
    gatedJobTexts.push(expanded);
    collectExplicitPaths(expanded, seeds);
    collectBasenames(expanded, seeds);
  }

  // Seeds from every non-Markdown, non-binary tracked file outside `.github/scripts/`
  // (excluding `.github/workflows/` which are non-ci.yml workflows or handled above,
  // and root `package.json` which is resolved per gated job above).
  for (const [file, baseClean] of baselineOutsideStripped()) {
    const clean = overrides.has(file)
      ? stripComments(overrides.get(file), file)
      : baseClean;
    collectExplicitPaths(clean, seeds);
    collectBasenames(clean, seeds, null, OUTSIDE_BASENAME_ALLOWLIST.get(file));
  }

  const reachable = new Set();
  const queue = [...seeds];
  while (queue.length > 0) {
    const cur = queue.shift();
    if (reachable.has(cur)) continue;
    reachable.add(cur);
    for (const dep of deps.get(cur) ?? []) {
      if (!reachable.has(dep)) queue.push(dep);
    }
  }

  const violations = files.filter(
    file => isExemptCiScript(file) && reachable.has(file),
  );
  return { files, reachable, violations, strippedCiScope, gatedJobTexts };
}

test('no exempt .github/scripts file is reachable from a gated ci.yml job, scope, or repo code', () => {
  const { reachable, violations, strippedCiScope, gatedJobTexts } =
    scanCiScriptReachability();

  // Prove the comment stripper preserved ci-scope.mjs code across `// templates/**`.
  assert.match(strippedCiScope, /export const EXEMPT_CI_SCRIPTS = new Set\(/);
  assert.match(strippedCiScope, /export function jvmShards\(/);

  // Back up the benchmark-harness allowlist: no gated ci.yml job invokes it.
  assert.equal(
    gatedJobTexts.some(text => text.includes('test/benchmarks/harness/')),
    false,
    'gated ci.yml job unexpectedly references test/benchmarks/harness/',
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

test('reachability guard negative controls catch dynamic imports, multi-line URLs, shell calls, npm scripts, and outside files', () => {
  const read = file => readFileSync(join(ROOT, file), 'utf8');
  const expectCaught = (label, overrides, expectedExempt) => {
    const { violations } = scanCiScriptReachability(overrides);
    assert.ok(
      violations.includes(expectedExempt),
      `${label}: expected ${expectedExempt} in violations, got ${JSON.stringify(violations)}`,
    );
  };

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
