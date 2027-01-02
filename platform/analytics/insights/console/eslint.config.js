import js from "@eslint/js";
import globals from "globals";
import reactHooks from "eslint-plugin-react-hooks";
import reactRefresh from "eslint-plugin-react-refresh";
import tseslint from "typescript-eslint";
import { globalIgnores } from "eslint/config";

const engineEntries = (extra) => ({
  patterns: [
    {
      regex: `^@ahoo-wang/wow-view-engine/(?!(react|ui|ui/embed|ui/workbench|ui/dashboard|react-router${extra}|styles\\.css|embed\\.css|themes\\.css|themes/[a-z]+\\.css|shadcn-bridge\\.css)$)`,
      message: "Import the view engine from its public entries.",
    },
  ],
});

export default tseslint.config([
  globalIgnores(["dist", "coverage"]),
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
    files: ["src/**/*.test.{ts,tsx}", "src/**/testing.{ts,tsx}"],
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
  {
    files: ["*.config.ts"],
    languageOptions: { globals: globals.node },
  },
]);
