/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { existsSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { trackedFiles } from './docs-layout.mjs';

// Holds the code samples of the documentation to the sources they show, so a
// sample compiles and its tests pass, or this check fails. A fenced block that
// follows a sample comment, with only blank lines between them,
//
//   <!-- sample: examples/quickstart/src/main/kotlin/.../Account.kt -->
//   <!-- sample: examples/eshop/ordering/ordering-domain/src/.../Order.kt#decide -->
//
// is that file of the repository (without its license header), or the region
// of that name in it: the lines between `// region <name>` (or `# region`,
// `<!-- region -->`) and the next `endregion`, without their common
// indentation. Region markers never show in a sample. The modules that own the
// sources compile and test them.
//
// A Kotlin or Java block that holds a whole file (a `package` or an `import`
// line) must be a sample. One that only illustrates says so with
// `<!-- sample: fragment -->`, which this check does not compare. A block
// that shows 9.x code, as a migration does, says `<!-- sample: 9.x -->`.
//
// A Kotlin or Java block that is no sample (a fragment, or a snippet) imports
// from Wow only what its published modules declare: each `import me.ahoo.wow.…`
// names a class, a top-level function or property, or a package of an ABI
// dump (`<module>/api/*.api`), so `@InternalWowApi` declarations and names that
// are gone fail. A sample's imports are its source's, which compiles.
//
// Read: the site's pages, the root READMEs, and the Skills (not their evals).
//
// The Skills' artifact names are held too: see `artifactProblems` below.

const ROOT = fileURLToPath(new URL('../..', import.meta.url));

/** The tracked Markdown whose samples this check holds. */
export const isSampled = path =>
  path.endsWith('.md') &&
  (path.startsWith('documentation/docs/') ||
    /^README(?:\.zh-CN)?\.md$/.test(path) ||
    (path.startsWith('skills/') && !/\/evals\//.test(path)));

const SAMPLE = /^<!-- sample: (\S+) -->[ \t]*$/;
const FENCE = /^(`{3,})([\w-]*)/;
const WHOLE_FILE = new Set(['kotlin', 'kt', 'java']);
const MARKER = /^\s*(?:\/\/|#|<!--)\s*(end)?region\b\s*([\w.-]*)/;
const SQL_SECTION = /^-- == ([\w.-]+) ==[ \t]*$/;
const LICENSE_HEADER = /^\/\*[\s\S]*?\*\/\n+/;

const PROTOCOL_PAGES = [
  'documentation/docs/en/reference/protocols.md',
  'documentation/docs/zh/reference/protocols.md',
];
const PROTOCOL_SAMPLES_DIR = 'core/runtime/src/test/resources/protocols';
export const REQUIRED_STORED_LOG_SAMPLES = [
  'core/spi/src/test/resources/protocols/partitioner-golden.json',
  'backends/postgres/src/test/resources/frozen/postgres-ddl.sql#event_log_aggregate',
  'backends/postgres/src/test/resources/frozen/postgres-rows.json#log_stream_write',
  'backends/mongo/src/test/resources/frozen/mongo-documents.json#log_stream',
  'backends/mongo/src/test/resources/frozen/mongo-indexes.json#indexes.event_log',
];

/** The fenced blocks of a page: `{ line, info, body, sample }`, sample the comment before it, if any. */
export function blocks(text) {
  const lines = text.split('\n');
  const found = [];
  let sample;
  for (let i = 0; i < lines.length; i++) {
    const comment = SAMPLE.exec(lines[i]);
    if (comment) {
      sample = { path: comment[1], line: i + 1 };
      continue;
    }
    const fence = FENCE.exec(lines[i]);
    if (fence) {
      const end = lines.findIndex(
        (line, j) =>
          j > i && line.startsWith(fence[1]) && line.trim() === fence[1],
      );
      const close = end < 0 ? lines.length : end;
      found.push({
        line: i + 1,
        info: fence[2],
        body: lines.slice(i + 1, close).join('\n'),
        sample,
      });
      sample = undefined;
      i = close;
      continue;
    }
    if (lines[i].trim() !== '') sample = undefined;
  }
  return found;
}

const dedent = lines => {
  const indent = Math.min(
    ...lines
      .filter(line => line.trim())
      .map(line => /^\s*/.exec(line)[0].length),
  );
  return lines.map(line => line.slice(Number.isFinite(indent) ? indent : 0));
};

const sqlSection = (lines, region) => {
  const start = lines.findIndex(line => SQL_SECTION.exec(line)?.[1] === region);
  if (start < 0) return undefined;
  let end = lines.length;
  for (let i = start + 1; i < lines.length; i++) {
    if (SQL_SECTION.test(lines[i])) {
      end = i;
      break;
    }
  }
  return lines
    .slice(start + 1, end)
    .join('\n')
    .trim();
};

const parseJsonAst = source => {
  let i = 0;
  const skip = () => {
    while (i < source.length && /\s/.test(source[i])) i++;
  };
  const readString = () => {
    const start = i++;
    while (i < source.length) {
      const ch = source[i++];
      if (ch === '\\') i++;
      else if (ch === '"') return source.slice(start, i);
    }
    return undefined;
  };
  const readValue = () => {
    skip();
    if (i >= source.length) return undefined;
    const ch = source[i];
    if (ch === '{') {
      i++;
      const entries = [];
      skip();
      if (source[i] === '}') {
        i++;
        return { kind: 'object', entries };
      }
      while (i < source.length) {
        skip();
        if (source[i] !== '"') return undefined;
        const rawKey = readString();
        if (!rawKey) return undefined;
        skip();
        if (source[i++] !== ':') return undefined;
        const value = readValue();
        if (!value) return undefined;
        entries.push([JSON.parse(rawKey), rawKey, value]);
        skip();
        if (source[i] === ',') {
          i++;
          continue;
        }
        if (source[i] === '}') {
          i++;
          return { kind: 'object', entries };
        }
        return undefined;
      }
      return undefined;
    }
    if (ch === '[') {
      i++;
      const items = [];
      skip();
      if (source[i] === ']') {
        i++;
        return { kind: 'array', items };
      }
      while (i < source.length) {
        const value = readValue();
        if (!value) return undefined;
        items.push(value);
        skip();
        if (source[i] === ',') {
          i++;
          continue;
        }
        if (source[i] === ']') {
          i++;
          return { kind: 'array', items };
        }
        return undefined;
      }
      return undefined;
    }
    if (ch === '"') {
      const text = readString();
      return text ? { kind: 'raw', text } : undefined;
    }
    const start = i;
    while (i < source.length && !/[\s,\]}]/.test(source[i])) i++;
    return i > start
      ? { kind: 'raw', text: source.slice(start, i) }
      : undefined;
  };
  const value = readValue();
  skip();
  return value && i === source.length ? value : undefined;
};

const prettyJsonAst = (node, indent = '') => {
  const inner = `${indent}  `;
  if (node.kind === 'raw') return node.text;
  if (node.kind === 'array') {
    if (node.items.length === 0) return '[]';
    return `[\n${node.items.map(item => `${inner}${prettyJsonAst(item, inner)}`).join(',\n')}\n${indent}]`;
  }
  if (node.entries.length === 0) return '{}';
  return `{\n${node.entries.map(([, rawKey, val]) => `${inner}${rawKey}: ${prettyJsonAst(val, inner)}`).join(',\n')}\n${indent}}`;
};

const jsonMember = (source, region) => {
  if (!source.trimStart().startsWith('{')) return undefined;
  let node = parseJsonAst(source);
  for (const segment of region.split('.')) {
    if (node?.kind !== 'object') return undefined;
    const found = node.entries.find(([key]) => key === segment);
    if (!found) return undefined;
    node = found[2];
  }
  return node ? prettyJsonAst(node) : undefined;
};

/** The text a sample shows: the file without its license header, one region, one SQL `-- ==` section, or one JSON dot-path member; undefined if there is none. */
export function sampleText(source, region) {
  const lines = source.replace(LICENSE_HEADER, '').split('\n');
  if (!region) {
    return lines
      .filter(line => !MARKER.test(line))
      .join('\n')
      .trimEnd();
  }
  const start = lines.findIndex(line => {
    const marker = MARKER.exec(line);
    return marker && !marker[1] && marker[2] === region;
  });
  if (start >= 0) {
    // Its own endregion: regions nest.
    let depth = 0;
    let end = lines.length;
    for (let i = start + 1; i < lines.length; i++) {
      const marker = MARKER.exec(lines[i]);
      if (!marker) continue;
      if (!marker[1]) depth++;
      else if (depth-- === 0) {
        end = i;
        break;
      }
    }
    const body = lines.slice(start + 1, end).filter(line => !MARKER.test(line));
    return dedent(body).join('\n').trimEnd();
  }
  return sqlSection(lines, region) ?? jsonMember(source, region);
}

/** Rewrites every `<!-- sample: path[#region] -->` fenced block in `text` from its live file under `root`. */
export function syncSamples(text, root = ROOT) {
  const lines = text.split('\n');
  const out = [];
  let sample;
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const comment = SAMPLE.exec(line);
    if (comment) {
      sample = comment[1];
      out.push(line);
      continue;
    }
    const fence = FENCE.exec(line);
    if (fence) {
      const end = lines.findIndex(
        (candidate, j) =>
          j > i &&
          candidate.startsWith(fence[1]) &&
          candidate.trim() === fence[1],
      );
      const close = end < 0 ? lines.length : end;
      out.push(line);
      let replacement;
      if (sample && sample !== 'fragment' && sample !== '9.x') {
        const [path, region] = sample.split('#');
        const file = join(root, path);
        if (existsSync(file)) {
          replacement = sampleText(readFileSync(file, 'utf8'), region);
        }
      }
      if (replacement !== undefined) {
        out.push(replacement);
      } else {
        for (let j = i + 1; j < close; j++) out.push(lines[j]);
      }
      if (end >= 0) out.push(lines[close]);
      sample = undefined;
      i = close;
      continue;
    }
    if (line.trim() !== '') sample = undefined;
    out.push(line);
  }
  return out.join('\n');
}

/** Ensures both EN and ZH protocols reference pages include every message envelope and stored log frozen sample. */
export function protocolSampleProblems(root = ROOT) {
  const dir = join(root, PROTOCOL_SAMPLES_DIR);
  const envelopeSamples = existsSync(dir)
    ? readdirSync(dir)
        .filter(name => name.endsWith('.json'))
        .sort()
        .map(name => `${PROTOCOL_SAMPLES_DIR}/${name}`)
    : [];
  const required = [...envelopeSamples, ...REQUIRED_STORED_LOG_SAMPLES];
  const problems = [];
  for (const page of PROTOCOL_PAGES) {
    const file = join(root, page);
    if (!existsSync(file)) {
      problems.push(`${page}: missing protocols reference page`);
      continue;
    }
    const included = new Set(
      blocks(readFileSync(file, 'utf8'))
        .map(block => block.sample?.path)
        .filter(Boolean),
    );
    for (const sample of required) {
      if (!included.has(sample)) {
        problems.push(`${page}: missing sample ${sample}`);
      }
    }
  }
  return problems;
}

/** The names the ABI dumps declare: a predicate over imported names. */
export function abiNames(dumps) {
  const names = new Set();
  for (const dump of dumps) {
    let type;
    for (const line of dump.split('\n')) {
      const declared = /^\S.*?\b((?:[\w$]+\/)+[\w$]+)\b/.exec(line);
      if (declared) {
        // The type and its packages; an outer type counts only by its own line (an internal type's
        // companion can show in a dump without it).
        const slash = declared[1].lastIndexOf('/');
        type = declared[1].replaceAll('/', '.').replaceAll('$', '.');
        names.add(type);
        const packages = declared[1].slice(0, slash).split('/');
        for (let i = 1; i <= packages.length; i++)
          names.add(packages.slice(0, i).join('.'));
        continue;
      }
      const member =
        type && /^\s+public (.*?)\b(?:fun|field) (\w+) /.exec(line);
      if (!member) continue;
      const [, modifiers, name] = member;
      const property = /^(?:get|is)([A-Z]\w*)$/.exec(name)?.[1];
      const named = property
        ? [name, `${property[0].toLowerCase()}${property.slice(1)}`]
        : [name];
      // A member of a type; a static one may also be a top-level function or property of its file facade
      // (`FooKt`, or the name `@file:JvmName` gives it), imported from the package.
      const owners = /\bstatic\b/.test(modifiers)
        ? [type, type.slice(0, type.lastIndexOf('.'))]
        : [type];
      for (const owner of owners)
        for (const each of named) names.add(`${owner}.${each}`);
    }
  }
  return name => names.has(name);
}

/** The Wow names a block imports: `me.ahoo.wow.a.B`, or `me.ahoo.wow.a` for `me.ahoo.wow.a.*`. */
export const wowImports = body =>
  [
    ...body.matchAll(
      /^\s*import\s+(?:static\s+)?(me\.ahoo\.wow(?:\.\w+)+?)(\.\*)?(?:\s+as\s+\w+)?\s*;?\s*$/gm,
    ),
  ].map(match => match[1]);

let published;
const readDumps = root =>
  abiNames(
    trackedFiles(root)
      .filter(path => /(?:^|\/)api\/[^/]+\.api$/.test(path))
      .map(path => readFileSync(join(root, path), 'utf8')),
  );

/** The problems of one page, its samples read from `root`; `declared` tells the names the ABI dumps declare (the repository's by default). */
export function sampleProblems(page, text, root = ROOT, declared) {
  const problems = [];
  for (const block of blocks(text)) {
    const where = `${page}:${block.line}`;
    if (block.sample?.path === '9.x') continue;
    if (
      WHOLE_FILE.has(block.info) &&
      (!block.sample || block.sample.path === 'fragment')
    ) {
      const known = declared ?? (published ??= readDumps(ROOT));
      for (const name of wowImports(block.body).filter(name => !known(name)))
        problems.push(
          `${where}: ${name} is not in the ABI dump of any published module`,
        );
    }
    if (!block.sample) {
      if (
        WHOLE_FILE.has(block.info) &&
        /^(?:package|import) /m.test(block.body)
      ) {
        problems.push(
          `${where}: a ${block.info} block with a package or import line is a whole file: show it as a sample (<!-- sample: <path> -->), or mark it <!-- sample: fragment -->`,
        );
      }
      continue;
    }
    if (block.sample.path === 'fragment') continue;
    const [path, region] = block.sample.path.split('#');
    const file = join(root, path);
    if (!existsSync(file)) {
      problems.push(`${where}: the sample's source ${path} does not exist`);
      continue;
    }
    const expected = sampleText(readFileSync(file, 'utf8'), region);
    if (expected === undefined) {
      problems.push(`${where}: ${path} has no region ${region}`);
    } else if (block.body.trimEnd() !== expected) {
      problems.push(
        `${where}: the sample differs from ${block.sample.path}; copy the source into the page`,
      );
    }
  }
  return problems;
}

// The Skills name Wow's artifacts by their ids (`wow-kernel`), and a 9.x one
// named as V10's sends a reader's build to a module 10.x does not publish
// (#9126). A `wow-*` name in a Skill (not in its evals) is an artifact a 10.x
// release publishes (a module with an ABI dump, the libraries published without
// one, the BOM and wow-dependencies, as the root build lists them), a
// TypeScript package of the repository, a Skill, or one of
// ARTIFACT_EXCEPTIONS. Any other, such as a 9.x starter, is named only as
// 9.x: on a line that says `9.x`, or in the first column of a table whose
// first header starts with `9.x`. That exemption is the line's or the cell's
// as a whole, and a package or Skill name passes wherever it stands: the check
// holds a 9.x artifact named as V10's, not every name on a 9.x line.

/** `wow-*` names in the Skills that are no artifact, each with what it is. */
export const ARTIFACT_EXCEPTIONS = new Map([
  [
    'wow-project-template',
    'the official project template, a repository of its own',
  ],
  ['wow-view-store-server', "the view store service's container image"],
]);

/** The artifact ids a 10.x release publishes, read from the root build and the ABI dumps under `root`. */
export function publishedArtifacts(root = ROOT) {
  const build = readFileSync(join(root, 'build.gradle.kts'), 'utf8');
  const renamed = new Map(
    [
      ...(/^val artifactIds = mapOf\((.*)\)$/m.exec(build)?.[1] ?? '').matchAll(
        /"([\w-]+)" to "([\w-]+)"/g,
      ),
    ].map(match => [match[1], match[2]]),
  );
  const projects = [
    ...trackedFiles(root)
      .map(path => /(?:^|\/)api\/([^/]+)\.api$/.exec(path)?.[1])
      .filter(Boolean),
    ...[
      ...(/^val publishedLibraries = .*$/m.exec(build)?.[0] ?? '').matchAll(
        /":([\w-]+)"/g,
      ),
    ].map(match => match[1]),
    ...[
      ...build.matchAll(
        /^val (?:bomProject|dependenciesProject) = project\(":([\w-]+)"\)/gm,
      ),
    ].map(match => match[1]),
  ];
  return new Set(
    projects.map(name =>
      name.startsWith('wow-') ? name : (renamed.get(name) ?? `wow-${name}`),
    ),
  );
}

/** Every `wow-*` name a Skill may give besides the 9.x ones: the published artifacts, the packages, the Skills and the exceptions. */
export function knownArtifacts(root = ROOT) {
  const files = trackedFiles(root);
  const packages = files
    .filter(path => /^typescript\/[^/]+\/package\.json$/.test(path))
    .map(path => JSON.parse(readFileSync(join(root, path), 'utf8')).name)
    .map(name => /^@ahoo-wang\/(wow-[\w-]+)$/.exec(name ?? '')?.[1])
    .filter(Boolean);
  const skills = files
    .map(path => /^skills\/(wow-[\w-]+)\//.exec(path)?.[1])
    .filter(Boolean);
  return new Set([
    ...publishedArtifacts(root),
    ...packages,
    ...skills,
    ...ARTIFACT_EXCEPTIONS.keys(),
  ]);
}

// A bare name, or the artifact of a `me.ahoo.wow:` coordinate; not a part of
// another name, an npm scope's (`@ahoo-wang/wow-client`) or a Gradle project
// path (`:wow-spring`), which names the reader's own project.
const ARTIFACT =
  /(?<![\w/.@-])(?:(?<=me\.ahoo\.wow:)|(?<!:))wow-[a-z0-9]+(?:-[a-z0-9]+)*(?![\w-])/g;
const cells = line => line.split(/(?<!\\)\|/).slice(1, -1);

/** The problems of one Skill page: a `wow-*` name that is not in `known` and not named as 9.x. */
export function artifactProblems(page, text, known) {
  const problems = [];
  let header;
  text.split('\n').forEach((line, index) => {
    const row = line.startsWith('|') ? cells(line) : undefined;
    const ninexRow = row && header && /^\s*9\.x\b/.test(header[0]);
    if (!row) header = undefined;
    else header ??= row;
    if (/\b9\.x\b/.test(line)) return;
    for (const match of line.matchAll(ARTIFACT)) {
      if (known.has(match[0])) continue;
      if (ninexRow && row !== header && match.index <= row[0].length + 1)
        continue;
      problems.push(
        `${page}:${index + 1}: ${match[0]} is no artifact a 10.x release publishes; name it as 9.x, or name the V10 module`,
      );
    }
  });
  return problems;
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const write = process.argv.includes('--write');
  const pages = trackedFiles().filter(isSampled);
  if (write) {
    let written = 0;
    for (const page of pages) {
      const file = join(ROOT, page);
      const before = readFileSync(file, 'utf8');
      const after = syncSamples(before, ROOT);
      if (after !== before) {
        writeFileSync(file, after, 'utf8');
        console.log(`Updated ${page}`);
        written++;
      }
    }
    console.log(`Synced ${written} documentation page(s)`);
    process.exit(0);
  }
  const known = knownArtifacts();
  const problems = [
    ...pages.flatMap(page => {
      const text = readFileSync(join(ROOT, page), 'utf8');
      return [
        ...sampleProblems(page, text),
        ...(page.startsWith('skills/')
          ? artifactProblems(page, text, known)
          : []),
      ];
    }),
    ...protocolSampleProblems(ROOT),
  ];
  for (const problem of problems) console.error(problem);
  if (problems.length > 0) process.exit(1);
  console.log(
    `The documentation samples match their sources (${pages.length} pages)`,
  );
}
