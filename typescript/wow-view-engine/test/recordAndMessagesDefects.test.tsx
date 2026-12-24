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

import { cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import { AggregationFunction } from '@ahoo-wang/wow-client/dsl';
import { MemoryViewStore, ViewEngine, text, type Issue } from '../src/index.js';
import type { RecordDetailController } from '../src/react/useRecordDetail.js';
import {
  en,
  zhCN,
  DataWorkbench,
  MessagesProvider,
  cellText,
  formatIssue,
  formatMessage,
  useViewMessages,
} from '../src/ui/index.js';
import { RecordDetail } from '../src/ui/record/RecordDetail.js';
import { cellValue } from '../src/ui/record/cells.js';
import { OffscreenSummary } from '../src/ui/record/OffscreenSummary.js';
import { TooltipProvider } from '../src/ui/components/tooltip.js';
import { DetailStructure } from '../src/ui/record/DetailStructure.js';
import { valueText } from '../src/ui/kit/display.js';
import { resourcesOf, testSource } from './fixtures.js';
import { dealsDefinition, dealsKanban } from './fixtures/kanban.js';

afterEach(cleanup);

function makeDetail(
  key: string,
  row: Record<string, unknown>,
): RecordDetailController {
  return {
    open: true,
    key,
    status: 'success',
    record: { key, data: row },
    sections: [],
    error: null,
    openRecord: () => {},
    openKey: () => {},
    close: () => {},
    refresh: () => {},
  } as unknown as RecordDetailController;
}

describe('#9970 item 1: nested RecordDetail breadcrumb says keyed section title', () => {
  it('resolves text(key) in the nested detail breadcrumb instead of rendering the raw key', () => {
    const parentRow = { id: 'o-1', title: 'Parent order' };
    const childRow = { id: 'c-1', title: 'Child item' };
    const sections = () => [
      {
        id: 'related',
        title: text('section.related'),
        render: () => <RecordDetail detail={makeDetail('c-1', childRow)} />,
      },
    ];
    render(
      <MessagesProvider
        messages={{ ...en, 'section.related': 'Related items' }}
      >
        <RecordDetail
          detail={makeDetail('o-1', parentRow)}
          sections={sections}
        />
      </MessagesProvider>,
    );
    const breadcrumb = screen.getAllByText('Related items');
    expect(breadcrumb.length).toBeGreaterThanOrEqual(2);
    expect(screen.queryByText(text('section.related'))).toBeNull();
  });
});

describe('#9970 item 3: plural form follows the catalogue language, not the number locale', () => {
  it('uses English plural rules for count 0 when en catalogue is paired with French locale', () => {
    // In French PluralRules('fr').select(0) === 'one', which must NOT pick
    // English's hard-coded '1 record in all' (-one) template.
    expect(
      formatMessage(en, 'label.pagination.total', { count: 0 }, 'fr'),
    ).toBe('0 records in all');
    expect(
      formatMessage(en, 'label.pagination.total', { count: 1 }, 'fr'),
    ).toBe('1 record in all');
    // Falls back to the caller locale when a partial catalogue omits label.language.
    const noLang = { ...en };
    delete (noLang as Record<string, string | undefined>)['label.language'];
    expect(
      formatMessage(noLang, 'label.pagination.total', { count: 0 }, 'fr'),
    ).toBe('1 record in all');
  });
});

describe('#9970 item 4 & Also: no raw action or view kind tokens in refusals', () => {
  it('words write actions in pending and read-only refusals in both English and Chinese', () => {
    const actions = [
      'save',
      'create',
      'rename',
      'changeAudience',
      'delete',
      'preferences',
    ] as const;
    const codes = [
      'view.write.unknown-pending',
      'view.write.conflict-pending',
      'view.write.rejected-pending',
      'view.system.read-only',
      'label.dashboard.write-conflict-pending',
      'label.dashboard.system-read-only',
    ] as const;
    for (const action of actions) {
      for (const code of codes) {
        const found: Issue = {
          code,
          severity: 'error',
          path: [],
          params: { action },
        };
        const enText = formatIssue(en, found);
        const zhText = formatIssue(zhCN, found);
        expect(enText, `en ${code} ${action}`).toContain(
          en[`label.write.noun.${action}`],
        );
        expect(enText, `en ${code} ${action}`).not.toContain('changeAudience');
        expect(zhText, `zh ${code} ${action}`).toContain(
          zhCN[`label.write.noun.${action}`],
        );
        expect(zhText, `zh ${code} ${action}`).not.toContain(action);
      }
    }
    // Unknown write action falls back to the raw token instead of crashing.
    expect(
      formatIssue(en, {
        code: 'view.system.read-only',
        severity: 'error',
        path: [],
        params: { action: 'customWrite' },
      }),
    ).toContain('customWrite');
  });

  it('words view kind in wrong-kind refusals without breaking "a {kind} view" elsewhere', () => {
    for (const kind of ['record', 'analysis', 'dashboard'] as const) {
      const wrongView: Issue = {
        code: 'view.open.wrong-kind',
        severity: 'error',
        path: [],
        params: { kind },
      };
      const wrongBoard: Issue = {
        code: 'label.dashboard.wrong-kind',
        severity: 'error',
        path: [],
        params: { kind },
      };
      expect(formatIssue(en, wrongView)).not.toContain(`(${kind})`);
      expect(formatIssue(zhCN, wrongView)).not.toContain(`（${kind}）`);
      expect(formatIssue(en, wrongBoard)).not.toContain(`(${kind})`);
      expect(formatIssue(zhCN, wrongBoard)).not.toContain(`（${kind}）`);
    }
    // Elsewhere "a {kind} view" must still read naturally without "Record view view".
    const notDeclared: Issue = {
      code: 'runtime.kind.not-declared',
      severity: 'error',
      path: [],
      params: { definition: 'orders', kind: 'record' },
    };
    expect(formatIssue(en, notDeclared)).not.toContain('Record view view');
    expect(formatIssue(zhCN, notDeclared)).not.toContain('记录视图 视图');
    // Unknown kind falls back to the raw token.
    expect(
      formatIssue(en, {
        code: 'view.open.wrong-kind',
        severity: 'error',
        path: [],
        params: { kind: 'customKind' },
      }),
    ).toContain('customKind');
  });

  it('uses the screen wording in both catalogues (Also items)', () => {
    expect(zhCN['view.write.unknown-pending']).toContain('放弃');
    expect(zhCN['view.write.unknown-pending']).not.toContain('搁置');
    expect(en['label.panel.copy-shared.description']).toContain(
      'Save saves the dashboard.',
    );
    expect(en['label.panel.copy-system.description']).toContain(
      'Save saves the dashboard.',
    );
    expect(zhCN['label.panel.copy-shared.description']).toContain(
      '按「保存」保存仪表盘。',
    );
    expect(zhCN['label.panel.copy-system.description']).toContain(
      '按「保存」保存仪表盘。',
    );
    expect(en['record.sort.too-many']).not.toContain('cursor');
    expect(zhCN['record.sort.too-many']).not.toContain('游标');
    expect(zhCN['label.bulk.done']).toContain('条');
    expect(zhCN['label.bulk.failed']).toContain('条');
    expect(zhCN['label.bulk.unknown']).toContain('条');
    expect(zhCN['label.bulk.skipped']).toContain('条');
    expect(zhCN['label.bulk.reason']).toContain('条');
    expect(zhCN['label.bulk.running-failed']).toContain('条');
  });
});

describe('#9970 item 5: int64 exact-number text formats grouped even with no numberFormat', () => {
  function CellProbe({
    value,
    kind,
  }: {
    value: string;
    kind: 'number' | 'string';
  }) {
    const messages = useViewMessages();
    const field = { kind };
    const rendered = cellValue(
      value,
      field,
      messages,
      { locale: 'en-US' },
      'table',
    );
    const textValue = cellText(value, field, messages, { locale: 'en-US' });
    return (
      <div>
        <span data-testid={`cell-${kind}`}>{rendered}</span>
        <span data-testid={`text-${kind}`}>{textValue}</span>
      </div>
    );
  }

  it('groups exact number text on number columns and leaves plain string columns alone', () => {
    render(
      <MessagesProvider messages={en} locale="en-US">
        <CellProbe value="9007199254740993" kind="number" />
        <CellProbe value="9007199254740993" kind="string" />
      </MessagesProvider>,
    );
    expect(screen.getByTestId('cell-number').textContent).toBe(
      '9,007,199,254,740,993',
    );
    expect(screen.getByTestId('text-number').textContent).toBe(
      '9,007,199,254,740,993',
    );
    expect(screen.getByTestId('cell-string').textContent).toBe(
      '9007199254740993',
    );
    expect(screen.getByTestId('text-string').textContent).toBe(
      '9007199254740993',
    );
  });
});

describe('#9970 item 6: kanban lane count formatting and off-screen summary caption', () => {
  it('formats kanban lane count with grouping matching the accessible label', async () => {
    const store = new MemoryViewStore({ instances: [dealsKanban] });
    const engine = new ViewEngine({
      resources: resourcesOf([dealsDefinition()], () =>
        testSource({
          paged: () =>
            Promise.resolve({
              total: 1234,
              exact: true,
              list: [
                {
                  id: 'd-1',
                  title: 'Big deal',
                  stage: 'LEAD',
                  amount: 100,
                },
              ],
            }),
          aggregate: query =>
            Promise.resolve({
              rows: [
                {
                  [query.groupBy![0]!.alias]: 'LEAD',
                  [query.metrics[0]!.alias]: 1234,
                },
              ],
            }),
        }),
      ),
      store,
    });
    const { container } = render(
      <DataWorkbench
        engine={engine}
        definitionId="deals"
        instanceId={dealsKanban.id}
        messages={en}
        locale="en-US"
      />,
    );
    await waitFor(() => {
      const count = container.querySelector('[data-slot="kanban-lane-count"]');
      expect(count).not.toBeNull();
    });
    const leadLane = container.querySelector(
      '[data-slot="kanban-lane"][data-lane*="LEAD"] [data-slot="kanban-lane-count"]',
    );
    expect(leadLane?.textContent).toBe('1,234');
  });

  it('composes off-screen summary caption through label.summary.of', () => {
    const { container } = render(
      <MessagesProvider messages={en} locale="en-US">
        <TooltipProvider>
          <OffscreenSummary
            hint={{
              side: 'right',
              count: 1,
              column: {
                field: 'amount',
                label: 'Amount',
                kind: 'number',
                cell: 'number',
                width: 100,
                sortable: false,
              },
              cell: {
                field: 'amount',
                label: 'Amount',
                function: AggregationFunction.SUM,
                value: 10,
                cell: 'number',
              },
            }}
            scope="page"
            withScope={false}
            onReveal={() => {}}
          />
        </TooltipProvider>
      </MessagesProvider>,
    );
    const label = container.querySelector(
      '[data-slot="summary-offscreen-label"]',
    );
    expect(label?.textContent).toBe('Sum of Amount');
  });
});

describe('#9970 item 7: DetailStructure tolerates bigint nested past 6 levels', () => {
  function DeepProbe({ value }: { value: object }) {
    const messages = useViewMessages();
    return (
      <>
        <DetailStructure
          value={value}
          field={{}}
          read={() => null}
          messages={messages}
          display={{}}
        />
        <span data-testid="deep-cell-text">
          {valueText({ id: 9007199254740995n, label: 'ok' }, messages)}
        </span>
      </>
    );
  }

  it('renders deep nested objects containing bigint without throwing', () => {
    const deep = {
      l1: {
        l2: { l3: { l4: { l5: { l6: { l7: { id: 9007199254740993n } } } } } },
      },
    };
    render(
      <MessagesProvider messages={en}>
        <DeepProbe value={deep} />
      </MessagesProvider>,
    );
    expect(screen.getByText(/9007199254740993/)).toBeTruthy();
    expect(screen.getByTestId('deep-cell-text').textContent).toBe(
      '{"id":"9007199254740995","label":"ok"}',
    );
  });
});
