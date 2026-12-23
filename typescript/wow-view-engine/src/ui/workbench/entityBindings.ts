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

import type { ReactNode } from 'react';
import type { RecordRow } from '../../record/index.js';
import type { RecordActions } from '../../runtime/actions.js';
import type { DisplayField } from '../../runtime/reading/display.js';
import type { RecordDetailOptions } from './RecordParts.js';

/** Context handed to {@link EntityBindingOptions.route}. */
export interface EntityRouteContext {
  readonly tenantId?: string;
  readonly row?: RecordRow;
}

/** Context handed to {@link EntityBindingOptions.renderChip}. */
export interface EntityChipContext {
  readonly label?: string;
  readonly row?: RecordRow;
  readonly field?: DisplayField;
}

/**
 * What a host says once of one aggregate (`context.aggregate`). The engine
 * draws `renderChip` alone, and only in the record views of a `DataWorkbench`
 * (or `DatasetWorkbench`): a board's panels, `EmbeddedView` and `QuickTable`
 * show the value itself. It draws nothing of `route`, `detail` and `actions`,
 * which are the host's to read back: a definition shows a detail or an action
 * once the host gives it to that definition's own binding (`bind`).
 */
export interface EntityBindingOptions {
  /** Builds a host route path for an instance of this entity; not drawn. */
  route?(id: string, context?: EntityRouteContext): string;
  /** The detail of this entity: how it is read and its sections; not drawn. */
  detail?: RecordDetailOptions;
  /** The commands of this entity, as `bind` takes them; not drawn. */
  actions?: RecordActions;
  /** Draws a record cell that refers to this entity, in a `DataWorkbench`. */
  renderChip?(id: string, context: EntityChipContext): ReactNode;
}

/** One bound entity (`context.aggregate`) registered with `createWowViewApp` or `ViewHost`. */
export interface EntityBinding extends EntityBindingOptions {
  readonly entityKey: string;
  readonly contextName: string;
  readonly aggregateName: string;
}

/**
 * Says once what a host has for one aggregate (`{context}.{aggregate}`): the
 * chip a `DataWorkbench` draws in every record cell that refers to it, and a
 * route, a detail and row actions, which the engine keeps for the host to
 * read and does not draw. {@link EntityBindingOptions} names where they go.
 */
export function bindEntity(
  entityKey: string,
  options: EntityBindingOptions = {},
): EntityBinding {
  const trimmed = entityKey.trim();
  const dot = trimmed.indexOf('.');
  if (
    dot <= 0 ||
    dot === trimmed.length - 1 ||
    trimmed.indexOf('.', dot + 1) !== -1
  ) {
    throw new Error(
      `bindEntity expects a "context.aggregate" key, got "${entityKey}".`,
    );
  }
  const contextName = trimmed.slice(0, dot);
  const aggregateName = trimmed.slice(dot + 1);
  return {
    ...options,
    entityKey: trimmed,
    contextName,
    aggregateName,
  };
}
