import {DefaultTheme} from "vitepress/types/default-theme";

export const navbarEn: DefaultTheme.NavItem[] = [
    {
        text: 'Start',
        activeMatch: '/start/',
        items: [
            {text: 'Start Here', link: '/start/'},
            {text: 'Why Wow', link: '/start/why-wow'},
            {text: 'Quickstart', link: '/start/quickstart'},
            {text: 'Tutorial: Two Contexts', link: '/start/tutorial'},
            {text: 'Add Wow to an Existing Service', link: '/start/existing-project'},
            {text: 'Performance Benchmarks', link: '/guide/performance'},
        ],
    },
    {text: 'Concepts', link: '/concepts/', activeMatch: '/concepts/'},
    {
        text: 'Guide',
        activeMatch: '/guide/',
        items: [
            {text: 'Developer Guide', link: '/guide/'},
            {text: 'Aggregates', link: '/guide/aggregates'},
            {text: 'Sagas', link: '/guide/sagas'},
            {text: 'Queries', link: '/guide/queries'},
            {text: 'Ownership and Access', link: '/guide/ownership'},
            {text: 'Manifest and Compatibility', link: '/guide/manifest'},
            {text: 'Testing', link: '/guide/testing'},
        ],
    },
    {
        text: 'TypeScript',
        activeMatch: '/(typescript|reference/typescript)/',
        items: [
            {text: 'Overview', link: '/typescript/'},
            {text: 'Generate a Client', link: '/typescript/generate'},
            {text: 'Send Commands', link: '/typescript/commands'},
            {text: 'Read and Query', link: '/typescript/queries'},
            {text: 'React Hooks', link: '/typescript/react'},
            {text: 'View Engine', link: '/typescript/view-engine/'},
            {text: 'AI Tools', link: '/typescript/ai-tools'},
            {text: 'Storybook', link: '/storybook/', target: '_blank'},
        ],
    },
    {
        text: 'Data & AI',
        activeMatch: '/data/',
        items: [
            {text: 'Data Overview', link: '/data/'},
            {text: 'Analysis Querying', link: '/data/querying'},
            {text: 'Datasets & Analytics Catalog', link: '/data/datasets'},
            {text: 'Wow Insights', link: '/data/insights'},
            {text: 'Interactive Workbench', link: '/data/workbench'},
            {text: 'AI Tools (wow-ai-tools)', link: '/typescript/ai-tools'},
            {text: 'Ask with an Agent', link: '/data/agents'},
            {text: 'Agent Skills', link: '/start/skills'},
        ],
    },
    {
        text: 'Operate',
        activeMatch: '/(operate|migrate)/',
        items: [
            {text: 'Running Wow', link: '/operate/'},
            {text: 'Deployment Model', link: '/operate/topology'},
            {text: 'Choose the Stores', link: '/operate/choosing-storage'},
            {text: 'Secure a Deployment', link: '/operate/security'},
            {text: 'Kubernetes', link: '/operate/kubernetes'},
            {text: 'The Ops Service and Console', link: '/operate/ops-console'},
            {text: 'Upgrade a Deployment', link: '/operate/upgrades'},
            {text: 'Migrate from 9.x', link: '/migrate/'},
        ],
    },
    {
        text: 'Reference',
        activeMatch: '/(reference/(?!typescript/)|contribute/)',
        items: [
            {
                text: 'Specs & Contracts',
                items: [
                    {text: 'Glossary', link: '/reference/glossary'},
                    {text: 'HTTP API', link: '/reference/http'},
                    {text: 'Query Language', link: '/reference/query-language'},
                    {text: 'Configuration Keys', link: '/reference/configuration'},
                    {text: 'Module Configuration Keys', link: '/reference/module-configuration'},
                    {text: 'Error Codes', link: '/reference/error-codes'},
                    {text: 'Annotations', link: '/reference/annotations'},
                    {text: 'Manifest Format', link: '/reference/manifest'},
                    {text: 'Modules and Artifacts', link: '/reference/modules'},
                    {text: 'Metrics, Spans and Health', link: '/reference/observability'},
                ],
            },
            {
                text: 'APIs & Project',
                items: [
                    {text: 'TypeScript API', link: '/reference/typescript/'},
                    {text: 'Kotlin API', link: '/dokka/index.html', target: '_blank'},
                    {text: 'Contribute', link: '/contribute/'},
                    {text: 'Changelog', link: 'https://github.com/Ahoo-Wang/Wow/releases'},
                ],
            },
        ],
    },
]
