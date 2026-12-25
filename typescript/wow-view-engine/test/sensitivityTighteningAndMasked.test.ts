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
  SensitivityLevel,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import { allowsMetricFilterField } from '../src/analysis/validateMetrics.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import { describedField as matchDescribedField } from '../src/capabilities/match.js';
import {
  builtinFieldKindRegistry,
  defineView,
  type DataViewDefinition,
  type FieldDefinition,
} from '../src/index.js';
import {
  isMaskedField,
  isWithheldField,
  maskedColumnsOf,
} from '../src/model/fieldSensitivity.js';
import { datasetMaskedCount } from '../src/ui/workbench/DatasetSwitcher.js';
import { ordersDefinition } from './fixtures.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

const narrow = (
  definition: DataViewDefinition,
  descriptor: QueryModelDescriptor,
) => narrowDefinition(definition, descriptor, builtinFieldKindRegistry);

describe('monotonic sensitivity tightening (TB-1)', () => {
  it('tightens level, comparable, aggregatable, and mask together during narrowing', () => {
    const def = ordersDefinition({
      fields: ordersDefinition().fields.map(field =>
        field.name === 'warehouse'
          ? {
              ...field,
              sensitivity: {
                level: SensitivityLevel.DISPLAY,
                comparable: true,
                aggregatable: true,
              },
            }
          : field,
      ),
    });
    const base = ordersDescriptor();
    const live: QueryModelDescriptor = {
      ...base,
      fields: base.fields.map(entry =>
        entry.path === 'warehouse'
          ? describedField('warehouse', {
              sensitivity: {
                level: SensitivityLevel.CONFIDENTIAL,
                comparable: false,
                aggregatable: false,
                mask: 'redact',
              },
            })
          : entry,
      ),
    };
    const { definition } = narrow(def, live);
    expect(
      definition.fields.find(f => f.name === 'warehouse')?.sensitivity,
    ).toEqual({
      level: SensitivityLevel.CONFIDENTIAL,
      comparable: false,
      aggregatable: false,
      mask: 'redact',
    });
  });

  it('drops aggregatable: true when live descriptor omits aggregatable, and adopts unknown stricter levels', () => {
    const def = ordersDefinition({
      fields: ordersDefinition().fields.map(field =>
        field.name === 'warehouse'
          ? {
              ...field,
              sensitivity: {
                level: SensitivityLevel.CONFIDENTIAL,
                comparable: true,
                aggregatable: true,
              },
            }
          : field,
      ),
    });
    const base = ordersDescriptor();
    const live: QueryModelDescriptor = {
      ...base,
      fields: base.fields.map(entry =>
        entry.path === 'warehouse'
          ? describedField('warehouse', {
              sensitivity: {
                level: 'sealed',
                comparable: false,
              },
            })
          : entry,
      ),
    };
    const { definition } = narrow(def, live);
    expect(
      definition.fields.find(f => f.name === 'warehouse')?.sensitivity,
    ).toEqual({
      level: 'sealed',
      comparable: false,
    });
  });

  it('prevents defineView spec.more.sensitivity from loosening described.sensitivity', () => {
    const descriptor = ordersDescriptor({
      fields: [
        describedField('id'),
        describedField('warehouse', {
          sensitivity: {
            level: SensitivityLevel.CONFIDENTIAL,
            comparable: false,
            aggregatable: false,
            mask: 'redact',
          },
        }),
      ],
    });
    const definition = defineView(descriptor, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: {
        id: 'Order',
        warehouse: {
          label: 'Warehouse',
          more: {
            sensitivity: {
              level: SensitivityLevel.DISPLAY,
              comparable: true,
              aggregatable: true,
            },
          } as never,
        },
      },
    });
    expect(
      definition.fields.find(f => f.name === 'warehouse')?.sensitivity,
    ).toEqual({
      level: SensitivityLevel.CONFIDENTIAL,
      comparable: false,
      aggregatable: false,
      mask: 'redact',
    });
  });
});

describe('fail-closed sensitivity withholding and masking (TB-2)', () => {
  const fieldOf = (
    sensitivity?: FieldDefinition['sensitivity'],
  ): FieldDefinition => ({
    name: 'contact',
    label: 'Contact',
    kind: 'string',
    ...(sensitivity ? { sensitivity } : {}),
  });

  it('withholds unknown levels, display without mask, non-comparable, and masked fields; allows plain public', () => {
    expect(isWithheldField(fieldOf())).toBe(false);
    expect(
      isWithheldField(fieldOf({ level: 'public', comparable: true })),
    ).toBe(false);
    expect(
      isWithheldField(fieldOf({ level: 'public', comparable: false })),
    ).toBe(true);
    expect(
      isWithheldField(
        fieldOf({ level: 'public', comparable: true, mask: 'last4' }),
      ),
    ).toBe(true);
    expect(
      isWithheldField(
        fieldOf({ level: SensitivityLevel.DISPLAY, comparable: true }),
      ),
    ).toBe(true);
    expect(
      isWithheldField(fieldOf({ level: 'sealed', comparable: true })),
    ).toBe(true);
    expect(
      isWithheldField(fieldOf({ level: 'regulated', comparable: true })),
    ).toBe(true);
    expect(
      isWithheldField(fieldOf({ level: 'internal', comparable: true })),
    ).toBe(true);
    expect(
      isWithheldField({ sensitivity: { comparable: true } as never }),
    ).toBe(true);
    expect(
      isMaskedField(
        { name: 'contact', sensitivity: { comparable: true } as never },
        undefined,
      ),
    ).toBe(true);
  });

  it('treats any non-public sensitivity as masked even without mask', () => {
    expect(isMaskedField(fieldOf(), undefined)).toBe(false);
    expect(
      isMaskedField(fieldOf({ level: 'public', comparable: true }), undefined),
    ).toBe(false);
    expect(
      isMaskedField(
        fieldOf({ level: 'public', comparable: true, mask: 'last4' }),
        undefined,
      ),
    ).toBe(true);
    expect(
      isMaskedField(
        fieldOf({ level: SensitivityLevel.DISPLAY, comparable: true }),
        undefined,
      ),
    ).toBe(true);
    expect(
      isMaskedField(fieldOf({ level: 'sealed', comparable: false }), undefined),
    ).toBe(true);
    expect(
      isMaskedField(fieldOf(), { scoped: false, maskedColumns: ['contact'] }),
    ).toBe(true);
    expect(
      isMaskedField(fieldOf(), {
        scoped: false,
        joinMasks: [{ source: 'crm.c', columns: ['contact'] }],
      }),
    ).toBe(true);
  });

  it('refuses metric filters on sensitive fields unless aggregatable === true', () => {
    const scopeOf = (field: FieldDefinition) => ({
      aggregations: new Map(),
      fields: new Map([[field.name, field]]),
    });
    expect(
      allowsMetricFilterField(
        undefined,
        scopeOf(fieldOf({ level: SensitivityLevel.DISPLAY, comparable: true })),
        'contact',
      ),
    ).toBe(false);
    expect(
      allowsMetricFilterField(
        undefined,
        scopeOf(fieldOf({ level: 'sealed', comparable: false })),
        'contact',
      ),
    ).toBe(false);
    expect(
      allowsMetricFilterField(
        undefined,
        scopeOf(
          fieldOf({ level: 'sealed', comparable: true, aggregatable: true }),
        ),
        'contact',
      ),
    ).toBe(false);
    expect(
      allowsMetricFilterField(
        undefined,
        scopeOf(
          fieldOf({
            level: SensitivityLevel.CONFIDENTIAL,
            comparable: true,
            aggregatable: true,
          }),
        ),
        'contact',
      ),
    ).toBe(false);
    expect(
      allowsMetricFilterField(
        undefined,
        scopeOf(
          fieldOf({
            level: SensitivityLevel.DISPLAY,
            comparable: false,
            aggregatable: true,
          }),
        ),
        'contact',
      ),
    ).toBe(false);
    expect(
      allowsMetricFilterField(
        undefined,
        scopeOf(
          fieldOf({
            level: SensitivityLevel.DISPLAY,
            comparable: true,
            aggregatable: true,
          }),
        ),
        'contact',
      ),
    ).toBe(true);
    expect(
      allowsMetricFilterField(
        undefined,
        scopeOf(fieldOf({ level: 'public', comparable: true })),
        'contact',
      ),
    ).toBe(true);
  });

  it('clamps operators, sort, comparable, and sensitive in describedField and narrowDefinition for unknown or non-comparable levels', () => {
    const base = ordersDescriptor();
    const sealedDescriptor: QueryModelDescriptor = {
      ...base,
      fields: base.fields.map(entry =>
        entry.path === 'warehouse'
          ? describedField('warehouse', {
              sensitivity: {
                level: 'sealed',
                comparable: true,
                aggregatable: true,
              },
            })
          : entry,
      ),
    };
    const matchedSealed = matchDescribedField(sealedDescriptor, 'warehouse');
    expect(matchedSealed?.operators.size).toBe(0);
    expect(matchedSealed?.sort).toEqual({ paged: false, cursor: false });
    expect(matchedSealed?.comparable).toBe(false);
    expect(matchedSealed?.sensitive).toBe(true);

    const { definition: narrowedSealed } = narrow(
      ordersDefinition({
        fields: ordersDefinition().fields.map(field =>
          field.name === 'warehouse' ? { ...field, sortable: true } : field,
        ),
      }),
      sealedDescriptor,
    );
    const narrowedWarehouse = narrowedSealed.fields.find(
      f => f.name === 'warehouse',
    );
    expect(narrowedWarehouse?.operators).toEqual([]);
    expect(narrowedWarehouse?.sortable).toBe(false);
    expect(
      narrowedSealed.analysis?.fields.map(entry => entry.field) ?? [],
    ).not.toContain('warehouse');

    const nonComparableDisplay: QueryModelDescriptor = {
      ...base,
      fields: base.fields.map(entry =>
        entry.path === 'warehouse'
          ? describedField('warehouse', {
              sensitivity: {
                level: SensitivityLevel.DISPLAY,
                comparable: false,
                aggregatable: true,
              },
            })
          : entry,
      ),
    };
    const matchedDisplay = matchDescribedField(
      nonComparableDisplay,
      'warehouse',
    );
    expect(matchedDisplay?.operators.size).toBe(0);
    expect(matchedDisplay?.sort).toEqual({ paged: false, cursor: false });
    expect(matchedDisplay?.comparable).toBe(false);
    expect(matchedDisplay?.sensitive).toBeUndefined();
  });
});

describe('maskedColumnsOf union helper (D8)', () => {
  it('deduplicates direct maskedColumns and joinMasks columns', () => {
    const access = {
      scoped: true,
      maskedColumns: ['phone', 'email'],
      joinMasks: [
        { source: 'crm.customer', columns: ['email', 'tax_id'] },
        { source: 'crm.org', columns: ['tax_id', 'bank_no'] },
      ],
    };
    expect([...maskedColumnsOf(access)]).toEqual([
      'phone',
      'email',
      'tax_id',
      'bank_no',
    ]);
    expect(maskedColumnsOf(undefined).size).toBe(0);
    expect(datasetMaskedCount(ordersDefinition({ access }))).toBe(4);
  });
});
