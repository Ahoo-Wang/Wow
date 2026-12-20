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
 * A context's service routes, as `emitters/manifest/serviceRoutes.ts` writes
 * them.
 */

import { describe, expect, it } from 'vitest';
import { generateCompiling } from '../../support/probes';

describe('the service routes of a context', () => {
  it('imports nothing for a parameter whose type names no type', async () => {
    const { read } = await generateCompiling({
      format: 1,
      contexts: [
        {
          name: 'probe',
          aggregates: [],
          routes: [
            {
              name: 'page',
              route: { method: 'GET', path: '/probe/pages/{number}' },
              parameters: [
                {
                  name: 'number',
                  in: 'path',
                  schema: { const: 1 },
                  required: true,
                },
              ],
              response: { type: 'string' },
            },
          ],
        },
      ],
      $defs: {},
    });
    const routes = read('probe/routes.ts');
    expect(routes).toContain(
      'page(number: 1, options?: ServiceRouteOptions): Promise<string>',
    );
    expect(routes).not.toMatch(/from '\.\/types\.js'/);
  });

  // The types a route names were once found by an ASCII identifier pattern
  // over its type text, which cut `Bestellübersicht` in two and found
  // nothing of a CJK name (#9888).
  it.each([
    ['German', 'Bestellübersicht', 'Bestellstatus'],
    ['CJK', '订单概览', '订单状态'],
    ['ASCII', 'OrderSummary', 'OrderStatus'],
  ])(
    'imports the %s $defs types its request, its answer and its parameter name',
    async (_, summary, status) => {
      const { read } = await generateCompiling(
        {
          format: 1,
          contexts: [
            {
              name: 'probe',
              aggregates: [],
              routes: [
                {
                  name: 'summarize',
                  route: { method: 'POST', path: '/probe/summaries/{status}' },
                  parameters: [
                    {
                      name: 'status',
                      in: 'path',
                      schema: { $ref: `#/$defs/shop.${status}` },
                      required: true,
                    },
                  ],
                  request: { $ref: `#/$defs/shop.${summary}` },
                  response: {
                    type: 'array',
                    items: { $ref: `#/$defs/shop.${summary}` },
                  },
                },
              ],
            },
          ],
          $defs: {
            [`shop.${summary}`]: {
              type: 'object',
              properties: { total: { type: 'string' } },
              required: ['total'],
            },
            [`shop.${status}`]: { type: 'string', enum: ['OPEN', 'PAID'] },
          },
        },
        `import type { ${summary} } from './out/probe/types.js';
import type { ProbeRoutes } from './out/probe/routes.js';
declare const routes: ProbeRoutes;
export const answer: Promise<${summary}[]> = routes.summarize('PAID', { total: '1' });
`,
      );
      const routes = read('probe/routes.ts');
      expect(routes).toContain(
        `import type { ${[summary, status].sort().join(', ')} } from './types.js';`,
      );
      expect(routes).toContain(
        `summarize(status: ${status}, body: ${summary}, options?: ServiceRouteOptions): Promise<${summary}[]>`,
      );
    },
  );

  // A type with read-only and write-only properties is named apart at input
  // and at read, and a route imports each by the name its position gives it.
  it('imports the input and read names of a non-ASCII type and a non-ASCII query parameter type', async () => {
    const { read } = await generateCompiling(
      {
        format: 1,
        contexts: [
          {
            name: 'probe',
            aggregates: [],
            routes: [
              {
                name: 'summarize',
                route: { method: 'POST', path: '/probe/summaries/{status}' },
                parameters: [
                  {
                    name: 'status',
                    in: 'path',
                    schema: { $ref: '#/$defs/shop.状态' },
                    required: true,
                  },
                  {
                    name: 'filter',
                    in: 'query',
                    schema: { $ref: '#/$defs/shop.Größe' },
                    required: false,
                  },
                ],
                request: { $ref: '#/$defs/shop.Bestellübersicht' },
                response: { $ref: '#/$defs/shop.Bestellübersicht' },
              },
            ],
          },
        ],
        $defs: {
          'shop.Bestellübersicht': {
            type: 'object',
            properties: {
              id: { type: 'string', readOnly: true },
              secret: { type: 'string', writeOnly: true },
              total: { type: 'string' },
            },
            required: ['total'],
          },
          'shop.状态': { type: 'string', enum: ['OPEN'] },
          'shop.Größe': { type: 'string', enum: ['S', 'M'] },
        },
      },
      `import type { BestellübersichtRead } from './out/probe/types.js';
import type { ProbeRoutes } from './out/probe/routes.js';
declare const routes: ProbeRoutes;
export const answer: Promise<BestellübersichtRead> = routes.summarize('OPEN', { total: '1', secret: 's' }, { filter: 'S' });
`,
    );
    const routes = read('probe/routes.ts');
    expect(routes).toContain(
      "import type { BestellübersichtInput, BestellübersichtRead, Größe, 状态 } from './types.js';",
    );
    expect(routes).toContain(
      'summarize(status: 状态, body: BestellübersichtInput, query?: { readonly filter?: Größe; }, options?: ServiceRouteOptions): Promise<BestellübersichtRead>',
    );
  });
});
