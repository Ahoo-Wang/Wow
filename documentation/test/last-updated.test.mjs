import assert from 'node:assert/strict'
import {execFileSync} from 'node:child_process'
import {readFileSync} from 'node:fs'
import {dirname, basename} from 'node:path'
import {test} from 'node:test'
import {fileURLToPath} from 'node:url'

// VitePress only collects per-page git timestamps when top-level `lastUpdated: true`
// is set (locale `themeConfig.lastUpdated` sets labels only) and git history is present.
const pages = [
    {html: 'start/quickstart.html', source: 'en/start/quickstart.md', label: 'Last updated:'},
    {html: 'zh/start/quickstart.html', source: 'zh/start/quickstart.md', label: '上次更新:'},
]

const docs = new URL('../docs/', import.meta.url)
const dist = (path) => new URL(`../docs/.vitepress/dist/${path}`, import.meta.url)
const LAST_UPDATED = /<p class="VPLastUpdated"[^>]*>([^<]+)<time datetime="([^"]+)"/

const gitTimestamp = (source) => {
    const file = fileURLToPath(new URL(source, docs))
    const raw = execFileSync('git', ['log', '-1', '--pretty=%ai', basename(file)], {
        cwd: dirname(file),
        encoding: 'utf8',
    }).trim()
    return new Date(raw).toISOString()
}

test('built documentation pages render localized last-updated timestamps from git', () => {
    for (const page of pages) {
        const html = readFileSync(dist(page.html), 'utf8')
        const match = LAST_UPDATED.exec(html)
        assert.ok(match, `${page.html} does not render VPLastUpdated`)
        assert.equal(match[1].trim(), page.label, `${page.html} has unexpected last-updated label`)
        assert.equal(match[2], gitTimestamp(page.source), `${page.html} datetime does not match git history`)
    }
})

test('built sitemap includes lastmod timestamps for documentation pages', () => {
    const sitemap = readFileSync(dist('sitemap.xml'), 'utf8')
    for (const page of pages) {
        const expected = `<loc>https://wow.ahoo.me/${page.html}</loc><lastmod>${gitTimestamp(page.source)}</lastmod>`
        assert.ok(sitemap.includes(expected), `sitemap.xml is missing expected lastmod for ${page.html}`)
    }
})

test('documentation deploy workflow checks out full git history for VitePress lastUpdated', () => {
    const workflow = readFileSync(new URL('../../.github/workflows/documentation-deploy.yml', import.meta.url), 'utf8')
    const siteJob = workflow.match(/^  site:\n([\s\S]*?)(?=^  \S)/m)
    assert.ok(siteJob, 'site job not found in documentation-deploy.yml')
    const checkout = siteJob[1].match(/uses: actions\/checkout@[^\n]+\n\s+with:\n([\s\S]*?)(?=\n\s+- name:)/)
    assert.ok(checkout, 'actions/checkout step not found in site job')
    assert.match(checkout[1], /\bfetch-depth:\s*0\b/, 'site job must set fetch-depth: 0 for accurate lastUpdated')
})
