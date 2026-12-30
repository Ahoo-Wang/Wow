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

import { act, cleanup, render, screen } from '@testing-library/react';
import type { Fetcher } from '@ahoo-wang/fetcher';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ViewHost, bind, createWowViewApp } from '../src/ui/index.js';
import { useBindings } from '../src/ui/workbench/ViewEngineProvider.js';
import { QueryModels } from '@ahoo-wang/wow-client/dsl';
import { ordersDescriptor } from './fixtures/descriptor.js';

afterEach(cleanup);

const descriptor = { ...ordersDescriptor(), model: QueryModels.DATASET };

/** A dataset service listing one dataset, `retail.sales`. */
function service() {
  const fetch = vi.fn(async (url: string) => {
    if (url.endsWith('/view-store/capabilities'))
      return new Response('{}', { status: 404 });
    if (url.endsWith('/wow/dataset'))
      return Response.json({
        datasets: [
          {
            name: 'retail.sales',
            context: 'retail',
            dataset: 'sales',
            title: 'Sales',
            path: '/retail/sales/query',
            version: descriptor.version,
          },
        ],
      });
    return Response.json(descriptor, {
      headers: { ETag: `"${descriptor.version}"` },
    });
  });
  return { fetch } as unknown as Fetcher;
}

function Route() {
  const binding = useBindings()('retail.sales');
  return <p>{binding?.route ? 'routed' : 'not routed'}</p>;
}

describe("a WowViewApp's bindings under a ViewHost drawn before they exist", () => {
  it('reach the host once a refresh derives them (#9948)', async () => {
    const app = createWowViewApp({
      fetcher: service(),
      datasets: { route: (_dataset, id) => `/sales/${id}` },
    });
    render(
      <ViewHost app={app}>
        <Route />
      </ViewHost>,
    );
    expect(screen.getByText('not routed')).toBeTruthy();

    await act(async () => {
      await app.ready();
    });

    expect(app.bindings.map(binding => binding.definitionId)).toEqual([
      'retail.sales',
    ]);
    expect(screen.getByText('routed')).toBeTruthy();
    app.dispose();
  });

  it('follow a refresh of the datasets that did not go through the app, as the switcher makes', async () => {
    const app = createWowViewApp({
      fetcher: service(),
      datasets: { route: (_dataset, id) => `/sales/${id}` },
    });
    const told = vi.fn();
    app.subscribeBindings?.(told);

    await app.datasets!.refresh();

    expect(app.bindings.map(binding => binding.definitionId)).toEqual([
      'retail.sales',
    ]);
    expect(told).toHaveBeenCalledTimes(1);
    app.dispose();
  });

  it('are only the host’s own once the caller changed, until the next one’s are read (G2-S2a-03)', async () => {
    const own = bind('orders', { route: id => `/orders/${id}` });
    const app = createWowViewApp({
      fetcher: service(),
      datasets: { route: (_dataset, id) => `/sales/${id}` },
      bindings: [own],
    });
    const ids = () => app.bindings.map(binding => binding.definitionId);
    await app.ready();
    expect(ids()).toEqual(['retail.sales', 'orders']);
    const told = vi.fn();
    app.subscribeBindings?.(told);

    app.engine.forgetCaller();

    expect(ids()).toEqual(['orders']);
    expect(app.datasets!.resources).toEqual([]);
    expect(told).toHaveBeenCalledTimes(1);
    expect((await app.ready()).datasets.map(({ id }) => id)).toEqual([
      'retail.sales',
    ]);
    expect(ids()).toEqual(['retail.sales', 'orders']);
    app.dispose();
  });

  it('are the next caller’s, not those a former one’s ready() was still reading', async () => {
    const app = createWowViewApp({
      fetcher: service(),
      datasets: { route: (_dataset, id) => `/sales/${id}` },
    });
    const theirs = expect(app.ready()).rejects.toMatchObject({
      name: 'AbortError',
    });

    app.engine.forgetCaller();

    await theirs;
    expect(app.bindings).toEqual([]);
    await app.ready();
    expect(app.bindings).toHaveLength(1);
    app.dispose();
  });

  it('route each dataset by its resource, and leave one the host bound itself as the host bound it', async () => {
    const options = {
      fetcher: service(),
      datasets: {
        route: (dataset: { id: string }, id: string | null) =>
          `/${dataset.id}/${id}`,
      },
    };
    const derived = createWowViewApp(options);
    await derived.ready();
    expect(derived.bindings).toHaveLength(1);
    expect(derived.bindings[0]?.route?.('v-1')).toBe('/retail.sales/v-1');
    derived.dispose();

    const own = bind('retail.sales', { route: id => `/own/${id}` });
    const bound = createWowViewApp({ ...options, bindings: [own] });
    await bound.ready();
    expect(bound.bindings).toEqual([own]);
    bound.dispose();
  });

  it('merges derived dataset route when explicit bind() omits route, in both app and ViewHost (#9952)', async () => {
    const actions = [
      { id: 'ping', label: 'Ping', run: () => Promise.resolve() },
    ];
    const explicit = bind('retail.sales', { actions });
    const app = createWowViewApp({
      fetcher: service(),
      datasets: {
        route: (dataset, id) => `/${dataset.id}/${id ?? 'new'}`,
      },
      bindings: [explicit],
    });
    await app.ready();

    expect(app.bindings).toHaveLength(1);
    expect(app.bindings[0]?.actions).toBe(actions);
    expect(app.bindings[0]?.route?.('v-1')).toBe('/retail.sales/v-1');

    // ViewHost own bindings without route also merge over app's derived route.
    const appDerivedOnly = createWowViewApp({
      fetcher: service(),
      datasets: {
        route: (dataset, id) => `/${dataset.id}/${id ?? 'new'}`,
      },
    });
    function Capture() {
      const binding = useBindings()('retail.sales');
      return (
        <p data-testid="merged">
          {`${binding?.route?.('v-2') ?? 'none'}|${binding?.actions?.length ?? 0}`}
        </p>
      );
    }
    render(
      <ViewHost app={appDerivedOnly} bindings={[explicit]}>
        <Capture />
      </ViewHost>,
    );
    await act(async () => {
      await appDerivedOnly.ready();
    });
    expect(screen.getByTestId('merged').textContent).toBe(
      '/retail.sales/v-2|1',
    );

    app.dispose();
    appDerivedOnly.dispose();
  });
});
