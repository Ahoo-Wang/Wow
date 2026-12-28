/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { appendFileSync, readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { scopes } from './ci-scope.mjs';

// A pull request's patch coverage from its own run's reports, the coverage
// part of ci.yml's merge signal (the patch-coverage job writes the verdict,
// ci-gate reads it):
//
//   BASE=<base sha> HEAD_SHA=<head sha> GITHUB_OUTPUT=<file> \
//     node .github/scripts/patch-coverage.mjs <reports directory>
//
// The reports are the run's coverage artifacts as the patch-coverage job
// downloads them, one directory each: the JaCoCo XML of the check and integration shards
// (already without their closing-brace lines, jacoco-braces.mjs) and each
// TypeScript package's Istanbul JSON (`coverage-final.json`, vitest's report,
// which Codecov reads too). A line counts when some report instruments it:
// covered when a report ran it and took every branch, partial when a branch
// was left, missed when nothing ran it. Patch coverage is covered ÷ counted
// over the main-source lines added or changed from BASE to HEAD_SHA (on pull
// requests, the merge commit diffed against its first parent so diff and
// reports share one tree), with codecov.yml's `ignore` left out, and must reach
// codecov.yml's patch target less its threshold (90% − 1%), as Codecov's
// patch status did. A pull request whose changed lines no report counts has
// no patch to judge.
//
// A changed main-source file no report instruments is named. When a report of
// its kind should have run for its path (a JVM-scoped Kotlin or Java file for
// the JVM shards, a TypeScript package's source for its unit job) and no
// report of that kind ran at all, its tests did not run, and the verdict fails.
// Otherwise it warns: on main (ddb557db7b, 2026-10-29) 386 of 2,160 main-source
// files have no line any report counts, and they are files with no executable
// line (annotations, interfaces, constants) or modules outside the coverage
// aggregation (skills, benchmarks, rehearsals).

/** The patch target and the threshold below it that still passes (codecov.yml). */
export const TARGET = 90;
export const THRESHOLD = 1;

/** Kotlin and Java main sources, and the TypeScript packages' sources. */
const MAIN_SOURCE = [
  /(^|\/)src\/main\/(kotlin|java)\/.+\.(kt|java)$/s,
  /^typescript\/(wow-[\w-]+)\/src\/.+\.tsx?$/s,
];
const NOT_SOURCE = /\.d\.ts$|\.(test|spec|stories)\.tsx?$/;

export function isMainSource(path) {
  return (
    MAIN_SOURCE.some(pattern => pattern.test(path)) && !NOT_SOURCE.test(path)
  );
}

/** The report a main-source file's lines come from: `jvm`, or its TypeScript package. */
export function reportKind(path) {
  const typescript = MAIN_SOURCE[1].exec(path);
  return typescript ? typescript[1] : 'jvm';
}

/**
 * Whether CI produces a coverage report of `path`'s kind when `path` changes:
 * Kotlin/Java trees outside ci-scope.mjs's `jvm` scope (skills eval fixtures,
 * standalone benchmarks such as axon-server) never trigger a JVM coverage job.
 */
function expectsReport(path) {
  return reportKind(path) !== 'jvm' || scopes([path]).jvm;
}

/** codecov.yml's `ignore` entries: paths and globs (`*`, `**`). */
export function ignorePatterns(codecovYaml) {
  const block = /\nignore:\n((?:[ \t]+(?:-.*|#.*)?\n)+)/.exec(
    `\n${codecovYaml}`,
  );
  if (!block) return [];
  return [...block[1].matchAll(/^[ \t]+-\s*["']?([^"'#\s]+)["']?/gm)].map(
    ([, glob]) => new RegExp(`^${globSource(glob)}$`),
  );
}

/** A glob as a regular expression's source: `**\/` zero or more segments, `**` any path, `*` within a segment. */
function globSource(glob) {
  let source = '';
  for (let i = 0; i < glob.length; i++) {
    const c = glob[i];
    if (c === '*' && glob[i + 1] === '*') {
      if ((i === 0 || glob[i - 1] === '/') && glob[i + 2] === '/') {
        source += '(?:.*/)?';
        i += 2;
      } else {
        source += '.*';
        i++;
      }
    } else if (c === '*') source += '[^/]*';
    else if (c === '?') source += '[^/]';
    else source += c.replace(/[.+^${}()|[\]\\]/g, '\\$&');
  }
  return source;
}

const DIFF_ESCAPES = {
  a: 0x07,
  b: 0x08,
  t: 0x09,
  n: 0x0a,
  v: 0x0b,
  f: 0x0c,
  r: 0x0d,
  '"': 0x22,
  '\\': 0x5c,
};

/** Decodes git's C-quoted diff path (`core.quotePath`) into a UTF-8 string. */
function unquoteDiffPath(quoted) {
  const bytes = [];
  for (let i = 0; i < quoted.length;) {
    if (quoted[i] === '\\' && i + 1 < quoted.length) {
      const next = quoted[i + 1];
      if (/^[0-7]{3}/.test(quoted.slice(i + 1, i + 4))) {
        bytes.push(Number.parseInt(quoted.slice(i + 1, i + 4), 8));
        i += 4;
      } else if (next in DIFF_ESCAPES) {
        bytes.push(DIFF_ESCAPES[next]);
        i += 2;
      } else {
        const ch = String.fromCodePoint(quoted.codePointAt(i + 1));
        bytes.push(...Buffer.from(ch, 'utf8'));
        i += 1 + ch.length;
      }
    } else {
      const ch = String.fromCodePoint(quoted.codePointAt(i));
      bytes.push(...Buffer.from(ch, 'utf8'));
      i += ch.length;
    }
  }
  return Buffer.from(bytes).toString('utf8');
}

/**
 * The repository path from a unified diff `+++ ` header: strips git's trailing
 * TAB separator (added for paths with spaces) and decodes C-quoted paths
 * (non-ASCII bytes, quotes, backslashes, control characters).
 */
function parseDiffPath(header) {
  const raw = header.slice(4).replace(/\t.*$/, '');
  if (raw === '/dev/null') return null;
  const path =
    raw.startsWith('"') && raw.endsWith('"')
      ? unquoteDiffPath(raw.slice(1, -1))
      : raw;
  return path.startsWith('b/') ? path.slice(2) : path;
}

/**
 * The lines a unified diff (`-U0`) adds or changes, by the new file's path. A hunk says how many lines it adds:
 * until they are read, `+++ ` begins a source line (`++ …`), not the next file's header (#9984).
 */
export function changedLines(diff) {
  const changed = new Map();
  let file = null;
  let line = 0;
  let left = 0;
  for (const text of diff.split('\n')) {
    if (left > 0 && text.startsWith('+')) {
      if (!changed.has(file)) changed.set(file, new Set());
      changed.get(file).add(line++);
      left--;
      continue;
    }
    if (text.startsWith('+++ ')) file = parseDiffPath(text);
    const hunk = /^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@/.exec(text);
    if (hunk) {
      line = Number(hunk[1]);
      left = Number(hunk[2] ?? 1);
    }
  }
  return changed;
}

/** Merges a line's state into a file's lines: a line any report covers is covered. */
const RANK = { missed: 0, partial: 1, covered: 2 };
function merge(coverage, path, nr, state) {
  if (!coverage.has(path)) coverage.set(path, new Map());
  const lines = coverage.get(path);
  const was = lines.get(nr);
  if (was === undefined || RANK[state] > RANK[was]) lines.set(nr, state);
}

const XML_ENTITIES = {
  amp: '&',
  lt: '<',
  gt: '>',
  quot: '"',
  apos: "'",
};

function decodeXmlEntities(text) {
  return text.replace(
    /&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos);/g,
    (match, entity) => {
      if (entity.startsWith('#x')) {
        const cp = Number.parseInt(entity.slice(2), 16);
        return cp <= 0x10ffff ? String.fromCodePoint(cp) : match;
      }
      if (entity.startsWith('#')) {
        const cp = Number.parseInt(entity.slice(1), 10);
        return cp <= 0x10ffff ? String.fromCodePoint(cp) : match;
      }
      return XML_ENTITIES[entity];
    },
  );
}

/** A JaCoCo XML report's lines, by repository path (the report's package is the file's directory). */
export function addJacoco(coverage, xml) {
  for (const [, pkg, body] of xml.matchAll(
    /<package name="([^"]*)">([\s\S]*?)<\/package>/g,
  )) {
    const decodedPkg = decodeXmlEntities(pkg);
    for (const [, name, lines] of body.matchAll(
      /<sourcefile name="([^"]*)">([\s\S]*?)<\/sourcefile>/g,
    )) {
      const decodedName = decodeXmlEntities(name);
      for (const [, attributes] of lines.matchAll(/<line ([^>]*?)\/>/g)) {
        const at = Object.fromEntries(
          [...attributes.matchAll(/(\w+)="(\d+)"/g)].map(([, k, v]) => [
            k,
            Number(v),
          ]),
        );
        if (at.mi + at.ci === 0) continue;
        const state =
          at.ci === 0 ? 'missed' : at.mb > 0 ? 'partial' : 'covered';
        merge(coverage, `${decodedPkg}/${decodedName}`, at.nr, state);
      }
    }
  }
  return coverage;
}

/**
 * An Istanbul JSON report's lines, by repository path (`root` is the checkout
 * the absolute paths start with). A line's count is its statements' highest,
 * as Istanbul's own line coverage; a run line with an untaken branch is partial.
 */
export function addIstanbul(coverage, json, root) {
  const prefix = root.endsWith('/') ? root : `${root}/`;
  for (const file of Object.values(json)) {
    const path = file.path.startsWith(prefix)
      ? file.path.slice(prefix.length)
      : file.path;
    const counts = new Map();
    for (const [id, location] of Object.entries(file.statementMap ?? {})) {
      const line = location.start.line;
      counts.set(line, Math.max(counts.get(line) ?? 0, file.s[id] ?? 0));
    }
    const untaken = new Set();
    for (const [id, branch] of Object.entries(file.branchMap ?? {}))
      (file.b[id] ?? []).forEach((count, i) => {
        if (count === 0)
          untaken.add((branch.locations?.[i] ?? branch.loc).start.line);
      });
    for (const [line, count] of counts)
      merge(
        coverage,
        path,
        line,
        count === 0 ? 'missed' : untaken.has(line) ? 'partial' : 'covered',
      );
  }
  return coverage;
}

/**
 * The verdict over the changed lines. `kinds` are the report kinds the run
 * has (`jvm`, the TypeScript packages), `ignored` codecov.yml's patterns.
 */
export function patchVerdict({
  changed,
  coverage,
  kinds,
  ignored = [],
  target = TARGET,
  threshold = THRESHOLD,
}) {
  let covered = 0;
  let counted = 0;
  const uncovered = [];
  const untested = [];
  const noData = [];
  for (const [path, lines] of changed) {
    if (!isMainSource(path) || ignored.some(pattern => pattern.test(path)))
      continue;
    const file = coverage.get(path);
    if (!file) {
      (kinds.has(reportKind(path)) || !expectsReport(path)
        ? noData
        : untested
      ).push(path);
      continue;
    }
    for (const nr of [...lines].sort((a, b) => a - b)) {
      const state = file.get(nr);
      if (state === undefined) continue;
      counted++;
      if (state === 'covered') covered++;
      else
        uncovered.push(
          `${path}:${nr}${state === 'partial' ? ' (partial)' : ''}`,
        );
    }
  }
  const percent = counted ? (covered / counted) * 100 : null;
  const floor = target - threshold;
  const short = percent !== null && percent < floor;
  const state = untested.length || short ? 'fail' : counted ? 'pass' : 'none';
  const parts = [];
  if (percent !== null)
    parts.push(
      `patch coverage ${percent.toFixed(2)}% (${covered} of ${counted} changed lines), ${short ? 'below' : 'at least'} ${floor}% (target ${target}%, threshold ${threshold}%)`,
    );
  else parts.push('no changed line that a report instruments');
  if (untested.length)
    parts.push(
      `no report of their kind ran, so their tests did not: ${untested.join(', ')}`,
    );
  return {
    state,
    percent,
    covered,
    counted,
    uncovered,
    untested,
    noData,
    message: parts.join('; '),
  };
}

/** Neutralizes the runner's legacy `##[command]` form, recognized anywhere in a printed line. */
const breakLegacyCommand = text => String(text).replaceAll('##[', '## [');

/** Escapes a GitHub Actions workflow-command parameter value (`%`, CR, LF, `:`, `,`, `##[`). */
export function escapeWorkflowProperty(value) {
  return breakLegacyCommand(value)
    .replaceAll('%', '%25')
    .replaceAll('\r', '%0D')
    .replaceAll('\n', '%0A')
    .replaceAll(':', '%3A')
    .replaceAll(',', '%2C');
}

/** Escapes GitHub Actions workflow-command data (`%`, CR, LF, `##[`) so a value stays a single safe line. */
export function escapeWorkflowData(value) {
  return breakLegacyCommand(value)
    .replaceAll('%', '%25')
    .replaceAll('\r', '%0D')
    .replaceAll('\n', '%0A');
}

/** Formats a GITHUB_OUTPUT entry using a randomized heredoc delimiter absent from `value`. */
export function formatGithubOutput(name, value) {
  const text = String(value);
  let delimiter;
  do {
    delimiter = `ghadelimiter_${randomBytes(16).toString('hex')}`;
  } while (text.includes(delimiter));
  return `${name}<<${delimiter}\n${text}\n${delimiter}\n`;
}

/** Keeps a displayed summary fragment on a single line so line breaks or `##[` cannot inject workflow commands. */
const sanitizeSummaryLine = text =>
  breakLegacyCommand(text).replaceAll('\r', '\\r').replaceAll('\n', '\\n');

/** The verdict as Markdown, for the job summary. */
export function summary(verdict) {
  const lines = [
    `### Patch coverage: ${verdict.state}`,
    '',
    sanitizeSummaryLine(verdict.message),
  ];
  if (verdict.uncovered.length)
    lines.push(
      '',
      '**Changed lines no test runs:**',
      '',
      ...verdict.uncovered.map(line => `- \`${sanitizeSummaryLine(line)}\``),
    );
  if (verdict.state === 'fail' && verdict.uncovered.length)
    lines.push(
      '',
      'Tested code the tool cannot see, such as an inline function: exclude its file in codecov.yml (.github/AGENTS.md, "Coverage").',
    );
  if (verdict.noData.length)
    lines.push(
      '',
      '**Changed files no report instruments** (no executable line, or outside the coverage aggregation):',
      '',
      ...verdict.noData.map(path => `- \`${sanitizeSummaryLine(path)}\``),
    );
  return `${lines.join('\n')}\n`;
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const [directory] = process.argv.slice(2);
  const { BASE, HEAD_SHA, GITHUB_OUTPUT, GITHUB_STEP_SUMMARY } = process.env;
  if (!directory || !BASE || !HEAD_SHA || !GITHUB_OUTPUT)
    throw new Error(
      'usage: BASE=<sha> HEAD_SHA=<sha> GITHUB_OUTPUT=<file> patch-coverage.mjs <reports directory>',
    );
  const coverage = new Map();
  const kinds = new Set();
  for (const report of readdirSync(directory)) {
    const kind =
      /^coverage-typescript-(wow-[\w-]+)$/.exec(report)?.[1] ?? 'jvm';
    for (const name of readdirSync(join(directory, report))) {
      const text = readFileSync(join(directory, report, name), 'utf8');
      if (name.endsWith('.xml')) addJacoco(coverage, text);
      else if (name.endsWith('.json'))
        addIstanbul(coverage, JSON.parse(text), process.cwd());
      else continue;
      kinds.add(kind);
    }
  }
  const diff = execFileSync(
    'git',
    ['diff', '-U0', '--no-renames', '--no-color', BASE, HEAD_SHA],
    { encoding: 'utf8', maxBuffer: 256 * 1024 * 1024 },
  );
  const verdict = patchVerdict({
    changed: changedLines(diff),
    coverage,
    kinds,
    ignored: ignorePatterns(readFileSync('codecov.yml', 'utf8')),
  });
  const text = summary(verdict);
  console.log(text);
  for (const path of verdict.noData)
    console.log(
      `::warning file=${escapeWorkflowProperty(path)}::no coverage report instruments this changed file`,
    );
  if (GITHUB_STEP_SUMMARY) appendFileSync(GITHUB_STEP_SUMMARY, text);
  const uncovered = verdict.uncovered.slice(0, 20).join(', ');
  const more =
    verdict.uncovered.length > 20
      ? ` and ${verdict.uncovered.length - 20} more`
      : '';
  const patchMessage = escapeWorkflowData(
    `${verdict.message}${uncovered ? `; uncovered: ${uncovered}${more}` : ''}`,
  );
  appendFileSync(
    GITHUB_OUTPUT,
    `patch=${verdict.state}\n${formatGithubOutput('patch-message', patchMessage)}`,
  );
}
