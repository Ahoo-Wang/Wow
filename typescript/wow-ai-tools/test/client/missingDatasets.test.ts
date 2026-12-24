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
