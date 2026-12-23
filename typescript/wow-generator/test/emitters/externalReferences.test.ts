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
import type {
  Components,
  OpenAPI,
  PathItem,
  Reference,
} from '@ahoo-wang/fetcher-openapi';
import { resolveReferenceModelInfo } from '../../src/analysis/modelInfo';
import { emitDocument, openAPIDocument } from '../support/emission';

/** The refusal of a document: a specification error (exit code 4). */
function refusal(message: string) {
  return expect.objectContaining({ kind: 'specification', message });
}

function generating(parts: Partial<OpenAPI>) {
  return () => emitDocument(openAPIDocument(parts));
}

const operation = { tags: ['Items'], operationId: 'item', responses: {} };

/**
 * The parts of an operation a document may write as a reference, each with
 * the place its components have and one of them, which shares the name the
 * references below end with and is never taken for the part they name.
 */
const parts: {
  written: string;
  kind: string;
  section: 'parameters' | 'requestBodies' | 'responses';
  pathItem: (reference: Reference) => PathItem;
  namesake: object;
}[] = [
  {
    written: 'a parameter',
    kind: 'parameter',
    section: 'parameters',
    pathItem: reference => ({ get: { ...operation, parameters: [reference] } }),
    namesake: { in: 'path', name: 'wrong', schema: { type: 'integer' } },
  },
  {
    written: "a path's parameter",
    kind: 'parameter',
    section: 'parameters',
    pathItem: reference => ({ parameters: [reference], get: operation }),
    namesake: { in: 'path', name: 'wrong', schema: { type: 'integer' } },
  },
  {
    written: 'a request body',
    kind: 'request body',
    section: 'requestBodies',
    pathItem: reference => ({ post: { ...operation, requestBody: reference } }),
    namesake: {
      content: { 'application/json': { schema: { type: 'string' } } },
    },
  },
  {
    written: 'the success response',
    kind: 'response',
    section: 'responses',
    pathItem: reference => ({
      get: { ...operation, responses: { '200': reference } },
    }),
    namesake: {
      description: 'OK',
      content: { 'application/json': { schema: { type: 'string' } } },
    },
  },
];

describe.each(parts)(
  '$written written as a reference the generator does not follow',
  ({ kind, section, pathItem, namesake }) => {
    const foreign = { $ref: `common.yaml#/components/${section}/Shared` };
    const external = `Unsupported ${kind} reference: ${foreign.$ref}. Bundle the document or write the ${kind} in place before generation.`;

    it.each<[string, Components | undefined]>([
      ['no components', undefined],
      ['no namesake', { [section]: {} }],
      ['a namesake', { [section]: { Shared: namesake } }],
    ])('refuses an external one, with %s', (_, components) => {
      expect(
        generating({
          paths: { '/items/{id}': pathItem(foreign) },
          components,
        }),
      ).toThrow(refusal(external));
    });

    it('refuses a component that leads to an external one', () => {
      expect(
        generating({
          paths: {
            '/items/{id}': pathItem({ $ref: `#/components/${section}/Alias` }),
          },
          components: { [section]: { Alias: foreign, Shared: namesake } },
        }),
      ).toThrow(refusal(external));
    });

    it.each([
      '#/paths/~1items/x-shared/0',
      '#/components/schemas/Shared',
      `#/components/${section}/Shared/x-shared`,
    ])('refuses a local one to another place, %s', $ref => {
      expect(
        generating({
          paths: {
            '/items': { 'x-shared': [namesake] },
            '/items/{id}': pathItem({ $ref }),
          },
          components: {
            [section]: { Shared: { ...namesake, 'x-shared': namesake } },
            schemas: { Shared: { type: 'string' } },
          },
        }),
      ).toThrow(
        refusal(
          `Unsupported ${kind} reference: ${$ref}. Move the ${kind} to #/components/${section}/ or write the ${kind} in place before generation.`,
        ),
      );
    });
  },
);

describe('a path item written as a reference', () => {
  it.each([
    ['external', 'items.yaml#/item', {}],
    ['local', '#/components/pathItems/Item', {}],
    [
      'external, beside operations of its own',
      'items.yaml#/item',
      { get: operation },
    ],
  ])('is refused, %s', (_, $ref, own) => {
    expect(
      generating({
        paths: { '/items/{id}': { $ref, ...own } },
        components: { pathItems: { Item: { get: operation } } } as Components,
      }),
    ).toThrow(
      refusal(
        `Unsupported path item reference at /items/{id}: ${$ref}. Write the path item in place, or bundle the document if it is external, before generation.`,
      ),
    );
  });

  it('is refused for all paths at once', () => {
    expect(
      generating({
        paths: { $ref: 'paths.yaml' } as unknown as OpenAPI['paths'],
      }),
    ).toThrow(
      refusal(
        'Unsupported path item reference at $ref: paths.yaml. Write the path item in place, or bundle the document if it is external, before generation.',
      ),
    );
  });

  it('is not what an extension of the paths holds', () => {
    const { method } = generating({
      paths: {
        'x-shared': { $ref: 'items.yaml#/item' },
        '/items': { get: operation },
      },
    })();
    expect(
      method('itemsApiClient.ts', 'ItemsApiClient', 'item').getName(),
    ).toBe('item');
  });
});

const foreignEvents = { $ref: 'common.yaml#/components/schemas/Events' };

it.each<[string, Reference, Components | undefined]>([
  ['with no components', foreignEvents, undefined],
  [
    'with a namesake',
    foreignEvents,
    { schemas: { Events: { type: 'array' } } },
  ],
  [
    'through an alias',
    { $ref: '#/components/schemas/Alias' },
    { schemas: { Alias: foreignEvents } },
  ],
])(
  'refuses the external schema of an event stream, %s',
  (_, schema, components) => {
    const responses = {
      '200': {
        description: 'OK',
        content: { 'text/event-stream': { schema } },
      },
    };
    expect(
      generating({
        paths: { '/items': { get: { ...operation, responses } } },
        components,
      }),
    ).toThrow(
      refusal(
        `Unsupported schema reference: ${foreignEvents.$ref}. Bundle or inline external schemas before generation.`,
      ),
    );
  },
);

it.each([false, true])(
  'rejects external schema aliases without local binding (namesake: %s)',
  namesake => {
    const reference = { $ref: 'common.yaml#/components/schemas/User' };
    const openAPI: OpenAPI = {
      openapi: '3.0.4',
      info: { title: 'Test', version: '1' },
      paths: {},
      components: {
        schemas: {
          Alias: reference,
          ...(namesake
            ? {
                User: {
                  type: 'object' as const,
                  properties: { id: { type: 'string' as const } },
                },
              }
            : {}),
        },
      },
    };
    const message = `Unsupported schema reference: ${reference.$ref}. Bundle or inline external schemas before generation.`;
    expect(() =>
      resolveReferenceModelInfo(reference, openAPI.components),
    ).toThrow(message);
    expect(() => emitDocument(openAPI)).toThrow(message);
  },
);
