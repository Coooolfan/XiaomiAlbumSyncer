import { fileURLToPath, URL } from 'node:url'
import fs from 'node:fs'
import path from 'node:path'

import { defineConfig } from 'vite'
import type { Plugin } from 'vite'
import react from '@vitejs/plugin-react'
import mdx from '@mdx-js/rollup'
import tailwindcss from '@tailwindcss/vite'
import remarkGfm from 'remark-gfm'
import rehypeSlug from 'rehype-slug'
import rehypeShiki from '@shikijs/rehype'

const SITE_URL = process.env.VITE_SITE_URL ?? 'http://localhost:5173'
const DOCS_DIR = path.resolve(import.meta.dirname, 'src/docs')
const LOCALES = ['zh-CN', 'en-US'] as const
const DOCKER_HUB_REPO = 'coolfan1024/xiaomi-album-syncer'
const DOCKER_PULL_COUNT_CACHE = path.resolve(import.meta.dirname, 'node_modules/.tmp/docker-pull-count.json')
const DOCKER_PULL_COUNT_TTL_MS = 60_000

function collectDocCodeLangs(): string[] {
  const langs = new Set<string>(['bash', 'json', 'yaml'])
  for (const locale of LOCALES) {
    const localeDir = path.join(DOCS_DIR, locale)
    if (!fs.existsSync(localeDir)) continue
    for (const file of fs.readdirSync(localeDir)) {
      if (!file.endsWith('.mdx')) continue
      const content = fs.readFileSync(path.join(localeDir, file), 'utf8')
      for (const match of content.matchAll(/```([a-zA-Z0-9_-]+)/g)) {
        const lang = match[1].toLowerCase()
        if (lang && lang !== 'text' && lang !== 'plaintext') {
          langs.add(lang)
        }
      }
    }
  }
  return [...langs]
}

function createMdxPlugin(): Plugin {
  const plugin = mdx({
    remarkPlugins: [remarkGfm],
    rehypePlugins: [
      rehypeSlug,
      [
        rehypeShiki,
        {
          langs: collectDocCodeLangs(),
          themes: {
            light: 'github-light',
            dark: 'github-dark',
          },
          defaultColor: false,
          defaultLanguage: 'text',
          fallbackLanguage: 'text',
        },
      ],
    ],
  }) as Plugin

  plugin.enforce = 'pre'

  if (typeof plugin.transform === 'function') {
    const originalTransform = plugin.transform
    plugin.transform = {
      filter: { id: /\.mdx(?:$|\?)/ },
      handler: originalTransform,
    }
  }

  return plugin
}

async function fetchDockerPullCount(): Promise<number | null> {
  const fromEnv = process.env.VITE_DOCKER_PULL_COUNT
  if (fromEnv !== undefined && /^\d+$/.test(fromEnv)) {
    return Number(fromEnv)
  }

  try {
    const cached = JSON.parse(fs.readFileSync(DOCKER_PULL_COUNT_CACHE, 'utf8')) as {
      pullCount?: unknown
      fetchedAt?: unknown
    }
    if (
      typeof cached.pullCount === 'number' &&
      typeof cached.fetchedAt === 'number' &&
      Date.now() - cached.fetchedAt < DOCKER_PULL_COUNT_TTL_MS
    ) {
      return cached.pullCount
    }
  } catch {
    // ignore cache miss
  }

  try {
    const response = await fetch(`https://hub.docker.com/v2/repositories/${DOCKER_HUB_REPO}/`, {
      signal: AbortSignal.timeout(5000),
    })
    if (!response.ok) return null
    const data = (await response.json()) as { pull_count?: unknown }
    if (typeof data.pull_count !== 'number') return null

    try {
      fs.mkdirSync(path.dirname(DOCKER_PULL_COUNT_CACHE), { recursive: true })
      fs.writeFileSync(
        DOCKER_PULL_COUNT_CACHE,
        JSON.stringify({ pullCount: data.pull_count, fetchedAt: Date.now() }),
      )
    } catch {
      // ignore cache write failure
    }

    return data.pull_count
  } catch {
    return null
  }
}

interface SitemapEntry {
  // canonical locale for this entry (used as x-default)
  defaultLocale: (typeof LOCALES)[number]
  // map of locale -> absolute URL
  alternates: Partial<Record<(typeof LOCALES)[number], string>>
}

function previewDirectoryRedirectPlugin(): Plugin {
  let outDir = path.resolve(import.meta.dirname, 'dist')

  return {
    name: 'preview-directory-redirect',
    configResolved(config) {
      outDir = path.resolve(config.root, config.build.outDir)
    },
    configurePreviewServer(server) {
      server.middlewares.use((req, res, next) => {
        if (!req.url || (req.method !== 'GET' && req.method !== 'HEAD')) {
          next()
          return
        }

        const requestUrl = new URL(req.url, 'http://localhost')
        const pathname = requestUrl.pathname

        if (pathname === '/' || pathname.endsWith('/') || path.extname(pathname)) {
          next()
          return
        }

        const targetIndex = path.join(outDir, pathname.replace(/^\//, ''), 'index.html')

        if (!fs.existsSync(targetIndex)) {
          next()
          return
        }

        res.statusCode = 308
        res.setHeader('Location', `${pathname}/${requestUrl.search}`)
        res.end()
      })
    },
  }
}

function sitemapPlugin(): Plugin {
  return {
    name: 'sitemap',
    generateBundle() {
      const entries: SitemapEntry[] = []

      // Homepage — locale-neutral, x-default points to itself
      entries.push({
        defaultLocale: 'zh-CN',
        alternates: { 'zh-CN': `${SITE_URL}/` },
      })

      const docsLandingEntry = [
        '  <url>',
        `    <loc>${SITE_URL}/docs/</loc>`,
        `    <xhtml:link rel="alternate" hreflang="x-default" href="${SITE_URL}/docs/"/>`,
        '  </url>',
      ].join('\n')

      // Collect slugs per locale
      const slugsByLocale: Partial<Record<(typeof LOCALES)[number], string[]>> = {}
      for (const locale of LOCALES) {
        const localeDir = path.join(DOCS_DIR, locale)
        const slugs: string[] = [''] // '' = docs root
        const files = fs.readdirSync(localeDir).filter((f) => f.endsWith('.mdx'))
        for (const file of files) {
          const content = fs.readFileSync(path.join(localeDir, file), 'utf-8')
          const match = content.match(/slug:\s*['"]([^'"]*)['"]/m)
          if (match === null) continue
          const slug = match[1].replace(/^\/+|\/+$/g, '')
          if (slug) slugs.push(slug)
        }
        slugsByLocale[locale] = slugs
      }

      // Build entries: pair up slugs that exist in both locales
      const zhSlugs = new Set(slugsByLocale['zh-CN'] ?? [])
      const enSlugs = new Set(slugsByLocale['en-US'] ?? [])
      const allSlugs = new Set([...zhSlugs, ...enSlugs])

      const docUrl = (locale: (typeof LOCALES)[number], slug: string) =>
        slug ? `${SITE_URL}/${locale}/docs/${slug}/` : `${SITE_URL}/${locale}/docs/`

      for (const slug of allSlugs) {
        const alternates: SitemapEntry['alternates'] = {}
        if (zhSlugs.has(slug)) alternates['zh-CN'] = docUrl('zh-CN', slug)
        if (enSlugs.has(slug)) alternates['en-US'] = docUrl('en-US', slug)
        entries.push({ defaultLocale: 'zh-CN', alternates })
      }

      // Render XML — each locale URL gets its own <url> entry, all sharing the same alternates
      const renderEntry = (entry: SitemapEntry) => {
        const xDefault = entry.alternates[entry.defaultLocale] ?? Object.values(entry.alternates)[0]!
        const altLinks = (Object.entries(entry.alternates) as [(typeof LOCALES)[number], string][]).map(
          ([locale, url]) => `    <xhtml:link rel="alternate" hreflang="${locale}" href="${url}"/>`,
        )
        altLinks.push(`    <xhtml:link rel="alternate" hreflang="x-default" href="${xDefault}"/>`)

        return Object.values(entry.alternates)
          .map((loc) => ['  <url>', `    <loc>${loc}</loc>`, ...altLinks, '  </url>'].join('\n'))
          .join('\n')
      }

      const sitemap = [
        '<?xml version="1.0" encoding="UTF-8"?>',
        '<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9"',
        '        xmlns:xhtml="http://www.w3.org/1999/xhtml">',
        docsLandingEntry,
        ...entries.map(renderEntry),
        '</urlset>',
      ].join('\n')

      this.emitFile({ type: 'asset', fileName: 'sitemap.xml', source: sitemap })
    },
  }
}

// https://vite.dev/config/
export default defineConfig(async ({ isSsrBuild }) => {
  const dockerPullCount = await fetchDockerPullCount()

  return {
    define: {
      __DOCKER_PULL_COUNT__: JSON.stringify(dockerPullCount),
    },
    build: {
      manifest: true,
      ...(isSsrBuild
        ? {}
        : {
            rolldownOptions: {
              output: {
                codeSplitting: {
                  groups: [
                    {
                      name: 'react',
                      test: /node_modules[\\/](react|react-dom|react-router|react-router-dom|scheduler)[\\/]/,
                      priority: 30,
                    },
                    {
                      name: 'i18n',
                      test: /node_modules[\\/](i18next|react-i18next)[\\/]/,
                      priority: 25,
                    },
                    {
                      name: 'docs-zh',
                      test: /src[\\/]docs[\\/]zh-CN[\\/]/,
                      priority: 20,
                    },
                    {
                      name: 'docs-en',
                      test: /src[\\/]docs[\\/]en-US[\\/]/,
                      priority: 20,
                    },
                    {
                      name: 'vendor',
                      test: /node_modules[\\/]/,
                      priority: 10,
                    },
                  ],
                },
              },
            },
          }),
    },
    plugins: [
      createMdxPlugin(),
      previewDirectoryRedirectPlugin(),
      ...(isSsrBuild ? [] : [sitemapPlugin()]),
      react({
        include: /\.(mdx|js|jsx|ts|tsx)$/,
      }),
      tailwindcss(),
    ],
    resolve: {
      alias: {
        '@': fileURLToPath(new URL('./src', import.meta.url)),
      },
    },
  }
})
