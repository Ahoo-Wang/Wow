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

const isPlainObject = value =>
  value !== null &&
  typeof value === 'object' &&
  !Array.isArray(value) &&
  !JSON.isRawJSON(value);

const parseJsonPreservingNumbers = source => {
  try {
    return JSON.parse(source, (_key, value, context) =>
      typeof value === 'number' && context?.source !== undefined
        ? JSON.rawJSON(context.source)
        : value,
    );
  } catch {
    return undefined;
  }
};

/** Extracts one JSON dot-path member while preserving exact decimal scales (e.g. `19.50`). */
export function jsonMember(source, region) {
  if (!source.trimStart().startsWith('{')) return undefined;
  let node = parseJsonPreservingNumbers(source);
  for (const segment of region.split('.')) {
    if (!isPlainObject(node) || !Object.hasOwn(node, segment)) return undefined;
    node = node[segment];
  }
  return JSON.stringify(node, null, 2);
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
  const parsed = parseJsonPreservingNumbers(readFileSync(file, 'utf8'));
  if (!isPlainObject(parsed)) return [];
  return Object.keys(parsed)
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
