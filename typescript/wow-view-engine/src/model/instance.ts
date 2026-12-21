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

import type { ViewConfig, ViewKind } from './config.js';

/**
 * Who configured a view, who sees it and who may change it.
 *
 * - `system`: developers or operators; read-only for everyone else — but a
 *   system view a store keeps (`stored`) is edited by whoever the host lets
 *   (`ViewPermissions.editSystem`, D81).
 * - `shared`: a user with permission; visible across the definition.
 * - `personal`: its owner only.
 *
 * These are the legal combinations of two facts — who a view is for, and
 * whether it came from a user — rather than one dimension. A system view is
 * always a shared view, and a personal system view is not a thing; holding
 * the pair as a single value is what makes that last sentence impossible to
 * write down instead of a rule somebody has to enforce. `audienceOf` and
 * `isSystemScope` read the two facts back out, and every caller asks through
 * them rather than comparing the value itself — a `scope !== 'personal'`
 * spelled out at the point of use is this rule, restated where nobody can
 * see it is the same rule.
 */
export type ViewScope = 'system' | 'shared' | 'personal';

export const VIEW_SCOPES: readonly ViewScope[] = [
  'system',
  'shared',
  'personal',
];

/** Who a view is for. A system view is a shared view; see `ViewScope`. */
export type ViewAudience = 'personal' | 'shared';

/**
 * The two, in the order every list of views shows them in: personal above
 * shared. The sidebar, the switcher's menu and the manager's dialog are three
 * views of one list, so the order is the model's rather than each of theirs.
 */
export const VIEW_AUDIENCES: readonly ViewAudience[] = ['personal', 'shared'];

/** The audience a scope puts a view in: `system` answers `shared`. */
export function audienceOf(scope: ViewScope): ViewAudience {
  return scope === 'personal' ? 'personal' : 'shared';
}

/** Whether the view was configured for everyone rather than by a user. */
export function isSystemScope(scope: ViewScope): boolean {
  return scope === 'system';
}

/** A saved config plus its identity. Only configs persist, never results. */
export interface ViewInstance {
  id: string;
  definitionId: string;
  title: string;
  scope: ViewScope;
  /** Opaque; compared for equality only. Code-declared system views use `code`. */
  revision: string;
  config: ViewConfig;
  /**
   * Set by a store on a system view it keeps and can write (D81): an admin
   * saved, renamed or published it there, and may save, rename and delete
   * it again when the host grants `ViewPermissions.editSystem`. Absent on
   * every other view — a system view declared in code (`system:` ids) or
   * in the backend's configuration stays read-only whatever is granted.
   */
  stored?: true;
}

/** Revision of a system view that ships with the definition. */
export const CODE_REVISION = 'code';

/**
 * The longest title a saved view may have, counted in UTF-16 code units
 * after trimming. One rule on both sides of the port: the server's
 * `ViewConfigs.MAX_TITLE_LENGTH` (`view-store/wow-view-store-domain`) is
 * the source, this mirrors it (`test/storeLimits.test.ts` reads both), the
 * engine refuses a longer one before sending (`view.title.too-long`), and
 * `MemoryViewStore` refuses it as the server does.
 */
export const MAX_VIEW_TITLE_LENGTH: number = 120;

/**
 * The largest config a saved view may store, in UTF-8 bytes of its JSON:
 * the server's `ViewConfigs.MAX_CONFIG_BYTES`, mirrored as the title's
 * limit is — below the 256 KB request body a WebFlux server buffers by
 * default, so the server's refusal is the one a larger config meets.
 */
export const MAX_VIEW_CONFIG_BYTES = 240 * 1024;

/**
 * What is wrong with a view's title, if anything: blank once trimmed, or
 * longer than `MAX_VIEW_TITLE_LENGTH`. A title is stored trimmed.
 */
export function titleProblem(title: string): 'empty' | 'too-long' | null {
  const trimmed = title.trim();
  if (trimmed.length === 0) return 'empty';
  return trimmed.length > MAX_VIEW_TITLE_LENGTH ? 'too-long' : null;
}

/** The size a config is stored at: the UTF-8 bytes of its JSON. */
export function configBytes(config: ViewConfig): number {
  let bytes = 0;
  for (const char of JSON.stringify(config)) {
    const point = char.codePointAt(0)!;
    bytes += point < 0x80 ? 1 : point < 0x800 ? 2 : point < 0x10000 ? 3 : 4;
  }
  return bytes;
}

/**
 * What a list returns: enough to render the sidebar, without the config.
 *
 * It is not "an instance minus its config": `kind` is the config's own tag,
 * projected, because one data definition holds record and analysis views
 * together and a list has to tell them apart. A store answering `list` reads
 * it off the config it stores — it never records a second copy, which could
 * then disagree with the config it names.
 */
export interface ViewInstanceSummary {
  id: string;
  definitionId: string;
  title: string;
  scope: ViewScope;
  /** Always equal to the `kind` of the config this summary names. */
  kind: ViewKind;
  revision: string;
  /** A system view the store keeps and can write; see `ViewInstance.stored`. */
  stored?: true;
  /**
   * The config the view holds, where the engine has it at hand as it lists:
   * a view the definition declares, or one this engine wrote, at the
   * revision it wrote. Absent for a view only a store's list named; a store
   * leaves it out.
   */
  config?: ViewConfig;
}

/** What a list shows: an instance without the config it holds. */
export function toSummary(instance: ViewInstance): ViewInstanceSummary {
  const { id, definitionId, title, scope, revision, config, stored } = instance;
  // Guard against corrupt snapshot rows whose `config` is missing or not an
  // object so listing never throws a TypeError (#8072).
  const kind: ViewKind =
    typeof config === 'object' && config !== null && !Array.isArray(config)
      ? config.kind
      : (undefined as unknown as ViewKind);
  return {
    id,
    definitionId,
    title,
    scope,
    kind,
    revision,
    ...(stored ? { stored } : {}),
  };
}

/** One user's ordering and default view for one definition. */
export interface ViewPreferences {
  /** Explicitly ordered instance ids; unlisted ones follow in server order. */
  order: string[];
  defaultInstanceId: string | null;
  /**
   * Whether an analysis runs again on its own as its question is edited
   * (D20 改了就跑); on when unsaid. The range still waits for Apply.
   */
  autoRun?: boolean;
  /**
   * The tab this reader last read each dashboard of the definition on, by
   * instance id (D22 E). The reader's, never the board's: a board's config
   * holds its tabs, not where anyone is on them.
   */
  lastTabs?: Record<string, string>;
  revision: string;
}
