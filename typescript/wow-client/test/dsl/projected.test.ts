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

import { describe, expectTypeOf, it } from 'vitest';
import {
  cursorQuery,
  filter,
  listQuery,
  pagedQuery,
  type PickPaths,
  type Projected,
  projection,
  singleQuery,
} from '../../src/dsl.js';
import {
  iterateAll,
  readAllPages,
  type SnapshotQueryClient,
  type Snapshot,
} from '../../src/index.js';

interface Line {
  sku: string;
  quantity: number;
}

interface Cart {
  name: string;
  note?: string;
  address: { city: string; street: string } | null;
  lines: Line[];
}

type CartField =
  | 'state.name'
  | 'state.note'
  | 'state.address'
  | 'state.address.city'
  | 'state.lines'
  | 'state.lines.sku';

// Read by `typeof` alone: what the client's methods return.

declare const client: SnapshotQueryClient<Cart, CartField>;

describe('projected records (review R4-Q, Q-14)', () => {
  it('narrows a record to the included paths, keeping descendants, arrays and nullability', () => {
    expectTypeOf<
      PickPaths<Cart, 'name' | 'address.city' | 'lines.sku'>
    >().toEqualTypeOf<{
      name: string;
      address: { city: string } | null;
      lines: { sku: string }[];
    }>();
    expectTypeOf<PickPaths<Cart, 'note' | 'address'>>().toEqualTypeOf<{
      note?: string;
      address: { city: string; street: string } | null;
    }>();
  });

  it('keeps the whole record without literal includes or with empty include', () => {
    expectTypeOf<Projected<Cart, string>>().toEqualTypeOf<Cart>();
    expectTypeOf<Projected<Cart, never>>().toEqualTypeOf<Cart>();
  });

  it('types what a snapshot query answers by its projection', () => {
    const listed = () =>
      client.list({
        filter: filter.matchAll(),
        projection: {
          include: ['aggregateId', 'state.name', 'state.lines.sku'],
        },
      });
    expectTypeOf(listed)
      .returns.resolves.toHaveProperty('list')
      .items.toEqualTypeOf<{
        readonly aggregateId: string;
        readonly state: { name: string; lines: { sku: string }[] };
      }>();
    // A query written where the client takes it narrows by its literal include.
    const inline = () =>
      client.paged({
        filter: filter.eq('state.name', 'a'),
        projection: { include: ['state.name', 'aggregateId'] },
      });
    expectTypeOf(inline)
      .returns.resolves.toHaveProperty('list')
      .items.toEqualTypeOf<{
        readonly aggregateId: string;
        readonly state: { name: string };
      }>();
    // An exclusion alone, or a wide include array, answers whole records.
    const excluded = () =>
      client.single({
        filter: filter.matchAll(),
        projection: { exclude: ['state.note'] },
      });
    expectTypeOf(excluded).returns.resolves.toEqualTypeOf<
      Snapshot<Cart> | undefined
    >();
    const dynamicFields: CartField[] = ['state.name'];
    const wide = () =>
      client.list(listQuery({ projection: { include: dynamicFields } }));
    expectTypeOf(wide)
      .returns.resolves.toHaveProperty('list')
      .items.toEqualTypeOf<{
        readonly state: {
          name: string;
          note?: string;
          address: { city: string; street: string } | null;
          lines: Line[];
        };
      }>();
    const emptyInclude = () =>
      client.list(listQuery({ projection: projection({ include: [] }) }));
    expectTypeOf(emptyInclude)
      .returns.resolves.toHaveProperty('list')
      .items.toEqualTypeOf<Snapshot<Cart>>();
    type Whole = Awaited<ReturnType<typeof client.single>>;
    expectTypeOf<Whole>().toEqualTypeOf<Snapshot<Cart> | undefined>();
  });

  it('preserves literal includes through DSL query factories, projection(), iterateAll and readAllPages', () => {
    // Also works when the query is assigned to a variable before passing to the client.
    const saved = listQuery({
      filter: filter.eq('state.note', 'vip'),
      projection: projection({ include: ['aggregateId', 'state.name'] }),
    });
    const fromSaved = () => client.list(saved);
    expectTypeOf(fromSaved)
      .returns.resolves.toHaveProperty('list')
      .items.toEqualTypeOf<{
        readonly aggregateId: string;
        readonly state: { name: string };
      }>();

    const fromList = () =>
      client.list(
        listQuery({
          filter: filter.eq('state.note', 'vip'),
          projection: projection({ include: ['aggregateId', 'state.name'] }),
        }),
      );
    expectTypeOf(fromList)
      .returns.resolves.toHaveProperty('list')
      .items.toEqualTypeOf<{
        readonly aggregateId: string;
        readonly state: { name: string };
      }>();

    const fromStream = () =>
      client.stream(
        listQuery({
          projection: { include: ['state.name', 'state.address.city'] },
        }),
      );
    expectTypeOf(fromStream).returns.resolves.toEqualTypeOf<
      ReadableStream<{
        readonly state: { name: string; address: { city: string } | null };
      }>
    >();

    const fromPaged = () =>
      client.paged(
        pagedQuery({
          filter: filter.eq('state.name', 'a'),
          projection: projection({
            include: ['state.name'],
            exclude: ['state.note'],
          }),
        }),
      );
    expectTypeOf(fromPaged)
      .returns.resolves.toHaveProperty('list')
      .items.toEqualTypeOf<{ readonly state: { name: string } }>();

    const fromSingle = () =>
      client.single(
        singleQuery({
          projection: { include: ['aggregateId', 'state.lines.sku'] },
        }),
      );
    expectTypeOf(fromSingle).returns.resolves.toEqualTypeOf<
      | {
          readonly aggregateId: string;
          readonly state: { lines: { sku: string }[] };
        }
      | undefined
    >();

    const fromCursor = () =>
      client.cursor(
        cursorQuery({
          projection: projection({ include: ['aggregateId', 'state.name'] }),
        }),
      );
    expectTypeOf(fromCursor)
      .returns.resolves.toHaveProperty('list')
      .items.toEqualTypeOf<{
        readonly aggregateId: string;
        readonly state: { name: string };
      }>();

    const fromReadAll = () =>
      readAllPages(client, {
        filter: filter.eq('state.note', 'vip'),
        projection: projection({ include: ['aggregateId', 'state.name'] }),
      });
    expectTypeOf(fromReadAll).returns.resolves.items.toEqualTypeOf<{
      readonly aggregateId: string;
      readonly state: { name: string };
    }>();

    const fromReadAllWhole = () => readAllPages(client);
    expectTypeOf(fromReadAllWhole).returns.resolves.toEqualTypeOf<
      Snapshot<Cart>[]
    >();

    const fromIterateAll = () =>
      iterateAll(client, {
        projection: { include: ['state.name'] },
      });
    expectTypeOf(fromIterateAll).returns.toEqualTypeOf<
      AsyncGenerator<{ readonly state: { name: string } }, void, undefined>
    >();

    const fromIterateAllWhole = () =>
      iterateAll(client, { projection: { exclude: ['state.note'] } });
    expectTypeOf(fromIterateAllWhole).returns.toEqualTypeOf<
      AsyncGenerator<Snapshot<Cart>, void, undefined>
    >();

    // Regression: a DSL factory with filter/sort and NO projection answers whole records.
    const filterOnlySingle = () =>
      client.single(singleQuery({ filter: filter.eq('state.name', 'a') }));
    expectTypeOf(filterOnlySingle).returns.resolves.toEqualTypeOf<
      Snapshot<Cart> | undefined
    >();
    const filterOnlyCursor = () =>
      client.cursor(
        cursorQuery({
          filter: filter.eq('state.name', 'a'),
          sort: [{ field: 'firstEventTime', direction: 'asc' }],
        }),
      );
    expectTypeOf(filterOnlyCursor)
      .returns.resolves.toHaveProperty('list')
      .items.toEqualTypeOf<Snapshot<Cart>>();
  });
});
