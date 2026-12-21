/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */

import { readdirSync } from 'node:fs';
import { join } from 'node:path';

// The experimental declarations of the published TypeScript packages, read
// from their sources as docs-reference-kotlin.mjs reads the Kotlin ones
// (D486 ②): a declaration whose TSDoc carries `@experimental`. Kotlin marks
// the dataset queries, the aggregation queries and their expressions, and the
// query schema types `@ExperimentalWowApi`; the TypeScript declarations of the
// same name carry `@experimental` (`unmarkedCounterparts`), and any exported
// declaration or member that depends on an imported `@experimental` symbol
// from another package carries `@experimental` too
// (`unmarkedExperimentalDependencies`). The compatibility page lists them
// between `<!-- experimental:begin -->` and `<!-- experimental:end -->`.

/** The packages whose sources are read, each with its source directory and API reports. */
export const TYPESCRIPT_PACKAGES = [
  { name: '@ahoo-wang/wow-client', dir: 'typescript/wow-client' },
  { name: '@ahoo-wang/wow-react', dir: 'typescript/wow-react' },
  { name: '@ahoo-wang/wow-view-store', dir: 'typescript/wow-view-store' },
  { name: '@ahoo-wang/wow-view-engine', dir: 'typescript/wow-view-engine' },
  { name: '@ahoo-wang/wow-ai-tools', dir: 'typescript/wow-ai-tools' },
];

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
  /^export\s+(?:declare\s+)?(?:abstract\s+)?(interface|type|const|let|function|class|enum|namespace)\s+([A-Za-z_$][\w$]*)/;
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

/** The names an entry's API report exports: `export interface X`, `export const y`. */
const reportedNames = report =>
  new Set(
    [
      ...report.matchAll(
        /^export (?:declare )?(?:abstract )?(?:interface|type|const|let|function|class|enum|namespace) ([A-Za-z_$][\w$]*)/gm,
      ),
    ].map(match => match[1]),
  );

const packageApiReports = (root, read, pkg, dir) =>
  readdirSync(join(root, dir, 'test/api'))
    .filter(file => file.endsWith('.api.md'))
    .sort((a, b) => {
      if (a === 'root.api.md') return -1;
      if (b === 'root.api.md') return 1;
      const aStem = a.slice(0, -'.api.md'.length);
      const bStem = b.slice(0, -'.api.md'.length);
      if (bStem.startsWith(`${aStem}-`)) return -1;
      if (aStem.startsWith(`${bStem}-`)) return 1;
      return a.localeCompare(b, 'en');
    })
    .map(file => {
      const report = file.slice(0, -'.api.md'.length);
      const text = read(`${dir}/test/api/${file}`);
      return {
        entry: report === 'root' ? pkg : `${pkg}/${report}`,
        text,
        names: reportedNames(text),
      };
    });

/**
 * The declarations of each package in `packages`, `{ name, kind, marked,
 * entry }`, with the entry that exports each (`@ahoo-wang/wow-client/dsl`),
 * read from the entry's API report (`test/api/<entry>.api.md`, `root` the
 * package itself). A declaration no entry exports is left out: an internal
 * one, which no host imports.
 */
export function typescriptPackageDeclarations(
  root,
  read,
  packages = TYPESCRIPT_PACKAGES,
) {
  return packages.flatMap(({ name: pkg, dir }) => {
    const reports = packageApiReports(root, read, pkg, dir);
    const declarations = new Map();
    for (const file of sourceFiles(root, `${dir}/src`))
      for (const declaration of typescriptDeclarations(read(file))) {
        const owner = declaration.name.split('.')[0];
        const entry = reports.find(({ names }) => names.has(owner))?.entry;
        if (!entry) continue;
        const key = `${entry} ${declaration.name}`;
        const known = declarations.get(key);
        if (known) known.marked ||= declaration.marked;
        else declarations.set(key, { ...declaration, entry });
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
const REPORT_MEMBER =
  /^ {4}(?:(?:public|static|readonly|async|abstract|declare|get|set)\s+)*([A-Za-z_$][\w$]*)\??\s*([<(:])/;
const REPORT_NON_EXPORT =
  /^(?:declare\s+)?(?:abstract\s+)?(?:interface|type|const|let|function|class|enum|namespace)\s/;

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

function referencedExperimental(text, importedExperimental) {
  const clean = stripNonReferences(text);
  const refs = [];
  for (const [local, source] of importedExperimental) {
    const pattern = new RegExp(`(?<![.\\w$])${local}(?![\\w$])`);
    if (pattern.test(clean)) refs.push(source);
  }
  return refs.sort();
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

/**
 * Unmarked exported declarations (or members of exported interfaces/classes)
 * in one API `report` for `entry` whose signature references an `@experimental`
 * declaration imported from another entry in `markedByEntry`.
 */
export function unmarkedReportDependencies(report, entry, markedByEntry) {
  const match = REPORT_CODE.exec(report);
  if (!match) return [];
  const code = match[1];
  const importedExperimental = new Map();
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
        importedExperimental.set(local, `${imp[2]} ${imported}`);
    }
  }
  if (importedExperimental.size === 0) return [];
  const localMarked = markedByEntry.get(entry) ?? new Set();
  const lines = code.split('\n');
  const found = new Map();
  for (let i = 0; i < lines.length; i++) {
    const top = TOP_LEVEL.exec(lines[i]);
    if (!top) continue;
    const [, kind, name] = top;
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
    if (localMarked.has(name)) continue;
    if ((kind === 'interface' || kind === 'class') && block[0].includes('{')) {
      const header = block[0].slice(0, block[0].indexOf('{'));
      recordDependent(
        found,
        name,
        entry,
        referencedExperimental(header, importedExperimental),
      );
      for (let k = 1; k < block.length; k++) {
        const member = REPORT_MEMBER.exec(block[k]);
        if (!member) continue;
        const memberName = member[1];
        const memberLines = [block[k]];
        let p = k + 1;
        while (
          p < block.length &&
          block[p] !== '}' &&
          !/^ {4}(?:\/\/|[A-Za-z_$])/.test(block[p])
        ) {
          memberLines.push(block[p]);
          p++;
        }
        k = p - 1;
        const fullName =
          memberName === 'constructor' ? name : `${name}.${memberName}`;
        if (localMarked.has(fullName)) continue;
        const signature = memberLines
          .join('\n')
          .slice(memberLines[0].indexOf(memberName) + memberName.length);
        recordDependent(
          found,
          fullName,
          entry,
          referencedExperimental(signature, importedExperimental),
        );
      }
    } else {
      const body = block.join('\n').slice(top[0].length);
      recordDependent(
        found,
        name,
        entry,
        referencedExperimental(body, importedExperimental),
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
 * references an `@experimental` declaration imported from another entry.
 */
export function unmarkedExperimentalDependencies(
  root,
  read,
  declarations,
  packages = TYPESCRIPT_PACKAGES,
) {
  const markedByEntry = new Map();
  for (const { entry, name, marked } of declarations) {
    if (!marked) continue;
    let names = markedByEntry.get(entry);
    if (!names) {
      names = new Set();
      markedByEntry.set(entry, names);
    }
    names.add(name);
  }
  return packages
    .flatMap(({ name: pkg, dir }) => {
      const reports = packageApiReports(root, read, pkg, dir);
      const entrySet = new Set(reports.map(report => report.entry));
      return reports.flatMap(({ entry, text }) => {
        const sub = entry.startsWith(`${pkg}/`)
          ? entry.slice(pkg.length + 1)
          : '';
        const dash = sub.indexOf('-');
        const parentEntry =
          dash > 0 ? `${pkg}/${sub.slice(0, dash)}` : undefined;
        const effectiveEntry =
          parentEntry && entrySet.has(parentEntry) ? parentEntry : entry;
        return unmarkedReportDependencies(text, effectiveEntry, markedByEntry);
      });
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
