---
title: TypeScript Reference
description: The reference of each Wow TypeScript package, with its status and entry points.
---

# TypeScript Reference

One reference per package. Start with the [TypeScript guide](../../typescript/) for task-oriented pages, and the [compatibility matrix](../../typescript/compatibility.md) for supported servers, API stability, and runtimes.

| Package | Status | Entry points | Reference |
| --- | --- | --- | --- |
| `@ahoo-wang/wow-client` | On npm since Wow 9.2.0 | `@ahoo-wang/wow-client`, `/dsl` (the query DSL without HTTP), `/errors`, `/routes`, `/testing` | [wow-client](./wow-client/) |
| `@ahoo-wang/wow-generator` | On npm since Wow 9.2.0 (programmatic API `@experimental`; generated code frozen) | CLI `wow-generator`; `CodeGenerator` | [wow-generator](./wow-generator/) |
| `@ahoo-wang/wow-react` | On npm since Wow 9.2.0 (all exports `@experimental`) | `@ahoo-wang/wow-react` | [wow-react](./wow-react/) |
| `@ahoo-wang/wow-view-engine` | On npm since Wow 9.2.0 | `@ahoo-wang/wow-view-engine`, `/react` (`/react/surface-host`), `/spi`, `/ui` (`/ui/embed`, `/ui/workbench`, `/ui/dashboard`), `/testing`, `/react-router`, stylesheets (`/styles.css`, `/embed.css`, `/themes.css`, `/shadcn-bridge.css`); CLI `wow-view-engine theme-check` | [wow-view-engine](./wow-view-engine/) |
| `@ahoo-wang/wow-view-store` | On npm since Wow 9.2.0 | `@ahoo-wang/wow-view-store` | [wow-view-store](./wow-view-store/) |
| `@ahoo-wang/wow-ai-tools` | On npm since Wow 10.0.0 (`@experimental`) | `@ahoo-wang/wow-ai-tools`, `/client`, `/registry`, `/view` | [Guide](../../typescript/ai-tools) · [Root](/reference/typescript/wow-ai-tools/symbols), [`/client`](/reference/typescript/wow-ai-tools/symbols-client), [`/registry`](/reference/typescript/wow-ai-tools/symbols-registry), [`/view`](/reference/typescript/wow-ai-tools/symbols-view) |

All six packages are published on npm with provenance.
