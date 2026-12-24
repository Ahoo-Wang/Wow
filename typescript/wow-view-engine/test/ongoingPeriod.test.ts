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
 * A monthly table read in the middle of a month: the month still running
 * says so, as a chart marks the end of its axis — half a month read as a
 * month was a drop that never happened (Storybook review P2, the sales
 * review's 「月度指标」).
 */

import { describe, expect, it } from 'vitest';
import type { AnalysisColumnView } from '../src/index.js';
import { plainFile } from '../src/spi.js';
import {
  analysisCellText,
  analysisCsvCell,
} from '../src/ui/analysis/tableColumns.js';
import { zhCN } from '../src/ui/index.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import { formattersFor } from './fixtures/columns.js';
import { AggregationDateUnit } from '@ahoo-wang/wow-client/dsl';

const en = formattersFor(defaultMessages);
const zh = formattersFor(zhCN);
const EN = { locale: 'en', timeZone: 'UTC' };
const ZH = { locale: 'zh-CN', timeZone: 'UTC' };
const july = Date.UTC(2026, 6, 1);
const august = Date.UTC(2026, 7, 1);
const september = Date.UTC(2026, 8, 1);
const month: AnalysisColumnView = {
  alias: 'month',
  label: '月份',
  role: 'group',
  kind: 'datetime',
  dateUnit: AggregationDateUnit.MONTH,
  timeZone: 'UTC',
  unfinished: september,
};

describe('a month still running or cut short, in a table cell and file', () => {
  it('writes the running month as under way, and the others as they are', () => {
    expect(analysisCellText(september, month, zh, ZH)).toBe(
      '2026年9月（进行中）',
    );
    expect(analysisCellText(august, month, zh, ZH)).toBe('2026年8月');
  });

  it('writes every month as it is where none is running', () => {
    const ended: AnalysisColumnView = { ...month, unfinished: undefined };
    expect(analysisCellText(september, ended, zh, ZH)).toBe('2026年9月');
  });

  it('writes a cut month and a month both cut and running, in a cell and in the file (#10310)', () => {
    const cutAndRunning: AnalysisColumnView = {
      ...month,
      cutPeriods: [july, september],
    };
    expect(analysisCellText(july, cutAndRunning, zh, ZH)).toBe(
      '2026年7月（只含一段）',
    );
    expect(analysisCellText(september, cutAndRunning, zh, ZH)).toBe(
      '2026年9月（只含一段，进行中）',
    );
    expect(analysisCsvCell(july, cutAndRunning, en, EN).text).toBe(
      'July 2026 (part of it)',
    );
    expect(analysisCsvCell(september, cutAndRunning, en, EN).text).toBe(
      'September 2026 (part of it, in progress)',
    );

    const rows = [{ month: july }, { month: august }, { month: september }];
    const file = plainFile(rows, [cutAndRunning], {
      context: { locale: 'en', timeZone: 'UTC' },
      other: String,
      shown: rows,
      withholds: () => false,
      unsaid: () => false,
    });
    expect(file.text).toContain('July 2026 (part of it)');
    expect(file.text).toContain('September 2026 (part of it, in progress)');
    expect(file.text).not.toContain('August 2026 (');
  });
});
