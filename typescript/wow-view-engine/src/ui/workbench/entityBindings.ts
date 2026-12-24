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
import type { DisplayField } from '../../runtime/reading/display.js';

/** Context handed to {@link EntityBindingOptions.renderChip}. */
export interface EntityChipContext {
  readonly label?: string;
  readonly row?: RecordRow;
  readonly field?: DisplayField;
}

/**
 * What a host says once of one aggregate (`context.aggregate`): how a
 * `DataWorkbench` (or `DatasetWorkbench`) draws a record cell that refers to
 * it. A board's panels, `EmbeddedView` and `QuickTable` show the value
 * itself. A detail or a row action belongs on a definition's own binding
 * (`bind`).
 */
export interface EntityBindingOptions {
  /** Draws a record cell that refers to this entity, in a `DataWorkbench`. */
  renderChip?(id: string, context: EntityChipContext): ReactNode;
}

/** One bound entity (`context.aggregate`) registered with `createWowViewApp` or `ViewHost`. */
export interface EntityBinding extends EntityBindingOptions {
  readonly entityKey: string;
}

/**
 * Says once how a host draws one aggregate (`{context}.{aggregate}`): the
 * chip a `DataWorkbench` draws in every record cell that refers to it. A link
 * goes inside `renderChip`, which receives the id and row; a detail or row
 * action goes on a definition's own binding (`bind`).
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
  return {
    ...(options.renderChip === undefined
      ? {}
      : { renderChip: options.renderChip }),
    entityKey: trimmed,
  };
}
