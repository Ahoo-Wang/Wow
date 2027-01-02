/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { execFileSync, spawnSync } from 'node:child_process';
import { readFileSync, statSync } from 'node:fs';
import { basename, dirname, extname, join, posix } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

// Holds the tracked files to the canonical locations of the documentation
// governance page (documentation/docs/en/contribute/documentation.md):
// nothing under the retired document/ and docs/superpowers/ trees, Markdown
// only where its reader looks for it, PlantUML only under documentation/diagrams/,
// and no rendered SVG beside the diagram source it was generated from.
// The rule files and the design pages name and link to nothing that is gone.

const ROOT = fileURLToPath(new URL('../..', import.meta.url));
const GOVERNANCE = 'documentation/docs/en/contribute/documentation.md';
const DESIGNS = 'documentation/designs/';

const RULE_FILE = /(?:^|\/)(?:AGENTS|CONTRIBUTING|RELEASING|RULES)\.md$/;
// The pages of documentation/designs/, as its README.md lists them.
const DESIGN_PAGE =
  /^documentation\/designs\/(?:README|constitution|principles|exceptions|\d\d-[^/]+)\.md$/;

/** Trees that must hold no tracked file at all. */
export const RETIRED = ['document/', 'docs/superpowers/'];

/** Where Markdown may live, one entry per row of the governance page. */
export const MARKDOWN_LOCATIONS = [
  // Project introduction, repository policy and working rules.
  /^(?:CONTRIBUTING|SECURITY|CODE_OF_CONDUCT|\.github\/RULES)\.md$/,
  /(?:^|\/)(?:AGENTS|CLAUDE)\.md$/,
  // Project introduction and module or package usage.
  /(?:^|\/)README(?:\.zh-CN)?\.md$/,
  // The documentation site and the design spanning JVM modules.
  /^documentation\/docs\//,
  DESIGN_PAGE,
  // The design of one TypeScript package or application.
  /^typescript\/[^/]+\/docs\/design\//,
  // Storybook's scenario catalog, which the stories cite by section.
  /^typescript\/storybook\/docs\/scenarios\.md$/,
  // The eShop's developer-experience gaps, to close before M7.
  /^examples\/eshop\/DX-GAPS\.md$/,
  // The release runbooks and the older TypeScript list of open work.
  /^(?:typescript\/)?RELEASING\.md$/,
  /^typescript\/(?:TODO|RELEASE_NOTES_TEMPLATE)\.md$/,
  // A minor release's notes draft, deleted once the release is published.
  /^typescript\/release-notes\/v[^/]+\.md$/,
  // Reproducible performance evidence.
  /^test\/benchmarks\//,
  // Agent capabilities: for users of Wow, and for work in this repository,
  // vendored ones included. `.claude/skills/` holds only links to the latter: a
  // Skill kept there would be read by one tool alone.
  /^skills\//,
  /^\.agents\/skills\//,
  // Generated API reports and third-party notices beside a package.
  /^typescript\/[^/]+\/test\/api\/[^/]+\.api\.md$/,
  /^typescript\/[^/]+\/THIRD_PARTY_NOTICES\.md$/,
  // GitHub issue and pull request templates.
  /^\.github\/(?:ISSUE_TEMPLATE\/[^/]+|PULL_REQUEST_TEMPLATE(?:\/[^/]+)?)\.md$/,
  // Release notes templates the release workflow fills (package-deploy.yml).
  /^\.github\/release-notes\/[^/]+\.md$/,
];

const PLANTUML = new Set(['.puml', '.plantuml', '.pu', '.iuml']);
const DIAGRAM_SOURCE = new Set([...PLANTUML, '.mmd']);
const PLANTUML_HOME = 'documentation/diagrams/';

const stem = path => `${dirname(path)}/${basename(path, extname(path))}`;

/** Every layout violation among the given repository-relative paths. */
export function layoutProblems(paths) {
  const problems = [];
  const sources = new Set(
    paths
      .filter(path => DIAGRAM_SOURCE.has(extname(path).toLowerCase()))
      .map(stem),
  );
  for (const path of paths) {
    const extension = extname(path).toLowerCase();
    const retired = RETIRED.find(tree => path.startsWith(tree));
    if (retired) {
      problems.push(`${path}: ${retired} is retired; track nothing under it`);
      continue;
    }
    if (
      extension === '.md' &&
      !MARKDOWN_LOCATIONS.some(location => location.test(path))
    )
      problems.push(
        `${path}: Markdown outside the canonical locations of ${GOVERNANCE}`,
      );
    if (PLANTUML.has(extension) && !path.startsWith(PLANTUML_HOME))
      problems.push(
        `${path}: PlantUML belongs under ${PLANTUML_HOME}, and only for diagrams Mermaid cannot express`,
      );
    if (extension === '.svg' && sources.has(stem(path)))
      problems.push(
        `${path}: rendered beside its diagram source; commit only the source`,
      );
  }
  return problems;
}

/** The tracked files of the repository at `root`. */
export function trackedFiles(root = ROOT) {
  return execFileSync('git', ['ls-files', '-z'], {
    cwd: root,
    encoding: 'utf8',
  })
    .split('\0')
    .filter(Boolean);
}

/** A Markdown text without its fenced blocks and HTML comments; its lines keep their numbers. */
const prose = text =>
  text.replace(/^ *(`{3,}|~{3,}).*?^ *\1 *$|<!--.*?-->/gms, quoted =>
    quoted.replace(/[^\n]/g, ''),
  );

/** The anchors GitHub gives the headings of a Markdown text. */
function anchorsOf(text) {
  const slugs = [];
  return [...prose(text).matchAll(/^#{1,6} +(.+)$/gm)].map(([, heading]) => {
    const slug = heading
      .replace(/\]\([^)]*\)/g, '')
      .trim()
      .toLowerCase()
      .replace(/[^\p{L}\p{M}\p{N}\p{Pc}\- ]/gu, '')
      .replaceAll(' ', '-');
    const before = slugs.filter(other => other === slug).length;
    slugs.push(slug);
    return before === 0 ? slug : `${slug}-${before}`;
  });
}

const LINK =
  /\]\(<?([^\s)>]+)|^ *\[[^\]]+\]: +<?([^\s>]+)|(?:href|src)="([^"]+)"/g;

/** Whether the target of a link in `file` is another site, or a path or a heading that is there. */
function leadsSomewhere(target, file, tree, read) {
  if (/^(?:[a-z]+:|\/\/)/i.test(target)) return true;
  const [path, anchor] = target.split('#');
  const to = path
    ? posix
        .join(path.startsWith('/') ? '.' : dirname(file), path)
        .replace(/\?.*|\/$/, '')
    : file;
  if (!tree.includes(`\n/${to}/`) && !tree.includes(`\n/${to}\n`)) return false;
  if (!anchor || !to.endsWith('.md')) return true;
  // A browser copies an anchor with its Chinese percent-encoded.
  return anchorsOf(read(to)).some(id =>
    [id, encodeURIComponent(id)].includes(anchor),
  );
}

// In backticks: a page, a script, a workflow or a test, `:module Test` too.
const NAME =
  /`(?::[\w-]+ )?([\w./-]+\.(?:md|sh|mjs|yml|test\.tsx?)|[A-Z]\w*(?:Tests?|Spec|Cases|Tck|Check))`/g;
const NOT_TAKEN = /^ *- (?:没取|Not taken)/m;

/** What the rule files and the design pages link to or name, and the design pages that sources name, that is gone. */
function pageProblems(files, tree, read, grep) {
  const problems = [];
  const names = [];
  for (const file of files) {
    const design = DESIGN_PAGE.test(file);
    if (!design && !RULE_FILE.test(file)) continue;
    for (const [index, line] of prose(read(file)).split('\n').entries()) {
      const at = `${file}:${index + 1}`;
      const links = line.replace(/(`+).+?\1/g, '').matchAll(LINK);
      for (const [, ...targets] of links) {
        const target = targets.find(Boolean);
        if (!leadsSomewhere(target, file, tree, read))
          problems.push(`${at}: the link ${target} leads nowhere`);
      }
      // A package's own rules also name what it builds.
      if (NOT_TAKEN.test(line) || file.startsWith('typescript/')) continue;
      for (const [, name] of line.matchAll(NAME))
        // A design page may tell what became of another page.
        if (!design || !name.endsWith('.md')) names.push([at, name]);
    }
  }
  const page = '([0-9]{4}-[0-9]{2}-)?[0-9]{2}-[a-z0-9-]+\\.md';
  for (const found of grep('-nowE', page, '--', ':!*.md', ':!*.test.mjs')) {
    const colon = found.lastIndexOf(':');
    names.push([found.slice(0, colon), found.slice(colon + 1)]);
  }
  for (const [at, name] of names)
    if (
      !tree.includes(`/${name}\n`) &&
      !tree.includes(`/${name}.kt\n`) &&
      !grep(
        '-lwE',
        `(class|object|interface|type) ${name}`,
        '--',
        '*.kt',
        '*.ts',
      ).length
    )
      problems.push(`${at}: ${name} is gone; name what says or holds this now`);
  return problems;
}

/** The directories and design pages "Read this first" of the root AGENTS.md names that are not there. */
function readFirstProblems(tree, agents) {
  const section = /^## Read this first\n.*?(?=^## )/ms.exec(agents)?.[0];
  if (!section) return ['AGENTS.md: has no section "Read this first"'];
  const problems = [];
  for (const [, changed, read] of section.matchAll(/^\|(.+)\|(.+)\|$/gm)) {
    for (const [, path] of changed.matchAll(/`([^`]+)`/g))
      if (!tree.includes(`/${path}/`) && !tree.includes(`/${path}\n`))
        problems.push(`has a row for ${path}, which does not exist`);
    for (const [page] of read.replace(/`[^`]+`/g, '').matchAll(/\b\d\d\b/g)) {
      const written = tree.includes(`\n/${DESIGNS}${page}-`);
      if (written === section.includes(`${page}†`))
        problems.push(
          written
            ? `marks page ${page} as not written, and it is; take the † off`
            : `sends to page ${page}, and ${DESIGNS} has none`,
        );
    }
  }
  return problems.map(problem => `AGENTS.md: "Read this first" ${problem}`);
}

/** The decision records of a design page, sections that say what was not taken, over their 1,000 bytes. */
const recordProblems = (file, text) =>
  text
    .split(/^(?=#{1,3} )/m)
    .filter(part => part.startsWith('### ') && NOT_TAKEN.test(part))
    .filter(part => Buffer.byteLength(part.trim()) > 1000)
    .map(
      part =>
        `${file}: "${part.split('\n')[0]}" has more than 1,000 bytes; keep the reason and what was not taken`,
    );

/** KiB a rule file or a design page may have; the first that matches counts. */
const SIZE_LIMITS = [
  // What is longer goes unread: one tool stops at 32 KiB from the root down to
  // where it works (16 + 8 + 8), another at 24,000 bytes of a file.
  [16, /^(AGENTS|CONTRIBUTING|(typescript\/)?RELEASING)\.md$/],
  [16, /^test\/benchmarks\/README\.md$/],
  [8, /\/AGENTS\.md$|^\.github\/RULES\.md$/],
  // The table in documentation/designs/README.md.
  [6, /^documentation\/designs\/constitution\.md$/],
  [4, /^documentation\/designs\/exceptions\.md$/],
  [26, /^documentation\/designs\/principles\.md$/],
  [20, /^documentation\/designs\/00-[^/]+\.md$/],
  [15, /^documentation\/designs\/\d\d-[^/]+\.md$/],
];

/** The bytes `path` may have; undefined when it has no limit. */
export function limitOf(path) {
  const limit = SIZE_LIMITS.find(([, pattern]) => pattern.test(path));
  return limit && limit[0] * 1024;
}

/** Rule files and design pages whose byte size exceeds their limit. */
function sizeProblems(files, root) {
  const problems = [];
  for (const file of files) {
    const limit = limitOf(file);
    if (limit === undefined) continue;
    const size = statSync(join(root, file)).size;
    if (size > limit)
      problems.push(
        `${file}: ${size} bytes exceeds its ${limit}-byte limit; take out what a check already holds or another page already says`,
      );
  }
  return problems;
}

/** Every problem of the repository at `root`. */
export function repositoryProblems(root = ROOT) {
  const files = trackedFiles(root);
  // A search in this answers for a path, the end of one and a directory.
  const tree = `\n/${files.join('\n/')}\n`;
  const read = file => readFileSync(join(root, file), 'utf8');
  const grep = (...args) => {
    const { status, stdout, stderr } = spawnSync(
      'git',
      ['grep', '-I', '--no-color', ...args],
      {
        cwd: root,
        encoding: 'utf8',
      },
    );
    // 1 says that nothing matches.
    if (status !== 0 && status !== 1) throw new Error(stderr);
    return stdout.split('\n').filter(Boolean);
  };
  return [
    ...layoutProblems(files),
    ...pageProblems(files, tree, read, grep),
    ...readFirstProblems(tree, read('AGENTS.md')),
    ...sizeProblems(files, root),
    ...files
      .filter(file => DESIGN_PAGE.test(file))
      .flatMap(file => recordProblems(file, read(file))),
  ];
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const problems = repositoryProblems();
  for (const problem of problems) console.error(problem);
  if (problems.length > 0) process.exit(1);
  console.log('Documentation layout follows the governance page');
}
