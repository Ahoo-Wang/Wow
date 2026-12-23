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
  Schema,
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

/** A GET, a POST or a 200 response around the part a row is about. */
const get = (own: object, path: object = {}) => ({
  paths: { '/items/{id}': { ...path, get: { ...operation, ...own } } },
});
const post = (content: object) => ({
  paths: { '/items': { post: { ...operation, requestBody: { content } } } },
});
const ok = (content: object) =>
  get({ responses: { '200': { description: 'OK', content } } });

/**
 * The parts the generator reads only where they stand. OpenAPI lets a path
 * item and, from 3.2 on, a media type be a reference; a document split by hand
 * writes the others so.
 */
describe.each<[string, string, (reference: Reference) => object]>([
  ['paths', 'all paths', paths => ({ paths })],
  ['path item', 'a path item', item => ({ paths: { '/items': item } })],
  [
    'path item',
    'a path item beside operations of its own',
    item => ({ paths: { '/items': { ...item, get: operation } } }),
  ],
  [
    'operation',
    'an operation',
    item => ({ paths: { '/items': { get: item } } }),
  ],
  ['tags', 'the tags of an operation', tags => get({ tags })],
  ['tags', 'the tags of the document', tags => ({ ...get({}), tags })],
  ['tag', 'a tag of an operation', tag => get({ tags: ['Items', tag] })],
  ['tag', 'a tag of the document', tag => ({ ...get({}), tags: [tag] })],
  [
    'parameters',
    'the parameters of a path',
    parameters => get({}, { parameters }),
  ],
  [
    'parameters',
    'the parameters of an operation',
    parameters => get({ parameters }),
  ],
  ['responses', 'the responses', responses => get({ responses })],
  ['content', 'the content of a request body', post],
  ['content', 'the content of a response', ok],
  [
    'media type',
    'the JSON of a request body',
    item => post({ 'application/json': item }),
  ],
  [
    'media type',
    'the JSON of a response',
    item => ok({ 'application/hal+json': item }),
  ],
  ['media type', 'the wildcard of a response', item => ok({ '*/*': item })],
  [
    'media type',
    'the event stream of a response',
    item => ok({ 'text/event-stream': item }),
  ],
  ['components', 'the components', components => ({ components })],
  ['schemas', 'the schemas', schemas => ({ components: { schemas } })],
])('%s written as a reference: %s', (what, _, document) => {
  it.each(['part.yaml#/item', '#/x-shared/item'])('is refused, %s', $ref => {
    expect(
      generating({
        'x-shared': { item: {} },
        ...document({ $ref }),
      } as Partial<OpenAPI>),
    ).toThrow(
      refusal(
        `Unsupported ${what} reference: ${$ref}. Write the ${what} in place, or bundle the document if it is external, before generation.`,
      ),
    );
  });
});

/** The methods of the only client a document generates, and the warnings. */
function generated(document: object) {
  const { model, warnings } = generating(document as Partial<OpenAPI>)();
  return {
    methods: model.apiClients.flatMap(client =>
      client.methods.map(method => method.name),
    ),
    warnings,
  };
}

const foreign = { $ref: 'common.yaml#/part' };

describe('a reference in a part the generator does not read', () => {
  it('is ignored below an operation that generates no method', () => {
    expect(
      generated({
        paths: {
          '/items': { get: operation },
          '/items/{id}': {
            parameters: [foreign],
            get: { responses: { '200': foreign } },
            put: {
              tags: ['Items', foreign],
              responses: {},
              parameters: [foreign],
            },
          },
        },
      }),
    ).toEqual({
      methods: ['item'],
      warnings: [
        'Skipping GET /items/{id}: it has no tag, and the tag names its API client.',
        'Skipping PUT /items/{id}: it has no operationId, and the operationId names its method.',
      ],
    });
  });

  it('is ignored in an extension of the paths', () => {
    expect(
      generated({
        paths: {
          'x-item': foreign,
          'x-shared': { get: foreign },
          'x-none': null,
          '/items': { get: operation },
        },
      }),
    ).toEqual({ methods: ['item'], warnings: [] });
  });

  it('is ignored in the events of a stream whose array is written in place, which types nothing', () => {
    const { model } = generating({
      paths: {
        '/items': {
          get: {
            ...operation,
            responses: {
              '200': {
                description: 'OK',
                content: {
                  'text/event-stream': {
                    schema: { type: 'array', items: foreign },
                  },
                },
              },
            },
          },
        },
      },
    })();
    expect(model.apiClients[0].methods[0].returns).toEqual({
      kind: 'eventStream',
      serverSentEvent: false,
    });
  });

  it('is none where it is the name of a schema', () => {
    expect(
      generated({
        paths: { '/items': { get: operation } },
        components: { schemas: { $ref: { type: 'object' } } },
      }),
    ).toEqual({ methods: ['item'], warnings: [] });
  });

  it.each([
    ['multipart/form-data', 'formData'],
    ['application/x-www-form-urlencoded', 'urlEncoded'],
    ['text/plain', 'text'],
    ['application/octet-stream', 'binary'],
  ])('is ignored for %s, whose schema types nothing', (type, kind) => {
    const { model } = generating(
      post({ [type]: foreign }) as Partial<OpenAPI>,
    )();
    expect(model.apiClients[0].methods[0].body?.content).toEqual({ kind });
  });
});

describe('an empty key, which YAML reads as null', () => {
  const id = { in: 'path', name: 'id', schema: { type: 'string' } };
  const empty = (section: string) => ({ $ref: `#/components/${section}/None` });

  it.each<[string, object, string[]]>([
    ['the parameters of an operation', get({ parameters: null }), []],
    ['the parameters of a path', get({}, { parameters: null }), []],
    [
      'the parameters of an operation below those of its path',
      get({ parameters: null }, { parameters: [id] }),
      ['id'],
    ],
    [
      'a component response',
      {
        ...get({ responses: { '200': empty('responses') } }),
        components: { responses: { None: null } },
      },
      [],
    ],
    [
      'a component request body',
      {
        ...get({ requestBody: empty('requestBodies') }),
        components: { requestBodies: { None: null } },
      },
      [],
    ],
  ])('holds nothing, and the method is generated: %s', (_, document, names) => {
    const { model } = generating(document as Partial<OpenAPI>)();
    const [method] = model.apiClients[0].methods;
    expect(method.parameters.map(({ name }) => name)).toEqual(names);
    expect(method.body).toBeUndefined();
    expect(method.returns).toEqual({ kind: 'response' });
  });
});

it.each(['properties', 'allOf'])(
  'does not take %s inside a schema for a reference',
  keyword => {
    const schema = { type: 'object', [keyword]: foreign };
    const json = (type: object) => ({ 'application/json': { schema: type } });
    for (const document of [
      ok(json(schema)),
      post(json(schema)),
      post(json({ $ref: '#/components/schemas/Item' })),
    ]) {
      expect(
        generated({ ...document, components: { schemas: { Item: schema } } }),
      ).toEqual({ methods: ['item'], warnings: [] });
    }
  },
);

describe('a component whose key the reference writes escaped', () => {
  it.each([
    ['Item[Id]', 'Item%5BId%5D'],
    ['item/id', 'item~1id'],
  ])('is found, %s', (key, written) => {
    const { method, file } = generating({
      ...get({
        parameters: [{ $ref: `#/components/parameters/${written}` }],
        responses: {
          '200': {
            description: 'OK',
            content: {
              'application/json': {
                schema: { $ref: `#/components/schemas/${written}` },
              },
            },
          },
        },
      }),
      components: {
        parameters: {
          [key]: { in: 'path', name: 'id', schema: { type: 'integer' } },
        },
        schemas: { [key]: { type: 'object', properties: { id: {} } } },
      },
    })();
    const item = method('itemsApiClient.ts', 'ItemsApiClient', 'item');
    expect(item.getParameterOrThrow('id').getText()).toContain('id: number');
    const [model] = file('types.ts').getInterfaces();
    expect(item.getReturnTypeNodeOrThrow().getText()).toBe(
      `Promise<${model.getName()}>`,
    );
  });
});

it('refuses a schema reference to a place inside a component, which may share the name of another', () => {
  const $ref = '#/components/schemas/User/properties/address';
  expect(
    generating({
      ...ok({ 'application/json': { schema: { $ref } } }),
      components: {
        schemas: {
          User: { type: 'object', properties: { address: { type: 'string' } } },
          Address: { type: 'object', properties: {} },
        },
      },
    }),
  ).toThrow(
    refusal(
      `Unsupported schema reference: ${$ref}. Move the schema to #/components/schemas/ or write the schema in place before generation.`,
    ),
  );
});

const foreignEvents = { $ref: 'common.yaml#/components/schemas/Events' };

it.each<[string, Schema | Reference, Components | undefined]>([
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
        `Unsupported schema reference: ${foreignEvents.$ref}. Bundle the document or write the schema in place before generation.`,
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
    const message = `Unsupported schema reference: ${reference.$ref}. Bundle the document or write the schema in place before generation.`;
    expect(() =>
      resolveReferenceModelInfo(reference, openAPI.components),
    ).toThrow(message);
    expect(() => emitDocument(openAPI)).toThrow(message);
  },
);
