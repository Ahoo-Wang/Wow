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
 * Two runs of a Manifest that could not end well (#7513). A service whose
 * two contexts share an aggregate name, which the Manifest merger allows,
 * got a warning for every name the root index leaves out by design, so
 * `--strict` (exit 4 on any warning) could never pass for it. A member the
 * Manifest's schema requires and the generator reads, an access attribute's
 * `type` or a route parameter's `in`, was read as known when absent: an
 * access attribute crashed the run (a `TypeError`, exit 1) and a route
 * parameter became a query parameter.
 */

import { afterAll, describe, expect, it } from 'vitest';
import { removeDirectories } from '../support/generation';
import { schema } from '../support/manifestProbes';
import { generateCompiling, generateFailing } from '../support/probes';

const directories: string[] = [];
afterAll(() => removeDirectories(directories));

/** A context `name` with the aggregate `thing`, its aggregate's members `members`. */
const context = (name: string, members: Record<string, unknown> = {}) => ({
  name,
  aggregates: [
    { name: 'thing', state: { schema: schema('a.ThingState') }, ...members },
  ],
});

/** A Manifest of `contexts`, and of the context's routes `routes`. */
const manifest = (contexts: unknown[]) => ({
  format: 1,
  service: { name: 'probe-service' },
  contexts,
  $defs: {
    'a.ThingState': { type: 'object', properties: { n: { type: 'integer' } } },
  },
});

describe('a Manifest', () => {
  it('whose two contexts share an aggregate name generates with no warning, the root index leaving the shared names out', async () => {
    // Each context's index exports its own, as the generated-output page says.
    const result = await generateCompiling(
      manifest([context('left'), context('right')]),
      `import { ThingAggregate as Left } from './out/left/index.js';
       import { ThingAggregate as Right } from './out/right/index.js';
       void [Left, Right];`,
    );
    directories.push(result.dir);
    // --strict exits 4 on any warning (runGenerate.test.ts).
    expect(result.logger.warnings).toEqual([]);
    expect(result.read('index.ts')).not.toContain('ThingAggregate');
  });

  it("without an access attribute's type or name, or with one that is no object, is refused naming each", async () => {
    expect(
      await generateFailing(
        manifest([
          context('probe', {
            access: [{ name: 'region' }, { type: 'string' }, 'region'],
          }),
        ]),
      ),
    ).toContain(
      'probe.thing.access[0] has no type; probe.thing.access[1] has no name; probe.thing.access[2] has no name; probe.thing.access[2] has no type',
    );
  });

  it("without a route parameter's location or name is refused naming each", async () => {
    expect(
      await generateFailing(
        manifest([
          {
            name: 'probe',
            aggregates: [],
            routes: [
              {
                name: 'pick',
                route: { method: 'GET', path: '/probe/pick/{key}' },
                parameters: [
                  { name: 'key', schema: { type: 'string' }, required: true },
                  { in: 'query', schema: { type: 'string' }, required: false },
                ],
                response: { type: 'string' },
              },
            ],
          },
        ]),
      ),
    ).toContain(
      'the route pick of probe: parameters[0] has no in; the route pick of probe: parameters[1] has no name',
    );
  });

  it('listing a route parameter twice is refused naming the route and the parameter, not as a generator bug (#9043)', async () => {
    // The generated method declared it twice and its compilation failed, exit
    // 1, asking for a report of a wow-generator bug.
    const limit = {
      name: 'limit',
      in: 'query',
      schema: { type: 'integer' },
      required: false,
    };
    expect(
      await generateFailing(
        manifest([
          {
            name: 'probe',
            aggregates: [],
            routes: [
              {
                name: 'search',
                route: { method: 'GET', path: '/probe/search' },
                parameters: [limit, limit],
                response: { type: 'object' },
              },
            ],
          },
        ]),
      ),
    ).toContain(
      'the route search of probe lists the query parameter limit twice',
    );
  });
});
