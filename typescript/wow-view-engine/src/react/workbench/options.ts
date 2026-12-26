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

import type { ViewKind } from '../../model/index.js';
import type { ViewHandOver, ViewNavigation } from '../../runtime/index.js';
import type { DashboardOpening } from '../useOpenView.js';
import type { DrillTarget } from './heldView.js';
import type { NewViewOptions } from './newView.js';

/** @experimental */
export interface WorkbenchOptions {
  /**
   * The kinds this workbench has parts for. They narrow the list — and with
   * it the effective default — and an instance of any other kind is reported
   * as unopenable. A data workbench draws record and analysis views in one
   * list (D20); a host narrows it to one kind by naming only that one (D9).
   */
  viewKinds: readonly ViewKind[];
  /**
   * Which view is open, as `value` is on an input: leaving it out is the
   * uncontrolled form and the workbench owns the open view from the effective
   * default on; passing it — a string, or `null` for that effective default —
   * makes the host the one that says which view is open, and every later
   * change of it opens that view.
   *
   * It converges rather than renders, because a view holds an unsaved draft:
   * a pushed value goes through the same leave guard a click goes through,
   * and `onInstanceChange` says what is open now. See
   * `workbench/instanceSync.ts` for the whole of that contract.
   */
  instanceId?: string | null;
  /**
   * Told which view is open whenever that changes: the user picked another,
   * a save-as opened its copy, a rename kept it, or a deleted view let the
   * pin go. `null` means the effective default, exactly as it does in
   * `instanceId`, so what comes out goes back in unchanged — which is what
   * makes a workbench addressable by a route.
   */
  onInstanceChange?(id: string | null): void;
  /**
   * Whether closing the tab is guarded as well as switching views. On by
   * default; a host that mounts this workbench as one part of a larger page
   * — or renders it on a server — can say no. See `workbench/leaveGuard.ts`.
   */
  guardUnload?: boolean;
  /**
   * What a view made from nothing opens as: the name it carries until its
   * first save, and the config it starts from. Left out, the workbench
   * offers no new view — the engine refuses a view with no title, and the
   * title is wording, which this layer does not carry. `/ui` passes its
   * catalogue's word; a host's own template goes in `templates`. A view
   * opened out of another is named by whoever opens it (`drill`, `follow`),
   * so this has no say there.
   */
  newView?: NewViewOptions;
  /**
   * Takes over drilling (H5): given, the workbench builds the record view a
   * row would open and hands it here instead of holding it — a host that
   * wants the records on a page of its own opens them there. `canDrill` is
   * unchanged by it; the gesture exists exactly when there is something to
   * drill into.
   */
  onDrilldown?(target: DrillTarget): void;
  /**
   * What a dashboard opens with (D22 E, F), asked as each view opens: the
   * tab and the filter values a host's route names. Nothing, and the board
   * opens where its reader last read it, every filter at its default
   * (`ViewEngine.open`).
   */
  opening?(instanceId: string): DashboardOpening | undefined;
  /**
   * A view a dashboard or an embed handed the host's route, to open here
   * (D22 H, D26 Q30): a saved one (`view`), opened by its id with what the
   * reader set on the board among its own conditions, or one nobody saved
   * (`unsaved`) — a follow-up on a group, a board's own analysis — opened as
   * a view made from nothing. Either runs under what the page holds as its
   * scope. Each new object opens once, through the leave guard
   * (`useHandOver`).
   */
  handOver?: ViewHandOver | null;
  /**
   * The host's route, which the way back to the board a view was handed
   * from goes by (`dashboardOrigin`, D26 Q33). Without it there is no way back drawn.
   */
  onNavigate?(to: ViewNavigation): void;
}
