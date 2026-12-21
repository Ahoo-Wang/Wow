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
 * The record a detail holds in the address (#9950): `?id=` is written with
 * the definition whose detail wrote it, `?idOf=`, and read back by that
 * definition only; a bare `?id=` (a link written before) only where one
 * definition is bound. Choosing another view drops both.
 */

import { act, renderHook } from '@testing-library/react';
import type { ReactNode } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { MemoryViewStore, ViewEngine, type ViewRouter } from '../src/index.js';
import {
  useAddressedDetail,
  useAddressedInstance,
} from '../src/ui/workbench/address.js';
import { ViewEngineProvider } from '../src/ui/workbench/ViewEngineProvider.js';
import { mine, ordersDefinition, resourcesOf, testSource } from './fixtures.js';

const standingAt = (
  search: string,
  go: ViewRouter['go'] = vi.fn(),
): ViewRouter => ({
  location: { pathname: '/orders', search, state: { s: 1 } },
  go,
});

describe('the record parameter, by the definition that wrote it', () => {
  it('is read back by that definition alone', () => {
    const { result } = renderHook(() =>
      useAddressedDetail(standingAt('?id=o-1&idOf=orders')),
    );
    expect(result.current?.('orders', false).open).toBe('o-1');
    expect(result.current?.('customers', false).open).toBeNull();
    expect(result.current?.('customers', true).open).toBeNull();
  });

  it('is read bare only where one definition is bound', () => {
    const { result } = renderHook(() =>
      useAddressedDetail(standingAt('?id=o-1')),
    );
    expect(result.current?.('orders', true).open).toBe('o-1');
    expect(result.current?.('orders', false).open).toBeNull();
  });

  it('is written with its writer, and closed with it', () => {
    const go = vi.fn();
    const { result } = renderHook(() =>
      useAddressedDetail(standingAt('?view=v1', go)),
    );
    act(() => result.current?.('orders', false).onOpenChange?.('o-2'));
    expect(go).toHaveBeenLastCalledWith('/orders?view=v1&id=o-2&idOf=orders', {
      state: { s: 1 },
      replace: false,
    });
    const closing = vi.fn();
    const { result: opened } = renderHook(() =>
      useAddressedDetail(standingAt('?view=v1&id=o-2&idOf=orders', closing)),
    );
    act(() => opened.current?.('orders', false).onOpenChange?.(null));
    expect(closing).toHaveBeenLastCalledWith('/orders?view=v1', {
      state: { s: 1 },
      replace: true,
    });
  });

  it('is dropped when the workbench that wrote it opens another view, and kept when another does', () => {
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore({ instances: [mine] }),
      onIssue: () => {},
    });
    const switching = (search: string) => {
      const go = vi.fn();
      const router = standingAt(search, go);
      const wrapper = ({ children }: { children: ReactNode }) => (
        <ViewEngineProvider engine={engine} router={router}>
          {children}
        </ViewEngineProvider>
      );
      const { result } = renderHook(
        () => useAddressedInstance(engine, 'orders', undefined, undefined),
        { wrapper },
      );
      act(() => result.current.onInstanceChange?.('orders-1'));
      return go.mock.lastCall?.[0] as string | undefined;
    };
    expect(switching('?id=o-1&idOf=orders')).toBe('/orders?view=orders-1');
    expect(switching('?id=o-1')).toBe('/orders?view=orders-1');
    expect(switching('?id=c-1&idOf=customers')).toBe(
      '/orders?id=c-1&idOf=customers&view=orders-1',
    );
  });
});
