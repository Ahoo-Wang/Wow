/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { existsSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath, pathToFileURL } from 'node:url';

// Holds the `max-lines` ceilings of the TypeScript workspaces: every main
// source has one, of 600 code lines at most, and a file allowed more has exactly
// the lines it is allowed, so that its ceiling shrinks with it. ESLint resolves
// the configurations and counts the lines; that a file is over its ceiling is
// for the lint of its workspace to say.

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const CEILING = 600;
const CODE_LINES = { skipBlankLines: true, skipComments: true };

/** Main sources that need not exist: which ceiling a path gets is asked by name. */
const PROBES = ['src/__probe__.ts', 'src/__probe__.tsx'];

/** The workspaces with main sources, each with the paths that narrower blocks of its configuration name. */
const WORKSPACES = {
  'typescript/wow-ai-tools': [],
  'typescript/wow-client': [],
  'typescript/wow-generator': [],
  'typescript/wow-react': [],
  'typescript/wow-view-engine': [
    'src/index.ts',
    'src/react/index.ts',
    'src/ui/index.ts',
    'src/ui/messages/wireKey.ts',
  ],
  'typescript/wow-view-store': [],
  'platform/console-kit': [],
  'platform/analytics/catalog/console': [],
  'platform/analytics/insights/console': [],
  'platform/ops/console': [],
  'examples/eshop/web': [],
};

// The CI job of these tests installs no package, so what needs ESLint is
// skipped there, and runs wherever the workspace is installed.
const ESLint = await import('eslint').then(
  module => module.ESLint,
  error => {
    if (error.code !== 'ERR_MODULE_NOT_FOUND') throw error;
  },
);
const needsESLint = {
  skip: !ESLint && 'eslint is not installed (pnpm install)',
};

/** The `max` of a `max-lines` setting; one that fails nothing allows any length. */
function ceilingOf(setting) {
  const [severity, option] = [setting].flat();
  if (severity !== 'error' && severity !== 2) return Infinity;
  return typeof option === 'number' ? option : (option?.max ?? 300);
}

/** What a flat configuration allows over 600 code lines, as `{ file, max }`; the tests under `test/` aside. */
function overridesOf(config) {
  return [config].flat(Infinity).flatMap(({ files = ['**/*'], rules = {} }) => {
    if (!('max-lines' in rules)) return [];
    const max = ceilingOf(rules['max-lines']);
    if (max <= CEILING) return [];
    return files
      .flat()
      .filter(file => !file.startsWith('test/'))
      .map(file => ({ file, max }));
  });
}

/** What is wrong with such an override, when `file` has `lines` code lines, or is not there (`null`). */
function overrideProblem({ file, max, lines }) {
  if (lines === null)
    return `${file}: there is no such file; delete its max-lines override`;
  if (lines <= CEILING)
    return `${file}: has ${lines} code lines, and ${CEILING} need no override; delete it`;
  if (lines < max)
    return `${file}: has ${lines} code lines, under its ceiling of ${max}; lower it to ${lines}`;
  return undefined;
}

/** The code lines of `file` as `max-lines` counts them, whatever the file itself disables. */
async function codeLines(cwd, file) {
  const eslint = new ESLint({
    cwd,
    allowInlineConfig: false,
    ruleFilter: ({ ruleId }) => ruleId === 'max-lines',
    overrideConfig: [
      {
        files: [file],
        languageOptions: { parserOptions: { tsconfigRootDir: cwd } },
        rules: { 'max-lines': ['error', { max: 0, ...CODE_LINES }] },
      },
    ],
  });
  const [{ messages }] = await eslint.lintFiles([file]);
  const count = messages
    .filter(({ ruleId }) => ruleId === 'max-lines')
    .map(({ message }) => /^File has too many lines \((\d+)\)/.exec(message))
    .find(Boolean);
  assert.ok(
    count,
    `${file}: no max-lines count in ${JSON.stringify(messages)}`,
  );
  return Number(count[1]);
}

test('a main source has a ceiling of 600 or less', needsESLint, async () => {
  for (const [workspace, named] of Object.entries(WORKSPACES)) {
    const eslint = new ESLint({ cwd: join(ROOT, workspace) });
    for (const path of [...PROBES, ...named]) {
      const where = `${workspace}/${path}`;
      const config = await eslint.calculateConfigForFile(path);
      const setting = config?.rules?.['max-lines'];
      assert.ok(setting, `${where}: no max-lines`);
      const [severity, { max, skipBlankLines, skipComments }] = setting;
      assert.equal(severity, 2, `${where}: max-lines is no error`);
      assert.ok(max <= CEILING, `${where}: may have ${max} code lines`);
      assert.deepEqual({ skipBlankLines, skipComments }, CODE_LINES, where);
    }
  }
});

test('a ceiling over 600 is what its file has', needsESLint, async () => {
  const problems = [];
  for (const workspace of Object.keys(WORKSPACES)) {
    const cwd = join(ROOT, workspace);
    const { href } = pathToFileURL(join(cwd, 'eslint.config.js'));
    const { default: config } = await import(href);
    for (const { file, max } of overridesOf(config)) {
      const lines = existsSync(join(cwd, file))
        ? await codeLines(cwd, file)
        : null;
      const problem = overrideProblem({ file, max, lines });
      if (problem) problems.push(`${workspace}/${problem}`);
    }
  }
  assert.deepEqual(problems, []);
});

test('an override is refused once its file shrank or is gone', () => {
  for (const [what, lines, expected] of [
    ['at its ceiling', 709, undefined],
    ['one line shorter', 708, /^a\.ts: .* lower it to 708$/],
    ['just over 600', 601, /^a\.ts: .* lower it to 601$/],
    ['at 600', 600, /^a\.ts: .* delete it$/],
    ['far under 600', 12, /^a\.ts: .* delete it$/],
    ['gone', null, /^a\.ts: there is no such file/],
  ]) {
    const problem = overrideProblem({ file: 'a.ts', max: 709, lines });
    if (expected) assert.match(problem ?? '', expected, what);
    else assert.equal(problem, undefined, what);
  }
});

test('an override is every setting that allows more than 600 code lines, the tests aside', () => {
  const max = value => ({ 'max-lines': ['error', { max: value }] });
  assert.deepEqual(
    overridesOf([
      { files: ['src/**/*.ts'], rules: max(600) },
      { files: ['src/other.ts'], rules: { 'no-console': 'error' } },
      { files: ['test/**/*.ts'], rules: max(1200) },
      [{ files: ['src/a.ts', ['src/b.ts']], rules: max(601) }],
      { files: ['src/c.ts'], rules: { 'max-lines': ['error', 700] } },
      { files: ['src/d.ts'], rules: { 'max-lines': 'off' } },
      { files: ['src/e.ts'], rules: { 'max-lines': ['warn', { max: 1 }] } },
      { rules: max(900) },
    ]),
    [
      { file: 'src/a.ts', max: 601 },
      { file: 'src/b.ts', max: 601 },
      { file: 'src/c.ts', max: 700 },
      { file: 'src/d.ts', max: Infinity },
      { file: 'src/e.ts', max: Infinity },
      { file: '**/*', max: 900 },
    ],
  );
});
