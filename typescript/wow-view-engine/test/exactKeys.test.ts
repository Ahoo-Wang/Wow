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

import { Fetcher } from '@ahoo-wang/fetcher';
import { DatasetClient, QueryModelClient } from '@ahoo-wang/wow-client';
import {
  AggregationGroupType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { drillConditions } from '../src/analysis/index.js';
import {
  builtinFieldKindRegistry,
  compileFilter,
  DEFAULT_RUNTIME_LIMITS,
  type FilterNode,
} from '../src/index.js';
import { dataViewRuntime } from '../src/runtime/recordRuntime.js';
import type { RecordDataViewRuntime } from '../src/runtime/recordRuntime.js';
import { RequestRunner } from '../src/runtime/requestRunner.js';
import { recordSource, type ViewSource } from '../src/runtime/source.js';
import { formatMessage } from '../src/ui/kit/messages.js';
import { cellText } from '../src/ui/kit/display.js';
import { en } from '../src/ui/messages/en.js';
import type { MessageFormatters } from '../src/ui/index.js';
import {
  analysisConfig,
  ordersDefinition,
  recordConfig,
  testEnvironment,
  testLabels,
} from './fixtures.js';

/**
 * A row key, or a group, past 2^53 goes back to the source as the number
 * the server compares its field with (#7320). wow-client reads an int64
 * field as its exact text (`'9007199254740993'`), and the engine hands that
 * text back in an `EQ`: a record read or a drill on such a key was sent a
 * JSON string, which the server refuses for an integer field (`400
 * wow.query.value-mismatch`). The source is wow-client's own query client,
 * marked as a generated one is.
 */

const KEY = '9007199254740993';

afterEach(() => vi.unstubAllGlobals());

/** wow-client's query client over a stubbed fetch, `id` an int64; the bodies it sent. */
function exactSource() {
  const bodies: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (_: RequestInfo | URL, init?: RequestInit) => {
      bodies.push(String(init?.body));
      return new Response(`{"total":1,"list":[{"id":${KEY},"amount":1}]}`, {
        headers: { 'Content-Type': 'application/json' },
      });
    }),
  );
  const source = new QueryModelClient<Record<string, unknown>>(
    '/shop/order/snapshot/query',
    { fetcher: new Fetcher({ baseURL: 'http://shop.test', headers: {} }) },
    { id: true },
  );
  return { source, bodies };
}

/**
 * A dataset's client, no marks given, over a stubbed fetch: its descriptor
 * declares `id` an integer (#8975); its page holds two ids that differ by
 * one past 2^53. The bodies it posted.
 */
function datasetSource() {
  const bodies: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (_: RequestInfo | URL, init?: RequestInit) => {
      if ((init?.method ?? 'GET') === 'GET') {
        return new Response(
          JSON.stringify({
            model: 'dataset',
            fields: [
              { path: 'id', types: ['integer'], kind: 'scalar', aliases: [] },
            ],
            elements: [],
            dynamic: [],
          }),
          { headers: { 'Content-Type': 'application/json' } },
        );
      }
      bodies.push(String(init?.body));
      return new Response(
        `{"total":2,"list":[{"id":${KEY},"amount":1},{"id":9007199254740992,"amount":2}]}`,
        { headers: { 'Content-Type': 'application/json' } },
      );
    }),
  );
  const source = new DatasetClient({
    fetcher: new Fetcher({ baseURL: 'http://shop.test', headers: {} }),
  }).dataset('shop', 'orders');
  return { source, bodies };
}

function runtimeOver(source: ViewSource): RecordDataViewRuntime {
  return dataViewRuntime({
    id: 'runtime-1',
    definition: ordersDefinition(),
    config: recordConfig(),
    title: 'Mine',
    scope: 'personal',
    saved: null,
    kinds: builtinFieldKindRegistry,
    limits: DEFAULT_RUNTIME_LIMITS,
    environment: testEnvironment().environment,
    source: recordSource(source),
    runner: new RequestRunner(),
    labels: testLabels(),
  }) as RecordDataViewRuntime;
}

describe('an int64 key read as exact text', () => {
  it('is sent back as a number when a record is read whole by it', async () => {
    const { source, bodies } = exactSource();
    const runtime = runtimeOver(source);

    await expect(runtime.fetchRecord(KEY)).resolves.toMatchObject({
      id: KEY,
    });
    expect(bodies[bodies.length - 1]).toContain(`"field":"id","value":${KEY}`);
  });

  it('is sent back as a number when its group is drilled', async () => {
    const { source, bodies } = exactSource();
    const definition = ordersDefinition();
    const conditions = drillConditions(
      analysisConfig({
        groups: [
          { alias: 'order', field: 'id', type: AggregationGroupType.TERMS },
        ],
      }),
      definition.fields,
      builtinFieldKindRegistry,
      { order: KEY },
      { timeZone: 'UTC' },
    ) as FilterNode[];
    const compiled = compileFilter(
      definition.fields,
      { op: 'and', children: conditions },
      builtinFieldKindRegistry,
      { now: new Date(0), timeZone: 'UTC' },
    );
    expect(compiled).toEqual({
      op: FilterOperator.EQ,
      field: 'id',
      value: KEY,
    });

    await source.paged({ filter: compiled });

    expect(bodies[bodies.length - 1]).toContain(`"value":${KEY}`);
  });
});

describe("a dataset's integer id, read as its descriptor declares it (#8975)", () => {
  const words: MessageFormatters = {
    label: key => formatMessage(en, key),
    say: value => value,
    issue: () => '',
    issues: () => '',
  };

  it('shows every digit in its cell, and goes back as the number it spells', async () => {
    const { source, bodies } = datasetSource();
    const page = await recordSource(source).paged({
      filter: { op: FilterOperator.MATCH_ALL },
    } as never);
    expect(
      page.list.map(row =>
        cellText(row.id, { kind: 'number' }, words, {
          locale: 'en-GB',
          timeZone: 'UTC',
        }),
      ),
    ).toEqual(['9007199254740993', '9007199254740992']);

    await expect(runtimeOver(source).fetchRecord(KEY)).resolves.toMatchObject({
      id: KEY,
    });
    expect(bodies[bodies.length - 1]).toContain(`"field":"id","value":${KEY}`);
  });
});
