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

import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import type { FieldOption } from '../src/model/index.js';
import type { OptionSource } from '../src/runtime/index.js';
import { useCandidates } from '../src/ui/filter/inputs/candidates.js';
import { nextTask } from './fixtures.js';

afterEach(cleanup);

interface Call {
  query: string;
  cursor?: string;
  signal?: AbortSignal;
}

interface Page {
  items: FieldOption[];
  nextCursor: string | null;
}

const option = (value: string): FieldOption => ({ value, label: value });

function gatedSource() {
  const calls: Call[] = [];
  const gates: Array<{
    answer(page: Page): void;
    refuse(error: unknown): void;
  }> = [];
  const source: OptionSource = {
    search(input, options) {
      calls.push({
        query: input.query,
        cursor: input.cursor,
        signal: options?.signal,
      });
      return new Promise((resolve, reject) => {
        gates.push({ answer: resolve, refuse: reject });
      });
    },
    resolve: async () => [],
  };
  return {
    source,
    calls,
    answer(at: number, page: Page | Error) {
      return act(async () => {
        if (page instanceof Error) gates[at].refuse(page);
        else gates[at].answer(page);
        await nextTask();
      });
    },
  };
}

const PAGE_ONE: Page = {
  items: [option('one'), option('two')],
  nextCursor: 'c1',
};
const PAGE_TWO: Page = { items: [option('three')], nextCursor: null };
const OLD_PAGE: Page = { items: [option('old-2')], nextCursor: 'c2' };

interface Props {
  source: OptionSource | null;
  query: string;
  active: boolean;
}

async function opened() {
  const gated = gatedSource();
  const { result, rerender } = renderHook(
    ({ source, query, active }: Props) => useCandidates(source, query, active),
    { initialProps: { source: null, query: '', active: false } as Props },
  );
  rerender({ source: gated.source, query: '', active: true });
  await waitFor(() => expect(gated.calls.length).toBe(1));
  await gated.answer(0, PAGE_ONE);
  expect(result.current.state.status).toBe('success');
  expect(result.current.state.items).toEqual(PAGE_ONE.items);
  return { ...gated, result, rerender };
}

describe('useCandidates (#8733)', () => {
  it('appends the next page when more() succeeds and surfaces failure on rejection', async () => {
    const { calls, answer, result } = await opened();

    act(() => result.current.more());
    expect(result.current.state.loadingMore).toBe(true);
    expect(calls[1]).toMatchObject({ query: '', cursor: 'c1' });
    await answer(1, PAGE_TWO);

    expect(result.current.state).toEqual({
      status: 'success',
      items: [...PAGE_ONE.items, ...PAGE_TWO.items],
      nextCursor: null,
      loadingMore: false,
    });

    // No further cursor: pressing more() does nothing.
    act(() => result.current.more());
    expect(calls.length).toBe(2);
  });

  it('keeps listed items when more() fails', async () => {
    const { answer, result } = await opened();

    act(() => result.current.more());
    await answer(1, new Error('network'));

    expect(result.current.state).toEqual({
      status: 'failed',
      items: PAGE_ONE.items,
      nextCursor: 'c1',
      loadingMore: false,
    });
  });

  it('aborts and drops a load-more page when the query changes', async () => {
    const { source, calls, answer, result, rerender } = await opened();

    act(() => result.current.more());
    expect(calls[1]).toMatchObject({ query: '', cursor: 'c1' });
    expect(calls[1].signal?.aborted).toBe(false);

    rerender({ source, query: 'x', active: true });
    expect(calls[1].signal?.aborted).toBe(true);
    expect(result.current.state.loadingMore).toBe(false);

    await answer(1, OLD_PAGE);

    expect(result.current.state.items).toEqual(PAGE_ONE.items);
    expect(result.current.state.nextCursor).toBe('c1');
  });

  it('does not leave the old query page 2 in a list whose new search then fails', async () => {
    const { source, calls, answer, result, rerender } = await opened();

    act(() => result.current.more());
    rerender({ source, query: 'x', active: true });
    await answer(1, OLD_PAGE);

    await waitFor(() =>
      expect(calls.map(call => call.query)).toEqual(['', '', 'x']),
    );
    await answer(2, new Error('refused'));

    expect(result.current.state.status).toBe('failed');
    expect(result.current.state.items).toEqual(PAGE_ONE.items);
  });

  it('aborts and drops a load-more page when the list closes (active -> false)', async () => {
    const { source, calls, answer, result, rerender } = await opened();

    act(() => result.current.more());
    expect(calls[1].signal?.aborted).toBe(false);

    rerender({ source, query: '', active: false });
    expect(calls[1].signal?.aborted).toBe(true);
    expect(result.current.state.loadingMore).toBe(false);

    await answer(1, OLD_PAGE);

    expect(result.current.state.items).toEqual(PAGE_ONE.items);
    expect(result.current.state.nextCursor).toBe('c1');
  });

  it('never sends the previous query cursor with a changed query during the debounce pause', async () => {
    const { source, calls, result, rerender } = await opened();

    rerender({ source, query: 'x', active: true });
    act(() => result.current.more());

    expect(calls.length).toBe(1);
  });
});
