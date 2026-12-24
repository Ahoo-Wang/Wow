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

import type { ToolJsonObject } from '../core/contract.js';
import type {
  ViewAudience,
  ViewEngine,
  ViewScope,
} from '@ahoo-wang/wow-view-engine';
import { describedAnewRefusal } from './describedAnew.js';
import { validateAudienceArg } from './manageViewExec.js';
import type { ShownWrite } from './manageViewWrite.js';
import type { SurfaceRegistrationEntry } from './types.js';

export interface ShownPanel {
  readonly id: string;
  readonly title: string;
  readonly definitionId?: string;
}

/** A saved view as a `view_manage` confirmation shows it and binds it. */
export interface ShownView {
  readonly id: string;
  readonly title: string;
  readonly scope: ViewScope;
  readonly definitionId: string;
  readonly revision: string;
  readonly stored?: true;
}

export interface ShownRuntime {
  readonly id: string;
  readonly title: string;
  readonly definitionId: string;
  readonly scope: ViewScope;
  /** The saved view it shows, or `null` for one not saved yet. */
  readonly savedId: string | null;
  readonly revision: string | null;
  readonly draft: string;
}

export type ConflictResolution = 'reload' | 'overwrite' | 'retry' | 'abandon';

interface ManageEffectBase {
  /** The surface the action reads, or `null` when it reads none. */
  readonly targetId: string | null;
}

/**
 * Everything a `view_manage` call does, resolved from its arguments and the
 * engine before the user is asked: the confirmation shows it, its snapshot
 * binds it, and `executeManageAction` runs it directly only if it is still
 * the same.
 */
export type ManageEffect =
  | (ManageEffectBase & {
      readonly action: 'save';
      readonly runtime: ShownRuntime;
      readonly view: ShownView | null;
      readonly newTitle?: string;
    })
  | (ManageEffectBase & {
      readonly action: 'save_as';
      readonly runtime: ShownRuntime;
      readonly newTitle: string;
      readonly audience: ViewAudience;
    })
  | (ManageEffectBase & {
      readonly action: 'rename';
      readonly view: ShownView;
      readonly newTitle: string;
    })
  | (ManageEffectBase & {
      readonly action: 'duplicate';
      readonly view: ShownView;
      readonly newTitle: string;
      readonly audience: ViewAudience;
      readonly runtime?: ShownRuntime;
      readonly panel?: ShownPanel;
    })
  | (ManageEffectBase & {
      readonly action: 'change_audience';
      readonly view: ShownView;
      readonly audience: ViewAudience;
    })
  | (ManageEffectBase & {
      readonly action: 'publish_as_system';
      readonly view: ShownView;
    })
  | (ManageEffectBase & {
      readonly action: 'delete';
      readonly view: ShownView;
    })
  | (ManageEffectBase & {
      readonly action: 'set_default';
      readonly definition: { readonly id: string; readonly title: string };
      readonly view: ShownView | null;
    })
  | (ManageEffectBase & {
      readonly action: 'add_to_dashboard';
      readonly board: ShownView;
      readonly view: ShownView;
    })
  | (ManageEffectBase & {
      readonly action: 'save_owned_view';
      readonly runtime: ShownRuntime;
      readonly panel: ShownPanel;
      readonly newTitle: string;
      readonly audience: ViewAudience;
    })
  | (ManageEffectBase & {
      readonly action: 'resolve_conflict';
      readonly write: ShownWrite;
      readonly view?: ShownView;
      readonly resolution: ConflictResolution;
    });

/** Why a `view_manage` call cannot be carried out, as its error says it. */
export interface ManageRefusal {
  readonly ok: false;
  readonly code: string;
  readonly message: string;
  readonly hint: string;
}

export type Resolved<T> =
  { readonly ok: true; readonly value: T } | ManageRefusal;

export const INSTANCE_HINT =
  'Call view_inspect(include: ["views"]) to list saved view IDs, then pass instanceId.';

export function refusal(
  code: string,
  message: string,
  hint: string,
): ManageRefusal {
  return { ok: false, code, message, hint };
}

export function stringArg(
  args: ToolJsonObject,
  key: string,
): string | undefined {
  const value = args[key];
  return typeof value === 'string' && value !== '' ? value : undefined;
}

/**
 * An id the call names: absent, or a non-empty string. An empty one is not
 * read as "none given", which would act on whatever the screen shows.
 */
export function idArg(
  args: ToolJsonObject,
  key: string,
): Resolved<string | undefined> {
  const value = args[key];
  if (value === undefined) return { ok: true, value: undefined };
  return typeof value === 'string' && value !== ''
    ? { ok: true, value }
    : refusal(
        'invalid_arguments',
        `${key} must be a non-empty string when given.`,
        INSTANCE_HINT,
      );
}

/** The engine's text marks: a title holding them is read as a key, not shown as typed. */
const TEXT_MARKS = /[\uE000\uE001]/;

/** The title the call gives, trimmed; `required` refuses a blank one. */
export function titleOf(
  args: ToolJsonObject,
  action: string,
  required: boolean,
): Resolved<string> {
  const title = typeof args.title === 'string' ? args.title.trim() : '';
  if (TEXT_MARKS.test(title)) {
    return refusal(
      'invalid_arguments',
      'The title holds U+E000 or U+E001, which the view engine reads as a text mark.',
      'Pass a title of plain text.',
    );
  }
  if (required && title === '') {
    return refusal(
      'invalid_arguments',
      `${action} requires a non-empty title.`,
      `Pass a non-empty title (e.g. view_manage(action: "${action}", title: "My View")).`,
    );
  }
  return { ok: true, value: title };
}

export function audienceOf(args: ToolJsonObject): Resolved<ViewAudience> {
  const checked = validateAudienceArg(args.audience);
  return checked.ok
    ? { ok: true, value: checked.audience }
    : refusal(
        'invalid_arguments',
        checked.reason,
        'Pass audience "personal" or "shared".',
      );
}

/**
 * The refusal of a call that writes what a surface, or a panel of it, holds as
 * it is open, or adds to a board that is open, where the board has to be opened
 * again first.
 */
export function boardWriteRefusal(
  engine: ViewEngine,
  entry: SurfaceRegistrationEntry | null,
  action: string,
  args: ToolJsonObject,
): ManageRefusal | undefined {
  const isOpen =
    action === 'save' ||
    action === 'save_as' ||
    action === 'save_owned_view' ||
    (action === 'duplicate' && args.panelId !== undefined);
  const written =
    action === 'add_to_dashboard'
      ? engine
          .openRuntimes()
          .filter(each => each.getSnapshot().saved?.id === args.dashboardId)
      : entry && isOpen
        ? [entry.binding.runtime]
        : [];
  const [refused] = written.flatMap(
    each => describedAnewRefusal(each, engine) ?? [],
  );
  return refused as (ToolJsonObject & ManageRefusal) | undefined;
}
