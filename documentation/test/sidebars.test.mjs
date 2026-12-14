import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
import {test} from 'node:test'

const configsDir = new URL('../docs/.vitepress/configs/', import.meta.url)

async function loadConfig(file) {
    const source = readFileSync(new URL(file, configsDir), 'utf8')
        .replace(/^import\s+(?:type\s+)?\{[^}]*\}\s+from\s+['"]vitepress\/types\/default-theme['"];?\s*$/gm, '')
        .replace(/:\s*DefaultTheme\.[A-Za-z0-9_.]+(?:\[\])?(?=\s*=)/g, '')
    return import(`data:text/javascript;base64,${Buffer.from(source).toString('base64')}`)
}

function flattenLinks(items, base = '', out = []) {
    for (const item of items) {
        const nextBase = item.base ?? base
        if (item.items) {
            flattenLinks(item.items, nextBase, out)
        } else if (item.link !== undefined) {
            const raw = item.link.startsWith('/') || /^https?:\/\//.test(item.link)
                ? item.link
                : `${nextBase}${item.link}`
            out.push(raw)
        }
    }
    return out
}

const stripZh = (path) => path.replace(/^\/zh(?=\/|$)/, '')

test('English and Chinese sidebars declare the same prefixes and resolved links', async () => {
    const {sidebarEn} = await loadConfig('sidebar.en.ts')
    const {sidebarZh} = await loadConfig('sidebar.zh.ts')

    const enByPrefix = Object.fromEntries(
        Object.entries(sidebarEn).map(([prefix, items]) => [prefix, flattenLinks(items)]),
    )
    const zhByPrefix = Object.fromEntries(
        Object.entries(sidebarZh).map(([prefix, items]) => [stripZh(prefix), flattenLinks(items).map(stripZh)]),
    )

    assert.deepEqual(Object.keys(zhByPrefix).sort(), Object.keys(enByPrefix).sort())
    for (const [prefix, enLinks] of Object.entries(enByPrefix)) {
        assert.deepEqual(
            zhByPrefix[prefix],
            enLinks,
            `Sidebar links for ${prefix} differ between sidebar.en.ts and sidebar.zh.ts`,
        )
    }
})

test('English and Chinese navbars declare the same resolved links', async () => {
    const {navbarEn} = await loadConfig('navbar.en.ts')
    const {navbarZh} = await loadConfig('navbar.zh.ts')

    assert.deepEqual(
        flattenLinks(navbarZh).map(stripZh),
        flattenLinks(navbarEn),
        'Navbar links differ between navbar.en.ts and navbar.zh.ts',
    )
})
