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
 * Client tools validate their own arguments against their `parameters` schema
 * through `schemaIssues`, refusing unknown keys while keeping null pass-over,
 * runtime clamping, forbidden-key refusal, and wrong-name hints (#10567).
 */

import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { createWowClientTools } from '../../src/client.js';
import { testFetcher } from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

function makeTools() {
  const services = { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } };
  const tools = createWowClientTools({
    services,
    profile: 'operator',
    includeCatalogTool: true,
    commandPolicy: {
      enabled: true,
      allowedCommands: ['crm.customer.CreateCustomer'],
    },
    routePolicy: {
      enabled: true,
      allowedRoutes: ['crm:customerSummary'],
    },
  });
  return {
    catalog: tools.find(t => t.name === 'catalog_discover')!,
    query: tools.find(t => t.name === 'wow_query')!,
    aggregate: tools.find(t => t.name === 'wow_aggregate')!,
    command: tools.find(t => t.name === 'wow_command_execute')!,
    route: tools.find(t => t.name === 'wow_service_route')!,
  };
}

const ctx = {
  signal: new AbortController().signal,
  confirmedAt: Date.now(),
};

describe('client tools refuse arguments outside their parameters schema (#10567)', () => {
  it('refuses unknown keys on catalog_discover, wow_command_execute, and wow_service_route', async () => {
    const { catalog, command, route } = makeTools();

    const catalogRes = (await catalog.execute(
      { action: 'list', extraKey: 'ignored-before' },
      ctx,
    )) as ToolJsonObject;
    expect(catalogRes).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(catalogRes.message).toContain('extraKey');

    const commandRes = (await command.execute(
      {
        command: 'crm.customer.CreateCustomer',
        body: { name: 'Alice', email: 'a@example.com' },
        extraKey: 'ignored-before',
      },
      ctx,
    )) as ToolJsonObject;
    expect(commandRes).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(commandRes.message).toContain('extraKey');

    const routeRes = (await route.execute(
      {
        context: 'crm',
        route: 'customerSummary',
        extraKey: 'ignored-before',
      },
      ctx,
    )) as ToolJsonObject;
    expect(routeRes).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(routeRes.message).toContain('extraKey');
  });

  it('rejects stringified integers for tool integer parameters (strictNumbers)', async () => {
    const { catalog, command } = makeTools();

    const catalogRes = (await catalog.execute(
      { action: 'list', limit: '10' },
      ctx,
    )) as ToolJsonObject;
    expect(catalogRes).toMatchObject({ ok: false, code: 'invalid_arguments' });

    const commandRes = (await command.execute(
      {
        command: 'crm.customer.CreateCustomer',
        body: { name: 'Alice', email: 'a@example.com' },
        expectedVersion: '1',
      },
      ctx,
    )) as ToolJsonObject;
    expect(commandRes).toMatchObject({ ok: false, code: 'invalid_arguments' });
  });

  it('continues passing over null for service, context, keyword, and preferForm and clamping catalog limit > 100', async () => {
    const { catalog, command } = makeTools();

    const listRes = (await catalog.execute(
      {
        action: 'list',
        service: null,
        context: null,
        keyword: null,
        limit: 500,
      },
      ctx,
    )) as ToolJsonObject;
    expect(listRes.ok).not.toBe(false);

    const cmdRes = (await command.execute(
      {
        command: 'crm.customer.CreateCustomer',
        service: null,
        preferForm: null,
        body: { name: 'Alice', email: 'a@example.com' },
      },
      ctx,
    )) as ToolJsonObject;
    expect(cmdRes.code).not.toBe('invalid_arguments');
  });

  it('keeps forbidden-key refusal first and wrong-name hints intact', async () => {
    const { catalog, command } = makeTools();

    const forbidden = (await catalog.execute(
      { action: 'list', headers: { Authorization: 'x' }, extraKey: 1 },
      ctx,
    )) as ToolJsonObject;
    expect(forbidden).toMatchObject({ ok: false, code: 'forbidden_argument' });

    const targetTypo = (await catalog.execute(
      {
        action: 'model_descriptor',
        target: { kind: 'snapshot', context: 'crm', name: 'customer' },
      },
      ctx,
    )) as ToolJsonObject;
    expect(targetTypo).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(targetTypo.message).toContain('not "target"');

    const waitTypo = (await command.execute(
      { command: 'crm.customer.CreateCustomer', waitStage: 'committed' },
      ctx,
    )) as ToolJsonObject;
    expect(waitTypo).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(waitTypo.message).toContain('not "waitStage"');
  });

  it('refuses blank target.context/name, stringified query/aggregate integers, and fromVersion > toVersion', async () => {
    const { query, aggregate } = makeTools();
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };

    for (const badTarget of [
      { kind: 'snapshot', context: '', name: 'n' },
      { kind: 'snapshot', context: 'c', name: '   ' },
    ]) {
      expect(
        await query.execute({ target: badTarget, mode: 'list' }, ctx),
      ).toMatchObject({ ok: false, code: 'invalid_arguments' });
      expect(
        await aggregate.execute(
          { target: badTarget, metrics: [{ type: 'count', alias: 'c' }] },
          ctx,
        ),
      ).toMatchObject({ ok: false, code: 'invalid_arguments' });
    }

    expect(
      await query.execute(
        { target, mode: 'list', pagination: { size: '10' } },
        ctx,
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    expect(
      await aggregate.execute(
        {
          target,
          metrics: [{ type: 'count', alias: 'c' }],
          limit: '10',
        },
        ctx,
      ),
    ).toMatchObject({ ok: false, code: 'validation_failed' });

    expect(
      await query.execute(
        {
          target,
          mode: 'trace',
          aggregateId: 'c-1',
          stateOptions: { fromVersion: 5, toVersion: 2 },
        },
        ctx,
      ),
    ).toMatchObject({
      ok: false,
      code: 'validation_failed',
      message: expect.stringContaining('fromVersion (5) must not exceed'),
    });
  });

  it('refuses null on read arguments of wow_query and wow_aggregate before I/O', async () => {
    const { query, aggregate } = makeTools();
    const target = { kind: 'snapshot', context: 'crm', name: 'customer' };
    const metrics = [{ type: 'count', alias: 'c' }];

    const badQueries: ToolJsonObject[] = [
      { target, mode: 'state', aggregateId: 'c-1', stateOptions: null },
      {
        target,
        mode: 'trace',
        aggregateId: 'c-1',
        stateOptions: { limit: null },
      },
      { target, mode: 'list', sort: null },
      { target, mode: 'list', projection: null },
      { target, mode: 'list', deletion: null },
      { target, mode: 'list', filter: null },
      { target, mode: 'list', pagination: null },
    ];
    for (const badQuery of badQueries) {
      const res = (await query.execute(badQuery, ctx)) as ToolJsonObject;
      expect(res).toMatchObject({ ok: false, code: 'validation_failed' });
    }

    for (const [key, expectedCode] of [
      ['deletion', 'validation_failed'],
      ['filter', 'validation_failed'],
      ['elements', 'validation_failed'],
      ['groupBy', 'validation_failed'],
      ['having', 'validation_failed'],
      ['sort', 'validation_failed'],
      ['limit', 'validation_failed'],
      ['suggestChart', 'invalid_arguments'],
    ] as const) {
      const res = (await aggregate.execute(
        { target, metrics, [key]: null },
        ctx,
      )) as ToolJsonObject;
      expect(res).toMatchObject({ ok: false, code: expectedCode });
    }
  });
});
