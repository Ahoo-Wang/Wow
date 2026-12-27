/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { existsSync, readdirSync } from 'node:fs';
import { join } from 'node:path';

// The experimental declarations of the published TypeScript packages, read
// from their sources as docs-reference-kotlin.mjs reads the Kotlin ones
// (D486 ②, D658 ⑤): a declaration whose TSDoc carries `@experimental`.
// Each entry's public names come from `test/surface/*.txt`. Every public name
// must be either `@experimental` or listed in `typescript-frozen-api.json`,
// by its package, but for the package's `experimentalEntries`, or by its name
// (`unclassifiedExports`), and no frozen declaration or member may reference
// an `@experimental` declaration — across entries or within its own entry
// (`unmarkedExperimentalDependencies`). The compatibility page lists all
// `@experimental` declarations between `<!-- experimental:begin -->` and
// `<!-- experimental:end -->`.

/** The published TypeScript packages checked for API level classification. */
export const TYPESCRIPT_PACKAGES = [
  { name: '@ahoo-wang/wow-client', dir: 'typescript/wow-client' },
  { name: '@ahoo-wang/wow-generator', dir: 'typescript/wow-generator' },
  { name: '@ahoo-wang/wow-react', dir: 'typescript/wow-react' },
  { name: '@ahoo-wang/wow-view-store', dir: 'typescript/wow-view-store' },
  { name: '@ahoo-wang/wow-view-engine', dir: 'typescript/wow-view-engine' },
  { name: '@ahoo-wang/wow-ai-tools', dir: 'typescript/wow-ai-tools' },
];

/** Checked-in list of frozen TypeScript packages and per-entry symbol names. */
export const FROZEN_API_PATH = '.github/scripts/typescript-frozen-api.json';

/**
 * A module's object of builders that an entry spreads into a public one, by
 * the name its members are reached under: `filter.expression` is written in
 * `expressionFilters`.
 */
export const BUILDER_OWNERS = { expressionFilters: 'filter' };

/** The Kotlin modules whose experimental declarations the TypeScript packages mirror: the query language, schema and read API. */
export const MIRRORED_MODULES = ['wow-api', 'wow-query-api', 'wow-query'];

export const BEGIN = '<!-- experimental:begin -->';
export const END = '<!-- experimental:end -->';

const TOP_LEVEL =
  /^export\s+(?:declare\s+)?(?:abstract\s+)?(?:async\s+)?(interface|type|const|let|function|class|enum|namespace)\s+([A-Za-z_$][\w$]*)/;
const MEMBER =
  /^ {2}(?:(?:public|static|readonly|async|abstract|declare|get|set)\s+)*([A-Za-z_$][\w$]*)\??\s*([<(:=,])/;
const OWNERS = new Set(['interface', 'class', 'enum', 'const']);

/**
 * The declarations of a TypeScript `source`, top-level exports and the
 * members of an exported interface, class, enum or object, each with whether
 * its TSDoc carries `@experimental`: `{ name, kind, marked }`, a member named
 * `Owner.member` (an owner of `BUILDER_OWNERS` by its public name), an
 * overload once.
 */
export function typescriptDeclarations(source, builders = BUILDER_OWNERS) {
  const found = new Map();
  let doc;
  let marked = false;
  let owner;
  let header;
  for (const line of source.split('\n')) {
    if (doc !== undefined) {
      doc += `\n${line}`;
      if (line.includes('*/')) {
        marked = /(?:^|\s)@experimental\b/m.test(doc);
        doc = undefined;
      }
      continue;
    }
    if (/^\s*\/\*\*/.test(line)) {
      if (line.includes('*/', line.indexOf('/**') + 3))
        marked = /(?:^|\s)@experimental\b/.test(line);
      else doc = line;
      continue;
    }
    if (!line.trim() || /^\s*(?:\/\/|\*|@)/.test(line)) continue;
    const top = TOP_LEVEL.exec(line);
    if (top) {
      const [, kind, name] = top;
      add(found, name, kind, marked);
      owner = undefined;
      header = OWNERS.has(kind) ? { name, kind } : undefined;
      if (header && /[{]\s*$/.test(line)) [owner, header] = [header, undefined];
    } else if (/^\S/.test(line)) {
      // The end of a body, or of a header written over several lines.
      if (header && /[{]\s*$/.test(line)) [owner, header] = [header, undefined];
      else if (/^[}\])]/.test(line)) owner = header = undefined;
    } else if (owner) {
      const member = MEMBER.exec(line);
      if (member) {
        const [, name, next] = member;
        const kind =
          owner.kind === 'enum'
            ? 'enum member'
            : next === '(' || next === '<'
              ? 'method'
              : 'property';
        add(
          found,
          `${builders[owner.name] ?? owner.name}.${name}`,
          kind,
          marked,
        );
      }
    }
    marked = false;
  }
  return [...found.values()];
}

function add(found, name, kind, marked) {
  const known = found.get(name);
  if (known) known.marked ||= marked;
  else found.set(name, { name, kind, marked });
}

const sourceFiles = (root, dir) => {
  try {
    return readdirSync(join(root, dir), { recursive: true })
      .map(file => String(file).split('\\').join('/'))
      .filter(file => /\.tsx?$/.test(file) && !file.endsWith('.d.ts'))
      .map(file => `${dir}/${file}`)
      .sort();
  } catch {
    return [];
  }
};

const SURFACE_ENTRY_HEADER = /^#\s+(@ahoo-wang\/[^\s—]+)/;
const SURFACE_DECLARATION = /^(?:type|value)\s+([A-Za-z_$][\w$]*)$/;

/** Parses exported symbol names from one `test/surface/<entry>.txt` file. */
export function parseSurfaceNames(text) {
  const names = new Set();
  for (const raw of text.split('\n')) {
    const line = raw.trim();
    const match = SURFACE_DECLARATION.exec(line);
    if (match) names.add(match[1]);
  }
  return names;
}

const compareEntryStem = (a, b) => {
  if (a === 'root') return -1;
  if (b === 'root') return 1;
  if (b.startsWith(`${a}-`)) return -1;
  if (a.startsWith(`${b}-`)) return 1;
  return a.localeCompare(b, 'en');
};

/**
 * Code entries of one package read from `test/surface/*.txt` (skipping
 * a surface that names no code, such as `bin.txt`).
 */
export function packageSurfaceEntries(root, read, pkg, dir) {
  const surfaceDir = join(root, dir, 'test/surface');
  if (!existsSync(surfaceDir)) return [];
  return readdirSync(surfaceDir)
    .filter(file => file.endsWith('.txt'))
    .map(file => file.slice(0, -'.txt'.length))
    .sort(compareEntryStem)
    .flatMap(stem => {
      const text = read(`${dir}/test/surface/${stem}.txt`);
      const names = parseSurfaceNames(text);
      if (names.size === 0) return [];
      const firstLine = text.split('\n')[0] ?? '';
      const header = SURFACE_ENTRY_HEADER.exec(firstLine);
      const entry = header
        ? header[1]
        : stem === 'root'
          ? pkg
          : `${pkg}/${stem}`;
      return [{ stem, entry, names }];
    });
}

const packageApiReports = (root, read, pkg, dir, surfaceByStem) => {
  const apiDir = join(root, dir, 'test/api');
  if (!existsSync(apiDir)) return [];
  return readdirSync(apiDir)
    .filter(file => file.endsWith('.api.md'))
    .map(file => file.slice(0, -'.api.md'.length))
    .sort(compareEntryStem)
    .map(stem => {
      const text = read(`${dir}/test/api/${stem}.api.md`);
      const surface = surfaceByStem.get(stem);
      const entry =
        surface?.entry ?? (stem === 'root' ? pkg : `${pkg}/${stem}`);
      return { stem, entry, text };
    });
};

/**
 * The declarations of each package in `packages`, `{ name, kind, marked,
 * entry, entries }`, read from `src/` and matched against each entry's
 * `test/surface/*.txt`. `entry` is the primary entry that owns the symbol on
 * the compatibility page; `entries` lists every entry of the package that
 * exports it. A declaration no entry exports is left out.
 */
export function typescriptPackageDeclarations(
  root,
  read,
  packages = TYPESCRIPT_PACKAGES,
) {
  return packages.flatMap(({ name: pkg, dir }) => {
    const surfaces = packageSurfaceEntries(root, read, pkg, dir);
    const declarations = new Map();
    for (const file of sourceFiles(root, `${dir}/src`))
      for (const declaration of typescriptDeclarations(read(file))) {
        const owner = declaration.name.split('.')[0];
        const matching = surfaces
          .filter(({ names }) => names.has(owner))
          .map(({ entry }) => entry);
        if (matching.length === 0) continue;
        const primary = matching[0];
        const key = `${primary} ${declaration.name}`;
        const known = declarations.get(key);
        if (known) known.marked ||= declaration.marked;
        else
          declarations.set(key, {
            ...declaration,
            entry: primary,
            entries: matching,
          });
      }
    return [...declarations.values()];
  });
}

/** The experimental declarations of `declarations`, by entry, then name. */
export function experimentalOf(declarations) {
  return declarations
    .filter(declaration => declaration.marked)
    .sort(
      (a, b) =>
        a.entry.localeCompare(b.entry, 'en') ||
        a.name.localeCompare(b.name, 'en'),
    );
}

/**
 * Checks every public surface export of `packages` against `frozen`
 * (`{ packages, experimentalEntries?, entries, pendingEntries? }`). Every
 * entry of a package in `packages` is frozen whole, but those in
 * `experimentalEntries`, which are experimental whole:
 * - fails on any export neither marked `@experimental` nor frozen, and on any
 *   unmarked export of an experimental entry (`reason: 'unclassified'`);
 * - fails on any frozen name that is also marked `@experimental`
 *   (`reason: 'marked-but-frozen'`);
 * - fails on any listed frozen name no longer exported by that entry
 *   (`reason: 'unknown-frozen'`);
 * - fails on any experimental entry no package has, under the name `*`
 *   (`reason: 'unknown-experimental-entry'`).
 */
export function unclassifiedExports(
  root,
  read,
  declarations,
  frozen,
  packages = TYPESCRIPT_PACKAGES,
) {
  const frozenPackages = new Set(frozen.packages ?? []);
  const experimentalEntries = new Set(frozen.experimentalEntries ?? []);
  const pendingEntries = new Set(frozen.pendingEntries ?? []);
  const frozenEntries = frozen.entries ?? {};
  const markedByEntry = markedNamesByEntry(declarations);
  const problems = [];
  const seenEntries = new Set();

  for (const { name: pkg, dir } of packages) {
    const surfaces = packageSurfaceEntries(root, read, pkg, dir);
    for (const { entry, names } of surfaces) {
      seenEntries.add(entry);
      if (pendingEntries.has(entry)) continue;
      const experimental = experimentalEntries.has(entry);
      const entryFrozen = frozenPackages.has(pkg) && !experimental;
      const marked = markedByEntry.get(entry) ?? new Set();
      const listed = new Set(frozenEntries[entry] ?? []);
      for (const name of names) {
        const isMarked = marked.has(name);
        const isFrozen = entryFrozen || listed.has(name);
        if (!isMarked && (experimental || !isFrozen))
          problems.push({ entry, name, reason: 'unclassified' });
        else if (isMarked && isFrozen)
          problems.push({ entry, name, reason: 'marked-but-frozen' });
      }
      for (const name of listed) {
        if (!names.has(name))
          problems.push({ entry, name, reason: 'unknown-frozen' });
      }
    }
  }
  for (const [entry, listed] of Object.entries(frozenEntries)) {
    if (seenEntries.has(entry)) continue;
    for (const name of listed)
      problems.push({ entry, name, reason: 'unknown-frozen' });
  }
  for (const entry of experimentalEntries) {
    if (!seenEntries.has(entry))
      problems.push({ entry, name: '*', reason: 'unknown-experimental-entry' });
  }
  return problems.sort(
    (a, b) =>
      a.entry.localeCompare(b.entry, 'en') ||
      a.name.localeCompare(b.name, 'en'),
  );
}

function markedNamesByEntry(declarations) {
  const markedByEntry = new Map();
  for (const declaration of declarations) {
    if (!declaration.marked) continue;
    const targets = declaration.entries ?? [declaration.entry];
    for (const entry of targets) {
      let names = markedByEntry.get(entry);
      if (!names) {
        names = new Set();
        markedByEntry.set(entry, names);
      }
      names.add(declaration.name);
    }
  }
  return markedByEntry;
}

/**
 * The TypeScript declarations named as an experimental Kotlin declaration of
 * a mirrored module is (`AggregationQuery`, `FilterOperator.EXPRESSION`, the
 * name past the package) that do not carry `@experimental`.
 */
export function unmarkedCounterparts(kotlin, declarations) {
  const experimental = new Set(
    kotlin
      .filter(({ artifact }) => MIRRORED_MODULES.includes(artifact))
      .map(({ name }) => {
        const parts = name.split('.');
        const first = parts.findIndex(part => /^[A-Z]/.test(part));
        return parts.slice(first < 0 ? parts.length - 1 : first).join('.');
      }),
  );
  return declarations.filter(
    ({ name, marked }) => !marked && experimental.has(name),
  );
}

const REPORT_CODE = /```ts\n([\s\S]*?)\n```/;
const REPORT_IMPORT =
  /^import\s+(?:type\s+)?\{([\s\S]*?)\}\s+from\s+'([^']+)';/gm;
const REPORT_EXPORT_ALIAS = /^export\s+\{([\s\S]*?)\}\s*;?\s*$/gm;
const REPORT_MEMBER =
  /^ {4}(?:(?:public|static|readonly|async|abstract|declare|get|set)\s+)*([A-Za-z_$][\w$]*)\??\s*([<(:])/;
const REPORT_NON_EXPORT =
  /^(?:declare\s+)?(?:abstract\s+)?(interface|type|const|let|function|class|enum|namespace)\s+([A-Za-z_$][\w$]*)/;

const stripNonReferences = text =>
  text
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/\/\/[^\n]*/g, ' ')
    .replace(/"(?:\\.|[^"\\])*"/g, ' ')
    .replace(/'(?:\\.|[^'\\])*'/g, ' ')
    .replace(
      /(^|[{;,([])(\s*)(?:(?:readonly|public|static|abstract|declare)\s+|\.\.\.)*[A-Za-z_$][\w$]*\??:/gm,
      '$1$2:',
    );

function referencedExperimental(text, experimentalRefs) {
  const clean = stripNonReferences(text);
  const refs = [];
  for (const [local, sources] of experimentalRefs) {
    const pattern = new RegExp(`(?<![.\\w$])${local}(?![\\w$])`);
    if (pattern.test(clean)) {
      if (typeof sources === 'string') refs.push(sources);
      else refs.push(...sources);
    }
  }
  return [...new Set(refs)].sort();
}

function recordDependent(found, name, entry, references) {
  if (references.length === 0) return;
  const known = found.get(name);
  if (known) {
    for (const ref of references) known.references.add(ref);
  } else {
    found.set(name, { name, entry, references: new Set(references) });
  }
}

function parseReportBlocks(lines) {
  const blocks = [];
  for (let i = 0; i < lines.length; i++) {
    const exported = TOP_LEVEL.exec(lines[i]);
    const local = exported ? null : REPORT_NON_EXPORT.exec(lines[i]);
    if (!exported && !local) continue;
    const isExported = Boolean(exported);
    const match = exported ?? local;
    const [, kind, name] = match;
    const block = [lines[i]];
    let j = i + 1;
    while (j < lines.length) {
      const line = lines[j];
      if (
        line === '' ||
        /^\/\/\s*@public/.test(line) ||
        /^export\s/.test(line) ||
        REPORT_NON_EXPORT.test(line)
      )
        break;
      block.push(line);
      if (line === '}') {
        j++;
        break;
      }
      j++;
    }
    i = j - 1;
    blocks.push({ isExported, kind, name, prefixLen: match[0].length, block });
  }
  return blocks;
}

const isBody = (kind, block) =>
  (kind === 'interface' || kind === 'class') && block[0].includes('{');

/** The line after the member of an interface or class `block` that starts at `start`. */
function memberEnd(block, start) {
  let end = start + 1;
  while (
    end < block.length &&
    block[end] !== '}' &&
    !/^ {4}[^\s})\]|&>.]/.test(block[end])
  )
    end++;
  return end;
}

/** `block` without the members of `owner` that `marked` holds as `owner.member`. */
function withoutMarkedMembers(owner, block, marked) {
  const kept = [block[0]];
  for (let k = 1; k < block.length; k++) {
    const member = REPORT_MEMBER.exec(block[k]);
    const end = member ? memberEnd(block, k) : k + 1;
    if (!member || !marked.has(`${owner}.${member[1]}`))
      kept.push(...block.slice(k, end));
    k = end - 1;
  }
  return kept;
}

/**
 * Unmarked exported declarations (or members of exported interfaces/classes)
 * in one API `report` for `entry` whose signature references an `@experimental`
 * declaration — either imported from another entry or defined in `entry`
 * itself. `siblingMarked` holds the marked names of the package's entries, a
 * member as `Owner.member`, by the entry that marks them.
 */
export function unmarkedReportDependencies(
  report,
  entry,
  markedByEntry,
  siblingMarked,
) {
  const match = REPORT_CODE.exec(report);
  if (!match) return [];
  const code = match[1];
  const experimentalRefs = new Map();
  for (const imp of code.matchAll(REPORT_IMPORT)) {
    const target = markedByEntry.get(imp[2]);
    if (!target) continue;
    for (const part of imp[1].split(',')) {
      const cleaned = part.trim().replace(/^type\s+/, '');
      if (!cleaned) continue;
      const alias = /^([A-Za-z_$][\w$]*)\s+as\s+([A-Za-z_$][\w$]*)$/.exec(
        cleaned,
      );
      const imported = alias ? alias[1] : cleaned;
      const local = alias ? alias[2] : cleaned;
      if (target.has(imported))
        experimentalRefs.set(local, `${imp[2]} ${imported}`);
    }
  }
  const localMarked = markedByEntry.get(entry) ?? new Set();
  const aliasToPublic = new Map();
  for (const exp of code.matchAll(REPORT_EXPORT_ALIAS)) {
    for (const part of exp[1].split(',')) {
      const cleaned = part.trim().replace(/^type\s+/, '');
      const alias = /^([A-Za-z_$][\w$]*)\s+as\s+([A-Za-z_$][\w$]*)$/.exec(
        cleaned,
      );
      if (alias) aliasToPublic.set(alias[1], alias[2]);
    }
  }
  for (const name of localMarked) {
    if (!name.includes('.') && !experimentalRefs.has(name))
      experimentalRefs.set(name, `${entry} ${name}`);
  }
  for (const [localName, publicName] of aliasToPublic) {
    if (localMarked.has(publicName) && !experimentalRefs.has(localName))
      experimentalRefs.set(localName, `${entry} ${publicName}`);
  }

  const blocks = parseReportBlocks(code.split('\n'));
  // API Extractor inlines sibling-entry types of the same package as
  // non-exported declarations; seed them when the sibling entry marks them.
  if (siblingMarked) {
    for (const { isExported, name } of blocks) {
      if (isExported || aliasToPublic.has(name) || experimentalRefs.has(name))
        continue;
      const siblingEntry = siblingMarked.get(name);
      if (siblingEntry && siblingEntry !== entry)
        experimentalRefs.set(name, `${siblingEntry} ${name}`);
    }
  }
  if (experimentalRefs.size === 0) return [];
  // Propagate references through unexported helper declarations in the same
  // report. A member that its sibling entry marks passes none on: whoever
  // names the frozen owner does not promise that member.
  let grew = true;
  while (grew) {
    grew = false;
    for (const { isExported, kind, name, prefixLen, block } of blocks) {
      if (isExported || aliasToPublic.has(name) || experimentalRefs.has(name))
        continue;
      const lines =
        siblingMarked && isBody(kind, block)
          ? withoutMarkedMembers(name, block, siblingMarked)
          : block;
      const body = lines.join('\n').slice(prefixLen);
      const refs = referencedExperimental(body, experimentalRefs);
      if (refs.length > 0) {
        experimentalRefs.set(name, refs);
        grew = true;
      }
    }
  }

  const found = new Map();
  for (const { isExported, kind, name: rawName, prefixLen, block } of blocks) {
    const publicName = isExported ? rawName : aliasToPublic.get(rawName);
    if (!publicName) continue;
    if (localMarked.has(publicName)) continue;
    if (isBody(kind, block)) {
      const header = block[0].slice(0, block[0].indexOf('{'));
      recordDependent(
        found,
        publicName,
        entry,
        referencedExperimental(header, experimentalRefs),
      );
      for (let k = 1; k < block.length; k++) {
        const member = REPORT_MEMBER.exec(block[k]);
        if (!member) {
          const line = block[k];
          if (line !== '}' && !/^\s*\/\//.test(line)) {
            recordDependent(
              found,
              publicName,
              entry,
              referencedExperimental(line, experimentalRefs),
            );
          }
          continue;
        }
        const memberName = member[1];
        const end = memberEnd(block, k);
        const memberLines = block.slice(k, end);
        k = end - 1;
        const fullName =
          memberName === 'constructor'
            ? publicName
            : `${publicName}.${memberName}`;
        if (localMarked.has(fullName)) continue;
        const signature = memberLines
          .join('\n')
          .slice(memberLines[0].indexOf(memberName) + memberName.length);
        recordDependent(
          found,
          fullName,
          entry,
          referencedExperimental(signature, experimentalRefs),
        );
      }
    } else {
      const body = block.join('\n').slice(prefixLen);
      recordDependent(
        found,
        publicName,
        entry,
        referencedExperimental(body, experimentalRefs),
      );
    }
  }
  return [...found.values()]
    .map(({ name, entry: itemEntry, references }) => ({
      name,
      entry: itemEntry,
      references: [...references].sort(),
    }))
    .sort((a, b) => a.name.localeCompare(b.name, 'en'));
}

/**
 * Exported declarations (or members of exported interfaces/classes) in
 * `packages` that are not `@experimental` even though their public API report
 * references an `@experimental` declaration (cross-entry or same-entry).
 */
export function unmarkedExperimentalDependencies(
  root,
  read,
  declarations,
  packages = TYPESCRIPT_PACKAGES,
) {
  const markedByEntry = markedNamesByEntry(declarations);
  const markedByPackage = new Map();
  for (const [entry, names] of markedByEntry) {
    const pkg = packages.find(
      ({ name }) => entry === name || entry.startsWith(`${name}/`),
    )?.name;
    if (!pkg) continue;
    let map = markedByPackage.get(pkg);
    if (!map) {
      map = new Map();
      markedByPackage.set(pkg, map);
    }
    for (const name of names) {
      if (!map.has(name)) map.set(name, entry);
    }
  }
  return packages
    .flatMap(({ name: pkg, dir }) => {
      const surfaces = packageSurfaceEntries(root, read, pkg, dir);
      const surfaceByStem = new Map(
        surfaces.map(surface => [surface.stem, surface]),
      );
      const reports = packageApiReports(root, read, pkg, dir, surfaceByStem);
      const siblingMarked = markedByPackage.get(pkg);
      return reports.flatMap(({ entry, text }) =>
        unmarkedReportDependencies(text, entry, markedByEntry, siblingMarked),
      );
    })
    .sort(
      (a, b) =>
        a.entry.localeCompare(b.entry, 'en') ||
        a.name.localeCompare(b.name, 'en'),
    );
}

const WORDS = {
  en: {
    generated:
      "<!-- Generated by .github/scripts/docs-reference.mjs from the packages' sources; regenerate with `pnpm docs:reference`. Do not edit. -->",
    head: '| Declaration | Kind | Entry |',
    none: 'No declaration is experimental.',
  },
  zh: {
    generated:
      '<!-- 由 .github/scripts/docs-reference.mjs 依据各包的源码生成；用 `pnpm docs:reference` 重新生成。请勿手改。 -->',
    head: '| 声明 | 种类 | 入口 |',
    none: '没有实验性的声明。',
  },
};

/** The block of the compatibility page that lists `experimental`, between its markers. */
export function experimentalBlock(locale, experimental) {
  const words = WORDS[locale];
  return [
    BEGIN,
    words.generated,
    '',
    ...(experimental.length
      ? [
          words.head,
          '| --- | --- | --- |',
          ...experimental.map(
            ({ name, kind, entry }) =>
              `| \`${name}\` | ${kind} | \`${entry}\` |`,
          ),
        ]
      : [words.none]),
    '',
    END,
  ].join('\n');
}

/** `text`, the compatibility page at `path`, with its block written from `experimental`. */
export function withExperimental(text, locale, experimental, path) {
  const start = text.indexOf(BEGIN);
  const end = text.indexOf(END, start);
  if (start < 0 || end < 0)
    throw new Error(`${path} must hold ${BEGIN} and then ${END}`);
  return (
    text.slice(0, start) +
    experimentalBlock(locale, experimental) +
    text.slice(end + END.length)
  );
}
