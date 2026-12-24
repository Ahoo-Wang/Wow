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
 * Regression suite for UI kit and filter fixes (#9962):
 * 1. Emptying a duration's amount clears the stored amount so Apply does not
 *    compile the old number.
 * 4. `optionLabel` and `DatasetAccessStrip` join lists with the catalogue's
 *    list joiner (`label.filter.join`) rather than a hard-coded `", "`.
 * 5. A condition whose field the definition dropped still shows its stored
 *    value inside its pill.
 * 6. A whitespace-only single text value is treated as blank (not compiled as
 *    `contains("   ")`), matching list entries and search/metadata kinds.
 * 8. `OptionValue` preserves the numeric type of a stored option value no
 *    longer among `options` instead of rewriting it as a string.
 */

import {
  ComparisonOperator,
  DateDiffUnit,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileFilter,
  isBlankLeafValue,
  validateFilter,
  writeValue,
} from '../src/filter/index.js';
import type {
  FieldDefinition,
  FilterLeaf,
  FilterTree,
  FilterValue,
} from '../src/model/index.js';
import { optionLabel } from '../src/runtime/reading/options.js';
import { MessagesProvider, ViewSurface, zhCN } from '../src/ui/index.js';
import { DatasetAccessStrip } from '../src/ui/kit/DatasetAccessStrip.js';
import { DurationValue } from '../src/ui/filter/inputs/duration.js';
import { OptionValue } from '../src/ui/filter/inputs/select.js';
import { ConditionPill } from '../src/ui/filter/ConditionPill.js';
import { GroupBlock } from '../src/ui/filter/GroupBlock.js';
import type { FilterTreeController } from '../src/react/index.js';

afterEach(cleanup);

describe('UI kit and filter fixes (#9962)', () => {
  it('clears a duration condition amount when emptied so Apply refuses the old amount (item 1)', async () => {
    const user = userEvent.setup();
    const initial = writeValue({
      from: 'paidAt',
      comparison: ComparisonOperator.GT,
      value: 48,
      unit: DateDiffUnit.HOUR,
    });
    const changes: FilterValue[] = [];
    const { rerender } = render(
      <ViewSurface>
        <DurationValue
          label="Shipped"
          value={initial}
          times={[{ value: 'paidAt', label: 'Paid' }]}
          onChange={next => changes.push(next)}
        />
      </ViewSurface>,
    );

    const amountInput = screen.getByLabelText(/Shipped ·/) as HTMLInputElement;
    expect(amountInput.value).toBe('48');

    await user.clear(amountInput);
    expect(changes.length).toBeGreaterThan(0);
    const emptied = changes[changes.length - 1];
    expect((emptied as Record<string, unknown>).value).toBeUndefined();

    // Re-rendering with the emptied value keeps the amount box enabled so the
    // user can type a new number.
    rerender(
      <ViewSurface>
        <DurationValue
          label="Shipped"
          value={emptied}
          times={[{ value: 'paidAt', label: 'Paid' }]}
          onChange={next => changes.push(next)}
        />
      </ViewSurface>,
    );
    expect(
      (screen.getByLabelText(/Shipped ·/) as HTMLInputElement).disabled,
    ).toBe(false);

    // Validation refuses the incomplete duration instead of compiling 48.
    const fields: FieldDefinition[] = [
      { name: 'paidAt', label: 'Paid', kind: 'datetime' },
      { name: 'shippedAt', label: 'Shipped', kind: 'datetime' },
    ];
    const tree: FilterTree = {
      op: 'and',
      children: [
        {
          field: 'shippedAt',
          operator: FilterOperator.EXPRESSION,
          value: emptied,
        },
      ],
    };
    const issues = validateFilter(fields, tree, builtinFieldKindRegistry);
    expect(issues.map(found => found.code)).toContain(
      'filter.value.expected-duration',
    );
  });

  it('joins DatasetAccessStrip columns and optionLabel with the catalogue list joiner (item 4)', () => {
    const fields: FieldDefinition[] = [
      { name: 'email', label: '邮箱', kind: 'string' },
      { name: 'phone', label: '手机', kind: 'string' },
    ];
    render(
      <MessagesProvider messages={zhCN}>
        <DatasetAccessStrip
          access={{
            scoped: false,
            maskedColumns: [],
            joinMasks: [{ source: 'customer', columns: ['email', 'phone'] }],
          }}
          fields={fields}
        />
      </MessagesProvider>,
    );
    fireEvent.click(screen.getByRole('button'));
    expect(
      screen.getByText(text =>
        text.includes(`邮箱${zhCN['label.filter.join']}手机`),
      ),
    ).toBeTruthy();

    expect(
      optionLabel(
        ['A', 'B'],
        [
          { value: 'A', label: '甲' },
          { value: 'B', label: '乙' },
        ],
        value => value,
        zhCN['label.filter.join'],
      ),
    ).toBe(`甲${zhCN['label.filter.join']}乙`);
  });

  it('shows the stored value inside the pill for a condition whose field the definition dropped (item 5)', () => {
    const leaf: FilterLeaf = {
      field: 'legacyCode',
      operator: FilterOperator.EQ,
      value: 'VIP-99',
    };
    const controller = {
      tree: { op: 'and', children: [leaf] },
      fields: [{ name: 'warehouse', label: 'Warehouse', kind: 'string' }],
      kinds: builtinFieldKindRegistry,
      issues: [
        {
          code: 'filter.field.unknown',
          severity: 'error',
          path: ['children', 0],
          params: { field: 'legacyCode' },
        },
      ],
      operatorsFor: () => [],
      editorFor: () => null,
      updateLeaf: vi.fn(),
      remove: vi.fn(),
      negate: vi.fn(),
    } as unknown as FilterTreeController;

    render(
      <ViewSurface>
        <ConditionPill
          filter={controller}
          leaf={leaf}
          path={[0]}
          Group={GroupBlock}
        />
      </ViewSurface>,
    );

    expect(screen.getByText('VIP-99')).toBeTruthy();
  });

  it('treats a whitespace-only single text condition as blank rather than compiling contains("   ") (item 6)', () => {
    const field: FieldDefinition = {
      name: 'note',
      label: 'Note',
      kind: 'string',
    };
    const kind = builtinFieldKindRegistry.get('string')!;
    expect(
      isBlankLeafValue(
        '   ',
        FilterOperator.CONTAINS,
        field,
        kind,
        builtinFieldKindRegistry,
      ),
    ).toBe(true);

    const compiled = compileFilter(
      [field],
      {
        op: 'and',
        children: [
          { field: 'note', operator: FilterOperator.CONTAINS, value: '   ' },
        ],
      },
      builtinFieldKindRegistry,
      { now: new Date('2026-09-17T00:00:00Z'), timeZone: 'UTC' },
    );
    expect(compiled).toEqual({ op: FilterOperator.MATCH_ALL });

    // A whitespace entry inside a non-empty list is refused.
    const listIssues = validateFilter(
      [field],
      {
        op: 'and',
        children: [
          { field: 'note', operator: FilterOperator.IN, value: ['ok', '   '] },
        ],
      },
      builtinFieldKindRegistry,
    );
    expect(listIssues.map(found => found.code)).toContain(
      'filter.value.expected-string-list',
    );
  });

  it('preserves the numeric type of a stored enum value no longer in options (item 8)', async () => {
    const user = userEvent.setup();
    const changes: FilterValue[] = [];
    render(
      <ViewSurface>
        <OptionValue
          label="Tier"
          multiple
          value={[99, 1]}
          options={[
            { value: 1, label: 'Gold' },
            { value: 2, label: 'Silver' },
          ]}
          onChange={next => changes.push(next)}
        />
      </ViewSurface>,
    );

    fireEvent.click(screen.getByLabelText('Tier'));
    await user.click(await screen.findByRole('option', { name: 'Silver' }));

    expect(changes).toHaveLength(1);
    expect(changes[0]).toEqual([99, 1, 2]);
  });
});
