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

/** A declared action runs on the records its dialog was opened over (#9963). */

import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  ActionInputError,
  actions,
  type RecordAction,
  type RecordActions,
  type RecordRow,
} from '../../src/index.js';
import {
  useRecordActions,
  type RecordActionTable,
} from '../../src/react/index.js';
import { deferred } from '../fixtures.js';

afterEach(cleanup);

const statusOf = (data: Record<string, unknown>) => data.status;

const table: RecordActionTable = {
  rows: [],
  selection: [],
  selectedRows: [],
  select: () => {},
  refresh: () => {},
};

// A dialog is over the records as they were pressed: a view that reads
// itself again meanwhile neither moves what is sent nor what is asked.
describe('a record read again while its dialog is open', () => {
  const at = (key: string, version: number, status = 'NEW') =>
    ({ key, data: { id: key, version, status } }) as RecordRow;
  const open = (
    declared: RecordActions,
    rows: readonly RecordRow[],
    selection: readonly string[] = [],
    more: { concurrency?: number; rowName?: string } = {},
  ) =>
    renderHook(
      (props: { rows: readonly RecordRow[] }) =>
        useRecordActions({
          actions: declared,
          concurrency: more.concurrency,
          table: {
            ...table,
            rowName: more.rowName,
            rows: props.rows,
            selection,
            selectedRows: props.rows.filter(each =>
              selection.includes(String(each.key)),
            ),
          },
        }),
      { initialProps: { rows } },
    );
  const asking = (run: RecordAction['run'], more: Partial<RecordAction> = {}) =>
    actions([
      {
        id: 'skip',
        label: 'Skip',
        confirm: { title: 'Skip?' },
        available: each =>
          statusOf(each.data) === 'SHIPPED' ? 'Already shipped.' : true,
        run,
        ...more,
      },
    ]);
  const sent = (run: ReturnType<typeof vi.fn>) =>
    run.mock.calls.map(([each]) => (each as RecordRow).data.version);
  const sentKeys = (run: ReturnType<typeof vi.fn>) =>
    run.mock.calls.map(([each]) => (each as RecordRow).key);

  it.each<{ place: 'row' | 'detail' | 'bulk'; selection: string[] }>([
    { place: 'row', selection: [] },
    { place: 'detail', selection: [] },
    { place: 'bulk', selection: ['a', 'b'] },
  ])(
    'runs on the record its dialog was opened over: $place',
    async ({ place, selection }) => {
      const run = vi.fn(() => Promise.resolve());
      const rows = [at('a', 1), at('b', 1)];
      const { result, rerender } = open(asking(run), rows, selection);
      act(() => result.current.start('skip', place, rows[0]));
      rerender({ rows: [at('a', 2), at('b', 2)] });
      act(() => result.current.confirm());
      await waitFor(() => expect(result.current.busy).toBe(false));
      expect(sent(run)).toEqual(place === 'bulk' ? [1, 1] : [1]);
    },
  );

  it('still refuses a record whose newest read no longer takes it', async () => {
    const run = vi.fn(() => Promise.resolve());
    const rows = [at('a', 1), at('b', 1)];
    const { result, rerender } = open(asking(run), rows, ['a', 'b']);
    act(() => result.current.start('skip', 'bulk'));
    rerender({ rows: [at('a', 2, 'SHIPPED'), at('b', 1)] });
    expect(result.current.pending?.able).toEqual(['b']);
    expect(result.current.pending?.refused).toEqual([
      { reason: 'Already shipped.', keys: ['a'] },
    ]);
    act(() => result.current.confirm());
    await waitFor(() => expect(result.current.busy).toBe(false));
    expect(sentKeys(run)).toEqual(['b']);
  });

  it('asks a record again at its turn, of what was read during the run', async () => {
    const first = deferred<void>();
    const run = vi.fn(() => first.promise);
    const rows = [at('a', 1), at('b', 1)];
    const { result, rerender } = open(asking(run), rows, ['a', 'b'], {
      concurrency: 1,
    });
    act(() => result.current.start('skip', 'bulk'));
    act(() => result.current.confirm());
    await waitFor(() => expect(run).toHaveBeenCalledTimes(1));
    rerender({ rows: [at('a', 1), at('b', 2, 'SHIPPED')] });
    await act(async () => first.resolve());
    await waitFor(() => expect(result.current.busy).toBe(false));
    expect(run).toHaveBeenCalledTimes(1);
    expect(result.current.outcome?.refused).toMatchObject([
      { key: 'b', reason: 'Already shipped.' },
    ]);
  });

  it('names the records as they were pressed', () => {
    const named = (name: string) =>
      ({ key: 'a', data: { id: 'a', name } }) as RecordRow;
    const { result, rerender } = open(asking(vi.fn()), [named('First')], [], {
      rowName: 'name',
    });
    act(() => result.current.start('skip', 'row', named('First')));
    rerender({ rows: [named('Second')] });
    expect(result.current.pending?.names?.get('a')).toBe('First');
  });

  it('asks the detail’s own read of a record pressed there, not the page’s row', () => {
    const whole = at('a', 1);
    const partial = { key: 'a', data: { id: 'a', status: 'SHIPPED' } };
    const { result, rerender } = renderHook(
      (props: { also: readonly RecordRow[] }) =>
        useRecordActions({
          actions: asking(vi.fn()),
          table: { ...table, rows: [partial as RecordRow] },
          also: props.also,
        }),
      { initialProps: { also: [whole] } },
    );
    act(() => result.current.start('skip', 'detail', whole));
    expect(result.current.pending?.able).toEqual(['a']);
    rerender({ also: [at('a', 2, 'SHIPPED')] });
    expect(result.current.pending?.refused).toEqual([
      { reason: 'Already shipped.', keys: ['a'] },
    ]);
  });

  it('does not take up a record refused at the press that qualifies since', () => {
    const rows = [at('a', 1, 'SHIPPED'), at('b', 1)];
    const { result, rerender } = open(asking(vi.fn()), rows, ['a', 'b']);
    act(() => result.current.start('skip', 'bulk'));
    rerender({ rows: [at('a', 2), at('b', 1)] });
    expect(result.current.pending?.able).toEqual(['b']);
  });

  it('resolves a field’s options over the record pressed', async () => {
    const optionsFor = vi
      .fn()
      .mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValue([{ value: 1, label: 'One' }]);
    const rows = [at('a', 1)];
    const { result, rerender } = open(
      asking(vi.fn(), { form: { to: { label: 'To', optionsFor } } }),
      rows,
    );
    act(() => result.current.start('skip', 'row', rows[0]));
    await waitFor(() =>
      expect(result.current.pending?.fieldOptions?.to.status).toBe('error'),
    );
    rerender({ rows: [at('a', 2)] });
    act(() => result.current.retryOptions?.('to'));
    await waitFor(() =>
      expect(result.current.pending?.fieldOptions?.to.status).toBe('ready'),
    );
    expect(optionsFor.mock.calls.map(([given]) => given)).toEqual([
      [rows[0]],
      [rows[0]],
    ]);
  });

  it('brings a form back over the record it was sent for', async () => {
    const run = vi
      .fn()
      .mockRejectedValueOnce(new ActionInputError('Too short.'))
      .mockResolvedValue(undefined);
    const rows = [at('a', 1)];
    const { result, rerender } = open(
      asking(run, { form: { note: { label: 'Note' } } }),
      rows,
    );
    act(() => result.current.start('skip', 'row', rows[0], { note: 'x' }));
    act(() => result.current.confirm());
    await waitFor(() => expect(result.current.pending?.returned).toBeTruthy());
    rerender({ rows: [at('a', 2)] });
    await waitFor(() => expect(result.current.busy).toBe(false));
    act(() => result.current.setInput('note', 'longer'));
    act(() => result.current.confirm());
    await waitFor(() => expect(run).toHaveBeenCalledTimes(2));
    expect(sent(run)).toEqual([1, 1]);
  });

  it('asks again when the record pressed changes by time, the newest read not', async () => {
    const opens = Date.now() + 1_500;
    const rows = [
      { key: 'a', data: { id: 'a', opens } } as unknown as RecordRow,
    ];
    const { result, rerender } = open(
      asking(vi.fn(), {
        available: (each, { now }) =>
          now.getTime() >= ((each.data as { opens?: number }).opens ?? 0)
            ? true
            : 'Not yet.',
        changesAt: each => {
          const { opens: moment } = each.data as { opens?: number };
          return moment === undefined ? null : new Date(moment);
        },
      }),
      rows,
    );
    act(() => result.current.start('skip', 'row', rows[0]));
    rerender({ rows: [{ key: 'a', data: { id: 'a' } } as RecordRow] });
    expect(result.current.pending?.able).toEqual([]);
    await waitFor(() => expect(result.current.pending?.able).toEqual(['a']), {
      timeout: 4_000,
    });
  });
});
