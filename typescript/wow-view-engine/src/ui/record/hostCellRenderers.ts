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

import { createContext, useContext, useMemo, type ReactNode } from 'react';
import type { RecordData } from '../../model/index.js';
import type { RecordColumnView } from '../../record/index.js';
import type { RecordCell } from './RecordTable.js';

/**
 * Custom cell renderers keyed by field path (`ViewHostProps.cellRenderers`).
 *
 * Each entry is either a screen-renderer function `(cell) => ReactNode` or an
 * object `{ render, text? }`, where `text` supplies the plain-text reading for
 * CSV exports; returning `undefined` from `text` falls back to default CSV
 * formatting.
 *
 * When a workbench also passes `record.renderCell`, `record.renderCell` takes
 * precedence for screen rendering whenever it returns a non-`undefined` value
 * (including `null`), while `record.renderCell` has no plain-text counterpart:
 * `cellRenderers[field].text` is still consulted for CSV exports.
 */
export type HostCellRenderers = Readonly<
  Record<
    string,
    | ((cell: RecordCell) => ReactNode)
    | {
        readonly render: (cell: RecordCell) => ReactNode;
        readonly text?: (
          value: unknown,
          column: RecordColumnView,
          row: RecordData,
        ) => string | undefined;
      }
  >
>;

const NO_CELL_RENDERERS: HostCellRenderers = {};

/**
 * Per-field custom cell renderers merged from enclosing `ViewHost`s
 * (`ViewHostProps.cellRenderers`, provided by `ViewEngineProvider`).
 */
export const HostCellRenderersContext =
  createContext<HostCellRenderers>(NO_CELL_RENDERERS);

/** Custom cell renderers registered on enclosing `ViewHost`s. */
export function useHostCellRenderers(): HostCellRenderers {
  return useContext(HostCellRenderersContext);
}

/**
 * Dispatches one host cell renderer entry (either a bare function or an object
 * `{ render, text? }`) on `cell`, returning `undefined` when no renderer is
 * registered for `cell.column.field`.
 */
export function renderHostCell(
  cellRenderers: HostCellRenderers,
  cell: RecordCell,
): ReactNode {
  const custom = cellRenderers[cell.column.field];
  if (!custom) return undefined;
  return typeof custom === 'function' ? custom(cell) : custom.render(cell);
}

/**
 * Resolves a `renderCell` callback from enclosing `ViewHost.cellRenderers`, or
 * `undefined` when none are registered so surface defaults stay untouched.
 */
export function useHostRenderCell():
  ((cell: RecordCell) => ReactNode) | undefined {
  const cellRenderers = useHostCellRenderers();
  return useMemo(() => {
    if (Object.keys(cellRenderers).length === 0) return undefined;
    return (cell: RecordCell) => renderHostCell(cellRenderers, cell);
  }, [cellRenderers]);
}
