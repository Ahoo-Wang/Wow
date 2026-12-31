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
 * How tall a board's rows are (#11677): what the host says, in the workbench
 * and in an embed alike, and 80px where it says nothing or says no height a
 * row can have. The grid, the blocks drawn under it while the board is built,
 * and the row a new panel is added from all read the one height.
 */

import {
  act,
  cleanup,
  render,
  renderHook,
  screen,
  waitFor,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { createElement, type ComponentProps } from 'react';
import type * as GridModule from 'react-grid-layout';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardRuntime,
  type ViewInstance,
} from '../src/index.js';
import { useDashboard } from '../src/react/index.js';
import {
  blockHeight,
  DEFAULT_ROW_HEIGHT,
  gridBlocks,
  resolveRowHeight,
} from '../src/ui/dashboard/gridBlocks.js';
import {
  DashboardEditExtensionsContext,
  DashboardGrid,
  DashboardWorkbench,
  EmbeddedDashboard,
} from '../src/ui/index.js';
import {
  dashboardConfig,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import { panel, pending } from './fixtures/dashboard.js';

/** The row height of every grid the library is handed. It still draws. */
const rows = vi.hoisted(() => [] as (number | undefined)[]);
vi.mock('react-grid-layout', async importOriginal => {
  const actual = await importOriginal<typeof GridModule>();
  const Grid = actual.default;
  function RecordingGrid(props: ComponentProps<typeof Grid>) {
    rows.push(props.gridConfig?.rowHeight);
    return createElement(Grid, props);
  }
  return { ...actual, default: RecordingGrid };
});

afterEach(() => {
  cleanup();
  rows.length = 0;
  vi.restoreAllMocks();
});

const slot = (name: string) =>
  document.querySelector<HTMLElement>(`[data-slot="${name}"]`);

/** The row heights the grids were laid out at, each once. */
const drawnRows = () => [...new Set(rows)];

function engineOf(): ViewEngine {
  const board: ViewInstance = {
    id: 'board',
    definitionId: 'overview',
    title: 'Operations',
    scope: 'personal',
    revision: '1',
    config: dashboardConfig({ panels: [panel({ title: 'Pending' })] }),
  };
  return new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store: new MemoryViewStore({ instances: [pending, board] }),
    environment: testEnvironment().environment,
  });
}

/** What is no height a row can have, whichever surface it is given to. */
const NO_HEIGHTS = [0, -20, NaN, Infinity];

describe('the row height a board is laid out at', () => {
  it('is 80px where none is given', () => {
    expect(DEFAULT_ROW_HEIGHT).toBe(80);
    expect(resolveRowHeight()).toBe(80);
    expect(resolveRowHeight(undefined)).toBe(80);
  });

  it.each([55, 42.5, 1, 120])('is the one given: %s', rowHeight => {
    expect(resolveRowHeight(rowHeight)).toBe(rowHeight);
  });

  it.each([0, -10, NaN, Infinity, -Infinity])(
    'is 80px where the one given is no height: %s',
    rowHeight => {
      expect(resolveRowHeight(rowHeight)).toBe(80);
    },
  );
});

describe('the blocks of a row of another height', () => {
  it('cuts a short row only while its gaps leave a block any height', () => {
    const log = vi.spyOn(Math, 'log');
    // The narrowest column asks for the most cuts: six blocks of a 55px row
    // take 50px of gaps, and a seventh would take more than the row has.
    expect(blockHeight(55, 1)).toBeCloseTo(5 / 6);
    expect(blockHeight(15, 1)).toBe(2.5);
    expect(blockHeight(5, 1)).toBe(5);
    expect(log.mock.calls.length).toBeGreaterThan(0);
    for (const [ratio] of log.mock.calls) expect(ratio).toBeGreaterThan(0);
  });

  it.each([55, 15, 5])('fills a %spx row edge to edge', rowHeight => {
    for (const width of [776, 1200, 1920]) {
      const row = gridBlocks({ width, cols: 24, rowHeight })!;
      expect(row.pitch).toBe(rowHeight + 10);
      for (const block of row.blocks) expect(block.height).toBeGreaterThan(0);
      expect(row.blocks[0]!.y).toBe(0);
      const last = row.blocks[row.blocks.length - 1]!;
      expect(last.y + last.height).toBeCloseTo(rowHeight);
    }
  });

  it('cuts a 55px row in two where the columns are narrow', () => {
    // 776px: a 22px column; two 22.5px blocks and the gap between them.
    const row = gridBlocks({ width: 776, cols: 24, rowHeight: 55 })!;
    expect(row.blocks).toHaveLength(48);
    expect(row.blocks.slice(0, 2).map(block => block.y)).toEqual([0, 32.5]);
    expect(row.blocks[0]!.height).toBe(22.5);
  });

  it.each([0, -5, NaN])('draws none for a row of no height: %s', rowHeight => {
    expect(blockHeight(rowHeight, 40)).toBe(rowHeight);
    expect(gridBlocks({ width: 1200, cols: 24, rowHeight })).toBeUndefined();
  });
});

describe('DashboardGrid', () => {
  async function controllerOf() {
    const runtime = (await engineOf().open('board')) as DashboardRuntime;
    const view = renderHook(() => useDashboard(runtime));
    await act(async () => {
      await nextTask();
    });
    return view.result.current;
  }

  it('lays its rows out at 80px, or at the height given', async () => {
    const dashboard = await controllerOf();
    const view = render(<DashboardGrid dashboard={dashboard} />);
    expect(drawnRows()).toEqual([80]);

    rows.length = 0;
    view.rerender(<DashboardGrid dashboard={dashboard} rowHeight={55} />);
    expect(drawnRows()).toEqual([55]);
  });

  it.each([0, -1, NaN, Infinity])(
    'lays its rows out at 80px where it is given no height: %s',
    async rowHeight => {
      const dashboard = await controllerOf();
      render(<DashboardGrid dashboard={dashboard} rowHeight={rowHeight} />);
      expect(drawnRows()).toEqual([80]);
    },
  );

  it('draws the blocks at the height its rows are laid out at', async () => {
    const dashboard = await controllerOf();
    const pitch = () =>
      slot('dashboard-grid-blocks')!
        .querySelector('pattern')!
        .getAttribute('height');
    const view = render(
      <DashboardGrid dashboard={dashboard} editable rowHeight={55} />,
    );
    // A row and the gap under it.
    expect(pitch()).toBe('65');
    view.rerender(
      <DashboardGrid dashboard={dashboard} editable rowHeight={NaN} />,
    );
    expect(pitch()).toBe('90');
  });
});

describe('DashboardWorkbench', () => {
  async function open(rowHeight?: number) {
    render(
      <DashboardWorkbench
        engine={engineOf()}
        definitionId="overview"
        instanceId="board"
        rowHeight={rowHeight}
      />,
    );
    await screen.findByText('Pending', { selector: 'h3' });
  }

  it('lays the board out at 80px rows where the host says nothing', async () => {
    render(
      <DashboardWorkbench
        engine={engineOf()}
        definitionId="overview"
        instanceId="board"
      />,
    );
    await screen.findByText('Pending', { selector: 'h3' });
    expect(drawnRows()).toEqual([80]);
  });

  it('lays the board out at the row height the host gives', async () => {
    await open(55);
    expect(drawnRows()).toEqual([55]);
  });

  it.each(NO_HEIGHTS)(
    'lays the board out at 80px rows where the host gives no height: %s',
    async rowHeight => {
      await open(rowHeight);
      expect(drawnRows()).toEqual([80]);
    },
  );

  /**
   * A panel is added from the first row on screen (D22 A), counted in the
   * rows the board is laid out at: 195px of the grid above the viewport is
   * three rows of 55px and their gaps, and two of 80px.
   */
  it.each([
    { given: 55, fromRow: 3 },
    { given: undefined, fromRow: 2 },
    { given: 0, fromRow: 2 },
  ])(
    'adds a panel from row $fromRow of a board scrolled 195px at a row height of $given',
    async ({ given, fromRow }) => {
      const onAddOwnedAnalysis = vi.fn();
      render(
        <DashboardEditExtensionsContext.Provider value={{ onAddOwnedAnalysis }}>
          <DashboardWorkbench
            engine={engineOf()}
            definitionId="overview"
            instanceId="board"
            rowHeight={given}
          />
        </DashboardEditExtensionsContext.Provider>,
      );
      const user = userEvent.setup({ pointerEventsCheck: 0 });
      await user.click(await screen.findByRole('button', { name: 'Edit' }));
      await screen.findByRole('region', { name: 'Editing' });

      const grid = document.querySelector<HTMLElement>(
        '[data-slot="dashboard-grid"] .react-grid-layout',
      )!;
      vi.spyOn(grid, 'getBoundingClientRect').mockReturnValue({
        x: 0,
        y: -195,
        top: -195,
        left: 0,
        right: 1280,
        bottom: 605,
        width: 1280,
        height: 800,
        toJSON: () => ({}),
      });
      await user.click(screen.getByRole('button', { name: 'Add' }));
      await user.click(
        await screen.findByRole('menuitem', { name: 'New analysis…' }),
      );
      expect(onAddOwnedAnalysis).toHaveBeenCalledWith({ fromRow });
    },
  );
});

describe('EmbeddedDashboard', () => {
  it('lays the board out at 80px rows where the host says nothing', async () => {
    render(<EmbeddedDashboard engine={engineOf()} instanceId="board" />);
    await waitFor(() => expect(slot('panel-title')).not.toBeNull());
    expect(drawnRows()).toEqual([80]);
  });

  it('lays the board out at the row height the host gives', async () => {
    render(
      <EmbeddedDashboard
        engine={engineOf()}
        instanceId="board"
        rowHeight={55}
      />,
    );
    await waitFor(() => expect(slot('panel-title')).not.toBeNull());
    expect(drawnRows()).toEqual([55]);
  });

  it.each(NO_HEIGHTS)(
    'lays the board out at 80px rows where the host gives no height: %s',
    async rowHeight => {
      render(
        <EmbeddedDashboard
          engine={engineOf()}
          instanceId="board"
          rowHeight={rowHeight}
        />,
      );
      await waitFor(() => expect(slot('panel-title')).not.toBeNull());
      expect(drawnRows()).toEqual([80]);
    },
  );
});
