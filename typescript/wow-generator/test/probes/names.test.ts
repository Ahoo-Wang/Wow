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
 * Probes of the names the generator derives: identifiers from anything the
 * document names, collisions after normalisation, and method names.
 */

import { existsSync, readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join } from 'node:path';
import { Node, Project } from 'ts-morph';
import { afterAll, describe, expect, it } from 'vitest';
import { API_CLIENT_MEMBERS } from '../../src/analysis/clientNames';
import { EXIT_CODES } from '../../src/api/errors';
import {
  generateCold,
  removeDirectories,
  runGenerated,
} from '../support/generation';
import { generateCompiling, generateFailing } from '../support/probes';
import { document, getOperation } from '../support/specs';

describe('names that are not identifiers', () => {
  it('turns path parameters and schema names into identifiers', async () => {
    const spec = document({});
    spec.paths['/items/{item-id}'] = getOperation(
      'getItem',
      { $ref: '#/components/schemas/Page«User»' },
      {
        parameters: [
          {
            name: 'item-id',
            in: 'path',
            required: true,
            schema: { type: 'string' },
          },
        ],
      },
    );
    spec.components.schemas['Page«User»'] = {
      type: 'object',
      properties: { first: { $ref: '#/components/schemas/1stThing' } },
      required: ['first'],
    };
    spec.components.schemas['1stThing'] = { type: 'string' };
    const { read } = await generateCompiling(
      spec,
      `import { ItemsApiClient, type PageUser, type _1stThing } from './out/index.js';
       declare const client: ItemsApiClient;
       const page: Promise<PageUser> = client.getItem('id-1');
       const first: _1stThing = 'x';
       void page; void first;`,
    );
    expect(read('itemsApiClient.ts')).toContain(
      "@path('item-id') itemId: string",
    );
  });

  it('keeps the acronyms of type names as the document writes them', async () => {
    const spec = document({
      '/tools': getOperation('listTools', {
        $ref: '#/components/schemas/MCPListTools',
      }),
    });
    spec.components.schemas.MCPListTools = {
      type: 'object',
      properties: {
        tools: {
          type: 'array',
          items: { $ref: '#/components/schemas/MCPTool' },
        },
      },
      required: ['tools'],
    };
    spec.components.schemas.MCPTool = {
      type: 'object',
      properties: { name: { type: 'string' } },
      required: ['name'],
    };
    const { read } = await generateCompiling(
      spec,
      `import type { MCPListTools, MCPTool } from './out/index.js';
       const tool: MCPTool = { name: 'search' };
       const tools: MCPListTools = { tools: [tool] };
       void tools;`,
    );
    expect(read('types.ts')).toContain('export interface MCPListTools {');
    expect(read('types.ts')).not.toContain('Mcp');
  });
});

describe('names that collide after normalisation', () => {
  it('fails on schemas that generate the same model', async () => {
    const message = await generateFailing(
      document(
        { '/items': getOperation('list') },
        {
          'Foo-Bar': { type: 'object', properties: { a: { type: 'string' } } },
          FooBar: { type: 'object', properties: { b: { type: 'string' } } },
        },
      ),
    );
    expect(message).toContain('Foo-Bar, FooBar → /FooBar');
  });

  it('keeps enum values that normalise alike as distinct members', async () => {
    const { read } = await generateCompiling(
      document(
        { '/items': getOperation('list', { $ref: '#/components/schemas/S' }) },
        {
          S: {
            type: 'string',
            enum: ['in-progress', 'IN_PROGRESS', 'inProgress'],
          },
        },
      ),
      `import { S } from './out/index.js';
       const values: string[] = [S.IN_PROGRESS, S['IN_PROGRESS'], S.inProgress];
       void values;`,
    );
    expect(read('types.ts')).toContain("IN_PROGRESS = 'in-progress'");
    expect(read('types.ts')).toContain("inProgress = 'inProgress'");
  });

  it('fails on two operations of one client that name the same method', async () => {
    const message = await generateFailing(
      document({
        '/a': getOperation('users.list'),
        '/b': getOperation('orders.list'),
      }),
    );
    expect(message).toBe(
      'Operations "orders.list" and "users.list" of tag "Items" both generate the method ItemsApiClient.list(). Name one of them with apiClients["Items"].methodNames in the generator configuration, or with the x-fetcher-method extension.',
    );
  });

  it('resolves a method name clash through the configuration', async () => {
    const { read } = await generateCompiling(
      document({
        '/a': getOperation('users.list'),
        '/b': getOperation('orders.list'),
      }),
      undefined,
      {
        apiClients: { Items: { methodNames: { 'orders.list': 'listOrders' } } },
      },
    );
    expect(read('itemsApiClient.ts')).toContain('listOrders(');
  });

  it('gives tags that name the same client distinct classes, with a warning', async () => {
    const spec = document({
      '/a': { get: { ...getOperation('a').get, tags: ['user-controller'] } },
      '/b': { get: { ...getOperation('b').get, tags: ['UserController'] } },
    });
    const { logger, read } = await generateCompiling(spec);
    expect(read('userControllerApiClient.ts')).toContain('b(');
    expect(read('userController2ApiClient.ts')).toContain('a(');
    expect(logger.warnings).toContain(
      'Tags UserController and user-controller both name the API client UserControllerApiClient; user-controller generates UserController2ApiClient.',
    );
  });

  it('leaves names two packages both export out of their common index', async () => {
    const { logger, read } = await generateCompiling(
      document(
        {
          '/a': getOperation('a', { $ref: '#/components/schemas/com.a.User' }),
          '/b': getOperation('b', { $ref: '#/components/schemas/com.b.User' }),
        },
        {
          'com.a.User': {
            type: 'object',
            properties: { a: { type: 'string' } },
          },
          'com.b.User': {
            type: 'object',
            properties: { b: { type: 'string' } },
          },
        },
      ),
    );
    expect(read('com/index.ts')).not.toContain('export *');
    expect(logger.warnings.join('\n')).toContain('User is exported by both');
  });
});

describe('method names', () => {
  it('derives names from the operationId alone', async () => {
    const { read } = await generateCompiling(
      document({
        '/a': getOperation('delete_user_by_id'),
        '/b': getOperation('get_user_by_id'),
        '/c': getOperation('getUser_1'),
        '/d': getOperation('users.list'),
      }),
    );
    const client = read('itemsApiClient.ts');
    for (const name of [
      'deleteUserById(',
      'getUserById(',
      'getUser1(',
      'list(',
    ]) {
      expect(client).toContain(name);
    }
  });

  it('never renames an existing method when an operation is added', async () => {
    const methods = (source: string) =>
      [...source.matchAll(/^ {2}(\w+)\(/gm)].map(match => match[1]);
    const before = await generateCompiling(
      document({ '/a': getOperation('users.getProfile') }),
    );
    const after = await generateCompiling(
      document({
        '/a': getOperation('users.getProfile'),
        '/b': getOperation('getProfileV2'),
      }),
    );
    expect(methods(after.read('itemsApiClient.ts'))).toEqual(
      expect.arrayContaining(methods(before.read('itemsApiClient.ts'))),
    );
  });
});

describe('names no API client method takes', () => {
  const directories: string[] = [];
  afterAll(() => removeDirectories(directories));

  /** The operationId each name is derived from. */
  const DERIVED: Record<string, string> = {
    constructor: 'thing.constructor',
    apiMetadata: 'thing.api_metadata',
    beforeExecute: 'thing.before_execute',
    afterExecute: 'thing.after_execute',
    requestExecutors: 'thing.request_executors',
    then: 'thing.then',
    toString: 'thing.to_string',
    valueOf: 'thing.value_of',
    toJSON: 'thing.to_j_s_o_n',
    toLocaleString: 'thing.to_locale_string',
  };

  /**
   * What each major of `@ahoo-wang/fetcher-decorator` in the peer range reads
   * on the client while one of its methods runs. CI runs the floor (5.1.5) and
   * the current peer (8.x); 6.x is read from its published code.
   */
  const READ_BY_DECORATORS: Record<string, readonly string[]> = {
    '5': ['apiMetadata', 'beforeExecute', 'afterExecute', 'requestExecutors'],
    '6': ['apiMetadata', 'beforeExecute', 'afterExecute'],
    '8': ['apiMetadata', 'beforeExecute', 'afterExecute'],
  };

  /** The major of `@ahoo-wang/fetcher-decorator` the tests run on. */
  const decoratorMajor = (): string => {
    let dir = dirname(
      createRequire(import.meta.url).resolve('@ahoo-wang/fetcher-decorator'),
    );
    while (!existsSync(join(dir, 'package.json'))) dir = dirname(dir);
    const { version } = JSON.parse(
      readFileSync(join(dir, 'package.json'), 'utf8'),
    ) as { version: string };
    return version.split('.')[0];
  };

  /** How the language calls each name on an object whose caller never names it. */
  const IMPLICIT_CALLS: Record<string, (target: object) => unknown> = {
    then: (target: object) => Promise.resolve(target),
    toString: (target: object) => String(target),
    valueOf: (target: object) => Number(target),
    toJSON: (target: object) => JSON.stringify(target),
    toLocaleString: (target: object) => [target].toLocaleString(),
  };

  it('lists every member the generated class holds and every name called on it unnamed', async () => {
    const { read, dir } = await generateCompiling(
      document({ '/a': getOperation('search') }),
    );
    const classDeclaration = new Project({ useInMemoryFileSystem: true })
      .createSourceFile('/client.ts', read('itemsApiClient.ts'))
      .getClassOrThrow('ItemsApiClient');
    const held = [
      ...(classDeclaration.getConstructors().length > 0 ? ['constructor'] : []),
      ...classDeclaration
        .getConstructors()
        .flatMap(ctor => ctor.getParameters())
        .filter(parameter => parameter.isParameterProperty())
        .map(parameter => parameter.getName()),
      ...classDeclaration
        .getMembers()
        .filter(member => !Node.isConstructorDeclaration(member))
        .map(member => (member as unknown as { getName(): string }).getName())
        .filter(name => name !== 'search'),
    ];
    for (const [name, call] of Object.entries(IMPLICIT_CALLS)) {
      const calls: string[] = [];
      await call({
        [name](...args: unknown[]) {
          calls.push(name);
          if (name === 'then') (args[0] as (value: unknown) => void)(1);
          return name === 'valueOf' || name === 'toJSON' ? 1 : 'text';
        },
      });
      expect(calls, name).toEqual([name]);
    }
    // What the decorators read on the client while one method runs.
    const readByRuntime: string[] = JSON.parse(
      runGenerated(
        dir,
        `const { ItemsApiClient } = await import('./out/index.js');
const read = new Set();
const client = new Proxy(new ItemsApiClient({ fetcher: new Fetcher({ baseURL: 'http://api.test' }) }), {
  get(target, key, receiver) {
    if (typeof key === 'string') read.add(key);
    return Reflect.get(target, key, receiver);
  },
});
await client.search();
console.log(JSON.stringify([...read].filter(key => key !== 'search')));`,
      ),
    );
    // Exactly what the table says this major reads: a member the decorators
    // read that the table (and so the list) lacks fails here.
    expect([...new Set(readByRuntime)].sort()).toEqual(
      [...(READ_BY_DECORATORS[decoratorMajor()] ?? [])].sort(),
    );
    // Each name is the class's own, read by some major, or the language's.
    expect([...API_CLIENT_MEMBERS].sort()).toEqual(
      [
        ...new Set([
          ...held,
          ...Object.values(READ_BY_DECORATORS).flat(),
          ...Object.keys(IMPLICIT_CALLS),
        ]),
      ].sort(),
    );
    expect(Object.keys(DERIVED).sort()).toEqual([...API_CLIENT_MEMBERS].sort());
  });

  const rows = API_CLIENT_MEMBERS.flatMap(name => [
    {
      name,
      source: 'methodNames',
      operation: getOperation('a'),
      config: { apiClients: { Items: { methodNames: { a: name } } } },
      operationId: 'a',
    },
    {
      name,
      source: 'x-fetcher-method',
      operation: getOperation('a', undefined, { 'x-fetcher-method': name }),
      config: undefined,
      operationId: 'a',
    },
    {
      name,
      source: 'the operationId',
      operation: getOperation(DERIVED[name]),
      config: undefined,
      operationId: DERIVED[name],
    },
  ]);

  it.each(rows)(
    'refuses $name named by $source, and writes nothing',
    async ({ name, operation, config, operationId }) => {
      const result = await generateCold(
        document({ '/a': operation }),
        directories,
        config,
      );
      expect(result.exitCode).toBe(EXIT_CODES.specification);
      expect(result.errors).toEqual([
        `Operation "${operationId}" of tag "Items" generates the method ItemsApiClient.${name}(), a name no API client's method may take. Name it with apiClients["Items"].methodNames["${operationId}"] in the generator configuration.`,
      ]);
      expect(existsSync(result.output)).toBe(false);
    },
  );

  it.each(['toString', 'constructor', 'valueOf'])(
    'refuses an operationId %s that names no methodNames entry for what it is',
    async operationId => {
      const result = await generateCold(
        document({ '/a': getOperation(operationId) }),
        directories,
        { apiClients: { Items: { methodNames: { other: 'other' } } } },
      );
      expect(result.errors).toEqual([
        `Operation "${operationId}" of tag "Items" generates the method ItemsApiClient.${operationId}(), a name no API client's method may take. Name it with apiClients["Items"].methodNames["${operationId}"] in the generator configuration.`,
      ]);
    },
  );

  it.each(['hasOwnProperty', 'isPrototypeOf'])(
    'generates an operationId %s beside methodNames entries',
    async operationId => {
      const { read } = await generateCompiling(
        document({ '/a': getOperation(operationId) }),
        undefined,
        { apiClients: { Items: { methodNames: { other: 'other' } } } },
      );
      expect(read('itemsApiClient.ts')).toContain(`  ${operationId}(`);
    },
  );

  it('generates the operation once methodNames names it another way', async () => {
    const { read } = await generateCompiling(
      document({
        '/a': getOperation('a', undefined, { 'x-fetcher-method': 'then' }),
      }),
      undefined,
      { apiClients: { Items: { methodNames: { a: 'thenDo' } } } },
    );
    expect(read('itemsApiClient.ts')).toContain('  thenDo(');
  });
});
