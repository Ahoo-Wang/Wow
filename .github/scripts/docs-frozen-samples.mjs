/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

const SQL_SECTION = /^-- == ([\w.-]+) ==[ \t]*$/;
const PROTOCOL_SAMPLES_DIR = 'core/runtime/src/test/resources/protocols';
const PARTITIONER_GOLDEN =
  'core/spi/src/test/resources/protocols/partitioner-golden.json';
const PG_DDL = 'backends/postgres/src/test/resources/frozen/postgres-ddl.sql';
const PG_ROWS =
  'backends/postgres/src/test/resources/frozen/postgres-rows.json';
const MONGO_DOCS =
  'backends/mongo/src/test/resources/frozen/mongo-documents.json';
const MONGO_INDEXES =
  'backends/mongo/src/test/resources/frozen/mongo-indexes.json';

/** Auxiliary frozen entries that describe counter/registry tables rather than stream log records. */
export const EXCLUDED_LOG_SAMPLES = new Set([
  `${PG_DDL}#event_log_registry_and_partitions`,
  `${MONGO_DOCS}#log_counter`,
]);

/** Frozen and protocol sample paths that VitePress expands live so pages need no second copy. */
export const isLiveSamplePath = path =>
  /^backends\/(?:postgres|mongo)\/src\/test\/resources\/frozen\//.test(path) ||
  /^core\/(?:runtime|spi)\/src\/test\/resources\/protocols\//.test(path);

/** Extracts one `-- == <section> ==` block from a frozen SQL file. */
export function sqlSection(lines, region) {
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
}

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

/** Extracts one JSON dot-path member while preserving exact decimal scales (e.g. `19.50`). */
export function jsonMember(source, region) {
  if (!source.trimStart().startsWith('{')) return undefined;
  let node = parseJsonAst(source);
  for (const segment of region.split('.')) {
    if (node?.kind !== 'object') return undefined;
    const found = node.entries.find(([key]) => key === segment);
    if (!found) return undefined;
    node = found[2];
  }
  return node ? prettyJsonAst(node) : undefined;
}

const sqlSections = (root, path, prefix) => {
  const file = join(root, path);
  if (!existsSync(file)) return [];
  return readFileSync(file, 'utf8')
    .split('\n')
    .map(line => SQL_SECTION.exec(line)?.[1])
    .filter(name => name && name.startsWith(prefix))
    .map(name => `${path}#${name}`);
};

const jsonTopKeys = (root, path, prefix) => {
  const file = join(root, path);
  if (!existsSync(file)) return [];
  const ast = parseJsonAst(readFileSync(file, 'utf8'));
  if (ast?.kind !== 'object') return [];
  return ast.entries
    .map(([key]) => key)
    .filter(key => key.startsWith(prefix))
    .map(key => `${path}#${key}`);
};

/**
 * Dynamically discovers every message-envelope and stored-log sample that
 * `documentation/docs/{en,zh}/reference/protocols.md` must include.
 */
export function requiredProtocolSamples(root) {
  const dir = join(root, PROTOCOL_SAMPLES_DIR);
  const envelopeSamples = existsSync(dir)
    ? readdirSync(dir)
        .filter(name => name.endsWith('.json'))
        .sort()
        .map(name => `${PROTOCOL_SAMPLES_DIR}/${name}`)
    : [];
  const partitioner = existsSync(join(root, PARTITIONER_GOLDEN))
    ? [PARTITIONER_GOLDEN]
    : [];
  const mongoIndexes =
    existsSync(join(root, MONGO_INDEXES)) &&
    jsonMember(
      readFileSync(join(root, MONGO_INDEXES), 'utf8'),
      'indexes.event_log',
    )
      ? [`${MONGO_INDEXES}#indexes.event_log`]
      : [];
  const logSamples = [
    ...sqlSections(root, PG_DDL, 'event_log'),
    ...jsonTopKeys(root, PG_ROWS, 'log_'),
    ...jsonTopKeys(root, MONGO_DOCS, 'log_'),
    ...mongoIndexes,
  ].filter(sample => !EXCLUDED_LOG_SAMPLES.has(sample));
  return [...envelopeSamples, ...partitioner, ...logSamples];
}
