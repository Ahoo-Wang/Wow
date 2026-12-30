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
 * What a system view is made from (D81): 「发布为系统视图」, a saved view
 * copied as a stored system view, which `ViewEngine.publishAsSystem`
 * sends; and the one rule a system board keeps — every saved view its
 * panels reference is a system view, since system views are read in every
 * tenant and a shared or personal one is not.
 */

import {
  isSystemInstanceId,
  isSystemScope,
  listParam,
  panelPlaceParam,
  parseSystemInstanceId,
  type ViewConfig,
  type ViewInstance,
  type ViewScope,
} from '../model/index.js';
import { isViewPanel } from '../dashboard/index.js';
import { isPlainObject, issue } from '../filter/index.js';
import { requireReadable, requireStorable } from './commandChecks.js';
import type { ViewStore } from '../store/ViewStore.js';
import type { DefinitionRegistry } from './definitions.js';
import { readFor } from './lifetime.js';
import type { PermissionGuard } from './permissions.js';
import type { SummaryCache } from './summaries.js';
import { ViewCommandError } from './write.js';
import type { WriteLedger } from './writeLedger.js';

/** What a saved view a panel references is, as far as it can be read. */
export type ReferenceOf = (
  id: string,
) => Promise<{ scope: ViewScope; title: string } | undefined>;

/**
 * Creates the copy of the saved view `id` (`read`: an open view's saved
 * instance, else the store's) — its title and its saved config, never a
 * draft — as a stored system view. Asked first: that the source is not a
 * system view already (`view.system.read-only`, as the manager offers no
 * such button), `editSystem` (`view.create.forbidden`) and the config's
 * size; a board's panels the ledger asks of every create into the system
 * scope (`requireSystemPanels`). The source is not
 * written; the copy lands like a 另存为 (`save-as`), bound to no open view.
 */
export async function publishCopy(
  guard: PermissionGuard,
  ledger: WriteLedger,
  id: string,
  read: () => Promise<ViewInstance>,
): Promise<ViewInstance> {
  const dispatch = ledger.begin();
  // A view declared in code is refused before anything is read: no store
  // holds it.
  const source = isSystemInstanceId(id)
    ? null
    : await readFor(dispatch.stillCalling, read());
  if (!source || isSystemScope(source.scope))
    throw new ViewCommandError(
      issue('view.system.read-only', [], { action: 'publish' }),
    );
  const { definitionId, title, config } = source;
  guard.requireCreate(definitionId, 'system');
  return (await dispatch(
    {
      action: 'create',
      input: {
        definitionId,
        title,
        scope: 'system',
        config: requireStorable(requireReadable(config)),
      },
      intent: 'save-as',
    },
    undefined,
  )) as ViewInstance;
}

/**
 * Refuses a board headed for the system views when any panel references a
 * saved view that is not a system view — the one it shows, the one
 * 「在工作台中打开」 opens, or the one a press opens — naming those panels
 * (`dashboard.system.non-system-panels`): such a panel would be blank for
 * every reader in every other tenant. A view the board owns, and a view
 * that cannot be read, count as they are: owned is fine, unreadable is not.
 * Asked of a `scope` other than `system`, it lets the board pass.
 */
export async function requireSystemPanels(
  config: ViewConfig,
  referenceOf: ReferenceOf,
  scope: ViewScope,
): Promise<void> {
  if (!isSystemScope(scope) || config.kind !== 'dashboard') return;
  const refused: string[] = [];
  // Order panels as the board draws them (reading order: top-to-bottom,
  // left-to-right, stable) while tolerating stored/malformed panels without a
  // valid layout (#7897, #8150). Untitled panels are named by their 1-based
  // place in this order, matching `panelName` on the board instead of `panel.id`.
  const ordered = [...config.panels].sort((a, b) => {
    const la = panelCoords(a);
    const lb = panelCoords(b);
    return la.y - lb.y || la.x - lb.x;
  });
  for (let index = 0; index < ordered.length; index += 1) {
    const panel = ordered[index];
    if (!isViewPanel(panel)) continue;
    const click: unknown = panel.click;
    // Each slot keeps its place, so the view a panel shows is read as its
    // own and never as the one it opens (#8071).
    const read = await Promise.all(
      [
        panel.owned === undefined ? panel.instanceId : undefined,
        panel.opens,
        isPlainObject(click) ? click.instanceId : undefined,
      ].map(async id =>
        isNamedId(id) ? readReference(id, referenceOf) : null,
      ),
    );
    const named = read.filter(found => found !== null);
    if (named.every(found => found !== undefined && isSystemScope(found.scope)))
      continue;
    // An empty or malformed title is no name: the panel is then named by
    // its view, else by its 1-based place in reading order (#8150).
    refused.push(
      textOf(panel.title) ??
        textOf(read[0]?.title) ??
        panelPlaceParam(index + 1),
    );
  }
  if (refused.length > 0)
    throw new ViewCommandError(
      issue('dashboard.system.non-system-panels', [], {
        panels: listParam(refused),
        count: refused.length,
      }),
    );
}

const isNamedId = (id: unknown): id is string =>
  typeof id === 'string' && id !== '';

const textOf = (value: unknown): string | undefined =>
  typeof value === 'string' && value !== '' ? value : undefined;

const panelCoords = (panel: unknown): { x: number; y: number } => {
  const layout =
    isPlainObject(panel) && isPlainObject(panel.layout) ? panel.layout : null;
  const x =
    typeof layout?.x === 'number' && Number.isFinite(layout.x)
      ? layout.x
      : Infinity;
  const y =
    typeof layout?.y === 'number' && Number.isFinite(layout.y)
      ? layout.y
      : Infinity;
  return { x, y };
};

/**
 * A saved view a panel names. An id in the code-declared namespace is a
 * system view whatever is read of it — no store holds it — and keeps the
 * title its definition declares, where one does.
 */
async function readReference(
  id: string,
  referenceOf: ReferenceOf,
): ReturnType<ReferenceOf> {
  if (!isSystemInstanceId(id)) return referenceOf(id);
  return { scope: 'system', title: (await referenceOf(id))?.title ?? '' };
}

/**
 * How the engine reads a panel's saved view for `requireSystemPanels`: a
 * view declared in code from its definition, else the summary it last saw,
 * else the store's copy; one that cannot be read is none. An id in the
 * code-declared namespace is never asked of the store, which issues none.
 */
export function readReferences(
  summaries: SummaryCache,
  store: ViewStore,
  registry: Pick<DefinitionRegistry, 'systemInstance'>,
): ReferenceOf {
  return async id => {
    if (isSystemInstanceId(id)) {
      const declared = parseSystemInstanceId(id);
      try {
        return declared
          ? registry.systemInstance(declared.definitionId, declared.viewId)
          : undefined;
      } catch {
        return undefined;
      }
    }
    return summaries.get(id) ?? store.get(id).catch(() => undefined);
  };
}
