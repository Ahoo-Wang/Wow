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

import { dequal } from 'dequal';
import {
  filterTypeOf,
  type AggregationDateUnitName,
  type DashboardFilters,
  type DashboardViewConfig,
  type FieldOption,
  type FilterValue,
  type Issue,
  type DataViewDefinition,
} from '../../model/index.js';
import {
  admitFilters,
  bindingsOf,
  boardCondition,
  type BoardClick,
  type DataPanelSource,
  defaultFilters,
  filtersOf,
  isBlankFilterValue,
  isViewPanel,
  panelsOf,
  wiredOptions,
} from '../../dashboard/index.js';
import {
  isEmptyFilter,
  isPlainObject,
  issue,
  type FieldKindRegistry,
} from '../../filter/index.js';
import { AUTO_APPLY_DELAY_MS } from '../autoApply.js';
import type { RuntimeEnvironment } from '../environment.js';
import { filterIds, leavesOf, wantAll } from '../labelIds.js';
import type { ReferenceLabels } from '../referenceLabels.js';
import { RefreshTimer } from '../refreshTimer.js';
import { storedShapeIssues } from '../storedConfig.js';
import type { ValueCandidateSource } from '../valueCandidates.js';
import type { PanelView } from './children.js';
import type {
  DashboardRuntime,
  DashboardRuntimeOptions,
  HeldFilters,
} from './contract.js';
import {
  FilterCandidates,
  type CandidateDefinition,
  type CandidateSourceFactory,
} from './filterCandidates.js';
import { panelScope } from './panelRun.js';

/** What the filter values need of the runtime that holds the board. */
interface FilterValuesHost {
  kinds: FieldKindRegistry;
  environment: RuntimeEnvironment;
  candidateSources?: CandidateSourceFactory;
  /** Registered definitions, as each source narrows them now. */
  definitions: DashboardRuntimeOptions['definitions'];
  /** Whether a definition's source hides small groups, refused or not. */
  hidesGroups?: DashboardRuntimeOptions['hidesGroups'];
  /** The engine's cache, which the filters' ids are read as names by. */
  labels: ReferenceLabels;
  /** The board on screen, which the values are admitted against. */
  applied(): DashboardViewConfig;
  /** What the filters hold now (`DashboardRuntimeState.filters`). */
  current(): DashboardFilters;
  /** Shows new values at once. */
  commit(filters: DashboardFilters): void;
  /** Whether the panels have run yet: until then a value is only noted. */
  started(): boolean;
  /** Runs the panels on the values in force. */
  run(): void;
  /** The view a data panel shows, once known. */
  viewOf(panel: DataPanelSource): PanelView | null;
}

/**
 * What a board's filters hold, and how a change of it reaches the panels:
 * admitted against the board on screen — what it refuses is
 * answered and nothing changes — shown at once, and run a moment later, so a
 * burst of keystrokes is one query per panel (「改了就跑」, the analysis's
 * `AUTO_APPLY_DELAY_MS`). Also what a text filter offers to pick from.
 */
export class FilterValues {
  private readonly timer: RefreshTimer;
  private readonly candidates: FilterCandidates;
  /** The filters the host holds, by name (`hold`). */
  private held: ReadonlySet<string> = new Set();
  /** What the host holds each held filter to, as it said it (`hold`). */
  private heldAsked: Readonly<Record<string, FilterValue | null>> = {};
  /** The held filters whose value the board does not take (`unheld`). */
  private refusedHeld: ReadonlySet<string> = new Set();
  /** Whether the host holds the time grouping too. */
  private heldUnit = false;
  /** The unit the host holds the grouping to; `null` for the default. */
  private heldUnitAsked: AggregationDateUnitName | null = null;
  /** The reads `askLabels` asked last. */
  private labelReads?: AbortController;

  constructor(private readonly host: FilterValuesHost) {
    this.timer = new RefreshTimer(host.environment, () => host.run());
    this.candidates = new FilterCandidates(host.candidateSources);
  }

  /**
   * One filter set; `null` clears it — a required one to its default. A
   * value set this way is nobody's press, so where the last one came from
   * goes with it (`DashboardFilters.from`).
   */
  set(name: string, value: FilterValue | null): Issue[] {
    if (this.held.has(name)) return [heldIssue(name)];
    return this.put(this.with(name, value, null));
  }

  /**
   * One filter set by a press on a group of `panelId` (D22 I): that panel is
   * then left unnarrowed by it. `null` clears it, and where it came from.
   */
  press(name: string, value: FilterValue | null, panelId: string): Issue[] {
    if (this.held.has(name)) return [heldIssue(name)];
    return this.put(this.with(name, value, value === null ? null : panelId));
  }

  /**
   * The filters a host holds (an embed's locked and hidden ones, D22) and
   * what they hold — `null` for a filter's default — and, with `unit`, the
   * time grouping: the reader's commands — a value set, a press, 「清空」, a
   * unit picked — leave them as they are. The values go in at once, as
   * admitted: what the board refuses is left out and answered, every time
   * it is asked, so a host that says the same again hears the same. Answers
   * too whether which filters are held, or which of them the board refuses,
   * changed: what the panels' clicks read, and whether a wired panel runs
   * (`unheld`). A
   * filter let go keeps its value and is the reader's again.
   */
  hold(held: HeldFilters | null): { refused: Issue[]; moved: boolean } {
    const values = held?.values ?? {};
    const next = new Set(Object.keys(values));
    const grouping = held !== null && held.unit !== undefined;
    const moved = !sameNames(next, this.held) || grouping !== this.heldUnit;
    this.held = next;
    this.heldAsked = { ...values };
    this.heldUnit = grouping;
    this.heldUnitAsked = held?.unit ?? null;
    // What was counted under the held values is counted again under the
    // new ones.
    if (moved) this.candidates.reset();

    const applied = this.host.applied();
    const current = this.host.current();
    const defaults = defaultFilters(applied);
    const from = current.from ? { ...current.from } : undefined;
    const wanted: DashboardFilters = {
      ...current,
      values: { ...current.values },
    };
    for (const [name, value] of Object.entries(values)) {
      const start = value ?? defaults.values[name];
      if (start === undefined) delete wanted.values[name];
      else wanted.values[name] = start;
      delete from?.[name];
    }
    if (from && Object.keys(from).length > 0) wanted.from = from;
    else delete wanted.from;
    if (grouping) {
      const unit = held?.unit ?? defaults.unit;
      if (unit !== undefined) wanted.unit = unit;
    }
    const { filters, refused } = admitFilters(
      applied,
      wanted,
      this.host.kinds,
      this.fieldsOf,
    );
    const shifted = this.refuse(refused);
    if (!dequal(filters, current)) this.commit(filters);
    return { refused, moved: moved || shifted };
  }

  /** Whether the host holds this filter (`hold`). */
  holds(name: string): boolean {
    return this.held.has(name);
  }

  /**
   * Whether the board does not take the value the host holds this filter
   * to — refused as held, or after an author's edit: a panel wired to it
   * then does not run (`boardPanels`, #9891). A blank value is no refusal.
   */
  unheld(name: string): boolean {
    return this.refusedHeld.has(name);
  }

  /**
   * What a click onto another board leaves behind of what the host holds,
   * each filter by its label: one held to a value that reaches none of that
   * board's filters, unmapped or mapped to one that does not take it —
   * `opened` is what that board opens at. A blank one narrows nothing here
   * either.
   */
  leftBehind(click: BoardClick, opened: DashboardFilters): string[] {
    const { values } = this.host.current();
    const carried = (name: string) =>
      Object.entries(click.values).some(
        ([target, source]) =>
          'filter' in source &&
          source.filter === name &&
          opened.values[target] === values[name],
      );
    return filtersOf(this.host.applied())
      .filter(
        field =>
          this.held.has(field.name) &&
          (this.refusedHeld.has(field.name) ||
            (!isBlankFilterValue(field, values[field.name], this.host.kinds) &&
              !carried(field.name))),
      )
      .map(field => field.label);
  }

  /**
   * Notes which held filters `refused` names, and answers whether that
   * changed: what is counted, and which panels run, moves with it.
   */
  private refuse(refused: readonly Issue[]): boolean {
    const names = new Set(
      refused.flatMap(({ path: [root, name] }) =>
        root === 'filters' && typeof name === 'string' && this.held.has(name)
          ? [name]
          : [],
      ),
    );
    if (sameNames(names, this.refusedHeld)) return false;
    this.refusedHeld = names;
    this.candidates.reset();
    return true;
  }

  /** Whether the host holds the time grouping unit (`hold`). */
  holdsUnit(): boolean {
    return this.heldUnit;
  }

  /**
   * 「清空」: every filter the reader holds cleared — a required one back to
   * its default — and the time grouping to its default; what the host holds
   * stays.
   */
  clear(): void {
    const current = this.host.current();
    const values: Record<string, FilterValue> = {};
    for (const name of this.held) {
      const value = current.values[name];
      if (value !== undefined) values[name] = value;
    }
    this.put(
      this.heldUnit && current.unit !== undefined
        ? { values, unit: current.unit }
        : { values },
    );
  }

  private with(
    name: string,
    value: FilterValue | null,
    panelId: string | null,
  ): DashboardFilters {
    const current = this.host.current();
    const values = { ...current.values };
    const from = { ...current.from };
    if (value === null) delete values[name];
    else values[name] = value;
    if (panelId === null) delete from[name];
    else from[name] = panelId;
    return { ...current, values, from };
  }

  /** The time grouping's unit; one the board does not offer is ignored. */
  unit(unit: AggregationDateUnitName): void {
    if (this.heldUnit) return;
    this.put({ ...this.host.current(), unit });
  }

  /**
   * Every filter as asked, all or nothing: a reader's one change (`set`,
   * `press`, a unit) is refused whole, and nothing moves.
   */
  private put(wanted: DashboardFilters): Issue[] {
    const { filters, refused } = admitFilters(
      this.host.applied(),
      wanted,
      this.host.kinds,
      this.fieldsOf,
    );
    if (refused.length > 0) return refused;
    if (!dequal(filters, this.host.current())) this.commit(filters);
    return [];
  }

  /**
   * Every filter at once, as a host's address has them (`setFilters`, and
   * what a board opens on): what the board takes goes in, and what it
   * refuses — a filter renamed or taken off since the address was written,
   * a value its kind cannot read, or a filter the host holds — is left out
   * and answered, so one stale name never costs the reader the rest of the
   * address. What the host holds (`hold`) stays in force.
   */
  take(wanted: DashboardFilters): Issue[] {
    const heldRefused: Issue[] = [];
    const candidate =
      this.held.size > 0 || this.heldUnit
        ? this.withHeld(wanted, heldRefused)
        : wanted;
    const { filters, refused } = admitFilters(
      this.host.applied(),
      candidate,
      this.host.kinds,
      this.fieldsOf,
    );
    if (!dequal(filters, this.host.current())) this.commit(filters);
    return [...heldRefused, ...refused];
  }

  /** Preserves host-held filter values and grouping over an incoming set. */
  private withHeld(
    wanted: DashboardFilters,
    refused: Issue[],
  ): DashboardFilters {
    const current = this.host.current();
    const record = isPlainObject(wanted) ? wanted : undefined;
    const asked = record && isPlainObject(record.values) ? record.values : {};
    const values: Record<string, FilterValue> = { ...asked };
    const from =
      record && isPlainObject(record.from) ? { ...record.from } : undefined;
    for (const name of this.held) {
      if (Object.prototype.hasOwnProperty.call(asked, name))
        refused.push(heldIssue(name));
      const kept = current.values[name];
      if (kept !== undefined) values[name] = kept;
      else delete values[name];
      delete from?.[name];
    }
    const unit = this.heldUnit ? current.unit : record?.unit;
    return {
      values,
      ...(from && Object.keys(from).length > 0 ? { from } : {}),
      ...(unit === undefined ? {} : { unit }),
    };
  }

  /** Shows what the filters hold at once, and runs it a moment later. */
  private commit(filters: DashboardFilters): void {
    this.host.commit(filters);
    if (this.host.started()) {
      this.timer.stop();
      this.timer.sync(AUTO_APPLY_DELAY_MS);
    }
  }

  /**
   * The values in force, admitted against `config`: a filter taken off
   * holds nothing, a required one never less than its default; the same
   * object while they say the same, so a re-sync does not tell the host
   * they changed.
   */
  on(config: DashboardViewConfig): DashboardFilters {
    const current = this.host.current();
    // What the host holds is asked again, so an edit taken back puts a
    // value the edit refused back in force.
    const { filters, refused } = admitFilters(
      config,
      this.asked(config, current),
      this.host.kinds,
      this.fieldsOf,
    );
    this.refuse(refused);
    return dequal(filters, current) ? current : filters;
  }

  /** `current` with each held filter at what the host holds it to. */
  private asked(
    config: DashboardViewConfig,
    current: DashboardFilters,
  ): DashboardFilters {
    if (this.held.size === 0 && !this.heldUnit) return current;
    const defaults = defaultFilters(config);
    const values = { ...current.values };
    for (const name of this.held) {
      const start = this.heldAsked[name] ?? defaults.values[name];
      if (start === undefined) delete values[name];
      else values[name] = start;
    }
    const asked: DashboardFilters = { ...current, values };
    if (this.heldUnit) {
      const unit = this.heldUnitAsked ?? defaults.unit;
      if (unit === undefined) delete asked.unit;
      else asked.unit = unit;
    }
    return asked;
  }

  private readonly fieldsOf = (panel: DataPanelSource) =>
    this.host.viewOf(panel)?.definition.fields;

  /**
   * Asks the names of the ids the board's filters and its fixed scope hold
   * that read as themselves (`filterIds`): a default, or a value a
   * host's address or hold put in, holds an id alone, and a filter wired to
   * no panel on the tab shown has no result to ask it with.
   */
  askLabels(config: DashboardViewConfig, filters: DashboardFilters): void {
    const leaves = [
      ...leavesOf(boardCondition(config)),
      ...Object.entries(filters.values).map(([field, value]) => ({
        field,
        value,
      })),
    ];
    const ids = filterIds(filtersOf(config), leaves);
    this.labelReads = wantAll(this.host.labels, ids, this.labelReads);
  }

  /**
   * What a text filter offers to pick from: the values of the fields it is
   * wired to, counted, one list across the board (`FilterCandidates`);
   * `null` for a filter of another type, one with a list of its own, or one
   * wired to no field that offers its values.
   */
  candidatesOf(name: string): ValueCandidateSource | null {
    const applied = this.host.applied();
    const filter = filtersOf(applied).find(field => field.name === name);
    if (!filter || filterTypeOf(filter.kind) !== 'text' || filter.options)
      return null;
    // A list the wired fields declare is picked from, never counted.
    if (this.optionsOf(name)) return null;
    const targets = panelsOf(applied).flatMap(panel => {
      if (!isViewPanel(panel)) return [];
      const binding = bindingsOf(panel).find(
        entry => entry.dashboardField === name,
      );
      const view = binding && this.host.viewOf(panel);
      if (!binding || !view) return [];
      // A panel stopped for a held value the board does not take is not
      // counted without it either (`unheld`, #9891).
      if (bindingsOf(panel).some(wire => this.unheld(wire.dashboardField)))
        return [];
      // Counted under the condition the panel runs under (`panelScope`) —
      // the board's fixed scope and the filters the host holds, never the
      // reader's own values — so a board fixed to one
      // region, or a page locked to one customer, offers that one's values
      // and no one else's. Read as it is asked: the source outlives this
      // call, and the board may have changed by then.
      const scope = () => {
        const board = this.host.applied();
        const now =
          panelsOf(board)
            .filter(isViewPanel)
            .find(entry => entry.id === panel.id) ?? panel;
        const tree = panelScope(now, {
          applied: board,
          filters: { values: this.heldValues() },
          kinds: this.host.kinds,
        });
        return isEmptyFilter(tree) ? null : tree;
      };
      return [
        {
          panelId: panel.id,
          inForce: () => this.inForce(view.definition),
          field: binding.panelField,
          scope,
        },
      ];
    });
    return this.candidates.of(name, targets);
  }

  /**
   * The definition in force of the one a panel was `read` by, which a saved
   * view's panel keeps from when it loaded. Where its source renames a field
   * since, the one read stays: the wires and the scope name the fields as it
   * does, and the source answers to those names too. Whether groups are
   * hidden is the source's word now either way, also where its descriptor
   * contradicts the definition, which leaves none to be found (`refused`).
   * A source that has not described itself yet, as one registered in place
   * of another, takes off no mark the panel was `read` with: that is never
   * done unsaid (`syncHidesGroups`). A definition no longer registered is
   * not refused: the board keeps what it read.
   */
  private inForce(read: DataViewDefinition): CandidateDefinition {
    const found = this.host.definitions(read.id)?.definition;
    const data = found?.kind === 'data' ? found : undefined;
    const now = data ?? read;
    const currentHides = this.host.hidesGroups?.(read.id);
    return {
      definition: dequal(now.narrowing?.renamed, read.narrowing?.renamed)
        ? now
        : read,
      hidesGroups: data
        ? data.analysis?.hidesGroups === true ||
          (data.narrowing === undefined && read.analysis?.hidesGroups === true)
        : (currentHides ?? read.analysis?.hidesGroups === true),
      refused: data === undefined && currentHides !== undefined,
    };
  }

  /**
   * The list a filter without one of its own picks from: what the fields
   * it is wired to declare, merged (`wiredOptions`); `null` when none does.
   */
  optionsOf(name: string): FieldOption[] | null {
    const applied = this.host.applied();
    // A board whose skeleton does not hold is read as no board (#9145).
    if (storedShapeIssues(applied).length > 0) return null;
    const filter = filtersOf(applied).find(field => field.name === name);
    if (!filter || filter.options) return null;
    return wiredOptions(
      applied,
      name,
      panel => this.host.viewOf(panel)?.definition.fields ?? null,
    );
  }

  /** See `DashboardRuntime.panelDefinition`. */
  definitionOf(panelId: string): DataViewDefinition | null {
    const panel = panelsOf(this.host.applied())
      .filter(isViewPanel)
      .find(each => each.id === panelId);
    return (panel && this.host.viewOf(panel)?.definition) ?? null;
  }

  /** See `DashboardRuntime.wiredFields`. */
  fieldsWiredTo(name: string): ReturnType<DashboardRuntime['wiredFields']> {
    return panelsOf(this.host.applied()).flatMap(panel => {
      if (!isViewPanel(panel)) return [];
      const definition = this.host.viewOf(panel)?.definition ?? null;
      return bindingsOf(panel)
        .filter(entry => entry.dashboardField === name)
        .map(entry => ({
          panelId: panel.id,
          definition,
          field:
            definition?.fields.find(each => each.name === entry.panelField) ??
            null,
        }));
    });
  }

  /** What the filters the host holds hold now. */
  private heldValues(): Record<string, FilterValue> {
    const { values } = this.host.current();
    return Object.fromEntries(
      Object.entries(values).filter(([name]) => this.held.has(name)),
    );
  }

  stop(): void {
    this.timer.stop();
    this.labelReads?.abort();
  }
}

/** What a reader's command on a filter the host holds is answered with. */
function heldIssue(name: string): Issue {
  return issue('dashboard.filter.held', ['filters', name], { field: name });
}

function sameNames(a: ReadonlySet<string>, b: ReadonlySet<string>): boolean {
  return a.size === b.size && [...a].every(name => b.has(name));
}
