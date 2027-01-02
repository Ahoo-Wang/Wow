import js from "@eslint/js";
import globals from "globals";
import reactHooks from "eslint-plugin-react-hooks";
import reactRefresh from "eslint-plugin-react-refresh";
import tseslint from "typescript-eslint";
import { globalIgnores } from "eslint/config";

// The view engine through its public entries only, as the compensation
// dashboard reaches it: the root, /react, /ui, the router adapter and the CSS
// entries; /testing for tests.
const engineEntries = (extra) => ({
  patterns: [
    {
      regex: `^@ahoo-wang/wow-view-engine/(?!(react|ui|react-router${extra}|styles\\.css|themes\\.css|themes/[a-z]+\\.css|shadcn-bridge\\.css)$)`,
      message: "Import the view engine from its public entries.",
    },
  ],
});

// Grandfathered sources over 600 code lines; keep each capped at its current size.
const grandfathered = {
  "src/pages/TopologyPage.tsx": 1113,
  "src/topology/TopologyInspector.tsx": 729,
  "src/topology/TopologyL1Canvas.tsx": 624,
  "src/topology/TopologyL2Canvas.tsx": 844,
  "src/topology/topologyGraph.ts": 1205,
};

export default tseslint.config([
  globalIgnores(["dist", "coverage", "test-results", "playwright-report"]),
  {
    files: ["**/*.{ts,tsx}"],
    extends: [
      js.configs.recommended,
      tseslint.configs.recommended,
      reactHooks.configs.flat.recommended,
      reactRefresh.configs.vite,
    ],
    languageOptions: { globals: globals.browser },
    rules: {
      "@typescript-eslint/consistent-type-imports": [
        "error",
        { prefer: "type-imports" },
      ],
      "no-restricted-imports": ["error", engineEntries("")],
    },
  },
  {
    files: ["src/**/*.test.{ts,tsx}"],
    rules: { "no-restricted-imports": ["error", engineEntries("|testing")] },
  },
  {
    files: ["**/*.jsx"],
    languageOptions: { parserOptions: { ecmaFeatures: { jsx: true } } },
  },
  {
    // Every source but tests, configs, and what is generated or vendored.
    files: ["**/*.{ts,tsx,js,jsx,mjs,cjs}"],
    ignores: [
      "e2e/**",
      "*.config.*",
      "src/generated/**",
      "src/components/ui/**",
      "src/**/*.{test,spec,stories}.{ts,tsx,js,jsx,mjs,cjs}",
      "src/**/testing.{ts,tsx,js,jsx,mjs,cjs}",
    ],
    rules: {
      "max-lines": [
        "error",
        { max: 600, skipBlankLines: true, skipComments: true },
      ],
    },
  },
  ...Object.entries(grandfathered).map(([file, max]) => ({
    files: [file],
    rules: {
      "max-lines": ["error", { max, skipBlankLines: true, skipComments: true }],
    },
  })),
  {
    files: ["*.config.ts", "e2e/**/*.ts"],
    languageOptions: { globals: globals.node },
  },
]);
