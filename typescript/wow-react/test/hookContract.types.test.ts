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

// Type-checked by `pnpm test:type`.

/**
 * The members of every public options and return type, name by name.
 *
 * `publicSurface.test.ts` holds the names the entry exports; this holds what
 * each of those types contains. A member added, removed or retyped here is a
 * change to the public API, made on purpose in both places: the test and the
 * reference page. The members are the package's own, declared in `src/types.ts`
 * and the hook files, so nothing another package adds to its types reaches
 * them.
 */

import { expectTypeOf, it } from 'vitest';
import type * as WowReact from '../src';
import type {
  DatasetClient,
  DatasetEntry,
  Positioned,
  Problem,
  QueryModelClient,
  RequestOptions,
  StreamOptions,
} from '@ahoo-wang/wow-client';
import type {
  AggregationQuery,
  AggregationResult,
  CountQuery,
  CountResult,
  CursorPage,
  CursorQuery,
  ListQuery,
  ListResult,
  PagedList,
  PagedQuery,
  QueryModelDescriptor,
  SingleQuery,
} from '@ahoo-wang/wow-client/dsl';
import type {
  QueryExecutor,
  QueryHookOptions,
  QueryHookReturn,
  QueryStatus,
  StreamExecutor,
  UseAggregateQueryOptions,
  UseAggregateQueryReturn,
  UseCountQueryOptions,
  UseCountQueryReturn,
  UseCursorQueryOptions,
  UseCursorQueryReturn,
  UseDatasetsOptions,
  UseDatasetsReturn,
  UseListQueryOptions,
  UseListQueryReturn,
  UsePagedQueryOptions,
  UsePagedQueryReturn,
  UseQueryDescriptorOptions,
  UseQueryDescriptorReturn,
  UseSingleQueryOptions,
  UseSingleQueryReturn,
  UseStreamQueryOptions,
  UseStreamQueryReturn,
} from '../src';

type Fields = 'id' | 'status';
type Item = { id: string; status: string };

/** What every query hook takes. */
type OptionKeys =
  | 'query'
  | 'initialQuery'
  | 'autoExecute'
  | 'requestOptions'
  | 'execute'
  | 'onSuccess'
  | 'onError';
/** What a request hook returns. */
type ReturnKeys =
  | 'status'
  | 'loading'
  | 'result'
  | 'error'
  | 'problem'
  | 'execute'
  | 'abort'
  | 'reset'
  | 'getQuery'
  | 'setQuery';
/** What the list-stream hook returns: the records in place of `result`. */
type StreamReturnKeys =
  Exclude<ReturnKeys, 'result'> | 'items' | 'position' | 'done';
/** What the cursor hook returns: the rows of its pages in place of `result`. */
type CursorReturnKeys =
  Exclude<ReturnKeys, 'result'> | 'items' | 'hasMore' | 'fetchNext';
/** The query the cursor hook takes: the hook owns the cursor. */
type PageQuery = Omit<CursorQuery<Fields>, 'cursor'>;
/** What `useDatasets` takes and returns. */
type DatasetsOptionKeys = 'tag' | 'enabled' | 'key' | 'requestOptions';
type DatasetsReturnKeys =
  | 'datasets'
  | 'missing'
  | 'version'
  | 'loading'
  | 'error'
  | 'problem'
  | 'reload';
/** What `useQueryDescriptor` takes and returns. */
type QueryDescriptorOptionKeys = 'enabled' | 'key' | 'requestOptions';
type QueryDescriptorReturnKeys =
  | 'descriptor'
  | 'version'
  | 'readyClient'
  | 'loading'
  | 'error'
  | 'problem'
  | 'reload';

/**
 * Every exported hook has a contract block here. Adding or removing a hook
 * export in `src/index.ts` fails `pnpm test:type` until this map matches.
 */
const HOOK_CONTRACTS: Record<keyof typeof WowReact, () => void> = {
  useSingleQuery: () => {
    expectTypeOf<UseSingleQueryOptions<Item, Fields>>().toEqualTypeOf<
      QueryHookOptions<SingleQuery<Fields>, Item | undefined>
    >();
    expectTypeOf<UseSingleQueryReturn<Item, Fields>>().toEqualTypeOf<
      QueryHookReturn<SingleQuery<Fields>, Item | undefined>
    >();
  },
  useListQuery: () => {
    expectTypeOf<UseListQueryOptions<Item, Fields>>().toEqualTypeOf<
      QueryHookOptions<ListQuery<Fields>, ListResult<Item>>
    >();
    expectTypeOf<UseListQueryReturn<Item, Fields>>().toEqualTypeOf<
      QueryHookReturn<ListQuery<Fields>, ListResult<Item>>
    >();
  },
  usePagedQuery: () => {
    expectTypeOf<UsePagedQueryOptions<Item, Fields>>().toEqualTypeOf<
      QueryHookOptions<PagedQuery<Fields>, PagedList<Item>>
    >();
    expectTypeOf<UsePagedQueryReturn<Item, Fields>>().toEqualTypeOf<
      QueryHookReturn<PagedQuery<Fields>, PagedList<Item>>
    >();
  },
  useCountQuery: () => {
    expectTypeOf<UseCountQueryOptions<Fields>>().toEqualTypeOf<
      QueryHookOptions<CountQuery<Fields>, CountResult>
    >();
    expectTypeOf<UseCountQueryReturn<Fields>>().toEqualTypeOf<
      QueryHookReturn<CountQuery<Fields>, CountResult>
    >();
  },
  useAggregateQuery: () => {
    expectTypeOf<UseAggregateQueryOptions<Item, Fields>>().toEqualTypeOf<
      QueryHookOptions<
        AggregationQuery<Fields, string>,
        AggregationResult<Item>
      >
    >();
    expectTypeOf<UseAggregateQueryReturn<Item, Fields>>().toEqualTypeOf<
      QueryHookReturn<AggregationQuery<Fields, string>, AggregationResult<Item>>
    >();
  },
  useStreamQuery: () => {
    type Options = UseStreamQueryOptions<Item, Fields>;
    type Return = UseStreamQueryReturn<Item, Fields>;

    expectTypeOf<keyof Options>().toEqualTypeOf<OptionKeys>();
    expectTypeOf<Options['execute']>().toEqualTypeOf<
      StreamExecutor<ListQuery<Fields>, Item>
    >();
    expectTypeOf<Options['requestOptions']>().toEqualTypeOf<
      Omit<StreamOptions, 'signal' | 'onFreshness'> | undefined
    >();
    expectTypeOf<Omit<Options, 'execute'>>().toEqualTypeOf<
      Omit<
        QueryHookOptions<ListQuery<Fields>, Item[], StreamOptions>,
        'execute'
      >
    >();

    expectTypeOf<keyof Return>().toEqualTypeOf<StreamReturnKeys>();
    expectTypeOf<Return['items']>().toEqualTypeOf<Item[]>();
    expectTypeOf<Return['position']>().toEqualTypeOf<string | undefined>();
    expectTypeOf<Return['done']>().toEqualTypeOf<boolean>();
    expectTypeOf<Omit<Return, 'items' | 'position' | 'done'>>().toEqualTypeOf<
      Omit<QueryHookReturn<ListQuery<Fields>, Item[]>, 'result'>
    >();
  },
  useCursorQuery: () => {
    type Options = UseCursorQueryOptions<Item, Fields>;
    type Return = UseCursorQueryReturn<Item, Fields>;

    expectTypeOf<keyof Options>().toEqualTypeOf<OptionKeys>();
    expectTypeOf<Options['execute']>().toEqualTypeOf<
      QueryExecutor<PageQuery & { cursor: string | null }, CursorPage<Item>>
    >();
    expectTypeOf<Omit<Options, 'execute'>>().toEqualTypeOf<
      Omit<QueryHookOptions<PageQuery, CursorPage<Item>>, 'execute'>
    >();

    expectTypeOf<keyof Return>().toEqualTypeOf<CursorReturnKeys>();
    expectTypeOf<Return['items']>().toEqualTypeOf<Item[]>();
    expectTypeOf<Return['hasMore']>().toEqualTypeOf<boolean>();
    expectTypeOf<Return['fetchNext']>().toEqualTypeOf<() => Promise<void>>();
    expectTypeOf<
      Omit<Return, 'items' | 'hasMore' | 'fetchNext'>
    >().toEqualTypeOf<
      Omit<QueryHookReturn<PageQuery, CursorPage<Item>>, 'result'>
    >();
  },
  useDatasets: () => {
    type Options = UseDatasetsOptions;
    type Return = UseDatasetsReturn;

    expectTypeOf<typeof WowReact.useDatasets>().toEqualTypeOf<
      (
        client: DatasetClient | null | undefined,
        options?: UseDatasetsOptions,
      ) => UseDatasetsReturn
    >();

    expectTypeOf<keyof Options>().toEqualTypeOf<DatasetsOptionKeys>();
    expectTypeOf<Options['tag']>().toEqualTypeOf<string | undefined>();
    expectTypeOf<Options['enabled']>().toEqualTypeOf<boolean | undefined>();
    expectTypeOf<Options['requestOptions']>().toEqualTypeOf<
      Omit<RequestOptions, 'signal'> | undefined
    >();

    expectTypeOf<keyof Return>().toEqualTypeOf<DatasetsReturnKeys>();
    expectTypeOf<Return['datasets']>().toEqualTypeOf<readonly DatasetEntry[]>();
    expectTypeOf<Return['missing']>().toEqualTypeOf<readonly string[]>();
    expectTypeOf<Return['version']>().toEqualTypeOf<string | undefined>();
    expectTypeOf<Return['loading']>().toEqualTypeOf<boolean>();
    expectTypeOf<Return['error']>().toEqualTypeOf<Error | undefined>();
    expectTypeOf<Return['problem']>().toEqualTypeOf<Problem | undefined>();
    expectTypeOf<Return['reload']>().toEqualTypeOf<() => Promise<void>>();
  },
  useQueryDescriptor: () => {
    type Options = UseQueryDescriptorOptions;
    type Return = UseQueryDescriptorReturn<Item, Fields>;
    type DefaultReturn = UseQueryDescriptorReturn;

    expectTypeOf<
      typeof WowReact.useQueryDescriptor<Item, Fields>
    >().toEqualTypeOf<
      (
        client: QueryModelClient<Item, Fields> | null | undefined,
        options?: UseQueryDescriptorOptions,
      ) => UseQueryDescriptorReturn<Item, Fields>
    >();

    expectTypeOf<keyof Options>().toEqualTypeOf<QueryDescriptorOptionKeys>();
    expectTypeOf<Options['enabled']>().toEqualTypeOf<boolean | undefined>();
    expectTypeOf<Options['requestOptions']>().toEqualTypeOf<
      Omit<RequestOptions, 'signal'> | undefined
    >();

    expectTypeOf<keyof Return>().toEqualTypeOf<QueryDescriptorReturnKeys>();
    expectTypeOf<Return['descriptor']>().toEqualTypeOf<
      QueryModelDescriptor | undefined
    >();
    expectTypeOf<Return['version']>().toEqualTypeOf<string | undefined>();
    expectTypeOf<Return['readyClient']>().toEqualTypeOf<
      QueryModelClient<Item, Fields> | undefined
    >();
    expectTypeOf<DefaultReturn['readyClient']>().toEqualTypeOf<
      QueryModelClient<Record<string, unknown>, string> | undefined
    >();
    expectTypeOf<Return['loading']>().toEqualTypeOf<boolean>();
    expectTypeOf<Return['error']>().toEqualTypeOf<Error | undefined>();
    expectTypeOf<Return['problem']>().toEqualTypeOf<Problem | undefined>();
    expectTypeOf<Return['reload']>().toEqualTypeOf<() => Promise<void>>();
  },
};

it('contracts every exported hook', () => {
  expectTypeOf<keyof typeof WowReact>().toEqualTypeOf<
    keyof typeof HOOK_CONTRACTS
  >();
  for (const check of Object.values(HOOK_CONTRACTS)) {
    check();
  }
});

it('names the four query statuses as a plain string union', () => {
  expectTypeOf<QueryStatus>().toEqualTypeOf<
    'idle' | 'loading' | 'success' | 'error'
  >();
  // A literal is a status: props, tests and stories write one directly.
  expectTypeOf<'success'>().toExtend<QueryStatus>();
  expectTypeOf<'done'>().not.toExtend<QueryStatus>();
});

it('hands every executor the query and the request options with a signal', () => {
  expectTypeOf<QueryExecutor<string, number>>().parameters.toEqualTypeOf<
    [string, RequestOptions & { readonly signal: AbortSignal }]
  >();
  expectTypeOf<QueryExecutor<string, number>>().returns.toEqualTypeOf<
    Promise<number>
  >();
  expectTypeOf<StreamExecutor<string, Item>>().toEqualTypeOf<
    QueryExecutor<string, ReadableStream<Positioned<Item>>, StreamOptions>
  >();
  expectTypeOf<StreamExecutor<string, Item>>().parameters.toEqualTypeOf<
    [string, StreamOptions & { readonly signal: AbortSignal }]
  >();
});

it('holds the members of the shared options and return', () => {
  type Options = QueryHookOptions<string, number>;
  type Return = QueryHookReturn<string, number>;

  expectTypeOf<keyof Options>().toEqualTypeOf<OptionKeys>();
  expectTypeOf<Options['query']>().toEqualTypeOf<string | undefined>();
  expectTypeOf<Options['initialQuery']>().toEqualTypeOf<string | undefined>();
  expectTypeOf<Options['autoExecute']>().toEqualTypeOf<boolean | undefined>();
  expectTypeOf<Options['requestOptions']>().toEqualTypeOf<
    Omit<RequestOptions, 'signal'> | undefined
  >();
  expectTypeOf<Options['execute']>().toEqualTypeOf<
    QueryExecutor<string, number>
  >();
  expectTypeOf<NonNullable<Options['onSuccess']>>().toEqualTypeOf<
    (result: number) => void | Promise<void>
  >();
  expectTypeOf<NonNullable<Options['onError']>>().toEqualTypeOf<
    (error: Error) => void | Promise<void>
  >();

  expectTypeOf<keyof Return>().toEqualTypeOf<ReturnKeys>();
  expectTypeOf<Return['status']>().toEqualTypeOf<QueryStatus>();
  expectTypeOf<Return['loading']>().toEqualTypeOf<boolean>();
  expectTypeOf<Return['result']>().toEqualTypeOf<number | undefined>();
  expectTypeOf<Return['error']>().toEqualTypeOf<Error | undefined>();
  expectTypeOf<Return['problem']>().toEqualTypeOf<Problem | undefined>();
  expectTypeOf<Return['execute']>().toEqualTypeOf<() => Promise<void>>();
  expectTypeOf<Return['abort']>().toEqualTypeOf<() => void>();
  expectTypeOf<Return['reset']>().toEqualTypeOf<() => void>();
  expectTypeOf<Return['getQuery']>().toEqualTypeOf<() => string | undefined>();
  expectTypeOf<Return['setQuery']>().toEqualTypeOf<(query: string) => void>();
});

it("reports an Error, and a Wow service's answer as problem", () => {
  expectTypeOf<UseSingleQueryReturn<Item>['error']>().toEqualTypeOf<
    Error | undefined
  >();
  expectTypeOf<UseStreamQueryReturn<Item>['problem']>().toEqualTypeOf<
    Problem | undefined
  >();
  expectTypeOf<UseCursorQueryReturn<Item>['problem']>().toEqualTypeOf<
    Problem | undefined
  >();
  expectTypeOf<UseDatasetsReturn['problem']>().toEqualTypeOf<
    Problem | undefined
  >();
  expectTypeOf<UseQueryDescriptorReturn<Item>['problem']>().toEqualTypeOf<
    Problem | undefined
  >();
  expectTypeOf<NonNullable<UseSingleQueryOptions<Item, Fields>['onError']>>()
    .parameter(0)
    .toEqualTypeOf<Error>();
});
