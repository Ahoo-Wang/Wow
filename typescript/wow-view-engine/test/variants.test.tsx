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
 * The four wrappers here that hold what a vendored component's cva does not
 * (`LineAlert` is the fifth, in `ui/kit/alerts.tsx`, and `test/statusStrip` holds
 * that one), and the one rule that put them there (D16-8): `ui/components/**` is
 * upstream source and is never edited by hand, and a call site never carries
 * a component's colours in a `className`.
 *
 * The assertions are on classes, which is unusual here and is the point: the
 * question each one asks is *where the colour is written*, and that is a
 * question about the class string and nothing else. What the colours then
 * measure against the surface belongs to the browser stories
 * (`BadgesOnRowsInLightTheme` / `InDarkTheme`).
 *
 * This file is also the **one home** for those class strings (A-09). A
 * wrapper says what it is on the element — `data-tone` on `ToneBadge` and
 * `DestructiveAction`, `aria-current` on `SidebarItem` — and every other
 * suite asks that instead: `test/viewList` asks which row is open,
 * `test/viewManagerUi` asks whether an answer is the destructive one, and
 * neither names a fill. A colour moving into a different variant therefore
 * turns this file red and nothing else.
 */

import { cleanup, render, screen } from '@testing-library/react';
import type { VariantProps } from 'class-variance-authority';
import { afterEach, describe, expect, expectTypeOf, it } from 'vitest';
import type {
  LineAlertFrame,
  lineAlertVariants,
} from '../src/ui/kit/alerts.js';
import type {
  ControlChromeProps,
  controlChromeVariants,
} from '../src/ui/kit/pills.js';
import {
  AddButton,
  SidebarItem,
  TableDataRow,
  ToneBadge,
} from '../src/ui/kit/variants.js';
import { PillInput, PillSelectTrigger } from '../src/ui/kit/pills.js';
import { Select } from '../src/ui/components/select.js';
import { ViewSurface } from '../src/ui/index.js';

afterEach(cleanup);

describe('ToneBadge', () => {
  it('tints a toned badge and leaves a neutral one its edge', () => {
    render(
      <ViewSurface>
        <ToneBadge tone="info">Running</ToneBadge>
        <ToneBadge tone="success">Shipped</ToneBadge>
        <ToneBadge tone="danger">Cancelled</ToneBadge>
        <ToneBadge>Boxed</ToneBadge>
      </ViewSurface>,
    );
    const [info, success, danger, neutral] = [
      ...document.querySelectorAll<HTMLElement>('[data-slot="badge"]'),
    ];

    // The soft recipe: a tint of the tone, written in the tone, with an edge
    // of it — the ink measured on every row ground in the browser stories.
    // The tint and the edge are the stylesheet's, by `data-tone`, as much of
    // the tone as the theme's `badge-fill` and `badge-edge` say (10% and 30%
    // unset; theme-architecture.md 4.2) — the recipe writes the words alone.
    expect(info.dataset.tone).toBe('info');
    expect(info.className).toContain('fve:text-info');
    expect(success.dataset.tone).toBe('success');
    expect(danger.dataset.tone).toBe('danger');
    expect(success.className).toContain('fve:text-success');
    expect(success.className).not.toContain('fve:bg-success/10');
    expect(success.className).not.toContain('fve:border-success/30');
    // Danger writes in its own token in both modes: the dark-only mix
    // toward the foreground went with the quieter dark status colours (Q44),
    // whose ink `test/presetContrast.test.ts` measures in every preset.
    expect(danger.className).toContain('fve:text-destructive');
    expect(danger.className).not.toContain('dark:text-');
    // No tone is no fill at all: the edge is the whole of a neutral badge,
    // because the row under it moves through the registry's `secondary`.
    expect(neutral.className).toContain('fve:border-input');
    expect(neutral.className).not.toContain('fve:bg-success');
    // The dot says "a status"; a neutral value is only a value.
    expect(success.className).toContain("fve:before:content-['']");
    expect(neutral.className).not.toContain('before:content');
  });

  it('says its tone on the element, so nothing has to read a colour', () => {
    render(
      <ViewSurface>
        <ToneBadge tone="warning">Pending</ToneBadge>
      </ViewSurface>,
    );
    expect(
      document.querySelector('[data-slot="badge"]')?.getAttribute('data-tone'),
    ).toBe('warning');
  });

  it('drops the dot where an icon already marks the badge', () => {
    render(
      <ViewSurface>
        <ToneBadge tone="success" dot={false}>
          +20%
        </ToneBadge>
      </ViewSurface>,
    );
    // The tone stays; only the dot the icon would stand beside goes.
    const badge = document.querySelector<HTMLElement>('[data-slot="badge"]')!;
    expect(badge.className).toContain('fve:text-success');
    expect(badge.className).toContain('fve:before:hidden');
  });
});

describe('AddButton', () => {
  /**
   * Not chosen yet (review of #3781): the registry's outline edge, dashed,
   * in the registry's own edge colours; hover and focus are the registry's.
   */
  it('draws the outline edge dashed, and says it adds', () => {
    render(
      <ViewSurface>
        <AddButton>Add</AddButton>
      </ViewSurface>,
    );
    const button = screen.getByRole('button', { name: 'Add' });
    expect(button.getAttribute('data-affordance')).toBe('add');
    expect(button.className).toContain('fve:border-dashed');
    expect(button.className).toContain('fve:border-border');
    expect(button.className).toContain('fve:dark:border-input');
    expect(button.className).toContain('fve:hover:bg-muted');
    expect(button.className).toContain('fve:focus-visible:ring-ring/50');
  });
});

describe('the controls of a condition pill', () => {
  /**
   * One border per condition (D12). The class is the control's own now
   * rather than a `[&_[data-slot=input]]:…` reaching down from the pill,
   * which is the pattern a registry rename undoes without a word.
   */
  it('draws no chrome of its own unless asked for the box back', () => {
    render(
      <ViewSurface>
        <PillInput aria-label="In a pill" />
        <PillInput aria-label="On its own" chrome="box" />
      </ViewSurface>,
    );
    const [inPill, alone] = [
      ...document.querySelectorAll<HTMLElement>('[data-slot="input"]'),
    ];
    expect(inPill.className).toContain('fve:border-transparent');
    expect(inPill.className).toContain('fve:bg-transparent');
    expect(alone.className).not.toContain('fve:border-transparent');
    // Everything the registry ships is still on both of them: the wrapper
    // adds a layer, it does not replace the component's own class.
    expect(alone.className).toContain('fve:border-input');
    expect(inPill.className).toContain('fve:focus-visible:ring-ring/50');
  });

  it('strips the select the same way, and keeps its accessible name', () => {
    render(
      <ViewSurface>
        <Select items={[]}>
          <PillSelectTrigger aria-label="Operator" size="sm" />
        </Select>
      </ViewSurface>,
    );
    const trigger = screen.getByLabelText('Operator');
    expect(trigger.getAttribute('data-slot')).toBe('select-trigger');
    expect(trigger.className).toContain('fve:border-transparent');
    expect(trigger.className).toContain('fve:shadow-none');
  });
});

describe('SidebarItem', () => {
  it('marks the open view as a raised sheet rather than with another grey', () => {
    render(
      <ViewSurface>
        <SidebarItem current>Mine</SidebarItem>
        <SidebarItem>Ours</SidebarItem>
      </ViewSurface>,
    );
    const current = screen.getByRole('button', { name: 'Mine' });
    const other = screen.getByRole('button', { name: 'Ours' });

    // A sheet of the work area's ground with an edge all round — no bar,
    // whose inset shadow bent round the item's corners into a "(".
    // The sheet is the theme's `nav-current` roles: the work area's
    // `background`, its words, the `border` edge and the `shadow-xs` lift
    // unless a theme says otherwise.
    expect(current.className).toContain('fve:bg-nav-current');
    expect(current.className).toContain('fve:text-nav-current-foreground');
    expect(current.className).toContain('fve:border-nav-current-edge');
    expect(current.className).toContain('fve:shadow-nav-current');
    expect(current.className).not.toContain('shadow-[inset');
    expect(current.getAttribute('aria-current')).toBe('true');
    // Hover is the column's own step in the other direction — on this ground
    // the ghost variant's `muted` *is* the ground.
    expect(other.className).toContain('fve:hover:bg-sidebar-accent');
    expect(other.className).not.toContain('fve:border-nav-current-edge');
  });
});

/**
 * The three states of one row of records, which is the one wrapper here
 * whose colours are load-bearing for something other than reading: a cell of
 * a held column is `bg-inherit`, so a row's fill is what a frozen column is
 * painted in as well (`ui/record/sticky.ts`).
 */
describe('TableDataRow', () => {
  const row = () => {
    const { container } = render(
      <table>
        <tbody>
          <TableDataRow />
          <TableDataRow data-state="selected" />
        </tbody>
      </table>,
    );
    return [...container.querySelectorAll('tr')];
  };

  it('fills a row opaquely at rest and under the pointer', () => {
    const [rest] = row();
    // A wash is what the registry hovers to — `bg-muted/50` — and through
    // it the reader saw the scrolling column the held cell stands in front
    // of. `--_fve-row-hover` is the same shade mixed rather than washed, and the
    // opacity itself is measured in the browser (`PinnedEdges`).
    // At rest the row is the rows' ground (`content`, the page's own
    // unset), and every other one the stripe a theme may turn on.
    expect(rest.className).toContain('fve:bg-content');
    expect(rest.className).toContain('fve:even:bg-row-stripe');
    expect(rest.className).toContain('fve:hover:bg-row-hover');
    // The row whose menu is open, which the registry washes the same way.
    expect(rest.className).toContain('fve:has-aria-expanded:bg-row-hover');
    expect(rest.className).not.toContain('fve:hover:bg-muted/50');
    expect(rest.className).not.toContain('fve:has-aria-expanded:bg-muted/50');
  });

  it('keeps a picked row picked while the pointer is on it', () => {
    const [, selected] = row();
    // Said again at the higher specificity, or the unqualified `:hover`
    // above takes the tint away and with it the only mark saying the row is
    // in the selection.
    // The tint is the theme's `row-selected` role, `muted` unset.
    expect(selected.className).toContain(
      'fve:data-[state=selected]:bg-row-selected',
    );
    expect(selected.className).toContain(
      'fve:data-[state=selected]:hover:bg-row-selected',
    );
    expect(selected.className).toContain(
      'fve:data-[state=selected]:text-row-selected-foreground',
    );
  });

  it('leaves the row its own layout classes', () => {
    const { container } = render(
      <table>
        <tbody>
          <TableDataRow className="fve:group/row" />
        </tbody>
      </table>,
    );
    expect(container.querySelector('tr')!.className).toContain('fve:group/row');
  });
});

/**
 * The public prop types are written out rather than read off the recipes
 * (R2-85), so a registry update cannot change `/ui`'s API; these hold the
 * written-out members to the recipes' variants, so the two cannot drift.
 */
describe('the variant props /ui publishes', () => {
  it('match the recipes they draw with', () => {
    expectTypeOf<LineAlertFrame>().toEqualTypeOf<
      NonNullable<VariantProps<typeof lineAlertVariants>['frame']>
    >();
    expectTypeOf<NonNullable<ControlChromeProps['chrome']>>().toEqualTypeOf<
      NonNullable<VariantProps<typeof controlChromeVariants>['chrome']>
    >();
  });
});
