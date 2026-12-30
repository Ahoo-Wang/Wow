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

import { describe, expect, it } from 'vitest';
import { analyzeManifest } from '../../src/manifest/analyze';
import type { ManifestDocument } from '../../src/manifest/document';
import { contextNamespaces, generatedNames } from '../../src/manifest/names';

describe("a service route's parameters", () => {
  it('name a path variable apart from the method parameters only, not from a query parameter listed before it', () => {
    const manifest = {
      format: 1,
      contexts: [
        {
          name: 'shop',
          aggregates: [],
          routes: [
            {
              name: 'item',
              route: { method: 'GET', path: '/shop/items/{id}/{options}' },
              parameters: [
                {
                  name: 'id',
                  in: 'query',
                  schema: { type: 'string' },
                  required: false,
                },
                {
                  name: 'id',
                  in: 'path',
                  schema: { type: 'string' },
                  required: true,
                },
                {
                  name: 'options',
                  in: 'path',
                  schema: { type: 'string' },
                  required: true,
                },
              ],
            },
          ],
        },
      ],
      $defs: {},
    } as unknown as ManifestDocument;
    const route = analyzeManifest(manifest).model.contexts[0]!.routes[0]!;
    expect(
      route.parameters.map(({ name, location, identifier }) => [
        name,
        location,
        identifier,
      ]),
    ).toEqual([
      ['id', 'query', 'id'],
      ['id', 'path', 'id'],
      ['options', 'path', 'options2'],
    ]);
  });
});

describe("the namespaces of a root index's contexts", () => {
  it('number the second of one type name apart from every type name, whatever order the Manifest lists them in', () => {
    const contexts = [
      { directory: 'a12', typeName: 'A12' },
      { directory: 'a1', typeName: 'A1' },
      { directory: 'a-1', typeName: 'A1' },
    ];
    const expected = [
      ['a-1', 'A1'],
      ['a1', 'A13'],
      ['a12', 'A12'],
    ];
    expect([...contextNamespaces(contexts)]).toEqual(expected);
    expect([...contextNamespaces(contexts.reverse())]).toEqual(expected);
  });
});

describe("the names a context's schemas.ts declares", () => {
  const manifest = {
    format: 1,
    contexts: [
      {
        name: 'shop',
        aggregates: [
          { name: 'order', state: { schema: '#/$defs/sales.ShopEnumValue' } },
        ],
      },
    ],
    $defs: {
      'sales.ShopEnumValue': {
        type: 'object',
        properties: { note: { type: 'string' } },
      },
    },
  } as unknown as ManifestDocument;
  const typeNames = (options?: { emitSchemas?: boolean }) =>
    analyzeManifest(manifest, options).model.types.map(type => type.name);

  it('are taken only when the run emits it', () => {
    const always = generatedNames(manifest);
    expect(generatedNames(manifest, { emitSchemas: false })).toEqual(always);
    expect(
      [...generatedNames(manifest, { emitSchemas: true })].filter(
        name => !always.has(name),
      ),
    ).toEqual([
      'ShopSchemas',
      'ShopEnumDefKeys',
      'ShopEnumDefKey',
      'ShopEnumValue',
    ]);
  });

  it('qualify a type of the same name only then', () => {
    expect(typeNames()).toEqual(['ShopEnumValue']);
    expect(typeNames({ emitSchemas: false })).toEqual(['ShopEnumValue']);
    expect(typeNames({ emitSchemas: true })).toEqual(['SalesShopEnumValue']);
  });
});

describe('the names the generated modules import from wow-client', () => {
  const holding = (key: string) =>
    ({
      format: 1,
      contexts: [
        {
          name: 'shop',
          aggregates: [{ name: 'order', state: { schema: `#/$defs/${key}` } }],
        },
      ],
      $defs: {
        [key]: { type: 'object', properties: { note: { type: 'string' } } },
      },
    }) as unknown as ManifestDocument;
  const typeNames = (key: string) =>
    analyzeManifest(holding(key)).model.types.map(type => type.name);

  it('hold no MANIFEST_FORMAT, which none imports, so a type named so stays unqualified', () => {
    const key = 'sales.MANIFEST_FORMAT';
    expect(generatedNames(holding(key))).not.toContain('MANIFEST_FORMAT');
    expect(typeNames(key)).toEqual(['ManifestFormat']);
  });

  it('qualify a type of a name one does import', () => {
    expect(typeNames('sales.RoutingManifest')).toEqual([
      'SalesRoutingManifest',
    ]);
  });
});
