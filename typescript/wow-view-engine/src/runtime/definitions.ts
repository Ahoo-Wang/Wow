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
 * The definition registry: what the application declared in code, and the
 * datasets' definitions a host registers at run time (D84).
 *
 * Definitions are code, so they are judged once — at construction, or when
 * registered — and a definition that fails is kept but refused at the point
 * of use. Everything
 * an engine reads out of a definition goes through here: the definition
 * itself, what admission said about it, and the instances it declares.
 */

import {
  CODE_REVISION,
  systemInstanceId,
  withText,
  type Issue,
  type TextResolver,
  type RuntimeLimits,
  type ViewDefinition,
  type ViewInstance,
} from '../model/index.js';
import { issue, type FieldKindRegistry } from '../filter/index.js';
import { BUILTIN_SYSTEM_FIELD_LABEL_KEYS } from './define/fields.js';
import {
  isUsableDefinition,
  validateDefinition,
} from './validateDefinition.js';
import { ViewCommandError } from './write.js';

export class DefinitionRegistry {
  private readonly registered: Map<string, ViewDefinition>;
  /** `validateDefinition` per registered definition, computed once. */
  private readonly findings = new Map<string, Issue[]>();
  private readonly text: TextResolver | undefined;

  constructor(
    private readonly host: {
      definitions: readonly ViewDefinition[];
      text?(key: string): string | undefined;
      /** Whether a source is registered under `key` (`resources`). */
      hasSource?(key: string): boolean;
    },
    private readonly kinds: FieldKindRegistry,
    private readonly limits: RuntimeLimits,
    private readonly report: (found: Issue, resource: string) => void,
  ) {
    // Kept as declared, keys and all: the engine says them as it hands a
    // definition out (`EngineText`), in whatever language is in force then,
    // so one engine serves every language (host-integration.md 3.1). The
    // words the host starts with (`ViewEngineOptions.text`) are only checked
    // here: a key they have no words for is warned of where it sits.
    // Called on the host's object, which a catalogue's method may read.
    this.text = host.text && (key => host.text?.(key));
    const definitions = host.definitions;
    this.registered = new Map(
      definitions.map(definition => [definition.id, definition]),
    );

    // Definitions are code, so they are judged once, here, rather than on
    // every open. One that fails is kept but refused at the point of use:
    // that beats a blank registry, and beats a crash at application start.
    // Two resources sharing an id put `definition.id-duplicate` on every
    // duplicate (including the last, whose findings win in `this.findings`).
    const seen = new Set<string>();
    for (const definition of definitions) {
      const duplicate = seen.has(definition.id);
      seen.add(definition.id);
      this.judge(
        definition,
        duplicate
          ? [issue('definition.id-duplicate', ['id'], { id: definition.id })]
          : [],
      );
    }
  }

  /** Every registered definition, by id. */
  get definitions(): ReadonlyMap<string, ViewDefinition> {
    return this.registered;
  }

  /**
   * Adds `definition`, or replaces the one of its id, at run time — a
   * dataset's, derived from its descriptor (D84) — and judges it as the
   * definitions declared in code are judged.
   */
  register(definition: ViewDefinition): void {
    this.registered.set(definition.id, definition);
    this.judge(definition);
  }

  /** Removes `definitionId` and what was said of it (D85). */
  unregister(definitionId: string): void {
    this.registered.delete(definitionId);
    this.findings.delete(definitionId);
  }

  private judge(
    definition: ViewDefinition,
    extra: readonly Issue[] = [],
  ): void {
    const { host, text } = this;
    const found = [
      ...extra,
      ...(text ? sayDefinition(definition, text).findings : []),
      // A data definition whose rows come from nowhere is refused where
      // it is used — its own views, and only the board panels over it.
      ...(definition.kind === 'data' &&
      host.hasSource &&
      !host.hasSource(definition.source)
        ? [
            issue('definition.source.unregistered', ['source'], {
              source: definition.source,
            }),
          ]
        : []),
      ...validateDefinition(definition, this.kinds, {
        limits: this.limits,
        definitions: id => this.registered.get(id),
      }),
    ];
    this.findings.set(definition.id, found);
    for (const entry of found) this.report(entry, definition.id);
  }

  /** What `validateDefinition` said about one definition, for a host to show. */
  issues(definitionId: string): Issue[] {
    return this.findings.get(definitionId) ?? [];
  }

  require(id: string): ViewDefinition {
    const definition = this.definitions.get(id);
    if (!definition)
      throw new ViewCommandError(
        issue('view.definition.not-found', [], { id }),
      );
    // A definition that failed admission cannot produce a usable view: its
    // defaults, its system views or its compiled queries would throw instead.
    const found = this.findings.get(id) ?? [];
    if (!isUsableDefinition(found))
      throw new ViewCommandError(
        issue('view.definition.invalid', [], {
          id,
          issues: found.filter(entry => entry.severity === 'error').length,
        }),
      );
    return definition;
  }

  /**
   * `instance`, where the caller draws views of `definitionId` — or of any
   * definition, left out — and otherwise a refusal
   * (`OpenOptions.definitionId`).
   */
  ofDefinition(
    instance: ViewInstance,
    definitionId: string | undefined,
  ): ViewInstance {
    if (definitionId === undefined || instance.definitionId === definitionId)
      return instance;
    throw new ViewCommandError(
      issue('view.open.other-definition', [], { id: instance.id }),
    );
  }

  /** One instance a definition declares in code, by its declared id. */
  systemInstance(definitionId: string, viewId: string): ViewInstance {
    const definition = this.require(definitionId);
    const view = definition.views?.find(entry => entry.id === viewId);
    if (!view)
      throw new ViewCommandError(
        issue('view.open.not-found', [], { id: viewId }),
      );
    return {
      id: systemInstanceId(definitionId, viewId),
      definitionId,
      title: view.title,
      scope: 'system',
      revision: CODE_REVISION,
      config: view.config,
    };
  }
}

/**
 * A definition in the words `text` says its keys in (`withText`), and a
 * warning for each key it has no words for, where the key sits.
 *
 * Built-in system field label keys injected by `defineView`
 * (`BUILTIN_SYSTEM_FIELD_LABEL_KEYS`) live in the default UI catalogues
 * (`en` / `zhCN`), so they are treated as known when `text` leaves them
 * unset; a host word still takes precedence when provided.
 */
export function sayDefinition(
  definition: ViewDefinition,
  text: TextResolver = () => undefined,
): { definition: ViewDefinition; findings: Issue[] } {
  const findings: Issue[] = [];
  const said = withText(definition, text, (key, path) => {
    if (BUILTIN_SYSTEM_FIELD_LABEL_KEYS.has(key)) return;
    findings.push(
      issue('definition.text.unknown', [...path], { key }, 'warning'),
    );
  });
  return { definition: said, findings };
}

/** Instances a definition declares in code, in declaration order. */
export function systemInstances(definition: ViewDefinition): ViewInstance[] {
  return (definition.views ?? []).map(view => ({
    id: systemInstanceId(definition.id, view.id),
    definitionId: definition.id,
    title: view.title,
    scope: 'system' as const,
    revision: CODE_REVISION,
    config: view.config,
  }));
}
