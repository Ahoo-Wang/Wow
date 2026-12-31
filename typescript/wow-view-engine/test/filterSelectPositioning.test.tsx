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
 * And what those lists are called, which is what their control is.
 */

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import type * as SelectModule from '@base-ui/react/select';
import {
  cleanup,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import axe from 'axe-core';
import { createElement, type ComponentProps, type ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { builtinFieldKindRegistry } from '../src/filter/index.js';
import type { FilterLeaf } from '../src/model/index.js';
import type { FilterTreeController } from '../src/react/index.js';
import {
  Select,
  SelectGroup,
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

/** Opens the one select named `name` and hands back its popup. */
async function openList(name: string, node: ReactNode): Promise<HTMLElement> {
  render(<ViewSurface>{node}</ViewSurface>);
  await userEvent.click(screen.getByRole('combobox', { name }));
  await screen.findAllByRole('option');
  const popups = document.querySelectorAll<HTMLElement>(
    '[data-slot="select-content"]',
  );
  expect(popups).toHaveLength(1);
  return popups[0]!;
}

/** Under the control, from its start edge. */
function expectUnderControl(popup: HTMLElement) {
  expect(popup.getAttribute('data-align-trigger')).toBe('false');
  expect(placed[placed.length - 1]).toEqual({
    side: 'bottom',
    align: 'start',
    alignItemWithTrigger: false,
  });
}

/**
 * The list named `name` inside the popup. The popup around it is
 * presentational, where a name says nothing, so it carries none itself.
 */
function namedList(popup: HTMLElement, name: string): HTMLElement {
  expect(popup.hasAttribute('aria-label')).toBe(false);
  expect(popup.hasAttribute('aria-labelledby')).toBe(false);
  return within(popup).getByRole('listbox', { name });
}

/** The rules broken anywhere on the page, the portalled lists included. */
async function violations(): Promise<string[]> {
  const result = await axe.run(document.body, {
    resultTypes: ['violations'],
    // A question about a whole page, which a fragment in a bare body is not;
    // see `accessibility.test.tsx`.
    rules: { region: { enabled: false } },
  });
  return result.violations.map(
    found => `${found.id} (${found.nodes.length} node(s))`,
  );
}

/**
 * Holds the popup in its exit animation once it is closed. jsdom animates
 * nothing, so the library would take the list away at once, where a browser
 * keeps it on screen until the animation ends.
 */
function holdClosing(popup: HTMLElement) {
  const running = { finished: new Promise<Animation>(() => undefined) };
  popup.getAnimations = () => [running as Animation];
}

const statuses = [
  { value: 'PENDING', label: 'Pending' },
  { value: 'SHIPPED', label: 'Shipped' },
];

/** A condition on a text field, with two operators to pick from. */
function warehouseCondition(): ReactNode {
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
  return (
    <ConditionPill
      filter={controller}
      leaf={leaf}
      path={[0]}
      Group={GroupBlock}
    />
  );
}

/** Every select of a filter editor, by the name its control goes by. */
const selects: { what: string; name: string; draw: () => ReactNode }[] = [
  {
    what: 'a condition’s operators',
    name: 'Warehouse operator',
    draw: warehouseCondition,
  },
  {
    what: 'declared options, picking one,',
    name: 'Status',
    draw: () => (
      <OptionValue
        label="Status"
        multiple={false}
        value="SHIPPED"
        options={statuses}
        onChange={vi.fn()}
      />
    ),
  },
  {
    what: 'declared options, picking several,',
    name: 'Status',
    draw: () => (
      <OptionValue
        label="Status"
        multiple
        value={['SHIPPED']}
        options={statuses}
        onChange={vi.fn()}
      />
    ),
  },
  {
    what: 'a short list of answers',
    name: 'Match',
    draw: () => (
      <ChoiceValue
        label="Match"
        value="SHIPPED"
        items={statuses}
        onChange={vi.fn()}
      />
    ),
  },
  {
    what: 'yes and no',
    name: 'Paid',
    draw: () => <BooleanValue label="Paid" value={false} onChange={vi.fn()} />,
  },
];

describe('where a filter editor’s lists open (#11678)', () => {
  it.each(selects)('opens $what under the control', async ({ name, draw }) => {
    expectUnderControl(await openList(name, draw()));
  });
});

/**
 * A listbox with no name is one axe refuses (`aria-input-field-name`). It
 * lets an open one pass, because the trigger points at it (`aria-controls`).
 * A closing one is still on screen until its animation ends, and the trigger
 * no longer points at it: that is where a missing name was found.
 */
describe('what a filter editor’s lists are called', () => {
  it.each(selects)('names $what as the control', async ({ name, draw }) => {
    const list = namedList(await openList(name, draw()), name);
    expect(list.getAttribute('aria-label')).toBe(name);
  });

  it.each(selects)(
    'passes axe with $what open, and still closing',
    async ({ name, draw }) => {
      const popup = await openList(name, draw());
      expect(await violations()).toEqual([]);

      holdClosing(popup);
      await userEvent.keyboard('{Escape}');
      await waitFor(() => expect(popup.hasAttribute('data-closed')).toBe(true));
      const trigger = screen.getByRole('combobox', { name });
      expect(trigger.hasAttribute('aria-controls')).toBe(false);
      expect(namedList(popup, name)).toBeDefined();
      expect(await violations()).toEqual([]);
    },
  );
});

describe('any other select', () => {
  it('keeps the chosen item on the trigger unless it is told otherwise', async () => {
    const popup = await openList(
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
    expect(popup.getAttribute('data-align-trigger')).toBe('true');
    expect(placed[placed.length - 1]).toEqual({
      side: 'bottom',
      align: 'center',
      alignItemWithTrigger: true,
    });
  });

  it('names its list after another element when it is given one', async () => {
    const popup = await openList(
      'Page size',
      <>
        <span id="page-size">Page size</span>
        <Select defaultValue="20">
          <SelectTrigger aria-labelledby="page-size">
            <SelectValue />
          </SelectTrigger>
          <SelectContent aria-labelledby="page-size">
            <SelectGroup>
              <SelectItem value="20">20</SelectItem>
              <SelectItem value="50">50</SelectItem>
            </SelectGroup>
          </SelectContent>
        </Select>
      </>,
    );
    const list = namedList(popup, 'Page size');
    expect(list.getAttribute('aria-labelledby')).toBe('page-size');
  });
});
