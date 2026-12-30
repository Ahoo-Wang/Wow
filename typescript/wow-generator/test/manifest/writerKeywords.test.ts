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

/**
 * Every keyword the Manifest writer can write is one this generator reads or
 * says why it leaves unread (#7512). `compiler/manifest-tools`'s
 * `WriterShapesTest` lists them (`writer-shapes/keywords.json`): its schema
 * library's for the Manifest's draft and Wow's own, each with what its value
 * holds. A keyword the writer comes to write fails here until the generator
 * reads it; and none of those it says the writer never writes appears in a
 * schema the writer wrote: its snapshots and the eShop services' baselines.
 */

import { readdirSync, readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { isObject, type ManifestDocument } from '../../src/manifest/document';

const KEYWORDS: Record<string, string[]> = JSON.parse(
  readFileSync(
    new URL(
      '../../../../compiler/manifest-tools/src/test/resources/writer-shapes/keywords.json',
      import.meta.url,
    ),
    'utf8',
  ),
);

/** The keywords whose values the generator reads: each changes a type, a mark or a doc comment. */
const READ = [
  '$ref',
  'additionalProperties',
  'allOf',
  'anyOf',
  'const',
  'description',
  'enum',
  'format',
  'items',
  'oneOf',
  'prefixItems',
  'properties',
  'readOnly',
  'required',
  'title',
  'type',
  'writeOnly',
  'x-wow-type-id',
];

/**
 * Bounds within a type that TypeScript does not narrow, the keys a map may
 * have among them (`propertyNames`): the server refuses what they refuse.
 */
const BOUNDS = [
  'exclusiveMaximum',
  'exclusiveMinimum',
  'maxItems',
  'maxLength',
  'maxProperties',
  'maximum',
  'minItems',
  'minLength',
  'minProperties',
  'minimum',
  'multipleOf',
  'pattern',
  'propertyNames',
  'uniqueItems',
];

/**
 * What a value is, not which values are: the query engine's words, a default
 * and how its class is read.
 */
const ANNOTATIONS = [
  '$comment',
  'default',
  'deprecated',
  'examples',
  'x-wow-alias',
  'x-wow-class',
  'x-wow-decimal',
  'x-wow-duration',
  'x-wow-enum-descriptions',
  'x-wow-given-up',
  'x-wow-index',
  'x-wow-json-alias',
  'x-wow-json-reader',
  'x-wow-mask',
  'x-wow-money',
  'x-wow-reference',
  'x-wow-sensitive',
  'x-wow-temporal',
  'x-wow-text',
];

/** A document's keywords, not a value's: the Manifest holds its own `$defs`. */
const DOCUMENT = ['$anchor', '$defs', '$id', '$schema'];

/**
 * What the writer's library can write and nothing the writer configures
 * does: a generator that met one would mistype its value, so one that
 * appears in a schema the writer wrote fails below.
 */
const UNWRITTEN = [
  'dependentRequired',
  'dependentSchemas',
  'else',
  'if',
  'not',
  'patternProperties',
  'then',
  'unevaluatedItems',
  'unevaluatedProperties',
];

const CLASSIFIED = [READ, BOUNDS, ANNOTATIONS, DOCUMENT, UNWRITTEN].flat();

const ROOT = new URL('../../../../', import.meta.url);
const SNAPSHOTS = new URL(
  'compiler/manifest-tools/src/test/resources/query-keywords/',
  ROOT,
);
const DIALECT_GOLDENS = new URL(
  'compiler/manifest-tools/src/test/resources/dialect/golden/',
  ROOT,
);
const json = (url: URL) => JSON.parse(readFileSync(url, 'utf8'));

/** The Manifests the writer wrote: its snapshot, and the eShop services' baselines. */
const MANIFESTS = [
  'compiler/manifest-tools/src/test/resources/writer-shapes/manifest.json',
  ...['basket', 'catalog', 'inventory', 'ordering', 'payment'].map(
    context =>
      `examples/eshop/${context}/${context}-server/manifest/baseline.json`,
  ),
];

/** Each keyword of `schema` and of the schemas it holds, as the writer's list says where they are. */
function keywordsOf(schema: unknown, into: Map<string, string>, at: string) {
  if (!isObject(schema)) return;
  for (const [keyword, value] of Object.entries(schema)) {
    if (!into.has(keyword)) into.set(keyword, `${at}.${keyword}`);
    const holds = KEYWORDS[keyword] ?? [];
    if (holds.includes('SCHEMA')) keywordsOf(value, into, `${at}.${keyword}`);
    if (holds.includes('ARRAY_OF_SCHEMAS') && Array.isArray(value)) {
      value.forEach((item, index) =>
        keywordsOf(item, into, `${at}.${keyword}[${index}]`),
      );
    }
    if (holds.includes('NAMED_SCHEMAS') && isObject(value)) {
      for (const [name, item] of Object.entries(value)) {
        keywordsOf(item, into, `${at}.${keyword}.${name}`);
      }
    }
  }
}

/** The schemas of a Manifest: its `$defs`, and its service routes' bodies, answers and parameters. */
function schemasOf(manifest: ManifestDocument): [string, unknown][] {
  const routes = (manifest.contexts ?? []).flatMap(
    context => context.routes ?? [],
  );
  return [
    ...Object.entries(manifest.$defs ?? {}).map(
      ([key, schema]): [string, unknown] => [`$defs.${key}`, schema],
    ),
    ...routes.flatMap((route): [string, unknown][] => [
      [`${route.name}.request`, route.request],
      [`${route.name}.response`, route.response],
      ...(route.parameters ?? []).map((parameter): [string, unknown] => [
        `${route.name}.${parameter.name}`,
        parameter.schema,
      ]),
    ]),
  ];
}

describe("the keywords the Manifest's writer can write", () => {
  it('are each read by the generator, or left unread for a reason', () => {
    expect(Object.keys(KEYWORDS)).toEqual(
      expect.arrayContaining(['prefixItems', 'allOf', '$ref', 'x-wow-class']),
    );
    expect(
      Object.keys(KEYWORDS).filter(keyword => !CLASSIFIED.includes(keyword)),
    ).toEqual([]);
    // A keyword classified twice, or one the writer cannot write, is a stale list.
    expect(CLASSIFIED.length).toBe(new Set(CLASSIFIED).size);
    expect(CLASSIFIED.filter(keyword => !(keyword in KEYWORDS))).toEqual([]);
  });

  it('are all the writer wrote, and none it never writes appears', () => {
    const found = new Map<string, string>();
    for (const file of readdirSync(SNAPSHOTS).filter(name =>
      name.endsWith('.defs.json'),
    )) {
      for (const [state, entry] of Object.entries(
        json(new URL(file, SNAPSHOTS)),
      )) {
        // A snapshot holds the $defs of one state, or of several by state:
        // a $defs key is a class's name, which a keyword never is.
        const defs = Object.keys(entry as object).every(key =>
          key.includes('.'),
        )
          ? Object.entries(entry as object)
          : [[state, entry]];
        for (const [key, schema] of defs) {
          keywordsOf(schema, found, `${file} ${key}`);
        }
      }
    }
    for (const file of readdirSync(DIALECT_GOLDENS).filter(name =>
      name.endsWith('.json'),
    )) {
      for (const [key, schema] of Object.entries(
        json(new URL(file, DIALECT_GOLDENS)),
      )) {
        keywordsOf(schema, found, `dialect/golden/${file} ${key}`);
      }
    }
    for (const file of MANIFESTS) {
      for (const [at, schema] of schemasOf(json(new URL(file, ROOT)))) {
        keywordsOf(schema, found, `${file} ${at}`);
      }
    }
    expect(found.get('prefixItems')).toBeDefined();
    const unknown = [...found].filter(([keyword]) => !(keyword in KEYWORDS));
    expect(unknown).toEqual([]);
    const unwritten = [...found].filter(([keyword]) =>
      UNWRITTEN.includes(keyword),
    );
    expect(unwritten).toEqual([]);
  });
});
