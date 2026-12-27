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
 * A stored data config as a runtime reads it — opening a view, a board
 * reading a panel's view, and a view taking the store's state whole on a
 * reload (`DataViewRuntime.adoptSaved`, #9067) — so what the store holds
 * reads one way wherever it lands.
 */

import { analysisScope } from '../analysis/index.js';
import { validateShape as analysisShape } from '../analysis/validateShape.js';
import {
  withCanonicalNames,
  withCanonicalState,
} from '../capabilities/index.js';
import { validateShape as dashboardShape } from '../dashboard/validateShape.js';
import { validateShape as recordShape } from '../record/validateShape.js';
import {
  configRequiresIssues,
  readFilter,
  type FieldKindRegistry,
} from '../filter/index.js';
import type {
  AnalysisCapability,
  AnalysisViewConfig,
  DataViewConfig,
  DataViewDefinition,
  FilterTree,
  Issue,
  ViewConfig,
  ViewDefinition,
  ViewInstance,
} from '../model/index.js';

/**
 * Whether a config the store handed back has its kind's skeleton: the
 * containers every reader walks without asking — the lists, the objects
 * their entries are — each judged by the kernel's own skeleton (record,
 * analysis, dashboard), the one admission refuses by. `[]` when it holds.
 *
 * What the store holds is data, not a typed config (#9068). One whose
 * skeleton does not hold is no config of its kind: nothing reads it as one —
 * it is not renamed, regrouped or read anew — and it is handed on as it was
 * stored, for admission to refuse in these words, naming the view. The same
 * holds, and is asked first, for one that requires what this release does
 * not understand: its skeleton may hold and mean something else.
 */
export function storedShapeIssues(config: ViewConfig): Issue[] {
  const requires = configRequiresIssues(config);
  if (requires.length > 0) return requires;
  if (config.kind === 'record') return recordShape(config);
  if (config.kind === 'analysis') return analysisShape(config);
  return dashboardShape(config);
}

/**
 * `config` where its skeleton holds (`storedShapeIssues`), else `instead`:
 * what a reader that must read something reads in place of a config that
 * is no config of its kind.
 */
export function shapedOr<C extends ViewConfig>(config: C, instead: C): C {
  return storedShapeIssues(config).length === 0 ? config : instead;
}

/**
 * A data config as a runtime over `definition` reads it: under the paths
 * its aliases rename (#3519), and each condition as its field's kind reads
 * it (`readFilter`) — an `EQ` saved before its field became an enum is the
 * `IN` of its one value, in the editor and on the bar as in the query.
 * The config itself where nothing reads differently, and one whose
 * skeleton does not hold (`storedShapeIssues`), as it was stored.
 */
export function readConfig<C extends DataViewConfig>(
  config: C,
  definition: ViewDefinition,
  kinds: FieldKindRegistry,
): C {
  if (definition.kind !== 'data') return config;
  if (storedShapeIssues(config).length > 0) return config;
  const named = withCanonicalNames(config, definition.narrowing?.renamed ?? {});
  const filter = readFilter(definition.fields, named.filter, kinds);
  const read = filter === named.filter ? named : { ...named, filter };
  return read.kind === 'analysis' && definition.analysis
    ? (readAnalysisFilters(read, definition, definition.analysis, kinds) as C)
    : read;
}

/**
 * An analysis's own filters — each metric's and each expanded element's —
 * read as `readFilter` reads the root one, against every field the view can
 * name (`AnalysisScope.reachable`): the analysis editor holds them as the
 * enum offers them too. The config itself where none reads differently; a
 * member that is not a list is left for admission to say.
 */
function readAnalysisFilters(
  config: AnalysisViewConfig,
  definition: DataViewDefinition,
  capability: AnalysisCapability,
  kinds: FieldKindRegistry,
): AnalysisViewConfig {
  if (!Array.isArray(config.metrics)) return config;
  const elements = Array.isArray(config.elements) ? config.elements : [];
  const fields = [
    ...analysisScope(definition, capability, { elements }).reachable.values(),
  ];
  const read = <T extends object>(entry: T): T => {
    const held = (entry as { filter?: FilterTree } | null)?.filter;
    if (!held) return entry;
    const filter = readFilter(fields, held, kinds);
    return filter === held ? entry : { ...entry, filter };
  };
  const metrics = config.metrics.map(metric => read(metric));
  const readElements = elements.map(element => read(element));
  const changed =
    metrics.some((metric, index) => metric !== config.metrics[index]) ||
    readElements.some((element, index) => element !== elements[index]);
  if (!changed) return config;
  return {
    ...config,
    metrics: metrics as AnalysisViewConfig['metrics'],
    ...(config.elements ? { elements: readElements } : {}),
  };
}

/**
 * What a view holds — its draft, applied config and saved baseline — under
 * the paths a new narrowing renames aliases to (`withCanonicalState`), each
 * that has its kind's skeleton; one that is no config of its kind, as a draft
 * adopted from the store may be, is left as it is (#9068).
 */
export function readState<C extends DataViewConfig>(
  state: { draft: C; applied: C; saved: ViewInstance | null },
  renamed: Readonly<Record<string, string>>,
): { draft: C; applied: C; saved?: ViewInstance } | null {
  return withCanonicalState(
    state,
    renamed,
    config => storedShapeIssues(config).length === 0,
  );
}

/** A saved instance whose data config is read as `readConfig` reads it. */
export function readSaved(
  instance: ViewInstance,
  definition: ViewDefinition,
  kinds: FieldKindRegistry,
): ViewInstance;
export function readSaved(
  instance: ViewInstance | null,
  definition: ViewDefinition,
  kinds: FieldKindRegistry,
): ViewInstance | null;
export function readSaved(
  instance: ViewInstance | null,
  definition: ViewDefinition,
  kinds: FieldKindRegistry,
): ViewInstance | null {
  if (!instance || instance.config.kind === 'dashboard') return instance;
  const config = readConfig(instance.config, definition, kinds);
  return config === instance.config ? instance : { ...instance, config };
}
