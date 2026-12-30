/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { execFileSync } from 'node:child_process';
import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { compareVersions, parseVersion, ROOT } from './project-version.mjs';
import { isBreaking } from './release-admission.mjs';

// Labels a pull request `breaking-change` when its title is a breaking
// Conventional Commit (`type(scope)!: …`), or its description says it breaks
// something: a `BREAKING CHANGE:` footer line, the template's breaking box
// ticked, or a `## Breaking` / `## Breaking changes` section that does not
// open by saying there is none (.github/PULL_REQUEST_TEMPLATE). A "Behaviour changes" section
// does not label: in the release notes it holds the user-visible changes that
// are not breaking (typescript/RELEASE_NOTES_TEMPLATE.md). The squash commit
// takes the title, so the title rule is the one release admission applies to
// the commit; admission also reads this label (release-admission.mjs), which
// is how a break the title does not mark still keeps a patch release out and
// must be named in the x.Y.0 release notes. The label also puts the PR under
// "Breaking Changes" in GitHub's generated release notes (.github/release.yml).
//
// It also labels a pull request whose diff takes a line out of a public
// surface record: a Kotlin ABI dump (`<module>/api/<module>.api`), an API
// Extractor report (`typescript/*/test/api/*.api.md`), a surface list
// (`typescript/*/test/surface/*.txt`) or the frozen routes and headers
// (`http-routes.json` of edge/http, under `frozen/` or a `frozen/<x.Y.0>/`).
// These files are one declaration per line, but for the lists of the routes,
// so a removed or renamed declaration is a `-` line and a changed signature is
// a `-`/`+` pair; a pure addition is `+` lines only. See `removedSurfaceLines`
// for the lines that do not count. A new `frozen/<x.Y.0>/http-routes.json` is
// all `+`, whatever it leaves out, so it is compared with the one it takes the
// place of, as the checked out base has it.
//
// And one whose diff takes out a configuration key or demotes a `Promised`
// key to `Tuning` or `Experimental`: the host's from the page generated of
// them, which has those below a map too, another module's from its metadata.
// A key whose type or default changed is not seen, nor is one below a map of
// another module: whoever changes these says so in the body.
//
// The ABI dumps (decision D216) get the same label. Until 10.0.0 a removed
// line is allowed, so the label is how such a pull request is marked, and its
// description says what went and why; Wow adds no `@Deprecated(HIDDEN)`
// compatibility signatures. What each API level promises from 10.0.0 on is in
// documentation/docs/en/reference/api-levels.md.
// Run by pr-labeler.yml:
//
//   PR_TITLE=… PR_BODY=… PR_NUMBER=… GITHUB_REPOSITORY=… GH_TOKEN=… node .github/scripts/breaking-label.mjs
//
// It only adds the label: a maintainer may add it by hand to a PR that does
// not say so, and removing a `!` later is rare enough to undo by hand too.

export const LABEL = 'breaking-change';

/** Whether a pull request title marks a breaking change. */
export function isBreakingTitle(title) {
  // Only the subject counts: a title has no body, so no BREAKING CHANGE footer.
  return isBreaking(title.split('\n')[0].trim());
}

// A level-2 or level-3 heading that is exactly "Breaking" or "Breaking
// changes", optionally qualified in parentheses ("### Breaking (SPI)") or
// followed by a colon. "Breaking down the work" is not one.
const BREAKING_HEADING =
  /^#{2,3}[ \t]+Breaking(?:[ \t]+changes?)?(?:[ \t]*\([^)\n]*\))?[ \t]*:?[ \t]*#*[ \t]*$/i;
const HEADING = /^(#{1,6})[ \t]/;
// A section body that opens by saying there is nothing, as a sentence of its
// own: "None.", "None:", "None," or a bare "None" ending the line or the
// section, and "No", "N/A", "_None_", "No breaking changes." the same way.
// What follows does not count: "None. A value that was refused is now read"
// is not breaking. "None of the old tokens are accepted" and "None in the
// API reports, but X is removed" do not open with the sentence, so they are.
const NOTHING =
  /^[*_]*(?:none|no|n\/?a)(?:[ \t]+breaking[ \t]+changes?)?[*_]*(?:[.:,]|[ \t]*(?:\n|$))/i;

/**
 * Strips CommonMark fenced code blocks (backtick or tilde, at least three
 * characters), including blocks indented under list items and longer fences
 * wrapping shorter inner fences.
 */
export function stripCodeFences(text) {
  const kept = [];
  let fenceChar = null;
  let fenceLen = 0;
  for (const line of text.split('\n')) {
    if (fenceChar === null) {
      const open = /^[ \t]*(`{3,}|~{3,})(.*)$/.exec(line);
      if (open && !(open[1][0] === '`' && open[2].includes('`'))) {
        fenceChar = open[1][0];
        fenceLen = open[1].length;
        continue;
      }
      kept.push(line);
    } else {
      const close = /^[ \t]*(`{3,}|~{3,})[ \t]*$/.exec(line);
      if (close && close[1][0] === fenceChar && close[1].length >= fenceLen) {
        fenceChar = null;
        fenceLen = 0;
      }
    }
  }
  return kept.join('\n');
}

/** A description without what a code fence or an HTML comment hides. */
const proseOf = body =>
  stripCodeFences((body ?? '').replace(/\r\n?/g, '\n')).replace(
    /<!--[\s\S]*?-->/g,
    '',
  );

/** The bodies of a description's `## Breaking` / `## Breaking changes` sections (level 2 or 3). */
export function breakingSections(body) {
  const lines = proseOf(body).split('\n');
  return lines.flatMap((line, index) => {
    if (!BREAKING_HEADING.test(line.trim())) return [];
    // The section runs to the next heading of the same or a higher level;
    // its subsections ("### SPI" under "## Breaking") are part of it.
    const level = line.trim().match(HEADING)[1].length;
    const end = lines.findIndex((next, at) => {
      const heading = next.trim().match(HEADING);
      return at > index && heading !== null && heading[1].length <= level;
    });
    // Joined with its line breaks: a bare "None" ends a line.
    return lines
      .slice(index + 1, end < 0 ? undefined : end)
      .join('\n')
      .trim();
  });
}

/**
 * Whether a pull request description declares a breaking change: a
 * `BREAKING CHANGE:` line, the template's breaking box ticked, or a
 * `## Breaking` section whose body is not empty and does not open with
 * None/No/N/A as a sentence of its own (`NOTHING`). Text inside code fences and
 * HTML comments does not count.
 */
export function isBreakingBody(body) {
  const prose = proseOf(body);
  return (
    /^BREAKING[ -]CHANGE:/m.test(prose) ||
    /^\s*[-*]\s+\[[xX]\]\s+\*\*Breaking\*\*/m.test(prose) ||
    breakingSections(body).some(
      section => section !== '' && !NOTHING.test(section),
    )
  );
}

/** Where edge/http keeps its frozen routes and headers: those of 10.0.0 right there. */
const FROZEN_ROUTES = 'edge/http/src/test/resources/frozen';
/** Those of a minor of their own, which take the place of the ones before. */
const MINOR_ROUTES =
  /^edge\/http\/src\/test\/resources\/frozen\/(\d+\.\d+\.0)\/http-routes\.json$/;

// Public surface records, one declaration per line.
const SURFACE_FILES = [
  /(?:^|\/)api\/[^/]+\.api$/,
  /^typescript\/[^/]+\/test\/api\/[^/]+\.api\.md$/,
  /^typescript\/[^/]+\/test\/surface\/[^/]+\.txt$/,
  /^edge\/http\/src\/test\/resources\/frozen\/(?:\d+\.\d+\.0\/)?http-routes\.json$/,
];

// The configuration keys: the host's metadata has no key below a map
// (`wow.stores.<name>.database`), the page written from it has.
const KEY_FILES = [
  /^documentation\/docs\/en\/reference\/configuration\.md$/,
  /^(?!host\/).*\/spring-configuration-metadata\.json$/,
];

/** Whether a repository path is a public surface record. */
export function isSurfaceFile(path) {
  return [...SURFACE_FILES, ...KEY_FILES].some(pattern =>
    pattern.test(path ?? ''),
  );
}

/**
 * What a line says: itself, but in JSON without the comma that only tells that
 * another follows, and each entry of a list by itself.
 */
function declarations(line, file) {
  const said = line.replace(/\s+/g, ' ').trim();
  if (!file.endsWith('.json')) return [said];
  const [, name, list] = /^("[^"]+" : )\[ (.*) \],?$/.exec(said) ?? [];
  return list
    ? list.split(', ').map(entry => name + entry)
    : [said.replace(/,$/, '')];
}

/**
 * The frozen routes that those of `release` take the place of, as `root` has
 * them: of the highest minor below it, else those right under `frozen/`;
 * undefined when it has neither.
 */
function routesBefore(release, root) {
  const frozen = join(root, FROZEN_ROUTES);
  const fileOf = (...minor) => join(frozen, ...minor, 'http-routes.json');
  const order = (a, b) => compareVersions(parseVersion(a), parseVersion(b));
  const minors = (existsSync(frozen) ? readdirSync(frozen) : [])
    .filter(
      name =>
        /^\d+\.\d+\.0$/.test(name) &&
        order(name, release) < 0 &&
        existsSync(fileOf(name)),
    )
    .sort(order);
  const file = fileOf(...minors.slice(-1));
  return existsSync(file) ? readFileSync(file, 'utf8') : undefined;
}

/** The configuration keys on the lines of a patch that start with `sign`. */
function keysOf(patch, sign) {
  const side = patch
    .split('\n')
    .filter(line => line[0] === sign || line[0] === ' ')
    .join('\n');
  // A group is no key: its type is the class its keys are bound to.
  return [
    ...side.matchAll(
      /^[-+](?:\| `([^`]+)` \||\s*"name" : "([^"]+)"(?!,\n.\s*"type" : "[^"<]*Properties))/gm,
    ),
  ].map(([, row, name]) => row ?? name);
}

const LEVEL_MARK =
  /\b(Tuning|Experimental): may change or be removed in a 10\.x minor release\.$/;

/**
 * Property key -> compatibility level parsed from `-` or `+` description lines
 * in a module `spring-configuration-metadata.json` unified diff.
 */
function metadataDescriptionLevels(patch) {
  const before = new Map();
  const after = new Map();
  let beforeName = null;
  let afterName = null;
  let beforeGroup = false;
  let afterGroup = false;
  for (const line of patch.split('\n')) {
    if (line.startsWith('@@')) {
      beforeName = afterName = null;
      beforeGroup = afterGroup = false;
      continue;
    }
    const sign = line[0];
    const text = line.slice(1);
    if (/^\s*\}/.test(text)) {
      if (sign !== '+') {
        beforeName = null;
        beforeGroup = false;
      }
      if (sign !== '-') {
        afterName = null;
        afterGroup = false;
      }
      continue;
    }
    const name = /^\s*"name" : "([^"]+)"/.exec(text)?.[1];
    if (name) {
      if (sign !== '+') {
        beforeName = name;
        beforeGroup = false;
      }
      if (sign !== '-') {
        afterName = name;
        afterGroup = false;
      }
      continue;
    }
    const type = /^\s*"type" : "([^"]+)"/.exec(text)?.[1];
    if (type && /^[^<]*Properties/.test(type)) {
      if (sign !== '+') beforeGroup = true;
      if (sign !== '-') afterGroup = true;
      continue;
    }
    const desc = /^\s*"description" : "(.*)",?$/.exec(text)?.[1];
    if (desc !== undefined) {
      const level = LEVEL_MARK.exec(desc)?.[1] ?? 'Promised';
      if (sign === '-' && beforeName && !beforeGroup)
        before.set(beforeName, level);
      if (sign === '+' && afterName && !afterGroup) after.set(afterName, level);
    }
  }
  return { before, after };
}

/** All non-Promised (`Tuning` / `Experimental`) keys on `+` lines across `KEY_FILES`. */
function nonPromisedAfter(files) {
  const result = new Map();
  for (const { filename, patch } of files) {
    if (
      !KEY_FILES.some(pattern => pattern.test(filename ?? '')) ||
      typeof patch !== 'string'
    )
      continue;
    if (filename.endsWith('.md')) {
      for (const [, key, level] of patch.matchAll(
        /^\+\| `([^`]+)` \| (Tuning|Experimental) \|/gm,
      ))
        result.set(key, level);
    } else {
      for (const [key, level] of metadataDescriptionLevels(patch).after)
        if (level !== 'Promised') result.set(key, level);
    }
  }
  return result;
}

/**
 * Configuration keys whose compatibility level was demoted from `Promised` to
 * `Tuning` or `Experimental` in `file` (including across a host/module move in
 * the same PR). A 4-column -> 5-column transition in `configuration.md` and
 * promotions (`Tuning|Experimental -> Promised`) return nothing.
 */
function demotedKeysOf(file, files) {
  const isMarkdown = path => (path ?? '').endsWith('.md');
  const wasPromised =
    isMarkdown(file.filename) || isMarkdown(file.previous_filename)
      ? [...file.patch.matchAll(/^-\| `([^`]+)` \| Promised \|/gm)].map(
          ([, key]) => key,
        )
      : [...metadataDescriptionLevels(file.patch).before.entries()]
          .filter(([, level]) => level === 'Promised')
          .map(([key]) => key);
  if (wasPromised.length === 0) return [];
  const after = nonPromisedAfter(files);
  return wasPromised
    .filter(key => after.has(key))
    .map(key => `${key} (Promised -> ${after.get(key)})`);
}

/**
 * The removed lines of one changed file (an entry of the REST API's
 * "list pull request files") that take something out of the public surface.
 * A file is judged by its own diff, so a renamed or moved record with the
 * same content removes nothing, and a deleted one removes every line. Lines
 * that do not count: blank lines; the `#` header of a surface list, which
 * holds no name; the comments of an API
 * report (release tags, `(undocumented)` markers and TSDoc, which change with
 * the words; a removed declaration still shows its own line); the bare
 * braces of the routes; and a removed line
 * that comes back as an added line of the same file once whitespace is
 * collapsed (re-indented, or moved within the file). Anything else,
 * including half of a changed signature's `-`/`+` pair, counts. When GitHub
 * leaves out the patch (a very large diff), a file with any deletion counts
 * as one line, since nothing else can be read. Of the configuration keys only
 * the names count, and one that `files`, all of the pull request, bring in
 * another place has moved. An added `frozen/<x.Y.0>/http-routes.json` takes out
 * what the one before it under `root` has and it has not; when either cannot be
 * read, that counts as one line too.
 */
export function removedSurfaceLines(
  file,
  files = [file],
  { root = ROOT } = {},
) {
  if (!isSurfaceFile(file.filename) && !isSurfaceFile(file.previous_filename))
    return [];
  const release =
    file.status === 'added' ? MINOR_ROUTES.exec(file.filename)?.[1] : undefined;
  if (release && typeof file.patch !== 'string')
    return [
      '(added versioned http-routes.json without patch to compare against predecessor)',
    ];
  const before = release && routesBefore(release, root);
  if (release && before === undefined)
    return [
      '(added versioned http-routes.json without a predecessor to compare against)',
    ];
  if (typeof file.patch !== 'string')
    return file.status === 'removed' || file.deletions > 0
      ? [`(${file.deletions ?? 'all'} deleted lines; no patch to read)`]
      : [];
  const names = path => KEY_FILES.some(pattern => pattern.test(path ?? ''));
  if (names(file.filename) || names(file.previous_filename)) {
    const there = files.flatMap(({ filename, patch }) =>
      names(filename) ? keysOf(patch ?? '', '+') : [],
    );
    const isMarkdown = path => (path ?? '').endsWith('.md');
    const beforeLevels =
      isMarkdown(file.filename) || isMarkdown(file.previous_filename)
        ? new Map(
            [
              ...file.patch.matchAll(
                /^-\| `([^`]+)` \| (Promised|Tuning|Experimental) \|/gm,
              ),
            ].map(([, key, level]) => [key, level]),
          )
        : metadataDescriptionLevels(file.patch).before;
    const removed = keysOf(file.patch, '-')
      .filter(key => !there.includes(key))
      .map(key =>
        beforeLevels.has(key)
          ? `${key} (${beforeLevels.get(key)}, removed)`
          : key,
      );
    return [...removed, ...demotedKeysOf(file, files)];
  }
  const removed = (before?.split('\n') ?? []).flatMap(line =>
    declarations(line, file.filename),
  );
  const added = new Map();
  for (const line of file.patch.split('\n')) {
    if (line.startsWith('+')) {
      for (const key of declarations(line.slice(1), file.filename))
        added.set(key, (added.get(key) ?? 0) + 1);
    } else if (line.startsWith('-'))
      removed.push(...declarations(line.slice(1), file.filename));
  }
  const comment = /\.txt$/.test(file.filename)
    ? /^#/
    : /\.api\.md$/.test(file.filename)
      ? /^(\/\/|\/?\*)/
      : null;
  const opens = file.filename.endsWith('.json') ? '"' : '';
  return removed.filter(key => {
    if (key === '' || comment?.test(key) || !key.startsWith(opens))
      return false;
    const count = added.get(key) ?? 0;
    if (count === 0) return true;
    added.set(key, count - 1);
    return false;
  });
}

/** The surface records a pull request's files take lines out of; `options` as `removedSurfaceLines` has them. */
export function breakingSurfaceFiles(files, options) {
  return files
    .map(file => ({
      file: file.filename,
      lines: removedSurfaceLines(file, files, options),
    }))
    .filter(({ lines }) => lines.length > 0);
}

export const PR_FILES_PER_PAGE = 100;
export const PR_FILES_MAX_PAGES = 30;
export const PR_FILES_LIMIT = PR_FILES_PER_PAGE * PR_FILES_MAX_PAGES;

/**
 * Collects changed files from GitHub's "list pull request files" pages up to
 * the API's 3,000-file cap and reports whether the file list was truncated.
 */
export function collectPullRequestFiles(readPage, totalFiles) {
  const files = [];
  let fullLastPage = false;
  for (let page = 1; page <= PR_FILES_MAX_PAGES; page++) {
    const batch = readPage(page);
    files.push(...batch);
    if (batch.length < PR_FILES_PER_PAGE) break;
    if (page === PR_FILES_MAX_PAGES) fullLastPage = true;
  }
  const truncated =
    typeof totalFiles === 'number' ? totalFiles > files.length : fullLastPage;
  return {
    files,
    truncated,
    totalFiles: typeof totalFiles === 'number' ? totalFiles : files.length,
  };
}

function pullRequestFiles(repo, number) {
  const totalText = execFileSync(
    'gh',
    ['api', `repos/${repo}/pulls/${number}`, '--jq', '.changed_files'],
    { encoding: 'utf8' },
  ).trim();
  const totalFiles = /^\d+$/.test(totalText) ? Number(totalText) : undefined;
  return collectPullRequestFiles(
    page =>
      JSON.parse(
        execFileSync(
          'gh',
          [
            'api',
            `repos/${repo}/pulls/${number}/files?per_page=${PR_FILES_PER_PAGE}&page=${page}`,
          ],
          { encoding: 'utf8', maxBuffer: 256 * 1024 * 1024 },
        ),
      ),
    totalFiles,
  );
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const {
    PR_TITLE: title = '',
    PR_BODY: body = '',
    PR_NUMBER: number,
    GITHUB_REPOSITORY: repo,
  } = process.env;
  if (!/^\d+$/.test(number ?? '') || !/^[\w.-]+\/[\w.-]+$/.test(repo ?? ''))
    throw new Error('PR_NUMBER and GITHUB_REPOSITORY are required');
  let breaking = isBreakingTitle(title) || isBreakingBody(body);
  let truncated = false;
  let totalFiles = 0;
  let inspectedFiles = 0;
  if (!breaking) {
    const result = pullRequestFiles(repo, number);
    truncated = result.truncated;
    totalFiles = result.totalFiles;
    inspectedFiles = result.files.length;
    const removals = breakingSurfaceFiles(result.files);
    for (const { file, lines } of removals)
      console.log(
        `${file}: ${lines.length} removed line(s), first: ${lines[0]}`,
      );
    breaking = removals.length > 0;
  }
  if (!breaking && truncated) {
    console.error(
      `::error::#${number}: pull request file list was truncated at ${inspectedFiles} of ${totalFiles} files (GitHub API limit ${PR_FILES_LIMIT}); cannot verify remaining files for breaking surface changes`,
    );
    process.exit(1);
  }
  if (!breaking) {
    console.log(
      `#${number}: neither title, description nor a surface record is breaking; no label`,
    );
  } else {
    if (truncated) {
      console.warn(
        `::warning::#${number}: pull request file list was truncated at ${inspectedFiles} of ${totalFiles} files (GitHub API limit ${PR_FILES_LIMIT}); breaking change already detected in inspected files`,
      );
    }
    execFileSync(
      'gh',
      [
        'api',
        '--method',
        'POST',
        `repos/${repo}/issues/${number}/labels`,
        '-f',
        `labels[]=${LABEL}`,
      ],
      { stdio: ['ignore', 'ignore', 'inherit'] },
    );
    console.log(`#${number}: labelled ${LABEL}`);
  }
}
