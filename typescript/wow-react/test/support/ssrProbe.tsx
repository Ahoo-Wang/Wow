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
 * A page that mounts every hook of the package once, each with a query and
 * `autoExecute` on, and prints what each shows. The SSR and hydration suites
 * render it on the server and hydrate it on the client.
 */

import type { Fetcher } from '@ahoo-wang/fetcher';
import {
  DatasetActionsClient,
  DatasetClient,
  QueryModelClient,
} from '@ahoo-wang/wow-client';
import {
  aggregation,
  filter,
  listQuery,
  pagedQuery,
  singleQuery,
} from '@ahoo-wang/wow-client/dsl';
import {
  useAggregateQuery,
  useCountQuery,
  useCursorQuery,
  useDatasetActions,
  useDatasets,
  useListQuery,
  useQueryDescriptor,
  useStreamQuery,
  usePagedQuery,
  useSingleQuery,
} from '../../src';

const paid = filter.eq('state.status', 'PAID');

/** The hook names, in the order the page prints them. */
export const HOOKS = [
  'useSingleQuery',
  'useListQuery',
  'usePagedQuery',
  'useCountQuery',
  'useStreamQuery',
  'useCursorQuery',
  'useAggregateQuery',
  'useDatasets',
  'useQueryDescriptor',
  'useDatasetActions',
] as const;

interface Shown {
  status: string;
  loading: boolean;
}

function Line({ name, hook }: { name: string; hook: Shown }) {
  return (
    <li data-hook={name}>
      {`${name}:${hook.status}:${hook.loading ? 'loading' : 'still'}`}
    </li>
  );
}

export function SsrProbe({
  fetcher,
  autoExecute,
}: {
  fetcher: Fetcher;
  autoExecute?: boolean;
}) {
  const client = new QueryModelClient<unknown>('/shop/order/snapshot/query', {
    fetcher,
  });
  const datasetsClient = new DatasetClient({ fetcher });
  const actionsClient = new DatasetActionsClient({ fetcher });
  const datasets = useDatasets(datasetsClient, { enabled: autoExecute });
  const descriptor = useQueryDescriptor(client, { enabled: autoExecute });
  const actions = useDatasetActions(
    actionsClient,
    { actionsPath: '/wow/dataset/shop/orders/actions' },
    { enabled: autoExecute },
  );
  const statusOf = (loading: boolean, loaded: boolean): Shown => ({
    status: loading ? 'loading' : loaded ? 'success' : 'idle',
    loading,
  });
  const hooks: Shown[] = [
    useSingleQuery<unknown>({
      initialQuery: singleQuery({ filter: paid }),
      autoExecute,
      execute: (q, o) => client.single(q, o),
    }),
    useListQuery<unknown>({
      initialQuery: listQuery({ filter: paid }),
      autoExecute,
      execute: (q, o) => client.list(q, o),
    }),
    usePagedQuery<unknown>({
      initialQuery: pagedQuery({ filter: paid }),
      autoExecute,
      execute: (q, o) => client.paged(q, o),
    }),
    useCountQuery({
      initialQuery: { filter: paid },
      autoExecute,
      execute: (q, o) => client.count(q, o),
    }),
    useStreamQuery<unknown>({
      initialQuery: listQuery({ filter: paid }),
      autoExecute,
      execute: (q, o) => client.streamRows(q, o),
    }),
    useCursorQuery<unknown>({
      initialQuery: { filter: paid },
      autoExecute,
      execute: (q, o) => client.cursor(q, o),
    }),
    useAggregateQuery<unknown>({
      initialQuery: { metrics: [aggregation.count('orders')] },
      autoExecute,
      execute: (q, o) => client.aggregate(q, o),
    }),
    statusOf(datasets.loading, datasets.version !== undefined),
    statusOf(descriptor.loading, descriptor.descriptor !== undefined),
    statusOf(actions.loading, actions.actions !== undefined),
  ];
  return (
    <ul>
      {hooks.map((hook, i) => (
        <Line key={HOOKS[i]} name={HOOKS[i]} hook={hook} />
      ))}
    </ul>
  );
}
