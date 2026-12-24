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

import type {
  InstancePermissions,
  ViewEngine,
} from '@ahoo-wang/wow-view-engine';
import { instanceAbilities } from '@ahoo-wang/wow-view-engine/spi';
import type { ViewManagePolicy } from './types.js';
import type { ManageEffect, ShownView } from './manageViewConfirm.js';

/** Why the policy refuses a resolved effect, and what the model should do instead. */
export interface EffectRefusal {
  readonly reason: string;
  readonly hint: string;
}

const MANUAL_HINT =
  'The policy does not let tools change this; do not retry, and ask the user to do it in the interface if they want it.';

/**
 * Whether the policy lets a tool write work of `scope`: a system view needs
 * `allowPublishSystem`, a shared one `allowSaveShared`, a personal one
 * `allowSavePersonal`. An audience not known (a view that cannot be read
 * any more) is held to the gate of a call that names none: one of the two.
 */
function audienceRefusal(
  scope: string | undefined,
  policy: ViewManagePolicy,
  what: string,
): EffectRefusal | undefined {
  const refused = (flag: string) => ({
    reason: `${what} is disabled by viewManagePolicy.${flag}.`,
    hint: MANUAL_HINT,
  });
  switch (scope) {
    case 'system':
      return policy.allowPublishSystem === true
        ? undefined
        : refused('allowPublishSystem');
    case 'personal':
      return policy.allowSavePersonal !== false
        ? undefined
        : refused('allowSavePersonal');
    case 'shared':
      return policy.allowSaveShared === true
        ? undefined
        : refused('allowSaveShared');
    default:
      // A view that cannot be read any more, or a write to no view: held to
      // the gate a call that names no audience has.
      return policy.allowSaveShared === true ||
        policy.allowSavePersonal !== false
        ? undefined
        : {
            reason: `${what} is disabled: view management writes are disabled by policy.`,
            hint: MANUAL_HINT,
          };
  }
}

/** The refusal of a `resolve_conflict` that sends its pending write again. */
function resendRefusal(
  effect: Extract<ManageEffect, { readonly action: 'resolve_conflict' }>,
  policy: ViewManagePolicy,
): EffectRefusal | undefined {
  const write = effect.write;
  if (effect.resolution !== 'retry' && effect.resolution !== 'overwrite') {
    return undefined;
  }
  const viewScope = effect.view?.scope;
  switch (write.action) {
    case 'delete':
      if (policy.allowDelete !== true) {
        return {
          reason: `Sending a pending delete again is disabled by viewManagePolicy.allowDelete.`,
          hint: MANUAL_HINT,
        };
      }
      return audienceRefusal(
        viewScope,
        policy,
        `Deleting a ${viewScope ?? 'stored'} view`,
      );
    case 'create':
      return audienceRefusal(
        write.scope,
        policy,
        `Creating a ${write.scope ?? 'stored'} view`,
      );
    case 'changeAudience':
      return (
        audienceRefusal(
          viewScope,
          policy,
          `Changing the audience of a ${viewScope ?? 'stored'} view`,
        ) ??
        audienceRefusal(
          write.audience,
          policy,
          `Moving a view to ${write.audience ?? 'another'} audience`,
        )
      );
    case 'preferences':
      // As set_default itself: a preference, of no view's audience.
      return audienceRefusal(undefined, policy, 'Setting a default view');
    case 'rename':
    case 'save':
      return audienceRefusal(
        viewScope,
        policy,
        `Writing a ${viewScope ?? 'stored'} view`,
      );
  }
}

const PERMISSION_HINT =
  'The current user lacks permission to create or publish views for that definition; do not retry.';

const STORE_PERMISSION_HINT =
  'The current user lacks permission in the view store for this action; do not retry.';

const INSTANCE_ACTION_LABEL: Readonly<
  Record<keyof InstancePermissions, string>
> = {
  save: 'save',
  rename: 'rename',
  delete: 'delete',
  changeAudience: 'change the audience of',
};

function instanceAbilityRefusal(
  view: ShownView | null | undefined,
  action: keyof InstancePermissions,
  engine: ViewEngine | undefined,
): EffectRefusal | undefined {
  if (!view || !engine) return undefined;
  const abilities = instanceAbilities(
    view,
    engine.permissions(view.definitionId),
  );
  if (abilities[action]) return undefined;
  const label = INSTANCE_ACTION_LABEL[action];
  return abilities.readOnly
    ? {
        reason: `Saved view "${view.id}" is read-only and cannot ${action === 'changeAudience' ? 'change audience' : `be ${label}d`}.`,
        hint: STORE_PERMISSION_HINT,
      }
    : {
        reason: `Current user lacks permission to ${label} view "${view.id}".`,
        hint: STORE_PERMISSION_HINT,
      };
}

function createPermissionRefusal(
  definitionId: string | undefined,
  audience: 'personal' | 'shared' | 'system',
  engine: ViewEngine | undefined,
): EffectRefusal | undefined {
  if (!definitionId || !engine) return undefined;
  const perms = engine.permissions(definitionId);
  if (audience === 'system') {
    return perms.editSystem
      ? undefined
      : {
          reason: 'Current user lacks editSystem permission.',
          hint: PERMISSION_HINT,
        };
  }
  const allowed =
    audience === 'shared' ? perms.createShared : perms.createPersonal;
  return allowed
    ? undefined
    : {
        reason: `Current user lacks permission to create ${audience} views.`,
        hint: PERMISSION_HINT,
      };
}

/**
 * Why the policy refuses `effect` by what it writes: the stored audience of
 * the view it renames, deletes or moves, of the board a view is added to,
 * of what a pending write sends again; creation permissions judged against
 * the definition of the new view; and a default set to a view of another
 * definition, which the engine would never read. `undefined` when it is
 * allowed; the arguments' own checks (`checkPolicyAndPermissions`) stay in
 * front of it.
 */
export function effectRefusal(
  effect: ManageEffect,
  policy: ViewManagePolicy,
  engine?: ViewEngine,
): EffectRefusal | undefined {
  switch (effect.action) {
    case 'save':
      return instanceAbilityRefusal(effect.view, 'save', engine);
    case 'rename':
      return (
        audienceRefusal(
          effect.view.scope,
          policy,
          `Renaming a ${effect.view.scope} view`,
        ) ?? instanceAbilityRefusal(effect.view, 'rename', engine)
      );
    case 'delete':
      return (
        audienceRefusal(
          effect.view.scope,
          policy,
          `Deleting a ${effect.view.scope} view`,
        ) ?? instanceAbilityRefusal(effect.view, 'delete', engine)
      );
    case 'change_audience':
      return (
        audienceRefusal(
          effect.view.scope,
          policy,
          `Changing the audience of a ${effect.view.scope} view`,
        ) ?? instanceAbilityRefusal(effect.view, 'changeAudience', engine)
      );
    case 'add_to_dashboard':
      return (
        audienceRefusal(
          effect.board.scope,
          policy,
          `Adding a view to a ${effect.board.scope} dashboard`,
        ) ?? instanceAbilityRefusal(effect.board, 'save', engine)
      );
    case 'publish_as_system':
      return createPermissionRefusal(
        effect.view.definitionId,
        'system',
        engine,
      );
    case 'duplicate':
      return createPermissionRefusal(
        effect.view.definitionId ?? effect.panel?.definitionId,
        effect.audience,
        engine,
      );
    case 'save_owned_view':
      return createPermissionRefusal(
        effect.panel.definitionId,
        effect.audience,
        engine,
      );
    case 'set_default':
      if (effect.view && effect.view.definitionId !== effect.definition.id) {
        return {
          reason: `Saved view "${effect.view.id}" belongs to definition "${effect.view.definitionId}", not "${effect.definition.id}"; it cannot be its default.`,
          hint: 'Pass a definitionId and an instanceId of a view of that definition (view_inspect(include: ["views"]) lists each view with its definition).',
        };
      }
      return engine && !engine.permissions(effect.definition.id).setDefault
        ? {
            reason: `Current user lacks permission to set the default view for "${effect.definition.id}".`,
            hint: STORE_PERMISSION_HINT,
          }
        : undefined;
    case 'resolve_conflict':
      return resendRefusal(effect, policy);
    default:
      return undefined;
  }
}
