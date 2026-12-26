# Security Policy

## Supported Versions

Security fixes target the current stable release line. Fixes for older release lines are evaluated case by case based on severity, affected users, and compatibility risk. The latest stable version is published on the [GitHub Releases](https://github.com/Ahoo-Wang/Wow/releases) page.

This policy covers the TypeScript npm packages built from [`typescript/`](typescript/) as well. They share Wow's version number and release together with it, so the same release lines apply.

## Reporting a Vulnerability

Do not report a suspected vulnerability in a public issue, discussion, or pull request.

Report it privately in either of these ways:

- **GitHub private vulnerability reporting** (preferred): open the repository's [Security tab](https://github.com/Ahoo-Wang/Wow/security) and choose **Report a vulnerability**. The report stays private between you and the maintainers, and the fix can be coordinated in a private advisory.
- **Email**: write to the maintainers at [ahoowang@qq.com](mailto:ahoowang@qq.com).

Either way, include:

- the affected Wow version and module;
- for an npm package: the package name and version, and the runtime (Node.js version, or browser name and version);
- the vulnerability type and expected impact;
- reproduction steps or a minimal proof of concept;
- any known mitigations;
- whether the report may be credited publicly.

Remove production credentials, tokens, private customer data, and unrelated sensitive information from the report.

The maintainers will assess the report, coordinate a fix and release when needed, and agree on disclosure timing with the reporter. Please allow time for users to upgrade before publishing technical details that would make exploitation easier.

## Scope

Reports about Wow source code and official release artifacts are in scope. The official release artifacts include:

- the published Maven modules (`me.ahoo.wow:*`);
- the published npm packages:
  - [`@ahoo-wang/wow-client`](https://www.npmjs.com/package/@ahoo-wang/wow-client)
  - [`@ahoo-wang/wow-react`](https://www.npmjs.com/package/@ahoo-wang/wow-react)
  - [`@ahoo-wang/wow-generator`](https://www.npmjs.com/package/@ahoo-wang/wow-generator)
  - [`@ahoo-wang/wow-view-engine`](https://www.npmjs.com/package/@ahoo-wang/wow-view-engine)
  - [`@ahoo-wang/wow-view-store`](https://www.npmjs.com/package/@ahoo-wang/wow-view-store)
  - [`@ahoo-wang/wow-ai-tools`](https://www.npmjs.com/package/@ahoo-wang/wow-ai-tools)
- the official container images (`wow-ops-server`, `wow-view-store-server`, `wow-analytics-catalog-server`, and `wow-migrate-data`);
- the official `wow-service` Helm chart (`deploy/helm/wow-service`).

Vulnerabilities in third-party dependencies should also be reported to the affected upstream project; include the dependency and affected Wow usage when Wow requires a mitigation.
