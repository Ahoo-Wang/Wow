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
  SearchMode,
  SensitivityLevel,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import { analysisScope } from '../src/analysis/capability.js';
import { allowsMetricFilterField } from '../src/analysis/metricFilterField.js';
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

  it('drops aggregatable: true when live descriptor omits aggregatable, and normalizes unknown or public live levels to confidential (L13)', () => {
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
      level: SensitivityLevel.CONFIDENTIAL,
      comparable: false,
    });

    // A live server level spelled 'public' is unknown on the wire and reads as confidential with comparable clamped false.
    const livePublic: QueryModelDescriptor = {
      ...base,
      fields: base.fields.map(entry =>
        entry.path === 'warehouse'
          ? describedField('warehouse', {
              sensitivity: {
                level: 'public',
                comparable: true,
              },
            })
          : entry,
      ),
    };
    const { definition: narrowedPublic } = narrow(def, livePublic);
    expect(
      narrowedPublic.fields.find(f => f.name === 'warehouse')?.sensitivity,
    ).toEqual({
      level: SensitivityLevel.CONFIDENTIAL,
      comparable: false,
    });

    // An unknown live level clamps comparable, aggregationFilterable, and aggregatable to false.
    const liveSealed: QueryModelDescriptor = {
      ...base,
      fields: base.fields.map(entry =>
        entry.path === 'warehouse'
          ? describedField('warehouse', {
              sensitivity: {
                level: 'sealed',
                comparable: true,
                aggregationFilterable: true,
                aggregatable: true,
              },
            })
          : entry,
      ),
    };
    const { definition: narrowedSealed } = narrow(def, liveSealed);
    expect(
      narrowedSealed.fields.find(f => f.name === 'warehouse')?.sensitivity,
    ).toEqual({
      level: SensitivityLevel.CONFIDENTIAL,
      comparable: false,
      aggregationFilterable: false,
      aggregatable: false,
    });

    // Tightening a permissive hand-written DISPLAY sensitivity against a live unknown level clamps all flags false.
    const permissiveDef: DataViewDefinition = {
      ...ordersDefinition(),
      fields: ordersDefinition().fields.map(field =>
        field.name === 'warehouse'
          ? {
              ...field,
              sensitivity: {
                level: SensitivityLevel.DISPLAY,
                comparable: true,
                aggregationFilterable: true,
                aggregatable: true,
              },
            }
          : field,
      ),
    };
    const { definition: tightenedSealed } = narrow(permissiveDef, liveSealed);
    expect(
      tightenedSealed.fields.find(f => f.name === 'warehouse')?.sensitivity,
    ).toEqual({
      level: SensitivityLevel.CONFIDENTIAL,
      comparable: false,
      aggregationFilterable: false,
      aggregatable: false,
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
  });

  it('refuses metric filters on sensitive fields unless aggregationFilterable === true or aggregatable === true', () => {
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
            comparable: true,
            aggregatable: true,
          } as never),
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
            aggregationFilterable: true,
            aggregatable: false,
          }),
        ),
        'contact',
      ),
    ).toBe(true);
    expect(
      allowsMetricFilterField(
        undefined,
        scopeOf(
          fieldOf({
            level: SensitivityLevel.DISPLAY,
            comparable: true,
            aggregationFilterable: false,
            aggregatable: false,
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
            level: SensitivityLevel.CONFIDENTIAL,
            comparable: true,
            aggregationFilterable: true,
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

    // Narrowing against a live descriptor drops unknown/confidential fields from
    // analysis.fields and records capability.analysis.field-unavailable, so
    // allowsMetricFilterField refuses them even when the definition initially
    // opted them into analysis.fields.
    const base = ordersDescriptor();
    const sealedWarehouseDescriptor: QueryModelDescriptor = {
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
    const { definition: narrowed } = narrow(
      ordersDefinition(),
      sealedWarehouseDescriptor,
    );
    expect(
      allowsMetricFilterField(
        narrowed,
        analysisScope(narrowed, narrowed.analysis!),
        'warehouse',
      ),
    ).toBe(false);
  });

  it('clamps operators, sort, comparable, and sensitive in describedField and narrowDefinition for unknown, missing, or non-comparable levels', () => {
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

    const missingLevelDescriptor: QueryModelDescriptor = {
      ...base,
      fields: base.fields.map(entry =>
        entry.path === 'warehouse'
          ? describedField('warehouse', {
              sensitivity: { comparable: true } as never,
            })
          : entry,
      ),
    };
    const matchedMissing = matchDescribedField(
      missingLevelDescriptor,
      'warehouse',
    );
    expect(matchedMissing?.operators.size).toBe(0);
    expect(matchedMissing?.comparable).toBe(false);
    expect(matchedMissing?.sensitive).toBe(true);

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

  it('refuses or narrows root, element, and unnamed search boxes on non-comparable or unknown-level fields', () => {
    const base = ordersDescriptor();
    const descriptor: QueryModelDescriptor = {
      ...base,
      record: {
        ...base.record,
        search: {
          modes: [SearchMode.TERMS],
          fields: ['warehouse', 'secret'],
        },
      },
      fields: [
        ...base.fields,
        describedField('secret', {
          sensitivity: { level: 'sealed', comparable: true },
        }),
        describedField('lines'),
        describedField('lines.note', { scope: 'lines' }),
        describedField('lines.secret', {
          scope: 'lines',
          sensitivity: { level: 'sealed', comparable: true },
        }),
      ],
      elements: [
        {
          path: 'lines',
          filter: true,
          aggregate: false,
          search: {
            modes: [SearchMode.TERMS],
            fields: ['lines.note', 'lines.secret'],
          },
        },
      ],
    };

    const def = ordersDefinition({
      fields: [
        ...ordersDefinition().fields,
        {
          name: 'searchSealedOnly',
          label: 'Search sealed',
          kind: 'search',
          searchFields: ['secret'],
        },
        {
          name: 'searchMixed',
          label: 'Search mixed',
          kind: 'search',
          searchFields: ['secret', 'warehouse'],
        },
        {
          name: 'searchAll',
          label: 'Search all',
          kind: 'search',
        },
        {
          name: 'lines',
          label: 'Lines',
          kind: 'elementMatch',
          elements: [
            { name: 'note', label: 'Note', kind: 'string' },
            {
              name: 'searchLineSealed',
              label: 'Search line sealed',
              kind: 'search',
              searchFields: ['secret'],
            },
            {
              name: 'searchLineMixed',
              label: 'Search line mixed',
              kind: 'search',
              searchFields: ['secret', 'note'],
            },
          ],
        },
      ],
    });

    const { definition: narrowed } = narrow(def, descriptor);
    const byName = (name: string) =>
      narrowed.fields.find(entry => entry.name === name);
    expect(byName('searchSealedOnly')?.operators).toEqual([]);
    expect(byName('searchMixed')?.searchFields).toEqual(['warehouse']);
    expect(byName('searchMixed')?.operators).not.toEqual([]);
    // Model-wide search naming no fields is refused when any indexed field is held.
    expect(byName('searchAll')?.operators).toEqual([]);

    const lines = byName('lines')?.elements ?? [];
    expect(lines.find(e => e.name === 'searchLineSealed')?.operators).toEqual(
      [],
    );
    expect(lines.find(e => e.name === 'searchLineMixed')?.searchFields).toEqual(
      ['note'],
    );
    expect(
      lines.find(e => e.name === 'searchLineMixed')?.operators,
    ).not.toEqual([]);

    // Mongo-style model-wide search (search.fields = []) is still refused when
    // any described field (root or element) is non-comparable.
    const mongoSealedDescriptor: QueryModelDescriptor = {
      ...descriptor,
      record: {
        ...descriptor.record,
        search: {
          modes: [SearchMode.TERMS],
          fields: [],
        },
      },
    };
    const { definition: mongoNarrowed } = narrow(def, mongoSealedDescriptor);
    expect(
      mongoNarrowed.fields.find(entry => entry.name === 'searchAll')?.operators,
    ).toEqual([]);

    // Even when every root field is comparable, a sealed element field still
    // disables unnamed model-wide search (matching server hasIncomparableFields).
    const elementOnlySealedDescriptor: QueryModelDescriptor = {
      ...descriptor,
      record: {
        ...descriptor.record,
        search: {
          modes: [SearchMode.TERMS],
          fields: ['warehouse'],
        },
      },
      fields: descriptor.fields.filter(entry => entry.path !== 'secret'),
    };
    const { definition: elementSealedNarrowed } = narrow(
      def,
      elementOnlySealedDescriptor,
    );
    expect(
      elementSealedNarrowed.fields.find(entry => entry.name === 'searchAll')
        ?.operators,
    ).toEqual([]);

    // Confirm an unnamed root search remains available (both with explicit
    // search.fields and Mongo-style empty search.fields) when every described
    // field on the model is comparable.
    const openFields = descriptor.fields.filter(
      entry => entry.path !== 'secret' && entry.path !== 'lines.secret',
    );
    const openDescriptor: QueryModelDescriptor = {
      ...descriptor,
      record: {
        ...descriptor.record,
        search: {
          modes: [SearchMode.TERMS],
          fields: ['warehouse'],
        },
      },
      fields: openFields,
    };
    const { definition: openNarrowed } = narrow(def, openDescriptor);
    expect(
      openNarrowed.fields.find(entry => entry.name === 'searchAll')?.operators,
    ).not.toEqual([]);

    const openMongoDescriptor: QueryModelDescriptor = {
      ...openDescriptor,
      record: {
        ...openDescriptor.record,
        search: {
          modes: [SearchMode.TERMS],
          fields: [],
        },
      },
    };
    const { definition: openMongoNarrowed } = narrow(def, openMongoDescriptor);
    expect(
      openMongoNarrowed.fields.find(entry => entry.name === 'searchAll')
        ?.operators,
    ).not.toEqual([]);
  });
});

describe('maskedColumnsOf helper (D8)', () => {
  it('deduplicates maskedColumns', () => {
    const access = {
      scoped: true,
      maskedColumns: ['phone', 'email', 'email', 'tax_id'],
    };
    expect([...maskedColumnsOf(access)]).toEqual(['phone', 'email', 'tax_id']);
    expect(maskedColumnsOf(undefined).size).toBe(0);
    expect(datasetMaskedCount(ordersDefinition({ access }))).toBe(3);
  });
});
