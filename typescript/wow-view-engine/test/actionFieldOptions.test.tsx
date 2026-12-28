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
 * Per-record dynamic action form options (`ActionFormField.optionsFor`, UI-38 /
 * #9288): selecting a target version directly from list views — synchronously
 * from row data or asynchronously on demand — with accessible Select, loading,
 * empty, error + retry, abort hygiene, fallback to typed/static controls,
 * development read-watching, and headless `actionHarness.formFor`.
 */

import { Activity } from 'react';
import {
  act,
  cleanup,
  fireEvent,
  render,
  renderHook,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, expectTypeOf, it, vi } from 'vitest';
import {
  ActionInputError,
  actions,
  MemoryViewStore,
  text,
  ViewEngine,
  type ActionFieldOptionsResolver,
  type ActionFormField,
  type ActionFormOptionsContext,
  type DataViewDefinition,
  type FieldOption,
  type Issue,
  type RecordActions,
  type RecordRow,
} from '../src/index.js';
import {
  useRecordActions,
  type PendingAction,
  type PendingFieldOptions,
  type RecordActionTable,
  type RecordActionsController,
} from '../src/react/index.js';
import { useActionFieldOptions } from '../src/react/actionFieldOptions.js';
import {
  ActionRefusedError,
  actionHarness,
  memorySource,
  type ActionHarness,
} from '../src/testing/index.js';
import { bind, DataWorkbench, ViewHost, zhCN } from '../src/ui/index.js';
import { deferred, recordConfig } from './fixtures.js';

afterEach(() => {
  cleanup();
  vi.unstubAllEnvs();
});

const DATASET_DOCS = [
  {
    id: 'ds-sales',
    title: 'Sales daily',
    status: 'PUBLISHED',
    current: 3,
    versions: [3, 2, 1],
  },
  {
    id: 'ds-orders',
    title: 'Orders summary',
    status: 'PUBLISHED',
    current: 2,
    versions: [2, 1],
  },
  {
    id: 'ds-single',
    title: 'New metric',
    status: 'PUBLISHED',
    current: 1,
    versions: [1],
  },
  {
    id: 'ds-draft',
    title: 'Draft table',
    status: 'DRAFT',
    current: 0,
    versions: [],
  },
];

function datasetsDefinition(
  overrides: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  return {
    id: 'datasets',
    title: 'Datasets',
    kind: 'data',
    source: 'datasets',
    fields: [
      { name: 'id', label: 'Dataset', kind: 'string', sortable: true },
      { name: 'title', label: 'Title', kind: 'string' },
      { name: 'status', label: 'Status', kind: 'string' },
      { name: 'current', label: 'Current version', kind: 'number' },
      { name: 'versions', label: 'Versions', kind: 'array' },
    ],
    record: {
      rowKey: 'id',
      rowName: 'title',
      paging: 'paged',
      layouts: ['table', 'card'],
      rowFields: ['status', 'current', 'versions'],
    },
    views: [
      {
        id: 'all',
        title: 'All datasets',
        config: recordConfig({
          table: {
            columns: [
              { field: 'id' },
              { field: 'title' },
              { field: 'current' },
            ],
          },
          card: { title: 'title', fields: ['current'] },
        }),
      },
    ],
    ...overrides,
  };
}

function versionOptionsOf(row: RecordRow): FieldOption[] {
  const current = row.data.current;
  const raw = Array.isArray(row.data.versions)
    ? (row.data.versions as number[])
    : [];
  return raw
    .filter(version => version !== current)
    .map(version => ({ value: version, label: `v${version}` }));
}

function renderDatasetList(
  actionList: RecordActions,
  options: {
    definition?: DataViewDefinition;
    messages?: Readonly<Record<string, string>>;
    onIssue?: (issue: Issue) => void;
  } = {},
) {
  const engine = new ViewEngine({
    resources: [
      {
        definition: options.definition ?? datasetsDefinition(),
        source: memorySource(DATASET_DOCS),
      },
    ],
    store: new MemoryViewStore(),
    ...(options.onIssue ? { onIssue: options.onIssue } : {}),
  });
  const view = render(
    <ViewHost
      engine={engine}
      colorMode="host"
      bindings={[bind('datasets', { actions: actionList })]}
      {...(options.messages ? { messages: options.messages } : {})}
    >
      <DataWorkbench definitionId="datasets" />
    </ViewHost>,
  );
  return { engine, view };
}

async function openRowAction(rowName: string, actionLabel: string) {
  fireEvent.click(
    screen.getByRole('button', { name: `Actions for ${rowName}` }),
  );
  fireEvent.click(await screen.findByRole('menuitem', { name: actionLabel }));
}

describe('list view version selection via ActionFormField.optionsFor (UI-38 / #9288)', () => {
  it('picks a target version directly from a list row synchronously and preserves numeric value', async () => {
    const run = vi.fn().mockResolvedValue(undefined);
    const rollbackActions = actions([
      {
        id: 'rollback',
        label: 'Roll back',
        available: row =>
          row.data.status === 'PUBLISHED' ? true : 'Never published.',
        form: {
          version: {
            label: 'Target version',
            input: 'number',
            optionsFor: ([row]) => (row ? versionOptionsOf(row) : undefined),
          },
        },
        confirm: {
          title: 'Roll back to {value}?',
          body: 'Queries will read the chosen version again.',
          action: 'Roll back',
        },
        run,
      },
    ]);

    const user = userEvent.setup();
    const { engine } = renderDatasetList(rollbackActions);
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(5));

    // Open Roll back directly from the list row "Sales daily" (serving v3 -> offers v2, v1).
    await openRowAction('Sales daily', 'Roll back');

    const dialog = await screen.findByRole('dialog');
    const selectTrigger = within(dialog).getByRole('combobox', {
      name: 'Target version',
    });
    await user.click(selectTrigger);

    // Options for ds-sales are v2 and v1 (v3 is currently serving).
    const optionV2 = await screen.findByRole('option', { name: 'v2' });
    const optionV1 = screen.getByRole('option', { name: 'v1' });
    expect(optionV2).toBeDefined();
    expect(screen.queryByRole('option', { name: 'v3' })).toBeNull();

    await user.click(optionV1);
    await waitFor(() =>
      expect(within(dialog).getByRole('heading').textContent).toBe(
        'Roll back to v1?',
      ),
    );

    fireEvent.click(within(dialog).getByRole('button', { name: 'Roll back' }));
    await waitFor(() => expect(run).toHaveBeenCalledTimes(1));
    expect(run.mock.calls[0]![0].key).toBe('ds-sales');
    // Numeric value 1 preserved (not string "1").
    expect(run.mock.calls[0]![1]).toEqual({ version: 1 });

    // Open Roll back on a different row "Orders summary" (serving v2 -> offers only v1).
    await openRowAction('Orders summary', 'Roll back');
    const dialog2 = await screen.findByRole('dialog');
    fireEvent.click(
      within(dialog2).getByRole('combobox', { name: 'Target version' }),
    );
    expect(await screen.findByRole('option', { name: 'v1' })).toBeDefined();
    expect(screen.queryByRole('option', { name: 'v2' })).toBeNull();

    engine.dispose();
  });

  it('loads versions asynchronously with loading state, abort on close, and error + retry', async () => {
    const firstLoad = deferred<readonly FieldOption[]>();
    const retryLoad = deferred<readonly FieldOption[]>();
    let calls = 0;
    const signals: AbortSignal[] = [];
    const run = vi.fn().mockResolvedValue(undefined);

    const asyncActions = actions([
      {
        id: 'rollback',
        label: 'Roll back',
        form: {
          version: {
            label: 'Version',
            input: 'number',
            optionsFor: (_rows, { signal }) => {
              signals.push(signal);
              calls++;
              if (calls === 1) return firstLoad.promise;
              if (calls === 2)
                return Promise.reject(
                  Object.assign(new Error('HTTP 503'), {
                    problem: {
                      status: 503,
                      detail: 'Catalog service unavailable',
                    },
                  }),
                );
              return retryLoad.promise;
            },
          },
        },
        run,
      },
    ]);

    const { engine } = renderDatasetList(asyncActions);
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(5));

    // 1. Open dialog -> loading state shown, Confirm held off.
    await openRowAction('Sales daily', 'Roll back');
    const dialog = await screen.findByRole('dialog');
    const loading = dialog.querySelector('[data-slot="action-field-loading"]');
    expect(loading?.getAttribute('aria-busy')).toBe('true');
    const confirmBtn = within(dialog).getByRole('button', {
      name: 'Roll back',
    });
    expect(confirmBtn.getAttribute('aria-disabled')).toBe('true');

    // Closing dialog aborts the in-flight request!
    fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }));
    await waitFor(() => expect(signals[0]!.aborted).toBe(true));
    // Late resolution after abort does nothing.
    firstLoad.resolve([{ value: 99, label: 'v99' }]);

    // 2. Re-open -> second call rejects -> error alert + Try again button shown.
    await openRowAction('Sales daily', 'Roll back');
    const dialog2 = await screen.findByRole('dialog');
    await waitFor(() =>
      expect(
        dialog2.querySelector('[data-slot="action-field-error"]')?.textContent,
      ).toContain('Catalog service unavailable'),
    );
    expect(
      within(dialog2)
        .getByRole('button', { name: 'Roll back' })
        .getAttribute('aria-disabled'),
    ).toBe('true');

    // 3. Click Retry -> third call resolves into version picker.
    fireEvent.click(within(dialog2).getByRole('button', { name: 'Try again' }));
    await waitFor(() =>
      expect(
        dialog2.querySelector('[data-slot="action-field-loading"]'),
      ).not.toBeNull(),
    );
    act(() => {
      retryLoad.resolve([
        { value: 2, label: 'v2' },
        { value: 1, label: 'v1' },
      ]);
    });
    const combo = await within(dialog2).findByRole('combobox', {
      name: 'Version',
    });
    fireEvent.click(combo);
    fireEvent.click(await screen.findByRole('option', { name: 'v2' }));
    fireEvent.click(within(dialog2).getByRole('button', { name: 'Roll back' }));
    await waitFor(() => expect(run).toHaveBeenCalledTimes(1));
    expect(run.mock.calls[0]![1]).toEqual({ version: 2 });

    engine.dispose();
  });

  it('shows localized empty state for empty options and falls back to typed input on undefined', async () => {
    const run = vi.fn().mockResolvedValue(undefined);
    const rollbackActions = actions([
      {
        id: 'rollback',
        label: '回滚',
        form: {
          version: {
            label: '版本',
            input: 'number',
            optionsFor: rows =>
              rows.length === 1 ? versionOptionsOf(rows[0]!) : undefined,
          },
        },
        run,
      },
    ]);

    const { engine } = renderDatasetList(rollbackActions, { messages: zhCN });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(5));

    // Row "New metric" has only v1 (currently serving) -> optionsFor returns [] -> empty message.
    fireEvent.click(screen.getByRole('button', { name: 'New metric 的操作' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: '回滚' }));
    const dialog = await screen.findByRole('dialog');
    await waitFor(() =>
      expect(
        dialog.querySelector('[data-slot="action-field-empty"]')?.textContent,
      ).toBe('没有可选项'),
    );
    // Required field has no value to select -> Confirm does not run.
    fireEvent.click(within(dialog).getByRole('button', { name: '回滚' }));
    expect(run).not.toHaveBeenCalled();
    fireEvent.click(within(dialog).getByRole('button', { name: '取消' }));

    // Bulk selection (2 rows) -> optionsFor returns undefined -> falls back to numeric input!
    fireEvent.click(screen.getByRole('checkbox', { name: '选择 Sales daily' }));
    fireEvent.click(
      screen.getByRole('checkbox', { name: '选择 Orders summary' }),
    );
    fireEvent.click(await screen.findByRole('button', { name: '回滚' }));
    const bulkDialog = await screen.findByRole('dialog');
    const numberInput = await within(bulkDialog).findByRole('textbox', {
      name: '版本',
    });
    fireEvent.change(numberInput, { target: { value: '1' } });
    fireEvent.click(
      within(bulkDialog).getByRole('button', { name: '回滚 2 条' }),
    );
    await waitFor(() => expect(run).toHaveBeenCalledTimes(2));
    expect(run.mock.calls[0]![1]).toEqual({ version: 1 });
    expect(run.mock.calls[1]![1]).toEqual({ version: 1 });

    engine.dispose();
  });

  it('handles sync throw in optionsFor and prunes stale selection when onlyAble narrows targets', async () => {
    let shouldThrow = true;
    const rows: RecordRow[] = [
      { key: 'a', data: { id: 'a', ok: true, versions: [2, 1] } },
      { key: 'b', data: { id: 'b', ok: false, versions: [3, 2] } },
    ];
    const table: RecordActionTable = {
      rows,
      selection: ['a', 'b'],
      selectedRows: rows,
      select: vi.fn(),
      refresh: vi.fn(),
    };
    const list = actions([
      {
        id: 'rollback',
        label: 'Roll back',
        available: row => (row.data.ok ? true : 'Not ready'),
        form: {
          version: {
            label: 'Version',
            optionsFor: targetRows => {
              if (shouldThrow)
                throw new TypeError('Cannot read properties of undefined');
              // Bulk over 2 rows includes v3; narrowing to row 'a' only has [v2, v1].
              return targetRows.length > 1
                ? [
                    { value: 3, label: 'v3' },
                    { value: 2, label: 'v2' },
                  ]
                : [
                    { value: 2, label: 'v2' },
                    { value: 1, label: 'v1' },
                  ];
            },
          },
        },
        run: vi.fn().mockResolvedValue(undefined),
      },
    ]);

    const { result } = renderHook(() =>
      useRecordActions({ actions: list, table }),
    );

    act(() => {
      result.current.start('rollback', 'bulk');
    });
    expect(result.current.pending?.fieldOptions?.version).toEqual({
      status: 'error',
      reason: null,
    });

    // Retry succeeds after clearing error condition.
    shouldThrow = false;
    act(() => {
      result.current.retryOptions?.('version');
    });
    expect(result.current.pending?.fieldOptions?.version).toEqual({
      status: 'ready',
      options: [
        { value: 3, label: 'v3' },
        { value: 2, label: 'v2' },
      ],
    });

    // Pick v3, then narrow selection via onlyAble (only row 'a', which only has [v2, v1]).
    act(() => {
      result.current.setInput('version', 3);
    });
    expect(result.current.pending?.input.version).toBe(3);

    act(() => {
      result.current.onlyAble();
    });
    // v3 is no longer valid for row 'a' -> pruned cleanly!
    expect(result.current.pending?.fieldOptions?.version).toEqual({
      status: 'ready',
      options: [
        { value: 2, label: 'v2' },
        { value: 1, label: 'v1' },
      ],
    });
    expect(result.current.pending?.input.version).toBeUndefined();
  });

  it('keeps a picked choice that is still among the options when onlyAble narrows targets', () => {
    const rows: RecordRow[] = [
      { key: 'a', data: { id: 'a', ok: true } },
      { key: 'b', data: { id: 'b', ok: false } },
    ];
    const table: RecordActionTable = {
      rows,
      selection: ['a', 'b'],
      selectedRows: rows,
      select: vi.fn(),
      refresh: vi.fn(),
    };
    const list = actions([
      {
        id: 'rollback',
        label: 'Roll back',
        available: row => (row.data.ok ? true : 'Not ready'),
        form: {
          version: {
            label: 'Version',
            optionsFor: targetRows =>
              targetRows.length > 1
                ? [
                    { value: 3, label: 'v3' },
                    { value: 2, label: 'v2' },
                  ]
                : [
                    { value: 2, label: 'v2' },
                    { value: 1, label: 'v1' },
                  ],
          },
        },
        run: vi.fn().mockResolvedValue(undefined),
      },
    ]);
    const { result } = renderHook(() =>
      useRecordActions({ actions: list, table }),
    );
    act(() => {
      result.current.start('rollback', 'bulk');
    });
    act(() => {
      result.current.setInput('version', 2);
    });
    act(() => {
      result.current.onlyAble();
    });
    // v2 is still offered for row 'a': the choice stands.
    expect(result.current.pending?.fieldOptions?.version).toEqual({
      status: 'ready',
      options: [
        { value: 2, label: 'v2' },
        { value: 1, label: 'v1' },
      ],
    });
    expect(result.current.pending?.input.version).toBe(2);
  });

  it('watches unfetched field reads inside optionsFor in development mode', async () => {
    vi.stubEnv('NODE_ENV', 'development');
    const reported: Issue[] = [];
    // Omit `versions` from rowFields so reading `row.data.versions` in optionsFor warns!
    const narrowDef = datasetsDefinition({
      record: {
        rowKey: 'id',
        rowName: 'title',
        paging: 'paged',
        layouts: ['table'],
        rowFields: ['status', 'current'],
      },
    });
    const rollbackActions = actions([
      {
        id: 'rollback',
        label: 'Roll back',
        form: {
          version: {
            label: 'Version',
            optionsFor: ([row]) => (row ? versionOptionsOf(row) : undefined),
          },
        },
        run: vi.fn().mockResolvedValue(undefined),
      },
    ]);

    const { engine } = renderDatasetList(rollbackActions, {
      definition: narrowDef,
      onIssue: issue => reported.push(issue),
    });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(5));
    await openRowAction('Sales daily', 'Roll back');

    await waitFor(() =>
      expect(
        reported.some(
          issue =>
            issue.code === 'record.action.unfetched' &&
            issue.params?.field === 'versions' &&
            issue.params?.action === 'rollback',
        ),
      ).toBe(true),
    );
    engine.dispose();
  });

  it('resolves sync, async, empty, and fallback options in actionHarness.formFor', async () => {
    const rows: RecordRow[] = DATASET_DOCS.map(data => ({
      key: data.id,
      data,
    }));
    const list = actions([
      {
        id: 'sync-rollback',
        label: 'Roll back',
        form: {
          version: {
            label: 'Version',
            input: 'number',
            optionsFor: targetRows =>
              targetRows.length === 1
                ? versionOptionsOf(targetRows[0]!)
                : undefined,
          },
        },
        run: vi.fn().mockResolvedValue(undefined),
      },
      {
        id: 'async-rollback',
        label: 'Async roll back',
        form: {
          version: {
            label: 'Version',
            optionsFor: async ([row]) =>
              Promise.resolve(row ? versionOptionsOf(row) : []),
          },
        },
        run: vi.fn().mockResolvedValue(undefined),
      },
      {
        id: 'no-form',
        label: 'Publish',
        run: vi.fn().mockResolvedValue(undefined),
      },
    ]);

    const harness = actionHarness(list, rows);
    expect(await harness.formFor('no-form', ['ds-sales'])).toBeNull();

    // Sync single row -> select with v2, v1.
    expect(await harness.formFor('sync-rollback', ['ds-sales'])).toEqual([
      {
        name: 'version',
        label: 'Version',
        input: 'select',
        options: [
          { value: 2, label: 'v2' },
          { value: 1, label: 'v1' },
        ],
        required: true,
      },
    ]);

    // Sync multiple rows -> returns undefined -> falls back to number input.
    expect(
      await harness.formFor('sync-rollback', ['ds-sales', 'ds-orders']),
    ).toEqual([
      {
        name: 'version',
        label: 'Version',
        input: 'number',
        options: null,
        required: true,
      },
    ]);

    // Async single row -> awaits promise and returns select options.
    expect(await harness.formFor('async-rollback', ['ds-orders'])).toEqual([
      {
        name: 'version',
        label: 'Version',
        input: 'select',
        options: [{ value: 1, label: 'v1' }],
        required: true,
      },
    ]);

    // Empty options -> select with [].
    expect(await harness.formFor('async-rollback', ['ds-single'])).toEqual([
      {
        name: 'version',
        label: 'Version',
        input: 'select',
        options: [],
        required: true,
      },
    ]);
  });

  it('exposes accurate public TypeScript contracts', () => {
    expectTypeOf<ActionFormField['optionsFor']>().toEqualTypeOf<
      ActionFieldOptionsResolver | undefined
    >();
    expectTypeOf<
      ActionFormOptionsContext['signal']
    >().toEqualTypeOf<AbortSignal>();
    expectTypeOf<PendingAction['fieldOptions']>().toEqualTypeOf<
      Readonly<Record<string, PendingFieldOptions>> | undefined
    >();
    expectTypeOf<RecordActionsController['retryOptions']>().toEqualTypeOf<
      ((name: string) => void) | undefined
    >();
    expectTypeOf<ActionHarness['formFor']>().toBeFunction();
  });

  it('re-runs in-flight optionsFor after Activity hide, settle, and show while keeping unmount silent (#9920)', async () => {
    const first = deferred<readonly FieldOption[]>();
    const second = deferred<readonly FieldOption[]>();
    const signals: AbortSignal[] = [];
    const resolver = vi.fn(
      (_rows: readonly RecordRow[], ctx: ActionFormOptionsContext) => {
        signals.push(ctx.signal);
        return signals.length === 1 ? first.promise : second.promise;
      },
    );
    const list = actions([
      {
        id: 'rollback',
        label: 'Rollback',
        form: {
          version: {
            label: 'Version',
            optionsFor: resolver,
          },
        },
        run: vi.fn(),
      },
    ]);
    const row: RecordRow = {
      key: 'ds-sales',
      data: DATASET_DOCS[0],
    };
    const table: RecordActionTable = {
      rows: [row],
      selection: [],
      selectedRows: [],
      select: vi.fn(),
      refresh: vi.fn(),
    };
    let latest!: RecordActionsController;
    function Probe() {
      latest = useRecordActions({ actions: list, table });
      return null;
    }

    const { rerender, unmount } = render(
      <Activity mode="visible">
        <Probe />
      </Activity>,
    );
    act(() => latest.start('rollback', 'row', row));
    await waitFor(() => expect(resolver).toHaveBeenCalledTimes(1));
    expect(latest.pending?.fieldOptions?.version).toEqual({
      status: 'loading',
    });

    // Hide via <Activity>: aborts in-flight resolver.
    rerender(
      <Activity mode="hidden">
        <Probe />
      </Activity>,
    );
    expect(signals[0]?.aborted).toBe(true);

    // Settle the aborted first request while hidden.
    await act(async () => {
      first.resolve([{ value: 1, label: 'v1' }]);
      await Promise.resolve();
    });

    // Show again: must re-run optionsFor instead of remaining stuck in loading.
    rerender(
      <Activity mode="visible">
        <Probe />
      </Activity>,
    );
    await waitFor(() => expect(resolver).toHaveBeenCalledTimes(2));
    expect(signals[1]?.aborted).toBe(false);

    await act(async () => {
      second.resolve([{ value: 2, label: 'v2' }]);
      await Promise.resolve();
    });
    await waitFor(() =>
      expect(latest.pending?.fieldOptions?.version).toEqual({
        status: 'ready',
        options: [{ value: 2, label: 'v2' }],
      }),
    );

    // Unmounting aborts any new in-flight request silently.
    unmount();
  });

  it('hides raw JS and network error.message in the dialog while keeping structured problem and host errors (#9930)', async () => {
    const rawErrors: { label: string; fail: () => never | Promise<never> }[] = [
      {
        label: 'sync TypeError',
        fail: () => {
          throw new TypeError(
            "Cannot read properties of undefined (reading 'versions')",
          );
        },
      },
      {
        label: 'sync generic Error',
        fail: () => {
          throw new Error('Internal SQL connection refused at 10.0.0.4');
        },
      },
      {
        label: 'sync thrown string',
        fail: () => {
          throw 'raw internal stack hint';
        },
      },
      {
        label: 'async fetch TypeError',
        fail: () => Promise.reject(new TypeError('Failed to fetch')),
      },
      {
        label: 'async generic Error',
        fail: () =>
          Promise.reject(
            new Error('ECONNREFUSED http://internal-catalog:8080/versions'),
          ),
      },
      {
        label: 'async unreachable ExchangeError',
        fail: () =>
          Promise.reject(
            Object.assign(
              new Error('Request failed for http://internal-catalog:8080/v1'),
              {
                cause: new TypeError('Failed to fetch'),
                exchange: { response: undefined },
              },
            ),
          ),
      },
      {
        label: 'async non-problem ExchangeError',
        fail: () =>
          Promise.reject(
            Object.assign(
              new Error('Request failed with status 502 for http://secret/api'),
              {
                exchange: {
                  response: { status: 502 },
                  extractResult: () => Promise.resolve('<html>502</html>'),
                },
              },
            ),
          ),
      },
      {
        label: 'async 502 gateway code-only JSON',
        fail: () =>
          Promise.reject(
            Object.assign(new Error('HTTP 502'), {
              exchange: {
                response: { status: 502 },
                extractResult: () =>
                  Promise.resolve({
                    code: 'ECONNREFUSED',
                    errno: -61,
                    address: '10.0.0.4',
                  }),
              },
            }),
          ),
      },
      {
        label: 'async 502 gateway title JSON without RFC 9457 shape',
        fail: () =>
          Promise.reject(
            Object.assign(new Error('HTTP 502'), {
              exchange: {
                response: { status: 502 },
                extractResult: () =>
                  Promise.resolve({
                    title: 'connect ECONNREFUSED 10.0.0.4:8080',
                    code: 'ECONNREFUSED',
                  }),
              },
            }),
          ),
      },
    ];

    for (const { label, fail } of rawErrors) {
      const actionList = actions([
        {
          id: 'rollback',
          label: 'Roll back',
          form: {
            version: {
              label: 'Version',
              optionsFor: () => fail(),
            },
          },
          run: vi.fn().mockResolvedValue(undefined),
        },
      ]);
      const { engine } = renderDatasetList(actionList);
      await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(5));
      await openRowAction('Sales daily', 'Roll back');
      const dialog = await screen.findByRole('dialog');
      await waitFor(() => {
        const alert = dialog.querySelector('[data-slot="action-field-error"]');
        expect(alert, label).not.toBeNull();
        expect(alert?.textContent, label).toContain('Could not load options');
      });
      const textContent = dialog.textContent ?? '';
      expect(textContent, label).not.toContain('Cannot read properties');
      expect(textContent, label).not.toContain('Failed to fetch');
      expect(textContent, label).not.toContain('ECONNREFUSED');
      expect(textContent, label).not.toContain('Internal SQL');
      expect(textContent, label).not.toContain('raw internal stack hint');
      expect(textContent, label).not.toContain('http://');
      engine.dispose();
      cleanup();
    }

    // Localized zh-CN fallback is shown when raw error.message is suppressed.
    const zhActions = actions([
      {
        id: 'rollback',
        label: '回滚',
        form: {
          version: {
            label: '版本',
            optionsFor: () => Promise.reject(new TypeError('Failed to fetch')),
          },
        },
        run: vi.fn().mockResolvedValue(undefined),
      },
    ]);
    const zh = renderDatasetList(zhActions, { messages: zhCN });
    await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(5));
    fireEvent.click(screen.getByRole('button', { name: 'Sales daily 的操作' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: '回滚' }));
    const zhDialog = await screen.findByRole('dialog');
    await waitFor(() =>
      expect(
        zhDialog.querySelector('[data-slot="action-field-error"]')?.textContent,
      ).toContain('未能加载选项'),
    );
    expect(zhDialog.textContent).not.toContain('Failed to fetch');
    zh.engine.dispose();
    cleanup();

    // Explicit host-written ActionRefusedError / ActionInputError and structured
    // RFC 9457 ExchangeError / problem responses still surface their safe reason.
    const safeErrors: {
      expected: string;
      fail: () => never | Promise<never>;
    }[] = [
      {
        expected: 'No published snapshots exist yet',
        fail: () => {
          throw new ActionRefusedError('No published snapshots exist yet');
        },
      },
      {
        expected: 'Target dataset is archived',
        fail: () =>
          Promise.reject(new ActionInputError('Target dataset is archived')),
      },
      {
        expected: 'Could not load options',
        fail: () => {
          throw new ActionRefusedError(text('label.action.options.failed'));
        },
      },
      {
        expected: 'Version catalog is warming up',
        fail: () =>
          Promise.reject(
            Object.assign(new Error('HTTP 503 for http://internal/v1'), {
              exchange: {
                response: { status: 503 },
                extractResult: () =>
                  Promise.resolve({
                    status: 503,
                    title: 'Service Unavailable',
                    detail: 'Version catalog is warming up',
                  }),
              },
            }),
          ),
      },
    ];

    for (const { expected, fail } of safeErrors) {
      const actionList = actions([
        {
          id: 'rollback',
          label: 'Roll back',
          form: {
            version: {
              label: 'Version',
              optionsFor: () => fail(),
            },
          },
          run: vi.fn().mockResolvedValue(undefined),
        },
      ]);
      const { engine } = renderDatasetList(actionList);
      await waitFor(() => expect(screen.getAllByRole('row')).toHaveLength(5));
      await openRowAction('Sales daily', 'Roll back');
      const dialog = await screen.findByRole('dialog');
      await waitFor(() =>
        expect(
          dialog.querySelector('[data-slot="action-field-error"]')?.textContent,
        ).toContain(expected),
      );
      expect(dialog.textContent).not.toContain('http://');
      engine.dispose();
      cleanup();
    }
  });

  it('reports suppressed optionsFor errors to host onError and turns non-iterable async results into retryable errors (#9930)', async () => {
    const reported: { error: unknown; operation: string; key: unknown }[] = [];
    const onError = vi.fn(
      (error: unknown, context: { operation: string; key: unknown }) => {
        reported.push({
          error,
          operation: context.operation,
          key: context.key,
        });
      },
    );
    const syncBoom = new TypeError(
      "Cannot read properties of undefined (reading 'x')",
    );
    const asyncBoom = new TypeError('Failed to fetch');
    const row: RecordRow = { key: 'ds-sales', data: DATASET_DOCS[0] };
    const table: RecordActionTable = {
      rows: [row],
      selection: [],
      selectedRows: [],
      select: vi.fn(),
      refresh: vi.fn(),
    };
    let mode: 'sync-boom' | 'async-boom' | 'host-refusal' | 'non-iterable' =
      'sync-boom';
    const list = actions([
      {
        id: 'rollback',
        label: 'Roll back',
        form: {
          version: {
            label: 'Version',
            optionsFor: () => {
              if (mode === 'sync-boom') throw syncBoom;
              if (mode === 'async-boom') return Promise.reject(asyncBoom);
              if (mode === 'host-refusal')
                throw new ActionInputError('Host refusal');
              return Promise.resolve(null as unknown as readonly FieldOption[]);
            },
          },
        },
        run: vi.fn().mockResolvedValue(undefined),
      },
    ]);

    const { result } = renderHook(() =>
      useRecordActions({ actions: list, table, onError }),
    );

    // 1. Sync throw: raw error goes to onError; UI reason stays null.
    act(() => result.current.start('rollback', 'row', row));
    expect(result.current.pending?.fieldOptions?.version).toEqual({
      status: 'error',
      reason: null,
    });
    expect(reported).toEqual([
      {
        error: syncBoom,
        operation: 'rollback.optionsFor.version',
        key: 'ds-sales',
      },
    ]);

    // 2. Async rejection: raw error goes to onError; UI reason stays null.
    mode = 'async-boom';
    act(() => result.current.retryOptions?.('version'));
    await waitFor(() =>
      expect(result.current.pending?.fieldOptions?.version).toEqual({
        status: 'error',
        reason: null,
      }),
    );
    expect(reported).toHaveLength(2);
    expect(reported[1]!.error).toBe(asyncBoom);

    // 3. Explicit host refusal (ActionInputError): surfaces reason, does NOT report to onError.
    mode = 'host-refusal';
    act(() => result.current.retryOptions?.('version'));
    expect(result.current.pending?.fieldOptions?.version).toEqual({
      status: 'error',
      reason: 'Host refusal',
    });
    expect(reported).toHaveLength(2);

    // 4. Promise resolving to a non-iterable (null) settles as retryable error instead of hanging in loading.
    mode = 'non-iterable';
    act(() => result.current.retryOptions?.('version'));
    await waitFor(() =>
      expect(result.current.pending?.fieldOptions?.version).toEqual({
        status: 'error',
        reason: null,
      }),
    );
    expect(reported).toHaveLength(3);
    expect(reported[2]!.error).toBeInstanceOf(TypeError);
  });

  it('settles an already-resolved optionsFor promise in a single microtask hop', async () => {
    const row: RecordRow = { key: 'ds-sales', data: DATASET_DOCS[0] };
    const [action] = actions([
      {
        id: 'rollback',
        label: 'Roll back',
        form: {
          version: {
            label: 'Version',
            optionsFor: () => Promise.resolve([{ value: 2, label: 'v2' }]),
          },
        },
        run: vi.fn().mockResolvedValue(undefined),
      },
    ]);
    const opening = {
      action: action!,
      place: 'row' as const,
      keys: [row.key],
      input: {},
    };
    const onResolved = vi.fn();
    let settledInFirstMicrotask = false;

    const { result } = renderHook(() =>
      useActionFieldOptions(opening, [row], new Date(0), onResolved),
    );
    // Scheduled immediately after the effect's single `.then(...)`: runs on the
    // same microtask turn only if `useActionFieldOptions` does not add extra
    // `.then()` hops on the happy path.
    const check = Promise.resolve().then(() => {
      settledInFirstMicrotask = onResolved.mock.calls.length === 1;
    });
    await act(async () => {
      await check;
    });

    expect(settledInFirstMicrotask).toBe(true);
    expect(result.current.fieldOptions?.version).toEqual({
      status: 'ready',
      options: [{ value: 2, label: 'v2' }],
    });
  });
});
