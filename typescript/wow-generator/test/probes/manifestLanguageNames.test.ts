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
 * No member of a Manifest client takes a name the language calls on it
 * without its caller naming it (#8190): a command, an aggregate or a route of
 * such a name is suffixed, as one that meets a member the class holds is, and
 * every list of reserved names holds the one list of those names.
 */

import { Node, Project } from 'ts-morph';
import { afterAll, describe, expect, it } from 'vitest';
import { COMMAND_CLIENT_MEMBERS } from '../../src/manifest/aggregates';
import {
  CONTEXT_CLIENT_MEMBERS,
  ROUTES_CLIENT_MEMBERS,
} from '../../src/manifest/names';
import { LANGUAGE_CALLED_MEMBERS } from '../../src/naming/naming';
import { removeDirectories, runGenerated } from '../support/generation';
import { manifest, schema } from '../support/manifestProbes';
import { generateCompiling } from '../support/probes';

const directories: string[] = [];
afterAll(() => removeDirectories(directories));

const EMPTY = { 'a.Empty': { type: 'object', properties: {} } };
const STATE = { schema: schema('a.ThingState') };

const capitalized = (name: string) =>
  name.charAt(0).toUpperCase() + name.slice(1);

/** An aggregate `name` with a command `Name`, sent by a route of no id. */
const aggregate = (name: string, commands: string[] = [capitalized(name)]) => ({
  name,
  state: STATE,
  commands: commands.map(command => ({
    name: command,
    schema: schema('a.Empty'),
    routes: [{ method: 'POST', path: `/probe/${name}/${command}` }],
  })),
});

const route = (name: string) => ({
  name,
  route: { method: 'GET', path: `/probe/routes/${name}` },
  parameters: [],
});

/**
 * Runs every way the language calls a member on each object `objects` names
 * without its caller naming it, and prints, per object, the requests each one
 * sent and what it threw, and the promises left rejected.
 */
const conversions = (objects: string) => `
const rejected = [];
process.on('unhandledRejection', error => rejected.push(String(error)));
const CALLS = {
  'String(x)': x => String(x),
  template: x => \`\${x}\`,
  "x + ''": x => x + '',
  'JSON.stringify(x)': x => JSON.stringify(x),
  '[x].toLocaleString()': x => [x].toLocaleString(),
  'await x': async x => { await x; },
};
const answers = {};
for (const [label, x] of Object.entries(${objects})) {
  for (const [call, run] of Object.entries(CALLS)) {
    const before = requests.length;
    let threw = null;
    try {
      await Promise.race([run(x), new Promise((_, reject) => setTimeout(() => reject(new Error('never settles')), 1000))]);
    } catch (error) {
      threw = String(error);
    }
    await new Promise(resolve => setTimeout(resolve, 20));
    answers[label + ': ' + call] = { sent: requests.length - before, threw };
  }
}
console.log(JSON.stringify({ answers, rejected }));`;

describe('the members of the Manifest clients', () => {
  it.each(LANGUAGE_CALLED_MEMBERS)(
    'take no name %s, which the language calls on the client unnamed: a command, an aggregate and a route of that name are suffixed, and no conversion sends a request',
    async name => {
      const { read, output } = await generateCompiling(
        manifest({}, EMPTY, {
          aggregates: [aggregate(name)],
          routes: [route(name)],
        }),
      );
      const type = capitalized(name);
      expect(read(`probe/client.ts`)).toContain(
        `  readonly ${name}Aggregate: {\n`,
      );
      expect(read(`probe/routes.ts`)).toMatch(
        new RegExp(`^ {2}${name}Route\\(options`, 'm'),
      );
      const commandClient = read(`probe/${name}/commandClient.ts`);
      expect(commandClient).toMatch(
        new RegExp(`^ {2}${name}Command\\(body`, 'm'),
      );
      expect(commandClient).toMatch(
        new RegExp(`^ {2}${name}CommandStream\\(body`, 'm'),
      );
      expect(commandClient).not.toMatch(new RegExp(`^ {2}${name}\\(`, 'm'));
      const { answers, rejected } = JSON.parse(
        runGenerated(
          output,
          `const { ProbeClient } = await import('./probe/index.js');
const client = new ProbeClient({ fetcher: new Fetcher({ baseURL: 'http://api.test' }) });
// Each member is there under its suffixed name.
if (typeof client.${name}Aggregate.commands.${name}Command !== 'function') throw new Error('${type}: no command method');
if (typeof client.routes.${name}Route !== 'function') throw new Error('${type}: no route method');
${conversions(`{ context: client, commands: client.${name}Aggregate.commands, routes: client.routes }`)}`,
        ),
      ) as {
        answers: Record<string, { sent: number; threw: string | null }>;
        rejected: string[];
      };
      expect(rejected).toEqual([]);
      for (const [call, answer] of Object.entries(answers)) {
        expect(answer, call).toEqual({ sent: 0, threw: null });
      }
    },
  );

  it.each(LANGUAGE_CALLED_MEMBERS)(
    'suffix %s beside a declaration that already holds its suffixed name, as every reserved name is',
    async name => {
      const { read } = await generateCompiling(
        manifest({}, EMPTY, {
          aggregates: [
            aggregate(name, [capitalized(name), `${capitalized(name)}Command`]),
            aggregate(`${name}Aggregate`, [
              `${capitalized(name)}Command`,
              capitalized(name),
            ]),
          ],
          routes: [route(name), route(`${name}Route`)],
        }),
      );
      const methods = (source: string) =>
        [...source.matchAll(/^ {2}([A-Za-z0-9_$]+)\(/gm)]
          .map(match => match[1])
          .filter(method => method !== 'constructor');
      // A command takes `Command`, then `Command2`, in the Manifest's order:
      // the first of the two takes its name, and the second the next one free.
      expect(methods(read(`probe/${name}/commandClient.ts`))).toEqual([
        `${name}Command`,
        `${name}CommandStream`,
        `${name}CommandCommand`,
        `${name}CommandCommandStream`,
      ]);
      expect(methods(read(`probe/${name}Aggregate/commandClient.ts`))).toEqual([
        `${name}Command`,
        `${name}CommandStream`,
        `${name}Command2`,
        `${name}Command2Stream`,
      ]);
      // An aggregate or a route that holds the suffixed name keeps it, and the
      // reserved one takes the suffix and the next number.
      const context = read('probe/client.ts');
      expect(context).toContain(`  readonly ${name}Aggregate2: {\n`);
      expect(context).toContain(`  readonly ${name}Aggregate: {\n`);
      expect(context).not.toMatch(new RegExp(`readonly ${name}: `));
      expect(methods(read('probe/routes.ts'))).toEqual([
        `${name}Route2`,
        `${name}Route`,
      ]);
    },
  );

  it('reserve exactly what each class holds, what its runtime reads, and every name the language calls unnamed', async () => {
    const { read, output } = await generateCompiling(
      manifest(
        {
          commands: [
            {
              name: 'Start',
              schema: schema('a.Empty'),
              routes: [{ method: 'POST', path: '/probe/thing/start' }],
            },
          ],
        },
        EMPTY,
        { routes: [route('ping')] },
      ),
    );
    // The members each class takes from the Manifest's names.
    const declared = new Set(['start', 'startStream', 'thing', 'ping']);
    const held = (file: string, className: string) => {
      const declaration = new Project({ useInMemoryFileSystem: true })
        .createSourceFile(`/${file}`, read(file))
        .getClassOrThrow(className);
      return [
        ...(declaration.getConstructors().length > 0 ? ['constructor'] : []),
        ...declaration
          .getMembers()
          .filter(member => !Node.isConstructorDeclaration(member))
          .map(member => (member as unknown as { getName(): string }).getName())
          .filter(name => !declared.has(name)),
      ];
    };
    // What the runtime reads on a generated client while one method runs.
    const readByRuntime: Record<string, string[]> = JSON.parse(
      runGenerated(
        output,
        `const { ProbeClient } = await import('./probe/index.js');
const watched = target => {
  const read = new Set();
  const proxy = new Proxy(target, {
    get(object, key, receiver) {
      if (typeof key === 'string') read.add(key);
      return Reflect.get(object, key, receiver);
    },
  });
  return { proxy, read };
};
const client = new ProbeClient({ fetcher: new Fetcher({ baseURL: 'http://api.test' }) });
const commands = watched(client.thing.commands);
await commands.proxy.start({});
const routes = watched(client.routes);
await routes.proxy.ping();
console.log(JSON.stringify({
  commands: [...commands.read].filter(key => !${JSON.stringify([...declared])}.includes(key)),
  routes: [...routes.read].filter(key => !${JSON.stringify([...declared])}.includes(key)),
}));`,
      ),
    );
    expect(readByRuntime).toEqual({
      commands: ['commands'],
      routes: ['routes'],
    });
    const expected = (...names: string[]) =>
      [...new Set([...names, ...LANGUAGE_CALLED_MEMBERS])].sort();
    expect([...COMMAND_CLIENT_MEMBERS].sort()).toEqual(
      expected(
        ...held('probe/thing/commandClient.ts', 'ThingCommandClient'),
        ...readByRuntime.commands,
      ),
    );
    expect([...CONTEXT_CLIENT_MEMBERS].sort()).toEqual(
      expected(...held('probe/client.ts', 'ProbeClient')),
    );
    expect([...ROUTES_CLIENT_MEMBERS].sort()).toEqual(
      expected(
        ...held('probe/routes.ts', 'ProbeRoutes'),
        ...readByRuntime.routes,
      ),
    );
  });
});
