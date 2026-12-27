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

export type EmbedMode =
  | "quick-analysis"
  | "quick-table"
  | "view-host"
  | "view-app";

export type EmbedRolePreset = "viewer" | "analyst" | "admin";

export interface EmbedSnippetOptions {
  readonly mode: EmbedMode;
  readonly datasetName: string;
  readonly height: number;
  readonly interactive: boolean;
  readonly locale: "zh-CN" | "en";
  readonly rolePreset: EmbedRolePreset;
}

const DEFAULT_HEIGHT = 480;

/**
 * Generates copy-ready React/TypeScript embed snippets targeting the public
 * `@ahoo-wang/wow-view-engine` sub-entries without duplicating a second engine.
 *
 * The code is pasted and run, and a dataset's name comes from whichever service
 * listed it: it is written as a string literal in braces, which JSX reads no
 * markup or expression out of, and the height as a whole number.
 */
export function generateEmbedSnippet(options: EmbedSnippetOptions): string {
  const { mode, interactive, locale, rolePreset } = options;
  const dataset = `{${JSON.stringify(options.datasetName)}}`;
  const height = Number.isFinite(options.height)
    ? Math.trunc(options.height)
    : DEFAULT_HEIGHT;
  const messagesImport = locale === "zh-CN" ? "zhCN" : "en";
  const interactionProp = interactive
    ? 'interaction="interactive"'
    : 'interaction="static"';

  switch (mode) {
    case "quick-analysis":
      return [
        `import { Fetcher } from '@ahoo-wang/fetcher';`,
        `import { QuickAnalysis, ${messagesImport} } from '@ahoo-wang/wow-view-engine/ui/embed';`,
        `import '@ahoo-wang/wow-view-engine/embed.css';`,
        ``,
        `const fetcher = new Fetcher({ baseURL: '', timeout: 30_000 });`,
        ``,
        `export function EmbeddedAnalysis() {`,
        `  return (`,
        `    <div style={{ height: ${height} }}>`,
        `      <QuickAnalysis`,
        `        fetcher={fetcher}`,
        `        dataset=${dataset}`,
        `        size="fill"`,
        `        ${interactionProp}`,
        `        locale="${locale}"`,
        `        messages={${messagesImport}}`,
        `      />`,
        `    </div>`,
        `  );`,
        `}`,
      ].join("\n");

    case "quick-table":
      return [
        `import { Fetcher } from '@ahoo-wang/fetcher';`,
        `import { QuickTable, ${messagesImport} } from '@ahoo-wang/wow-view-engine/ui/embed';`,
        `import '@ahoo-wang/wow-view-engine/embed.css';`,
        ``,
        `const fetcher = new Fetcher({ baseURL: '', timeout: 30_000 });`,
        ``,
        `export function EmbeddedTable() {`,
        `  return (`,
        `    <div style={{ height: ${height} }}>`,
        `      <QuickTable`,
        `        fetcher={fetcher}`,
        `        dataset=${dataset}`,
        `        size="fill"`,
        `        ${interactionProp}`,
        `        locale="${locale}"`,
        `        messages={${messagesImport}}`,
        `      />`,
        `    </div>`,
        `  );`,
        `}`,
      ].join("\n");

    case "view-host":
      return [
        `import { Fetcher } from '@ahoo-wang/fetcher';`,
        `import {`,
        `  createWowViewApp,`,
        `  DataWorkbench,`,
        `  ViewHost,`,
        `  ${messagesImport},`,
        `} from '@ahoo-wang/wow-view-engine/ui/workbench';`,
        `import '@ahoo-wang/wow-view-engine/styles.css';`,
        ``,
        `const app = createWowViewApp({`,
        `  fetcher: new Fetcher({ baseURL: '', timeout: 30_000 }),`,
        `  datasets: true,`,
        `  store: 'local',`,
        `});`,
        `void app.ready();`,
        ``,
        `export function EmbeddedWorkbench() {`,
        `  return (`,
        `    <ViewHost`,
        `      app={app}`,
        `      locale="${locale}"`,
        `      messages={${messagesImport}}`,
        `      rolePreset="${rolePreset}"`,
        `      tokenSource="auto"`,
        `    >`,
        `      <DataWorkbench definitionId=${dataset} />`,
        `    </ViewHost>`,
        `  );`,
        `}`,
      ].join("\n");

    case "view-app":
      return [
        `import { Fetcher } from '@ahoo-wang/fetcher';`,
        `import {`,
        `  createWowViewApp,`,
        `  DatasetWorkbench,`,
        `  ViewHost,`,
        `  ${messagesImport},`,
        `} from '@ahoo-wang/wow-view-engine/ui/workbench';`,
        `import { useDatasets } from '@ahoo-wang/wow-view-engine/react';`,
        `import { WowViewStore } from '@ahoo-wang/wow-view-store';`,
        `import '@ahoo-wang/wow-view-engine/styles.css';`,
        ``,
        `const fetcher = new Fetcher({ baseURL: '', timeout: 30_000 });`,
        `const app = createWowViewApp({`,
        `  fetcher,`,
        `  datasets: true,`,
        `  store: { kind: 'auto', remote: new WowViewStore({ fetcher }), fallback: 'local' },`,
        `});`,
        `void app.ready();`,
        ``,
        `export function InsightsPage() {`,
        `  const datasets = useDatasets(app.datasets!);`,
        `  return (`,
        `    <ViewHost app={app} locale="${locale}" messages={${messagesImport}} rolePreset="${rolePreset}" tokenSource="auto">`,
        `      <DatasetWorkbench datasets={datasets} datasetId=${dataset} />`,
        `    </ViewHost>`,
        `  );`,
        `}`,
      ].join("\n");
  }
}
