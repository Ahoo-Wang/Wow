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

import { StrictMode, useState, type ReactNode } from 'react';
import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import { MemoryViewStore, ViewEngine } from '@ahoo-wang/wow-view-engine';
import {
  ToolRegistryContext,
  ToolRegistryProvider,
  ToolSurfaceScope,
  useRegisterForm,
  useRegisterSurface,
  useScopedToolRegistry,
} from '../../src/registry/index.js';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { ViewHost } from '@ahoo-wang/wow-view-engine/ui';
import {
  ToolSurfaceScope as EntryToolSurfaceScope,
  createViewToolRegistry,
  useScopedToolRegistry as useEntryScopedToolRegistry,
  type FormToolHandle,
  type RecordSurfaceBinding,
  type ViewToolRegistry,
} from '../../src/registry/index.js';
import { createViewEngineTools } from '../../src/view/index.js';
import { ordersDefinition, recordConfig } from '../fixtures.js';

afterEach(cleanup);

function makeEngine(): ViewEngine {
  return new ViewEngine({
    resources: [{ definition: ordersDefinition(), source: memorySource([]) }],
    store: new MemoryViewStore(),
  });
}

function makeRecordBinding(
  engine: ViewEngine,
  targetId: string,
): RecordSurfaceBinding {
  const runtime = engine.create('orders', {
    title: targetId,
    config: recordConfig(),
    audience: 'personal',
  });
  if (runtime.kind !== 'record') throw new Error('expected record runtime');
  return {
    kind: 'record',
    targetId,
    surfaceRole: 'workbench',
    engine,
    runtime,
  };
}

function makeFormHandle(formId: string): FormToolHandle {
  return {
    formId,
    isOpen: () => true,
    snapshot: () => ({
      formId,
      sessionId: `session-${formId}`,
      title: `Form ${formId}`,
      mode: 'create',
      risk: 'safe',
      readOnly: false,
      submitting: false,
      dirty: false,
      dirtyFields: [],
      valid: true,
      submitBlockedReason: null,
      fields: [],
      values: {},
      fieldErrors: {},
      formErrors: [],
    }),
    validate: () => Promise.resolve([]),
    prefill: () => ({
      applied: [],
      skipped: [],
      rejected: [],
      valid: true,
      dirtyFields: [],
      fieldErrors: {},
      formErrors: [],
    }),
  };
}

function StatefulTabSurface({
  tabId,
  binding,
  form,
}: {
  readonly tabId: string;
  readonly binding: RecordSurfaceBinding;
  readonly form: FormToolHandle;
}) {
  const [clicks, setClicks] = useState(0);
  useRegisterSurface(binding);
  useRegisterForm(form);
  return (
    <button
      type="button"
      data-testid={`tab-${tabId}`}
      onClick={() => setClicks(count => count + 1)}
    >
      {tabId}:{clicks}
    </button>
  );
}

describe('ToolSurfaceScope & useScopedToolRegistry (#9712)', () => {
  it('unregisters surfaces and forms when inactive while preserving mounted state, and re-registers cleanly under StrictMode', async () => {
    const registry = createViewToolRegistry();
    const engine = makeEngine();
    const binding = makeRecordBinding(engine, 'tab-a-view');
    const form = makeFormHandle('tab-a-form');

    function Harness({ active }: { readonly active: boolean }) {
      return (
        <StrictMode>
          <ToolRegistryContext.Provider value={registry}>
            <EntryToolSurfaceScope active={active}>
              <StatefulTabSurface tabId="a" binding={binding} form={form} />
            </EntryToolSurfaceScope>
          </ToolRegistryContext.Provider>
        </StrictMode>
      );
    }

    try {
      const { rerender, unmount } = render(<Harness active={true} />);

      await waitFor(() => {
        expect(registry.getSnapshot().surfaces).toHaveLength(1);
        expect(registry.getSnapshot().forms).toHaveLength(1);
      });

      fireEvent.click(screen.getByTestId('tab-a'));
      expect(screen.getByTestId('tab-a').textContent).toBe('a:1');

      // Switching active to false unregisters without unmounting component state.
      rerender(<Harness active={false} />);

      await waitFor(() => {
        expect(registry.getSnapshot().surfaces).toHaveLength(0);
        expect(registry.getSnapshot().forms).toHaveLength(0);
      });
      expect(screen.getByTestId('tab-a').textContent).toBe('a:1');

      // Re-activating re-registers once with zero duplicate entries and preserved state.
      rerender(<Harness active={true} />);

      await waitFor(() => {
        expect(registry.getSnapshot().surfaces).toHaveLength(1);
        expect(registry.getSnapshot().forms).toHaveLength(1);
      });
      expect(registry.getSnapshot().surfaces[0].targetId).toBe('tab-a-view');
      expect(registry.getSnapshot().forms[0].formId).toBe('tab-a-form');
      expect(screen.getByTestId('tab-a').textContent).toBe('a:1');

      unmount();
    } finally {
      engine.dispose();
    }
  });

  it('composes nested ToolSurfaceScope boundaries so inner scopes stay inactive when an ancestor is inactive', async () => {
    const registry = createViewToolRegistry();
    const engine = makeEngine();
    const binding = makeRecordBinding(engine, 'nested-view');
    const form = makeFormHandle('nested-form');

    function NestedHarness({
      outerActive,
      innerActive,
    }: {
      readonly outerActive: boolean;
      readonly innerActive: boolean;
    }) {
      return (
        <ToolRegistryContext.Provider value={registry}>
          <ToolSurfaceScope active={outerActive}>
            <ToolSurfaceScope active={innerActive}>
              <StatefulTabSurface
                tabId="nested"
                binding={binding}
                form={form}
              />
            </ToolSurfaceScope>
          </ToolSurfaceScope>
        </ToolRegistryContext.Provider>
      );
    }

    try {
      const { rerender, unmount } = render(
        <NestedHarness outerActive={false} innerActive={true} />,
      );

      await waitFor(() => {
        expect(registry.getSnapshot().surfaces).toHaveLength(0);
        expect(registry.getSnapshot().forms).toHaveLength(0);
      });

      rerender(<NestedHarness outerActive={true} innerActive={false} />);
      await waitFor(() => {
        expect(registry.getSnapshot().surfaces).toHaveLength(0);
        expect(registry.getSnapshot().forms).toHaveLength(0);
      });

      rerender(<NestedHarness outerActive={true} innerActive={true} />);
      await waitFor(() => {
        expect(registry.getSnapshot().surfaces).toHaveLength(1);
        expect(registry.getSnapshot().forms).toHaveLength(1);
      });

      rerender(<NestedHarness outerActive={false} innerActive={true} />);
      await waitFor(() => {
        expect(registry.getSnapshot().surfaces).toHaveLength(0);
        expect(registry.getSnapshot().forms).toHaveLength(0);
      });

      unmount();
    } finally {
      engine.dispose();
    }
  });

  it('isolates KeepAlive multi-tab surfaces so view_inspect and form_inspect see only the active tab', async () => {
    const registry = createViewToolRegistry();
    const engine = makeEngine();
    const tools = createViewEngineTools({ registry, profile: 'operator' });
    const viewInspect = tools.find(tool => tool.name === 'view_inspect')!;
    const formInspect = tools.find(tool => tool.name === 'form_inspect')!;

    const bindingA = makeRecordBinding(engine, 'orders-tab-a');
    const bindingB = makeRecordBinding(engine, 'orders-tab-b');
    const formA = makeFormHandle('form-tab-a');
    const formB = makeFormHandle('form-tab-b');

    function MultiTabApp({ activeTab }: { readonly activeTab: 'a' | 'b' }) {
      return (
        <ToolRegistryContext.Provider value={registry}>
          <ToolSurfaceScope active={activeTab === 'a'}>
            <StatefulTabSurface tabId="a" binding={bindingA} form={formA} />
          </ToolSurfaceScope>
          <ToolSurfaceScope active={activeTab === 'b'}>
            <StatefulTabSurface tabId="b" binding={bindingB} form={formB} />
          </ToolSurfaceScope>
        </ToolRegistryContext.Provider>
      );
    }

    try {
      const { rerender, unmount } = render(<MultiTabApp activeTab="a" />);

      await waitFor(() => {
        expect(
          registry.getSnapshot().surfaces.map(entry => entry.targetId),
        ).toEqual(['orders-tab-a']);
        expect(registry.getSnapshot().forms.map(entry => entry.formId)).toEqual(
          ['form-tab-a'],
        );
      });

      fireEvent.click(screen.getByTestId('tab-a'));
      expect(screen.getByTestId('tab-a').textContent).toBe('a:1');

      const inspectViewA = (await viewInspect.execute(
        {},
        { signal: new AbortController().signal },
      )) as Record<string, unknown>;
      expect(inspectViewA.ok).toBe(true);
      expect((inspectViewA.target as Record<string, unknown>).targetId).toBe(
        'orders-tab-a',
      );

      const inspectFormA = (await formInspect.execute(
        {},
        { signal: new AbortController().signal },
      )) as Record<string, unknown>;
      expect(inspectFormA.ok).toBe(true);
      expect((inspectFormA.form as Record<string, unknown>).formId).toBe(
        'form-tab-a',
      );

      // Switch to Tab B: Tab A unregisters cleanly while staying mounted.
      rerender(<MultiTabApp activeTab="b" />);

      await waitFor(() => {
        expect(
          registry.getSnapshot().surfaces.map(entry => entry.targetId),
        ).toEqual(['orders-tab-b']);
        expect(registry.getSnapshot().forms.map(entry => entry.formId)).toEqual(
          ['form-tab-b'],
        );
      });
      expect(screen.getByTestId('tab-a').textContent).toBe('a:1');

      const inspectViewB = (await viewInspect.execute(
        {},
        { signal: new AbortController().signal },
      )) as Record<string, unknown>;
      expect(inspectViewB.ok).toBe(true);
      expect((inspectViewB.target as Record<string, unknown>).targetId).toBe(
        'orders-tab-b',
      );

      const inspectFormB = (await formInspect.execute(
        {},
        { signal: new AbortController().signal },
      )) as Record<string, unknown>;
      expect(inspectFormB.ok).toBe(true);
      expect((inspectFormB.form as Record<string, unknown>).formId).toBe(
        'form-tab-b',
      );

      unmount();
    } finally {
      engine.dispose();
    }
  });

  it('returns the inherited registry only when active in useScopedToolRegistry', () => {
    const registry = createViewToolRegistry();
    const observed: (ViewToolRegistry | null)[] = [];

    function Probe({ active }: { readonly active: boolean }) {
      const fromReact = useScopedToolRegistry(active);
      const fromEntry = useEntryScopedToolRegistry(active);
      observed.push(fromReact, fromEntry);
      return (
        <div
          data-testid="probe"
          data-same={String(fromReact === fromEntry)}
          data-present={String(fromReact !== null)}
        />
      );
    }

    const { rerender, unmount } = render(<Probe active={true} />);
    expect(screen.getByTestId('probe').getAttribute('data-present')).toBe(
      'false',
    );

    rerender(
      <ToolRegistryContext.Provider value={registry}>
        <Probe active={true} />
      </ToolRegistryContext.Provider>,
    );
    expect(screen.getByTestId('probe').getAttribute('data-present')).toBe(
      'true',
    );
    expect(screen.getByTestId('probe').getAttribute('data-same')).toBe('true');

    rerender(
      <ToolRegistryContext.Provider value={registry}>
        <Probe active={false} />
      </ToolRegistryContext.Provider>,
    );
    expect(screen.getByTestId('probe').getAttribute('data-present')).toBe(
      'false',
    );
    expect(observed).toEqual([null, null, registry, registry, null, null]);
    unmount();
  });
});

describe('a registry given inside a ToolSurfaceScope', () => {
  function Surface({
    binding,
    registry,
  }: {
    binding: RecordSurfaceBinding;
    registry?: ViewToolRegistry;
  }) {
    useRegisterSurface(binding, registry);
    useRegisterForm(useState(() => makeFormHandle('form'))[0], registry);
    return null;
  }

  it.each<{
    name: string;
    tree: (
      registry: ViewToolRegistry,
      surface: (registry?: ViewToolRegistry) => ReactNode,
    ) => ReactNode;
  }>([
    { name: 'passed to the hooks', tree: (own, surface) => surface(own) },
    {
      name: 'passed to a ViewHost',
      tree: (own, surface) => (
        <ViewHost surfaceHost={own}>{surface()}</ViewHost>
      ),
    },
    {
      name: 'provided by the context',
      tree: (own, surface) => (
        <ToolRegistryContext.Provider value={own}>
          {surface()}
        </ToolRegistryContext.Provider>
      ),
    },
    {
      name: 'under an active scope within',
      tree: (own, surface) => (
        <ToolSurfaceScope active>{surface(own)}</ToolSurfaceScope>
      ),
    },
  ])('registers nothing while inactive: $name', ({ tree }) => {
    const engine = makeEngine();
    const registry = createViewToolRegistry();
    const binding = makeRecordBinding(engine, 'kept');
    const view = (active: boolean) => (
      <ToolSurfaceScope active={active}>
        {tree(registry, own => (
          <Surface binding={binding} registry={own} />
        ))}
      </ToolSurfaceScope>
    );
    const { rerender } = render(view(false));
    expect(registry.getSnapshot().surfaces).toEqual([]);
    expect(registry.getSnapshot().forms).toEqual([]);
    rerender(view(true));
    expect(registry.getSnapshot().surfaces).toHaveLength(1);
    expect(registry.getSnapshot().forms).toHaveLength(1);
    rerender(view(false));
    expect(registry.getSnapshot().surfaces).toEqual([]);
    expect(registry.getSnapshot().forms).toEqual([]);
  });
});

it('gives no registry inside an inactive scope, nor below a host given none', () => {
  const registry = createViewToolRegistry();
  const seen: unknown[] = [];
  function Reads() {
    seen.push(useScopedToolRegistry(true));
    return null;
  }
  render(
    <ToolSurfaceScope active={false}>
      <ToolRegistryContext.Provider value={registry}>
        <Reads />
      </ToolRegistryContext.Provider>
    </ToolSurfaceScope>,
  );
  render(
    <ToolRegistryProvider registry={registry}>
      <ViewHost surfaceHost={null as never}>
        <Reads />
      </ViewHost>
    </ToolRegistryProvider>,
  );
  expect(seen).toEqual([null, null]);
});
