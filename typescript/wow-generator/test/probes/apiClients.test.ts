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
 * Probes of the API clients: typed parameters and request bodies, success
 * responses, and the operations left out.
 */

import { describe, expect, it } from 'vitest';
import { runGenerated } from '../support/generation';
import { generateCompiling, generateFailing } from '../support/probes';
import { document, getOperation } from '../support/specs';

describe('typed parameters and request bodies', () => {
  const tenantHeader = {
    name: 'X-Tenant',
    in: 'header',
    required: true,
    description: 'The tenant\nthe request acts for',
    schema: { type: 'string' },
  };
  const spec = document(
    {
      '/items/{item-id}/search': getOperation(
        'search',
        { type: 'array', items: { $ref: '#/components/schemas/Item' } },
        {
          parameters: [
            {
              name: 'item-id',
              in: 'path',
              required: true,
              schema: { type: 'string' },
            },
            { name: 'page', in: 'query', schema: { type: 'integer' } },
            {
              name: 'q',
              in: 'query',
              required: true,
              schema: { type: 'string' },
            },
            {
              name: 'status',
              in: 'query',
              schema: { type: 'string', enum: ['open', 'closed'] },
            },
            tenantHeader,
            { name: 'session', in: 'cookie', schema: { type: 'string' } },
          ],
        },
      ),
      '/items': {
        post: {
          tags: ['Items'],
          operationId: 'create',
          requestBody: {
            required: true,
            content: {
              'application/json': {
                schema: { $ref: '#/components/schemas/Item' },
              },
            },
          },
          responses: { '201': { description: 'Created' } },
        },
        put: {
          tags: ['Items'],
          operationId: 'replace',
          requestBody: {
            required: true,
            content: {
              'application/json;charset=UTF-8': {
                schema: {
                  type: 'object',
                  properties: {
                    name: { type: 'string' },
                    tags: { type: 'array', items: { type: 'string' } },
                  },
                  required: ['name'],
                },
              },
            },
          },
          responses: { '204': { description: 'Replaced' } },
        },
      },
      '/forms': {
        post: {
          tags: ['Items'],
          operationId: 'submitForm',
          requestBody: {
            content: {
              'application/x-www-form-urlencoded': {
                schema: { type: 'object' },
              },
            },
          },
          responses: { '204': { description: 'Submitted' } },
        },
      },
      '/notes': {
        post: {
          tags: ['Items'],
          operationId: 'addNote',
          requestBody: {
            required: true,
            content: { 'text/plain': { schema: { type: 'string' } } },
          },
          responses: { '204': { description: 'Added' } },
        },
      },
    },
    {
      Item: {
        type: 'object',
        properties: { id: { type: 'string' }, name: { type: 'string' } },
        required: ['name'],
      },
    },
  );

  it('types query and header parameters and request bodies, required first', async () => {
    const { read, logger } = await generateCompiling(
      spec,
      `import { ItemsApiClient, type Item } from './out/index.js';
       declare const client: ItemsApiClient;
       const found: Promise<Item[]> = client.search('i-1', 'term', 't1', 2, 'open');
       client.search('i-1', 'term', 't1');
       // @ts-expect-error q is required
       client.search('i-1');
       // @ts-expect-error status is one of the enum values
       client.search('i-1', 'term', 't1', undefined, 'other');
       client.create({ name: 'n' });
       // @ts-expect-error the body is required
       client.create();
       client.replace({ name: 'n', tags: ['a'] });
       // @ts-expect-error name is required
       client.replace({ tags: ['a'] });
       client.submitForm();
       client.submitForm(new URLSearchParams({ a: '1' }));
       client.addNote('text');
       void found;`,
    );
    const client = read('itemsApiClient.ts');
    expect(client).toContain(
      "search(@path('item-id') itemId: string, @query('q') q: string, @header('X-Tenant') xTenant: string, @query('page') page?: number, @query('status') status?: 'open' | 'closed', @request() httpRequest?: ParameterRequest, @attribute() attributes?: Record<string, unknown>): Promise<Item[]>",
    );
    expect(client).toContain(
      "create(@body() body: PartialBy<Item, 'id'>, @request() httpRequest?: ParameterRequest",
    );
    expect(client).toContain(
      '@param xTenant - The tenant the request acts for',
    );
    expect(logger.warnings).toEqual([
      'GET /items/{item-id}/search leaves out its cookie parameter(s) session: the browser sends cookies, and fetch cannot set them.',
    ]);
  });

  it("leaves a request body's read-only properties optional, as OpenAPI 3.0 requires them of a response only", async () => {
    const { read } = await generateCompiling(
      document(
        {
          '/orders': {
            post: {
              tags: ['Orders'],
              operationId: 'create',
              requestBody: {
                required: true,
                content: {
                  'application/json': {
                    schema: { $ref: '#/components/schemas/Order' },
                  },
                },
              },
              responses: { '204': { description: 'Created' } },
            },
          },
        },
        {
          Order: {
            type: 'object',
            properties: {
              code: { type: 'string' },
              searchCode: { type: 'string', readOnly: true },
            },
            required: ['code', 'searchCode'],
          },
        },
      ),
      `import { OrdersApiClient, type Order } from './out/index.js';
       declare const client: OrdersApiClient;
       declare const read: Order;
       client.create({ code: 'c' });
       client.create(read);
       // @ts-expect-error code is required
       client.create({ searchCode: 's' });
       // @ts-expect-error what the service writes holds it
       const written: Order = { code: 'c' };
       void written;`,
    );
    expect(read('ordersApiClient.ts')).toContain(
      "create(@body() body: PartialBy<Order, 'searchCode'>,",
    );
  });

  it("requires a request body's required write-only properties, which its model, a response's too, leaves optional (#9007)", async () => {
    const { read } = await generateCompiling(
      document(
        {
          '/vaults': {
            post: {
              tags: ['Vaults'],
              operationId: 'open',
              requestBody: {
                required: true,
                content: {
                  'application/json': {
                    schema: { $ref: '#/components/schemas/Vault' },
                  },
                },
              },
              responses: {
                '200': {
                  description: 'Opened',
                  content: {
                    'application/json': {
                      schema: { $ref: '#/components/schemas/Vault' },
                    },
                  },
                },
              },
            },
          },
        },
        {
          Vault: {
            type: 'object',
            properties: {
              name: { type: 'string' },
              secret: { type: 'string', writeOnly: true },
              hint: { type: 'string', writeOnly: true },
              id: { type: 'string', readOnly: true },
            },
            required: ['name', 'secret', 'id'],
          },
        },
      ),
      `import { VaultsApiClient, type Vault } from './out/index.js';
       declare const client: VaultsApiClient;
       void client.open({ name: 'n', secret: 's' });
       void client.open({ name: 'n', secret: 's', hint: 'h' });
       // @ts-expect-error the request requires its write-only property
       void client.open({ name: 'n' });
       // A response holds none of them.
       const answered: Vault = { name: 'n', id: 'i' };
       void answered;
       void client.open({ name: 'n', secret: 's' }).then(vault => {
         const secret: string | undefined = vault.secret;
         return secret;
       });`,
    );
    const client = read('vaultsApiClient.ts');
    expect(client).toContain(
      "open(@body() body: PartialBy<Vault, 'hint' | 'id'> & globalThis.Required<globalThis.Pick<Vault, 'secret'>>,",
    );
    // TypeScript's own types: the fetcher import is the one a body has always taken.
    expect(client).not.toContain('RequiredBy');
    expect(client).toContain(
      "import type { PartialBy } from '@ahoo-wang/fetcher';",
    );
    expect(read('types.ts')).toContain('secret?: string;');
  });

  it("compiles the issue's nested reproduction from a document's input components (#6642)", async () => {
    const ref = (name: string) => ({ $ref: `#/components/schemas/${name}` });
    const productRef = (required: string[]) => ({
      type: 'object',
      required,
      properties: {
        id: { type: 'string' },
        code: { type: 'string' },
        brandName: { type: 'string' },
        searchCode: { type: 'string', readOnly: true },
      },
    });
    // The shape of Wow's own document for it: the request refers to the input.
    const { read } = await generateCompiling(
      document(
        {
          '/orders': {
            post: {
              tags: ['Orders'],
              operationId: 'create',
              requestBody: {
                required: true,
                content: {
                  'application/json': { schema: ref('CreateOrderInput') },
                },
              },
              responses: { '204': { description: 'Created' } },
            },
          },
        },
        {
          ProductRef: productRef(['id', 'code', 'brandName', 'searchCode']),
          ProductRefInput: productRef(['id', 'code', 'brandName']),
          CreateOrderInput: {
            type: 'object',
            required: ['product'],
            properties: { product: ref('ProductRefInput') },
          },
          OrderState: {
            type: 'object',
            required: ['product'],
            properties: { product: ref('ProductRef') },
          },
        },
      ),
      `import { OrdersApiClient, type OrderState, type ProductRef } from './out/index.js';
       declare const client: OrdersApiClient;
       declare const state: OrderState;
       client.create({ product: { id: 'p', code: 'c', brandName: 'b' } });
       client.create({ product: state.product });
       client.create({ product: { id: 'p', code: 'c', brandName: 'b', searchCode: 'c|b' } });
       // @ts-expect-error a property the service reads is still required
       client.create({ product: { id: 'p', code: 'c' } });
       // @ts-expect-error what the service writes holds it
       const written: ProductRef = { id: 'p', code: 'c', brandName: 'b' };
       // @ts-expect-error it is read-only
       state.product.searchCode = 'x';
       void written;`,
    );
    const types = read('types.ts');
    expect(types).toContain('readonly searchCode: string;');
    expect(types).toContain('readonly searchCode?: string;');
  });

  it('sends each parameter where the document says, and omits an absent one', async () => {
    const { dir } = await generateCompiling(spec);
    const output = runGenerated(
      dir,
      `const { ItemsApiClient } = await import('./out/index.js');
const client = new ItemsApiClient({ fetcher: new Fetcher({ baseURL: 'http://api.test' }) });
await client.search('i 1', 'term', 't1');
await client.search('i-1', 'term', 't1', 2, 'open');
await client.create({ name: 'n' }).catch(() => {});
await client.addNote('text').catch(() => {});
console.log(JSON.stringify(requests.map(({ url, method, headers, body }) => [method, url, headers['x-tenant'] ?? null, body])));`,
    );
    expect(JSON.parse(output)).toEqual([
      ['GET', 'http://api.test/items/i%201/search?q=term', 't1', null],
      [
        'GET',
        'http://api.test/items/i-1/search?q=term&page=2&status=open',
        't1',
        null,
      ],
      ['POST', 'http://api.test/items', null, '{"name":"n"}'],
      ['POST', 'http://api.test/notes', null, 'text'],
    ]);
  });
});

describe('success responses', () => {
  it.each([
    [
      '201 application/json',
      {
        '201': {
          content: { 'application/json': { schema: { type: 'integer' } } },
        },
      },
      'Promise<number>',
    ],
    [
      'charset parameter',
      {
        '200': {
          content: {
            'application/json;charset=UTF-8': { schema: { type: 'integer' } },
          },
        },
      },
      'Promise<number>',
    ],
    [
      'hal+json',
      {
        '200': {
          content: { 'application/hal+json': { schema: { type: 'integer' } } },
        },
      },
      'Promise<number>',
    ],
    [
      'text/plain',
      { '200': { content: { 'text/plain': { schema: { type: 'string' } } } } },
      'Promise<string>',
    ],
  ])('types a %s response', async (_, responses, returnType) => {
    const { read } = await generateCompiling(
      document({
        '/x': { get: { tags: ['Items'], operationId: 'x', responses } },
      }),
    );
    expect(read('itemsApiClient.ts')).toContain(`): ${returnType} {`);
  });
});

describe('what the generator leaves out', () => {
  it('warns about an operation without operationId or tag', async () => {
    const { logger } = await generateCompiling(
      document({
        '/a': { get: { tags: ['Items'], responses: {} } },
        '/b': { get: { operationId: 'b', responses: {} } },
      }),
    );
    expect(logger.warnings).toEqual([
      'Skipping GET /a: it has no operationId, and the operationId names its method.',
      'Skipping GET /b: it has no tag, and the tag names its API client.',
    ]);
  });

  it('fails on a dangling reference', async () => {
    const message = await generateFailing(
      document(
        {
          '/a': getOperation('a', {
            $ref: '#/components/schemas/DoesNotExist',
          }),
        },
        {},
      ),
    );
    expect(message).toMatch(
      /has 1 \$ref\(s\) that point at nothing: #\/components\/schemas\/DoesNotExist \(at \/paths\/~1a\/get\/responses\/200\/content\/application~1json\/schema\)$/,
    );
  });

  it('compiles HEAD and OPTIONS operations and skips TRACE with a warning', async () => {
    const { dir, logger } = await generateCompiling(
      document({
        '/items/{id}': {
          head: {
            tags: ['Items'],
            operationId: 'existsItem',
            parameters: [
              {
                name: 'id',
                in: 'path',
                required: true,
                schema: { type: 'string' },
              },
            ],
            responses: { '200': { description: 'OK' } },
          },
          options: {
            tags: ['Items'],
            operationId: 'optionsItem',
            parameters: [
              {
                name: 'id',
                in: 'path',
                required: true,
                schema: { type: 'string' },
              },
            ],
            responses: { '200': { description: 'OK' } },
          },
          trace: {
            tags: ['Items'],
            operationId: 'traceItem',
            responses: { '200': { description: 'OK' } },
          },
        },
      }),
    );
    expect(logger.warnings).toEqual([
      expect.stringMatching(/TRACE \/items\/\{id\}/),
    ]);
    const output = runGenerated(
      dir,
      `const { ItemsApiClient } = await import('./out/index.js');
const client = new ItemsApiClient({ fetcher: new Fetcher({ baseURL: 'http://api.test' }) });
await client.existsItem('42');
await client.optionsItem('42');
console.log(JSON.stringify(requests.map(({ method, url }) => [method, url])));`,
    );
    expect(JSON.parse(output)).toEqual([
      ['HEAD', 'http://api.test/items/42'],
      ['OPTIONS', 'http://api.test/items/42'],
    ]);
  });

  it('sends the declared Content-Type for non-default bodies, alongside stream Accept, and lets a call header win', async () => {
    const { dir } = await generateCompiling(
      document(
        {
          '/merge': {
            patch: {
              tags: ['Items'],
              operationId: 'mergeItem',
              requestBody: {
                required: true,
                content: {
                  'application/merge-patch+json': {
                    schema: { $ref: '#/components/schemas/Item' },
                  },
                },
              },
              responses: { '204': { description: 'OK' } },
            },
          },
          '/csv': {
            post: {
              tags: ['Items'],
              operationId: 'importCsv',
              requestBody: {
                required: true,
                content: {
                  'text/csv': { schema: { type: 'string' } },
                },
              },
              responses: {
                '200': {
                  description: 'OK',
                  content: {
                    'text/plain': { schema: { type: 'string' } },
                  },
                },
              },
            },
          },
          '/xml': {
            post: {
              tags: ['Items'],
              operationId: 'importXml',
              requestBody: {
                required: true,
                content: {
                  'application/xml': { schema: { type: 'string' } },
                },
              },
              responses: {
                '200': {
                  description: 'OK',
                  content: {
                    'application/json': {
                      schema: { $ref: '#/components/schemas/Item' },
                    },
                  },
                },
              },
            },
          },
          '/stream': {
            post: {
              tags: ['Items'],
              operationId: 'streamMerge',
              requestBody: {
                required: true,
                content: {
                  'application/merge-patch+json': {
                    schema: { $ref: '#/components/schemas/Item' },
                  },
                },
              },
              responses: {
                '200': {
                  description: 'Stream',
                  content: {
                    'text/event-stream': {
                      schema: { type: 'string' },
                    },
                  },
                },
              },
            },
          },
        },
        {
          Item: {
            type: 'object',
            properties: { name: { type: 'string' } },
            required: ['name'],
          },
        },
      ),
    );
    const output = runGenerated(
      dir,
      `const { ItemsApiClient } = await import('./out/index.js');
const client = new ItemsApiClient({ fetcher: new Fetcher({ baseURL: 'http://api.test' }) });
await client.mergeItem({ name: 'a' }).catch(() => {});
await client.importCsv('a,b').catch(() => {});
await client.importXml('<x/>').catch(() => {});
await client.streamMerge({ name: 'a' }).catch(() => {});
await client.importCsv('a,b', { headers: { 'Content-Type': 'text/tab-separated-values' } }).catch(() => {});
console.log(JSON.stringify(requests.map(({ url, headers }) => [new URL(url).pathname, headers['content-type'] ?? null, headers['accept'] ?? null])));`,
    );
    expect(JSON.parse(output)).toEqual([
      ['/merge', 'application/merge-patch+json', null],
      ['/csv', 'text/csv', null],
      ['/xml', 'application/xml', null],
      ['/stream', 'application/merge-patch+json', 'text/event-stream'],
      ['/csv', 'text/tab-separated-values', null],
    ]);
  });

  it('keeps optional and required write-only fields on inline JSON bodies with enums, nullables or | in docs, while leaving real unions and intersections bare (#10457)', async () => {
    const inlineSpec = document(
      {
        '/inline-enum': {
          post: {
            tags: ['Inline'],
            operationId: 'withEnum',
            requestBody: {
              required: true,
              content: {
                'application/json': {
                  schema: {
                    type: 'object',
                    properties: {
                      name: { type: 'string' },
                      note: { type: 'string' },
                      status: { type: 'string', enum: ['a', 'b'] },
                    },
                    required: ['name'],
                  },
                },
              },
            },
            responses: { '204': { description: 'OK' } },
          },
        },
        '/inline-nullable': {
          post: {
            tags: ['Inline'],
            operationId: 'withNullable',
            requestBody: {
              required: true,
              content: {
                'application/json': {
                  schema: {
                    type: 'object',
                    properties: {
                      name: { type: 'string' },
                      note: { type: 'string', nullable: true },
                    },
                    required: ['name'],
                  },
                },
              },
            },
            responses: { '204': { description: 'OK' } },
          },
        },
        '/inline-doc': {
          post: {
            tags: ['Inline'],
            operationId: 'withPipeInDoc',
            requestBody: {
              required: true,
              content: {
                'application/json': {
                  schema: {
                    type: 'object',
                    properties: {
                      name: { type: 'string' },
                      note: {
                        type: 'string',
                        description: 'Format: a | b & c',
                      },
                    },
                    required: ['name'],
                  },
                },
              },
            },
            responses: { '204': { description: 'OK' } },
          },
        },
        '/inline-writeonly': {
          post: {
            tags: ['Inline'],
            operationId: 'withEnumAndWriteOnly',
            requestBody: {
              required: true,
              content: {
                'application/json': {
                  schema: {
                    type: 'object',
                    properties: {
                      name: { type: 'string' },
                      secret: { type: 'string', writeOnly: true },
                      status: { type: 'string', enum: ['a', 'b'] },
                    },
                    required: ['name', 'secret'],
                  },
                },
              },
            },
            responses: { '204': { description: 'OK' } },
          },
        },
        '/union': {
          post: {
            tags: ['Inline'],
            operationId: 'realUnion',
            requestBody: {
              required: true,
              content: {
                'application/json': {
                  schema: {
                    oneOf: [
                      { type: 'string' },
                      {
                        type: 'object',
                        properties: {
                          code: { type: 'string' },
                          opt: { type: 'string' },
                        },
                        required: ['code'],
                      },
                    ],
                  },
                },
              },
            },
            responses: { '204': { description: 'OK' } },
          },
        },
        '/allof': {
          post: {
            tags: ['Inline'],
            operationId: 'allOfObjects',
            requestBody: {
              required: true,
              content: {
                'application/json': {
                  schema: {
                    allOf: [
                      {
                        type: 'object',
                        properties: { a: { type: 'string' } },
                        required: ['a'],
                      },
                      {
                        type: 'object',
                        properties: { b: { type: 'string' } },
                      },
                    ],
                  },
                },
              },
            },
            responses: { '204': { description: 'OK' } },
          },
        },
        '/typed-extra': {
          post: {
            tags: ['Inline'],
            operationId: 'typedAdditionalProps',
            requestBody: {
              required: true,
              content: {
                'application/json': {
                  schema: {
                    type: 'object',
                    properties: {
                      name: { type: 'string' },
                      opt: { type: 'string' },
                    },
                    required: ['name'],
                    additionalProperties: { type: 'number' },
                  },
                },
              },
            },
            responses: { '204': { description: 'OK' } },
          },
        },
      },
      {
        Item: {
          type: 'object',
          properties: { id: { type: 'string' }, name: { type: 'string' } },
          required: ['name'],
        },
      },
    );

    const { read } = await generateCompiling(
      inlineSpec,
      `import { InlineApiClient } from './out/index.js';
       declare const client: InlineApiClient;
       client.withEnum({ name: 'x' });
       client.withEnum({ name: 'x', status: 'a' });
       client.withNullable({ name: 'x' });
       client.withNullable({ name: 'x', note: null });
       client.withPipeInDoc({ name: 'x' });
       client.withEnumAndWriteOnly({ name: 'x', secret: 's' });
       // @ts-expect-error secret is required and writeOnly
       client.withEnumAndWriteOnly({ name: 'x' });`,
    );
    const client = read('inlineApiClient.ts');
    expect(client).toContain('realUnion(@body() body: (string | {');
    expect(client).toContain(
      'typedAdditionalProps(@body() body: ({\n    name: string;\n    opt: string;\n  } & globalThis.Record<string, number>)',
    );
    expect(client).not.toMatch(/allOfObjects\(@body\(\) body: PartialBy</);
    expect(client).not.toMatch(/realUnion\(@body\(\) body: PartialBy</);
    expect(client).not.toMatch(
      /typedAdditionalProps\(@body\(\) body: PartialBy</,
    );
  });
});
