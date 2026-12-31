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
 * Where a filter editor's lists open (#11678): under the control they belong
 * to, from its start edge, rather than over it with the chosen item on the
 * trigger. Every other select keeps the kit's default, which is the latter.
 */

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import type * as SelectModule from '@base-ui/react/select';
import { cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { createElement, type ComponentProps, type ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { builtinFieldKindRegistry } from '../src/filter/index.js';
import type { FilterLeaf } from '../src/model/index.js';
import type { FilterTreeController } from '../src/react/index.js';
import {
  Select,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '../src/ui/components/select.js';
import { ConditionPill } from '../src/ui/filter/ConditionPill.js';
import { GroupBlock } from '../src/ui/filter/GroupBlock.js';
import { BooleanValue, OptionValue } from '../src/ui/filter/inputs/select.js';
import { ChoiceValue } from '../src/ui/filter/inputs/shared.js';
import { ViewSurface } from '../src/ui/index.js';
import { SelectContent } from '../src/ui/kit/popups.js';

/** What the library is asked of a list's place. */
interface Placement {
  side: unknown;
  align: unknown;
  alignItemWithTrigger: unknown;
}

/**
 * Every select list the library is asked to place, as it was asked. jsdom
 * lays nothing out, so the side and the edge a list ends up on there say
 * nothing; what it was asked for does. The library itself still draws.
 */
const placed = vi.hoisted(() => [] as Placement[]);
vi.mock('@base-ui/react/select', async importOriginal => {
  const actual = await importOriginal<typeof SelectModule>();
  const Positioner = actual.Select.Positioner;
  function RecordingPositioner(props: ComponentProps<typeof Positioner>) {
    placed.push({
      side: props.side,
      align: props.align,
      alignItemWithTrigger: props.alignItemWithTrigger,
    });
    return createElement(Positioner, props);
  }
  return {
    ...actual,
    Select: { ...actual.Select, Positioner: RecordingPositioner },
  };
});

afterEach(() => {
  cleanup();
  placed.length = 0;
});

/** Opens the one select named `name` and hands back its list. */
async function openList(name: string, node: ReactNode): Promise<HTMLElement> {
  render(<ViewSurface>{node}</ViewSurface>);
  await userEvent.click(screen.getByRole('combobox', { name }));
  await screen.findAllByRole('option');
  const lists = document.querySelectorAll<HTMLElement>(
    '[data-slot="select-content"]',
  );
  expect(lists).toHaveLength(1);
  return lists[0]!;
}

/** Under the control, from its start edge. */
function expectUnderControl(list: HTMLElement) {
  expect(list.getAttribute('data-align-trigger')).toBe('false');
  expect(placed[placed.length - 1]).toEqual({
    side: 'bottom',
    align: 'start',
    alignItemWithTrigger: false,
  });
}

const statuses = [
  { value: 'PENDING', label: 'Pending' },
  { value: 'SHIPPED', label: 'Shipped' },
];

describe('where a filter editor’s lists open (#11678)', () => {
  it('opens a condition’s operators under the operator', async () => {
    const leaf: FilterLeaf = {
      field: 'warehouse',
      operator: FilterOperator.CONTAINS,
      value: 'CN',
    };
    const controller = {
      tree: { op: 'and', children: [leaf] },
      fields: [{ name: 'warehouse', label: 'Warehouse', kind: 'string' }],
      kinds: builtinFieldKindRegistry,
      issues: [],
      operatorsFor: () => [FilterOperator.EQ, FilterOperator.CONTAINS],
      editorFor: () => null,
      updateLeaf: vi.fn(),
      remove: vi.fn(),
      negate: vi.fn(),
    } as unknown as FilterTreeController;

    expectUnderControl(
      await openList(
        'Warehouse operator',
        <ConditionPill
          filter={controller}
          leaf={leaf}
          path={[0]}
          Group={GroupBlock}
        />,
      ),
    );
  });

  it.each([
    { picks: 'one', multiple: false, value: 'SHIPPED' },
    { picks: 'several', multiple: true, value: ['SHIPPED'] },
  ])(
    'opens declared options under the value, picking $picks',
    async ({ multiple, value }) => {
      expectUnderControl(
        await openList(
          'Status',
          <OptionValue
            label="Status"
            multiple={multiple}
            value={value}
            options={statuses}
            onChange={vi.fn()}
          />,
        ),
      );
    },
  );

  it('opens a short list of answers under the value', async () => {
    expectUnderControl(
      await openList(
        'Match',
        <ChoiceValue
          label="Match"
          value="SHIPPED"
          items={statuses}
          onChange={vi.fn()}
        />,
      ),
    );
  });

  it('opens yes and no under the value', async () => {
    expectUnderControl(
      await openList(
        'Paid',
        <BooleanValue label="Paid" value={false} onChange={vi.fn()} />,
      ),
    );
  });
});

describe('where any other select opens', () => {
  it('keeps the chosen item on the trigger unless it is told otherwise', async () => {
    const list = await openList(
      'Page size',
      <Select defaultValue="20">
        <SelectTrigger aria-label="Page size">
          <SelectValue />
        </SelectTrigger>
        <SelectContent>
          <SelectItem value="20">20</SelectItem>
          <SelectItem value="50">50</SelectItem>
        </SelectContent>
      </Select>,
    );
    expect(list.getAttribute('data-align-trigger')).toBe('true');
    expect(placed[placed.length - 1]).toEqual({
      side: 'bottom',
      align: 'center',
      alignItemWithTrigger: true,
    });
  });
});
