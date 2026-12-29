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
  ViewConfig,
  ViewInstance,
  ViewPreferences,
} from '../model/index.js';
import { tabsOf } from '../dashboard/index.js';
import { Generations } from './generations.js';
import { pruneLastTabs } from './preferences.js';
import { isViewWriteError, type WriteHandle } from './write.js';

/** What the memory borrows of the engine: the preferences and their writes. */
interface TabMemoryHost {
  /** The preferences a board opens on (`PreferenceCache.current`). */
  current(definitionId: string): Promise<ViewPreferences>;
  /** The definition's view ids known to be gone (`SummaryCache.gone`). */
  goneViewIds(definitionId: string): ReadonlySet<string> | undefined;
  /** The board is being read, so it is not gone (`SummaryCache.noteSeen`). */
  noteSeen(definitionId: string, id: string): void;
  /**
   * One preference change, written behind the reader's own writes and never
   * refusing one (`PreferenceCommands.quietly`).
   */
  update(
    definitionId: string,
    change: (current: ViewPreferences) => ViewPreferences | null,
  ): Promise<void>;
  /** Lets an unsettled write go, so it holds nothing else back. */
  abandon(handle: WriteHandle): void;
}

/**
 * Where each reader last read each dashboard: kept in their
 * preferences for the board's definition (`ViewPreferences.lastTabs`), by
 * instance id, and where a board opens when its host names no tab.
 *
 * It is a convenience and nothing more, so it never rejects and never leaves
 * an outcome behind. A burst of tab switches writes the last one, once the
 * write in flight settles — the ledger lets one preference write out at a
 * time, and the reader's own reorder, default or auto-run waits for it
 * rather than being refused, then keeps the tab (#6911). A write that fails
 * is let go: an unsettled preference write would hold back the list's own
 * reorder and default, which matter more than which tab a board opens on.
 */
export class TabMemory {
  /** Which switch of each board is the last one made (`Generations.latest`). */
  private switches = new Generations<string>();
  /** Each board's last switch in hand, so the next waits for it: one write at a time. */
  private readonly turns = new Map<string, Promise<void>>();

  constructor(private readonly host: TabMemoryHost) {}

  remember(
    definitionId: string,
    instanceId: string,
    tabId: string,
  ): Promise<void> {
    // Said at the switch, not at the write: a board deleted while its write
    // waits its turn is gone all the same.
    this.host.noteSeen(definitionId, instanceId);
    const key = `${definitionId}\u0000${instanceId}`;
    const { switches } = this;
    const before = this.turns.get(key) ?? Promise.resolve();
    // The ticket is issued now, at the switch, so a later switch made while
    // this one waits its turn is the later one.
    const turn = switches.run(key, async ticket => {
      await before;
      // Still the last one made, and by who is reading now (`forget`).
      const latest = () =>
        this.switches === switches && switches.latest(ticket);
      await this.write(latest, definitionId, instanceId, tabId);
      if (this.turns.get(key) === turn) this.turns.delete(key);
    });
    this.turns.set(key, turn);
    return turn;
  }

  /** Leaves every switch not yet written unwritten: it was another reader's. */
  forget(): void {
    this.switches = new Generations();
    this.turns.clear();
  }

  /**
   * Writes one switch, if it is still the last one made once its turn has
   * come and the preferences are read: a switch made meanwhile is the one to
   * remember. Judged before the read only, a first switch to the tab already
   * remembered ended the burst and took the later switch with it (#5508).
   * The tabs of views known to be gone are left out, but never this board's.
   */
  private async write(
    latest: () => boolean,
    definitionId: string,
    instanceId: string,
    tabId: string,
  ): Promise<void> {
    try {
      if (!latest()) return;
      await this.host.update(definitionId, current =>
        !latest() || current.lastTabs?.[instanceId] === tabId
          ? null
          : {
              ...current,
              lastTabs: {
                ...pruneLastTabs(
                  current.lastTabs,
                  this.host.goneViewIds(definitionId),
                  instanceId,
                ),
                [instanceId]: tabId,
              },
            },
      );
    } catch (error) {
      if (isViewWriteError(error)) this.host.abandon(error.handle);
    }
  }

  /**
   * The tab a board opens on: the one asked for while the board has it,
   * else the one its reader last read it on; `null` for its first, and for
   * any view that is no board.
   */
  async opensOn(
    instance: ViewInstance,
    asked: string | null | undefined,
  ): Promise<string | null> {
    if (instance.config.kind !== 'dashboard') return null;
    if (hasTab(instance.config, asked)) return asked;
    try {
      const preferences = await this.host.current(instance.definitionId);
      const tab: unknown = preferences.lastTabs?.[instance.id];
      return typeof tab === 'string' ? tab : null;
    } catch {
      // The list reports a store that cannot read preferences; a board
      // opens on its first tab meanwhile.
      return null;
    }
  }
}

/** Whether a stored board has the tab named; a config is read as untrusted. */
function hasTab(
  config: ViewConfig,
  tab: string | null | undefined,
): tab is string {
  return (
    typeof tab === 'string' &&
    config.kind === 'dashboard' &&
    tabsOf(config).some(entry => entry.id === tab)
  );
}
