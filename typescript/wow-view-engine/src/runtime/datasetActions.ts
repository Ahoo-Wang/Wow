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

import type { FieldOption } from '../model/index.js';
import {
  actions,
  type ActionForm,
  type ActionFormField,
  type RecordAction,
  type RecordActions,
} from './actions.js';

/** Authoritative `actionsPath` string or `DatasetEntry` carrying `actionsPath`. */
export type DatasetActionsSourceLike =
  string | { readonly actionsPath?: string | null };

/** One discovered command input parameter on a dataset reference action. */
export interface DatasetCommandInput {
  readonly name: string;
  readonly type: string;
  readonly required: boolean;
  readonly description?: string | null;
  readonly options?: readonly string[] | null;
}

/** One discovered command on a dataset reference field. */
export interface DatasetReferenceCommand {
  readonly name: string;
  readonly description?: string | null;
  readonly inputs: readonly DatasetCommandInput[];
}

/** One reference field returned by `GET {actionsPath}`. */
export interface DatasetReferenceField {
  readonly field: string;
  readonly label?: string | null;
  readonly context: string;
  readonly aggregate: string;
  readonly tenantField?: string | null;
  readonly statePreview?: boolean;
  readonly commands: readonly DatasetReferenceCommand[];
}

/** Wire payload returned by `GET {actionsPath}` (structurally identical to `ReferenceActions`). */
export interface DatasetReferenceActions {
  readonly fields: readonly DatasetReferenceField[];
}

/** Minimal `DatasetActionsClient` sender contract (DOM-lib-free, structurally matches `DatasetActionsClient`). */
export interface DatasetActionsSender {
  send(
    entryOrPath: DatasetActionsSourceLike,
    field: string,
    command: string,
    request: {
      readonly target: { readonly id: string; readonly tenantId?: string };
      readonly body?: unknown;
    },
    options?: {
      readonly signal?: AbortSignal;
      readonly wait?: unknown;
    },
  ): Promise<unknown>;
}

/** Minimal entity override contract accepted by {@link datasetReferenceActions}. */
export interface EntityActionsOverride {
  /** `{context}.{aggregate}` key matching a reference field's target entity. */
  readonly entityKey: string;
  /** Typed `CommandClient`-backed or custom actions replacing generic commands by name. */
  readonly actions?: RecordActions;
}

/** One entity group of generated/merged row actions for a dataset. */
export interface DatasetEntityActionGroup {
  /** `{context}.{aggregate}` key of the referenced aggregate. */
  readonly entityKey: string;
  /** Display label of the referenced entity. */
  readonly label: string;
  /** Reference field path on the dataset row holding the target aggregate id. */
  readonly field: string;
  /** Ordered row actions belonging to this entity group. */
  readonly actions: RecordActions;
}

/**
 * Options for {@link datasetReferenceActions}: turns `GET {actionsPath}`
 * discovery into declared {@link RecordActions} grouped by referenced entity
 * and merged with typed overrides by command name.
 */
export interface DatasetReferenceActionsOptions {
  /** Client calling `POST {actionsPath}/{field}/{command}`. */
  readonly client: DatasetActionsSender;
  /** Authoritative `actionsPath` (or `DatasetEntry` carrying it). */
  readonly entryOrPath: DatasetActionsSourceLike;
  /** Discovered reference fields and commands returned by `GET {actionsPath}`. */
  readonly referenceActions: DatasetReferenceActions;
  /** Entity-level bindings whose typed `actions` override generic commands by command name. */
  readonly entities?: readonly EntityActionsOverride[];
  /**
   * Explicit per-dataset overrides replacing generic commands: by action id
   * (`{field}:{command}`), by `{context}.{aggregate}:{command}`, or by the
   * command name alone, which gives way to an entity's own action where
   * several entities of the dataset have the command.
   */
  readonly overrides?: RecordActions;
  /** Optional `Wow-Wait` plan forwarded to `DatasetActionsClient.send`. */
  readonly wait?: unknown;
}

/**
 * Result of {@link datasetReferenceActions}: flat {@link RecordActions} ready
 * for `bind(..., { actions })` alongside entity-grouped metadata.
 */
export interface DatasetReferenceActionsResult {
  readonly actions: RecordActions;
  readonly groups: readonly DatasetEntityActionGroup[];
}

/**
 * Builds entity-grouped {@link RecordActions} from a dataset's discovered
 * `ReferenceActions` (`GET {actionsPath}`), seamlessly merging typed
 * `CommandClient` overrides from `entities` / `overrides` by command name.
 */
export function datasetReferenceActions(
  options: DatasetReferenceActionsOptions,
): DatasetReferenceActionsResult {
  const { client, entryOrPath, referenceActions, entities, overrides, wait } =
    options;
  const entityMap = new Map<string, EntityActionsOverride>();
  for (const entity of entities ?? []) entityMap.set(entity.entityKey, entity);

  const flatOverrides = new Map<string, RecordAction>();
  for (const action of overrides ?? []) flatOverrides.set(action.id, action);

  // Which entities have a command: a bare name in `overrides` says none.
  const entitiesWith = (command: string) =>
    new Set(
      referenceActions.fields
        .filter(field => field.commands.some(each => each.name === command))
        .map(field => `${field.context}.${field.aggregate}`),
    ).size;

  const groups: DatasetEntityActionGroup[] = [];
  const allActions: RecordAction[] = [];

  for (const refField of referenceActions.fields) {
    const entityKey = `${refField.context}.${refField.aggregate}`;
    const entityOverrides = new Map<string, RecordAction>();
    const consumedEntityIds = new Set<string>();
    for (const action of entityMap.get(entityKey)?.actions ?? []) {
      entityOverrides.set(action.id, action);
    }

    const groupActions: RecordAction[] = [];
    for (const cmd of refField.commands) {
      const actionId = `${refField.field}:${cmd.name}`;
      // The most specific match first, the dataset's own before the entity's.
      const entityOverride =
        entityOverrides.get(actionId) ??
        entityOverrides.get(`${entityKey}:${cmd.name}`) ??
        entityOverrides.get(cmd.name);
      const chosenOverride =
        [actionId, `${entityKey}:${cmd.name}`]
          .map(id => flatOverrides.get(id) ?? entityOverrides.get(id))
          .find(found => found !== undefined) ??
        // Both name the command alone: the dataset's replaces the entity's
        // where no other entity has it, and gives way where one has.
        (entitiesWith(cmd.name) > 1
          ? (entityOverrides.get(cmd.name) ?? flatOverrides.get(cmd.name))
          : (flatOverrides.get(cmd.name) ?? entityOverrides.get(cmd.name)));

      if (chosenOverride) {
        if (entityOverride === chosenOverride)
          consumedEntityIds.add(chosenOverride.id);
        groupActions.push({
          ...chosenOverride,
          id: actionId,
          hidden: (row, ctx) => {
            if (targetIdOf(row.data, refField.field) === null) return true;
            return chosenOverride.hidden?.(row, ctx) ?? false;
          },
        });
      } else {
        groupActions.push(
          genericCommandAction(client, entryOrPath, refField, cmd, wait),
        );
      }
    }

    // Append extra entity-level custom actions not matching a discovered command
    for (const action of entityMap.get(entityKey)?.actions ?? []) {
      if (consumedEntityIds.has(action.id)) continue;
      const scopedId = action.id.includes(':')
        ? action.id
        : `${refField.field}:${action.id}`;
      if (groupActions.some(existing => existing.id === scopedId)) continue;
      groupActions.push({
        ...action,
        id: scopedId,
        hidden: (row, ctx) => {
          if (targetIdOf(row.data, refField.field) === null) return true;
          return action.hidden?.(row, ctx) ?? false;
        },
      });
    }

    if (groupActions.length > 0) {
      const frozen = actions(groupActions);
      groups.push({
        entityKey,
        label: nonBlank(refField.label) ?? entityKey,
        field: refField.field,
        actions: frozen,
      });
      allActions.push(...frozen);
    }
  }

  return {
    actions: actions(allActions),
    groups: Object.freeze(groups),
  };
}

function genericCommandAction(
  client: DatasetActionsSender,
  entryOrPath: DatasetActionsSourceLike,
  refField: DatasetReferenceField,
  command: DatasetReferenceCommand,
  wait: unknown,
): RecordAction {
  const form = buildActionForm(command.inputs);
  return {
    id: `${refField.field}:${command.name}`,
    label: nonBlank(command.description) ?? command.name,
    ...(form ? { form } : {}),
    hidden: row => targetIdOf(row.data, refField.field) === null,
    // Masked, either would be sent as the id or the tenant itself.
    needs: [
      refField.field,
      ...(refField.tenantField ? [refField.tenantField] : []),
    ],
    run: async (row, input, { signal }) => {
      const id = targetIdOf(row.data, refField.field);
      if (id === null)
        throw new Error(`Missing target id in field "${refField.field}".`);
      const tenantId =
        refField.tenantField != null && refField.tenantField !== ''
          ? (targetIdOf(row.data, refField.tenantField) ?? undefined)
          : undefined;
      return client.send(
        entryOrPath,
        refField.field,
        command.name,
        {
          target: tenantId === undefined ? { id } : { id, tenantId },
          body: input,
        },
        {
          signal,
          ...(wait === undefined ? {} : { wait }),
        },
      );
    },
  };
}

function buildActionForm(
  inputs: readonly DatasetCommandInput[],
): ActionForm | undefined {
  if (inputs.length === 0) return undefined;
  const form: Record<string, ActionFormField> = {};
  for (const input of inputs) {
    const options: FieldOption[] | undefined =
      input.options && input.options.length > 0
        ? input.options.map(value => ({ value, label: value }))
        : undefined;
    const fieldType: ActionFormField['input'] =
      input.type === 'boolean'
        ? 'boolean'
        : input.type === 'number' || input.type === 'integer'
          ? 'number'
          : 'text';
    form[input.name] = {
      label: nonBlank(input.description) ?? input.name,
      required: input.required,
      ...(options ? { options } : { input: fieldType }),
    };
  }
  return form;
}

function targetIdOf(
  data: Readonly<Record<string, unknown>>,
  path: string,
): string | null {
  let value: unknown = data;
  for (const segment of path.split('.')) {
    if (value === null || value === undefined || typeof value !== 'object') {
      return null;
    }
    value = (value as Record<string, unknown>)[segment];
  }
  if (typeof value === 'string') return value.trim() === '' ? null : value;
  if (typeof value === 'number' && Number.isFinite(value)) return String(value);
  return null;
}

function nonBlank(value: unknown): string | undefined {
  return typeof value === 'string' && value.trim() !== '' ? value : undefined;
}
