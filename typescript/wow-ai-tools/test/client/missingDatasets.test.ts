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
 * A dataset listing that misses an upstream of a federated BFF (#10374): the
 * tools name it, and say of no dataset that it does not exist while it may
 * only be missing.
 */

import { describe, expect, it } from 'vitest';
import type { DatasetList } from '@ahoo-wang/wow-client';
import { ServiceRegistry } from '../../src/client/serviceRegistry.js';
import {
  BASE_URL,
  jsonResponse,
  stubFetch,
  testFetcher,
} from '../fixtures/fetchStub.js';
import { TEST_DATASETS, TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';
import { DATASET_READS, result, signal, toolsOf } from './toolServer.js';

const LEADS = {
  name: 'crm.leads',
  context: 'crm',
  dataset: 'leads',
  path: '/api/datasets/sales/wow/dataset/crm/leads/query',
};
const WHOLE: DatasetList = { datasets: [...TEST_DATASETS.datasets, LEADS] };
const PARTIAL: DatasetList = { ...TEST_DATASETS, missing: ['sales'] };

/** A BFF whose listing the case sets, and what was sent to it. */
function bff(listing: DatasetList) {
  const answers = { listing };
  const { requests } = stubFetch(request => {
    const path = request.url.replace(BASE_URL, '');
    if (path === '/wow/dataset')
      return new Response(JSON.stringify(answers.listing), {
        headers: {
          'Content-Type': 'application/json',
          ...(answers.listing.missing ? {} : { ETag: '"whole"' }),
        },
      });
    return jsonResponse(
      request.method === 'GET'
        ? TEST_DESCRIPTOR
        : {
            list: [],
            limited: false,
            rows: [],
            total: 0,
            exact: true,
            count: 0,
            nextCursor: null,
          },
    );
  });
  return {
    answers,
    listings: () =>
      requests
        .filter(({ url }) => url === `${BASE_URL}/wow/dataset`)
        .map(({ headers }) => headers.get('If-None-Match')),
  };
}

const services = () => ({
  crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
});

describe('a dataset listing that misses an upstream', () => {
  it('is named by catalog_discover, beside the datasets listed', async () => {
    const { answers } = bff(PARTIAL);
    const { catalog } = toolsOf(services());
    const list = async () =>
      result(
        await catalog.execute(
          { action: 'list', scope: 'datasets' },
          { signal },
        ),
      );
    const said =
      '"sales" gave no listing: datasets of theirs may exist that are not in this list.';
    const partial = await list();
    expect(partial).toMatchObject({
      ok: true,
      degraded: [
        {
          service: 'crm',
          source: 'datasets',
          reason: 'error',
          target: 'sales',
          message: said,
        },
      ],
      warnings: [`crm datasets: ${said}`],
    });
    expect(partial.datasets).toHaveLength(2);

    answers.listing = WHOLE;
    const whole = await list();
    expect(whole.datasets).toHaveLength(3);
    expect(whole).not.toHaveProperty('degraded');
    expect(whole).not.toHaveProperty('warnings');
  });

  for (const { what, read } of DATASET_READS) {
    it(`${what} says of no dataset that it was not found, and finds it once listed`, async () => {
      const { answers } = bff(PARTIAL);
      const tools = toolsOf(services());
      const target = { kind: 'dataset', context: 'crm', name: 'leads' };
      const refused = result(await read(tools, target));
      expect(refused).toMatchObject({
        ok: false,
        code: 'failed',
        message:
          'Dataset "crm.leads" is not among those service "crm" lists, but "sales" gave no listing: it may be one of theirs.',
      });
      expect(JSON.stringify(refused)).not.toMatch(/not.found/i);
      // One the listing holds is read as ever.
      const listed = { ...target, name: 'orders_wide' };
      expect(result(await read(tools, listed))).toMatchObject({ ok: true });

      answers.listing = WHOLE;
      expect(result(await read(tools, target))).toMatchObject({ ok: true });
      expect(
        result(await read(tools, { ...target, name: 'gone' })),
      ).toMatchObject({ ok: false, code: 'not_found' });
    });
  }

  it('takes the place of no whole listing: that one is held, and asked with again', async () => {
    const { answers, listings } = bff(WHOLE);
    const registry = new ServiceRegistry(services());
    await registry.listDatasets('crm');
    answers.listing = PARTIAL;
    expect((await registry.listDatasets('crm')).missing).toEqual(['sales']);
    expect(
      (await registry.findModel('crm', 'dataset', 'crm', 'leads')).entry?.path,
    ).toBe(LEADS.path);
    await registry.listDatasets('crm');
    expect(listings()).toEqual([null, '"whole"', '"whole"']);
  });
});

describe('a dataset resolved from a listing that misses an upstream (#10822)', () => {
  const ORDERING_ORDERS = {
    name: 'shop.orders',
    context: 'shop',
    dataset: 'orders',
    path: '/api/datasets/ordering/wow/dataset/shop/orders/query',
  };
  const CATALOG_ORDERS = {
    name: 'shop.orders',
    context: 'shop',
    dataset: 'orders',
    path: '/api/datasets/catalog/wow/dataset/shop/orders/query',
  };
  const PARTIAL_SAME_NAME: DatasetList = {
    datasets: [CATALOG_ORDERS],
    missing: ['ordering'],
  };
  const WHOLE_SAME_NAME: DatasetList = {
    datasets: [ORDERING_ORDERS, CATALOG_ORDERS],
  };

  for (const { what, read } of DATASET_READS) {
    it(`${what} warns about missing upstreams when resolving a listed dataset, and stops once the listing is whole`, async () => {
      const { answers } = bff(PARTIAL_SAME_NAME);
      const tools = toolsOf(services());
      const target = { kind: 'dataset', context: 'shop', name: 'orders' };

      const whileDown = result(await read(tools, target));
      expect(whileDown).toMatchObject({ ok: true });
      expect(whileDown.warnings).toEqual([
        expect.stringContaining('"ordering"'),
      ]);

      answers.listing = WHOLE_SAME_NAME;
      const recovered = result(await read(tools, target));
      expect(recovered).toMatchObject({ ok: true });
      expect(recovered).not.toHaveProperty('warnings');
    });
  }

  it('carries missingUpstreams on findModel and does not cache the fallback descriptor across upstream recovery', async () => {
    let down = true;
    const described: string[] = [];
    stubFetch(request => {
      const path = request.url.replace(BASE_URL, '');
      if (path === '/wow/dataset') {
        return jsonResponse(down ? PARTIAL_SAME_NAME : WHOLE_SAME_NAME);
      }
      described.push(
        `${request.method} ${path} ${request.headers.get('If-None-Match') ?? 'none'}`,
      );
      if (path === CATALOG_ORDERS.path) {
        return new Response(
          JSON.stringify({ ...TEST_DESCRIPTOR, version: 'same-etag' }),
          {
            headers: {
              'Content-Type': 'application/json',
              ETag: '"same-etag"',
            },
          },
        );
      }
      return new Response(
        JSON.stringify({
          ...TEST_DESCRIPTOR,
          version: 'same-etag',
          fields: [
            ...TEST_DESCRIPTOR.fields,
            {
              path: 'orderingOnly',
              types: ['string'],
              kind: 'scalar',
              aliases: [],
            },
          ],
        }),
        {
          headers: {
            'Content-Type': 'application/json',
            ETag: '"same-etag"',
          },
        },
      );
    });

    const registry = new ServiceRegistry(services());
    const partialModel = await registry.findModel(
      'crm',
      'dataset',
      'shop',
      'orders',
    );
    expect(partialModel.entry?.path).toBe(CATALOG_ORDERS.path);
    expect(partialModel.missingUpstreams).toEqual(['ordering']);
    const fallbackDesc = await registry.describe('crm', partialModel);
    expect(fallbackDesc.fields.some(f => f.path === 'orderingOnly')).toBe(
      false,
    );

    down = false;
    const wholeModel = await registry.findModel(
      'crm',
      'dataset',
      'shop',
      'orders',
    );
    expect(wholeModel.entry?.path).toBe(ORDERING_ORDERS.path);
    expect(wholeModel.missingUpstreams).toBeUndefined();
    const realDesc = await registry.describe('crm', wholeModel);
    expect(realDesc.fields.some(f => f.path === 'orderingOnly')).toBe(true);
    // Ordering's describe must not reuse catalog's ETag.
    expect(described[1]).toBe(`GET ${ORDERING_ORDERS.path} none`);
  });

  it('keeps the missing-upstream warning even when querying the fallback dataset fails', async () => {
    stubFetch(request => {
      const path = request.url.replace(BASE_URL, '');
      if (path === '/wow/dataset') return jsonResponse(PARTIAL_SAME_NAME);
      if (request.method === 'GET') return jsonResponse(TEST_DESCRIPTOR);
      return new Response(JSON.stringify({ title: 'boom', status: 500 }), {
        status: 500,
        headers: { 'Content-Type': 'application/problem+json' },
      });
    });

    const tools = toolsOf(services());
    const failed = result(
      await tools.query.execute(
        {
          target: { kind: 'dataset', context: 'shop', name: 'orders' },
          mode: 'list',
        },
        { signal },
      ),
    );
    expect(failed).toMatchObject({ ok: false });
    expect(failed.warnings).toEqual([expect.stringContaining('"ordering"')]);
  });

  it('keeps the missing-upstream warning on post-findModel validation_failed answers in wow_query and wow_aggregate', async () => {
    bff(PARTIAL_SAME_NAME);
    const tools = toolsOf(services());
    const target = { kind: 'dataset', context: 'shop', name: 'orders' };

    const badQuery = result(
      await tools.query.execute(
        {
          target,
          mode: 'list',
          filter: {
            field: 'orderingOnlyField',
            operator: 'eq',
            value: 'x',
          },
        },
        { signal },
      ),
    );
    expect(badQuery).toMatchObject({ ok: false, code: 'validation_failed' });
    expect(badQuery.warnings).toEqual([expect.stringContaining('"ordering"')]);

    const badAggregate = result(
      await tools.aggregate.execute(
        {
          target,
          filter: {
            field: 'orderingOnlyField',
            operator: 'eq',
            value: 'x',
          },
          metrics: [{ type: 'count', alias: 'total' }],
        },
        { signal },
      ),
    );
    expect(badAggregate).toMatchObject({
      ok: false,
      code: 'validation_failed',
    });
    expect(badAggregate.warnings).toEqual([
      expect.stringContaining('"ordering"'),
    ]);
  });
});
