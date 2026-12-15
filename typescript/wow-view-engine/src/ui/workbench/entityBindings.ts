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
import type { DisplayField } from '../kit/display.js';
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
 * Host-declared entity interaction options for one aggregate
 * (`context.aggregate`), automatically applied across every dataset and
 * dashboard referencing that entity (D623/D624 §6.3–§6.4).
 */
export interface EntityBindingOptions {
  /** Builds a host route path for an instance of this entity. */
  route?(id: string, context?: EntityRouteContext): string;
  /**
   * How clicking or inspecting this entity opens its detail:
   * - `'auto-state'`: automatically reads live aggregate state via
   *   `DatasetActionsClient.readState` (`GET {actionsPath}/{field}/state`).
   * - `RecordDetailOptions`: custom detail reading/sections.
   */
  detail?: 'auto-state' | RecordDetailOptions;
  /** Typed `CommandClient`-backed or custom row actions merged by command name. */
  actions?: RecordActions;
  /** Custom chip renderer for cells referencing this entity. */
  renderChip?(id: string, context: EntityChipContext): ReactNode;
}

/** One bound entity (`context.aggregate`) registered with `createWowViewApp` or `ViewHost`. */
export interface EntityBinding extends EntityBindingOptions {
  readonly entityKey: string;
  readonly contextName: string;
  readonly aggregateName: string;
}

/**
 * Declares entity-level navigation, live state detail (`'auto-state'`), typed
 * row action overrides, and chip rendering for a `{context}.{aggregate}` once,
 * shared across all wide tables and dashboards referencing that aggregate
 * (D623/D624 §6.4).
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
