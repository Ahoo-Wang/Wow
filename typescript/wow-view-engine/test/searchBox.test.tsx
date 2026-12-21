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

import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import type { PagedQuery } from '@ahoo-wang/wow-client/dsl';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  builtinFieldKindRegistry,
  MemoryViewStore,
  ViewEngine,
  type ChartSpec,
  type FilterNode,
  type FilterTree,
} from '../src/index.js';
import { appliedWindow } from '../src/analysis/timeAxis.js';
import { treeController } from '../src/react/filterTree.js';
import { namedReferences } from '../src/react/referenceNames.js';
import { DataTab } from '../src/ui/analysis/DataTab.js';
import { DisplayTab } from '../src/ui/analysis/DisplayTab.js';
import {
  besideRootSearch,
  rootSearch,
  withRootSearch,
  withoutSearchLeaf,
} from '../src/filter/search.js';
import { DataWorkbench, type WorkbenchFeatures } from '../src/ui/index.js';
import {
  ROWS,
  mine,
  ordersDefinition,
  testSource,
  resourcesOf,
} from './fixtures.js';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

const status: FilterNode = {
  field: 'status',
  operator: FilterOperator.EQ,
  value: 'PAID',
};
const and = (...children: FilterNode[]): FilterTree => ({
  op: 'and',
  children,
});

describe('the root search', () => {
  it('is added at the end, replaced where it is, and taken out when blank', () => {
    const added = withRootSearch(and(status), 'keyword', 'late');
    expect(added.children).toEqual([
      status,
      { field: 'keyword', operator: FilterOperator.SEARCH, value: 'late' },
    ]);
    expect(rootSearch(added, 'keyword')).toBe('late');

    const replaced = withRootSearch(added, 'keyword', 'lost');
    expect(replaced.children).toHaveLength(2);
    expect(rootSearch(replaced, 'keyword')).toBe('lost');

    expect(withRootSearch(replaced, 'keyword', '  ')).toEqual(and(status));
  });

  it('narrows an advanced tree whose top is an or, rather than joining it', () => {
    const either: FilterTree = { op: 'or', children: [status] };
    expect(withRootSearch(either, 'keyword', 'late')).toEqual(
      and(either, {
        field: 'keyword',
        operator: FilterOperator.SEARCH,
        value: 'late',
      }),
    );
  });

  it('leaves a search composed inside a group to the editor', () => {
    const nested = and({
      op: 'or',
      children: [
        { field: 'keyword', operator: FilterOperator.SEARCH, value: 'x' },
      ],
    });
    expect(rootSearch(nested, 'keyword')).toBe('');
  });
});

describe('the root search over a stored tree with a malformed child (#9926)', () => {
  // Left as it is for admission to report (`filter.node.invalid`); reading
  // the search off it must not throw first, from a render.
  const malformed = {
    op: 'and',
    children: [null, 7, { field: 'keyword', operator: 'EQ', value: 'late' }],
  } as unknown as FilterTree;

  it('reads and writes past it, rather than throwing', () => {
    expect(rootSearch(malformed, 'keyword')).toBe('late');
    expect(() => withRootSearch(malformed, 'keyword', 'early')).not.toThrow();
    expect(() => withoutSearchLeaf(malformed, 'keyword')).not.toThrow();
    expect(() => besideRootSearch(malformed, 'keyword')).not.toThrow();
  });
});

describe('the search box', () => {
  function open(withSearch = true, features?: WorkbenchFeatures) {
    const base = ordersDefinition();
    const definition = withSearch
      ? ordersDefinition({
          fields: [
            ...base.fields,
            { name: 'keyword', label: 'Search orders', kind: 'search' },
          ],
        })
      : base;
    const paged = vi.fn(() =>
      Promise.resolve({ total: ROWS.length, exact: true, list: [...ROWS] }),
    );
    const engine = new ViewEngine({
      resources: resourcesOf([definition], () => testSource({ paged })),
      store: new MemoryViewStore({ instances: [mine] }),
    });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
        features={features}
      />,
    );
    const last = () =>
      (
        paged.mock.calls[paged.mock.calls.length - 1] as unknown as [PagedQuery]
      )[0];
    return { paged, last };
  }

  it('searches on Enter, not on every key, by the field’s own label', async () => {
    const { paged, last } = open();
    await screen.findAllByRole('row');
    const box = screen.getByRole('searchbox', { name: 'Search orders' });
    const before = paged.mock.calls.length;

    fireEvent.change(box, { target: { value: 'late' } });
    expect(paged.mock.calls.length).toBe(before);

    fireEvent.keyDown(box, { key: 'Enter' });
    await waitFor(() =>
      expect(JSON.stringify(last().filter)).toContain('late'),
    );
  });

  it('leaves an input method’s Enter to the input method', async () => {
    const { paged } = open();
    await screen.findAllByRole('row');
    const box = screen.getByRole('searchbox', { name: 'Search orders' });
    const before = paged.mock.calls.length;

    fireEvent.change(box, { target: { value: '延迟' } });
    fireEvent.keyDown(box, { key: 'Enter', isComposing: true });
    await act(async () => {});
    expect(paged.mock.calls.length).toBe(before);

    // Safari's: the confirming Enter comes after `compositionend`, with
    // `isComposing` already false and `keyCode` still 229.
    fireEvent.keyDown(box, { key: 'Enter', keyCode: 229 });
    await act(async () => {});
    expect(paged.mock.calls.length).toBe(before);
  });

  it('takes the search away, and asks again, from its ✕', async () => {
    const { last } = open();
    await screen.findAllByRole('row');
    const box = screen.getByRole('searchbox', { name: 'Search orders' });
    fireEvent.change(box, { target: { value: 'late' } });
    fireEvent.keyDown(box, { key: 'Enter' });
    await waitFor(() =>
      expect(JSON.stringify(last().filter)).toContain('late'),
    );

    fireEvent.click(screen.getByRole('button', { name: 'Clear the search' }));
    await waitFor(() =>
      expect(JSON.stringify(last().filter)).not.toContain('late'),
    );
    expect((box as HTMLInputElement).value).toBe('');
  });

  it('is not there when the definition declares nothing to search', async () => {
    open(false);
    await screen.findAllByRole('row');
    expect(screen.queryByRole('searchbox')).toBeNull();
  });

  it('is left out where the host turns it off', async () => {
    open(true, { search: false });
    await screen.findAllByRole('row');
    expect(screen.queryByRole('searchbox')).toBeNull();
  });

  it('renders and clears a search past a malformed root child without throwing (#10107)', async () => {
    const base = ordersDefinition();
    const definition = ordersDefinition({
      fields: [
        ...base.fields,
        { name: 'keyword', label: 'Search orders', kind: 'search' },
      ],
    });
    const malformedFilter = {
      op: 'and',
      children: [
        null,
        { field: 'keyword', operator: FilterOperator.EQ, value: 'late' },
      ],
    } as unknown as FilterTree;
    const saved = {
      ...mine,
      config: { ...mine.config, filter: malformedFilter },
    };
    const engine = new ViewEngine({
      resources: resourcesOf([definition], () => testSource()),
      store: new MemoryViewStore({ instances: [saved] }),
    });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );
    const box = (await screen.findByRole('searchbox', {
      name: 'Search orders',
    })) as HTMLInputElement;
    expect(box.value).toBe('late');

    // treeController actions over a malformed root child stay total too.
    let latest = malformedFilter;
    const controller = treeController({
      tree: malformedFilter,
      fields: definition.fields,
      kinds: builtinFieldKindRegistry,
      issues: [],
      searchField: 'keyword',
      onChange: next => {
        latest = next;
      },
    });
    expect(() => controller.clearValue([1])).not.toThrow();
    expect(latest.children).toEqual([null]);
    expect(() => controller.clearValue([0])).not.toThrow();
    expect(controller.editorFor([0])).toBeNull();
    expect(() => controller.updateLeaf([0], { value: 'x' })).not.toThrow();
    expect(() => controller.updateGroup([0], 'or')).not.toThrow();

    // Updating a leaf path that points at a group, or a group path that points
    // at a leaf, leaves the mismatched node untouched instead of throwing.
    const mixedTree: FilterTree = {
      op: 'and',
      children: [
        { op: 'and', children: [] },
        { field: 'keyword', operator: FilterOperator.EQ, value: 'late' },
      ],
    };
    let mixedLatest = mixedTree;
    const mixedController = treeController({
      tree: mixedTree,
      fields: definition.fields,
      kinds: builtinFieldKindRegistry,
      issues: [],
      searchField: 'keyword',
      onChange: next => {
        mixedLatest = next;
      },
    });
    mixedController.updateLeaf([0], { value: 'ignored' });
    expect(mixedLatest.children[0]).toEqual({ op: 'and', children: [] });
    mixedController.updateGroup([1], 'or');
    expect(mixedLatest.children[1]).toEqual({
      field: 'keyword',
      operator: FilterOperator.EQ,
      value: 'late',
    });
    mixedController.updateGroup([0], 'or');
    expect(mixedLatest.children[0]).toEqual({ op: 'or', children: [] });

    // Unknown or prototype-named chart types render nothing in DataTab/DisplayTab (#10105).
    const tabProps = {
      chart: { type: 'constructor' } as unknown as ChartSpec,
      shape: {
        groups: [],
        metrics: [],
        quantities: [],
        moments: new Set<string>(),
        additive: new Set<string>(),
        measures: new Map<string, string>(),
      },
      onChange: () => {},
    } as unknown as Parameters<typeof DataTab>[0];
    expect(render(<DataTab {...tabProps} />).container.innerHTML).toBe('');
    expect(render(<DisplayTab {...tabProps} />).container.innerHTML).toBe('');
    expect(() =>
      namedReferences(malformedFilter, definition.fields, {
        text: (_r: string, id: string | number) => String(id),
        subscribe: () => () => {},
      } as never),
    ).not.toThrow();
    expect(
      appliedWindow(malformedFilter, 'createdAt', new Date(), 'UTC'),
    ).toEqual({ from: null, to: null });
  });
});
