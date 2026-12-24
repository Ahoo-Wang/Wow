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

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { act, cleanup, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type RecordViewRuntime,
  type ViewInstance,
  type ViewSource,
} from '../src/index.js';
import { memorySource } from '../src/testing/index.js';
import { DataWorkbench, RecordKanban, ViewSurface } from '../src/ui/index.js';
import type {
  RecordKanbanController,
  RecordTableController,
} from '../src/react/index.js';
import { recordConfig, resourcesOf } from './fixtures.js';
import { DEALS, dealsDefinition, STAGES } from './fixtures/kanban.js';

afterEach(cleanup);

const dealsTable: ViewInstance = {
  id: 'deals-table',
  definitionId: 'deals',
  title: 'Deals',
  scope: 'personal',
  revision: '1',
  config: recordConfig({ layout: 'table' }),
};

const dealsCards: ViewInstance = {
  id: 'deals-cards',
  definitionId: 'deals',
  title: 'Deals',
  scope: 'personal',
  revision: '1',
  config: recordConfig({ layout: 'card' }),
};

function workbenchOf(
  instance: ViewInstance,
  wrap: (base: ViewSource) => ViewSource = base => base,
) {
  const base = memorySource(DEALS);
  const engine = new ViewEngine({
    resources: resourcesOf([dealsDefinition()], () => wrap(base)),
    store: new MemoryViewStore({ instances: [instance] }),
  });
  render(
    <DataWorkbench
      engine={engine}
      definitionId="deals"
      instanceId={instance.id}
    />,
  );
  return { engine };
}

function openRecord(engine: ViewEngine): RecordViewRuntime {
  const found = engine.openRuntimes().find(entry => entry.kind === 'record');
  if (!found) throw new Error('expected an open record runtime');
  return found as RecordViewRuntime;
}

describe('switching into kanban over a non-kanban result (#10825)', () => {
  it('keeps the table rows and paging when a condition waits for Apply and Kanban is pressed', async () => {
    const user = userEvent.setup();
    const { engine } = workbenchOf(dealsTable);
    await screen.findByRole('table');
    await screen.findByText('d-1');

    act(() => {
      openRecord(engine).edit({
        filter: {
          op: 'and',
          children: [
            { field: 'stage', operator: FilterOperator.EQ, value: 'LEAD' },
          ],
        },
      });
    });

    await user.click(screen.getByRole('button', { name: 'Kanban' }));

    expect(document.querySelector('[data-slot="record-kanban"]')).toBeNull();
    expect(screen.getByRole('table')).toBeTruthy();
    expect(screen.getByText('d-1')).toBeTruthy();
    expect(
      document.querySelector('[data-slot="record-pagination"]')?.textContent,
    ).toContain('6 on this page');

    act(() => openRecord(engine).apply());
    expect(
      await screen.findByRole('region', { name: 'Lead, 3 records' }),
    ).toBeTruthy();
  });

  it('keeps the table rows under the error strip when switching to Kanban fails', async () => {
    const user = userEvent.setup();
    let failNext = false;
    workbenchOf(dealsTable, base => ({
      ...base,
      paged(query, options) {
        if (failNext) return Promise.reject(new Error('source unavailable'));
        return base.paged!(query, options);
      },
      cursor(query, options) {
        if (failNext) return Promise.reject(new Error('source unavailable'));
        return base.cursor!(query, options);
      },
      aggregate(query, options) {
        if (failNext) return Promise.reject(new Error('source unavailable'));
        return base.aggregate!(query, options);
      },
    }));

    await screen.findByRole('table');
    await screen.findByText('d-1');

    failNext = true;
    await user.click(screen.getByRole('button', { name: 'Kanban' }));

    expect(
      await screen.findByText(/Showing the last successful result/),
    ).toBeTruthy();
    expect(document.querySelector('[data-slot="record-kanban"]')).toBeNull();
    expect(screen.getByRole('table')).toBeTruthy();
    expect(screen.getByText('d-1')).toBeTruthy();
  });

  it('draws the lane skeleton while switching from a populated table to Kanban loads', async () => {
    const user = userEvent.setup();
    let holdNext = false;
    const releases: (() => void)[] = [];
    const gated = <T,>(run: () => Promise<T>): Promise<T> => {
      if (!holdNext) return run();
      return new Promise<T>((resolve, reject) => {
        releases.push(() => {
          run().then(resolve, reject);
        });
      });
    };
    workbenchOf(dealsTable, base => ({
      ...base,
      paged: (query, options) => gated(() => base.paged!(query, options)),
      cursor: (query, options) => gated(() => base.cursor!(query, options)),
      aggregate: (query, options) =>
        gated(() => base.aggregate!(query, options)),
    }));

    await screen.findByRole('table');
    await screen.findByText('d-1');

    holdNext = true;
    await user.click(screen.getByRole('button', { name: 'Kanban' }));

    await waitFor(() => {
      expect(
        document.querySelector('[data-slot="record-kanban-skeleton"]'),
      ).not.toBeNull();
    });
    expect(document.querySelector('[data-slot="record-kanban"]')).toBeNull();

    holdNext = false;
    await act(async () => {
      for (const release of releases.splice(0)) release();
    });
    expect(
      await screen.findByRole('region', { name: 'Lead, 3 records' }),
    ).toBeTruthy();
  });

  it('keeps the card layout when switching from cards to Kanban while a condition waits for Apply', async () => {
    const user = userEvent.setup();
    const { engine } = workbenchOf(dealsCards);
    await waitFor(() => {
      expect(
        document.querySelector('[data-slot="record-cards"]'),
      ).not.toBeNull();
    });
    await screen.findByText('d-1');

    act(() => {
      openRecord(engine).edit({
        filter: {
          op: 'and',
          children: [
            { field: 'stage', operator: FilterOperator.EQ, value: 'LEAD' },
          ],
        },
      });
    });

    await user.click(screen.getByRole('button', { name: 'Kanban' }));

    expect(document.querySelector('[data-slot="record-kanban"]')).toBeNull();
    expect(document.querySelector('[data-slot="record-cards"]')).not.toBeNull();
    expect(screen.getByText('d-1')).toBeTruthy();
  });

  it('draws a skeleton while loading, cards over rows without lanes, and nothing over an empty error when RecordKanban is rendered directly', () => {
    const baseTable = {
      hasResult: true,
      status: 'loading',
      rows: [{ key: 'd-1', data: DEALS[0] }],
      columns: [],
      card: {
        title: 'id',
        fields: [{ field: 'amount', label: 'Amount', kind: 'number' }],
        perRow: 3,
      },
      summaries: null,
      paging: null,
      error: null,
      sort: [],
      ranSort: [],
      layout: 'kanban',
      layouts: ['table', 'card', 'kanban'],
      selection: [],
      selectedRows: [],
      isSelected: () => false,
    } as unknown as RecordTableController;
    const emptyKanban: RecordKanbanController = {
      lanes: [],
      folded: false,
      loadingLane: null,
      loadLane: () => {},
      spec: { lane: 'stage' },
      setKanban: () => {},
      laneFields: [],
      laneOptions: STAGES,
      maxLanes: 12,
    };

    const { rerender } = render(
      <ViewSurface>
        <RecordKanban table={baseTable} kanban={emptyKanban} />
      </ViewSurface>,
    );
    expect(
      document.querySelector('[data-slot="record-kanban-skeleton"]'),
    ).not.toBeNull();

    rerender(
      <ViewSurface>
        <RecordKanban
          table={{ ...baseTable, status: 'error' }}
          kanban={emptyKanban}
        />
      </ViewSurface>,
    );
    expect(document.querySelector('[data-slot="record-kanban"]')).toBeNull();
    expect(document.querySelector('[data-slot="record-cards"]')).not.toBeNull();
    expect(screen.getByText('d-1')).toBeTruthy();

    rerender(
      <ViewSurface>
        <RecordKanban
          table={{ ...baseTable, status: 'error', rows: [] }}
          kanban={emptyKanban}
        />
      </ViewSurface>,
    );
    expect(document.querySelector('[data-slot="record-kanban"]')).toBeNull();
    expect(document.querySelector('[data-slot="record-cards"]')).toBeNull();
  });
});
