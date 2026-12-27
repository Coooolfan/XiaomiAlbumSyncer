import { Link } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import Dither from '@/components/Dither'
import { GITHUB_URL, GithubIcon } from '@/components/GithubIcon'
import { SiteHeader } from '@/components/SiteHeader'
import { useTheme } from '@/hooks/useTheme'
import { setLocale, type AppLocale } from '@/i18n'

const DOCKER_URL = 'https://hub.docker.com/r/coolfan1024/xiaomi-album-syncer'

function formatPullCount(count: number | null): string | null {
  if (count === null || count < 0) return null
  if (count >= 1_000_000) return `${(count / 1_000_000).toFixed(1).replace(/\.0$/, '')}M`
  if (count >= 1_000) return `${(count / 1_000).toFixed(1).replace(/\.0$/, '')}k`
  return String(count)
}

const DOCKER_PULL_COUNT_LABEL = formatPullCount(__DOCKER_PULL_COUNT__)
const DOCKER_PULL_COUNT_TITLE =
  __DOCKER_PULL_COUNT__ !== null ? `${__DOCKER_PULL_COUNT__.toLocaleString('en-US')} pulls` : undefined

export default function HomePage() {
  const { t, i18n } = useTranslation()
  const { theme, toggle } = useTheme()
  const dark = theme === 'dark'
  const nextLocale: AppLocale = i18n.language === 'zh-CN' ? 'en-US' : 'zh-CN'

  return (
    <div className="relative flex min-h-screen flex-col justify-between">
      {/* 背景：ReactBits Dither */}
      <div className="fixed inset-0 -z-10">
        <Dither
          waveSpeed={0.03}
          waveFrequency={1.5}
          waveColor={dark ? [0.42, 0.42, 0.42] : [0.5137254901960784, 0.5137254901960784, 0.5137254901960784]}
          backgroundColor={dark ? [0, 0, 0] : [1, 1, 1]}
          colorNum={3}
          enableMouseInteraction={false}
          mouseRadius={0}
        />
      </div>
      <div className="fixed inset-0 -z-10 bg-white/55 dark:bg-black/68" />
      <div className="pointer-events-none fixed inset-0 -z-10 bg-[radial-gradient(ellipse_70%_50%_at_50%_50%,rgba(255,255,255,0.72)_0%,transparent_100%)] dark:bg-[radial-gradient(ellipse_70%_50%_at_50%_50%,rgba(0,0,0,0.82)_0%,transparent_100%)]" />

      <SiteHeader
        section="home"
        containerClassName="max-w-5xl px-4 sm:px-6"
        languageSwitch={{
          kind: 'button',
          onClick: () => setLocale(nextLocale),
          ariaLabel: t('nav.language'),
        }}
        onToggleTheme={toggle}
      />

      {/* Hero */}
      <main className="mx-auto flex w-full max-w-5xl flex-1 flex-col items-center justify-center px-6 py-10 text-center">
        <p className="mb-6 rounded-full border border-black/20 bg-white/60 px-4 py-1 font-mono text-xs tracking-widest text-slate-700 backdrop-blur-sm dark:border-white/25 dark:bg-black/50 dark:text-slate-200">
          {t('hero.badge')}
        </p>
        <h1 className="font-mono text-3xl leading-tight font-bold tracking-tight text-balance text-slate-900 sm:text-5xl lg:text-6xl dark:text-white">
          Xiaomi Album Syncer
        </h1>
        <p className="mt-6 max-w-xl text-balance text-base leading-relaxed text-slate-700 sm:text-lg dark:text-slate-200">
          {t('hero.subtitle')}
        </p>
        <div className="mt-10 flex flex-wrap items-center justify-center gap-4">
          <Link
            to="/docs"
            className="rounded-md bg-slate-900 px-6 py-3 font-mono text-sm font-semibold text-white transition-colors hover:bg-slate-700 dark:bg-white dark:text-black dark:hover:bg-slate-200"
          >
            {t('nav.docs')}
          </Link>
          <a
            href={GITHUB_URL}
            target="_blank"
            rel="noreferrer"
            className="rounded-md border border-black/20 bg-white/80 px-6 py-3 font-mono text-sm text-slate-900 backdrop-blur-md transition-colors hover:bg-white hover:border-black/35 dark:border-white/20 dark:bg-black/60 dark:text-white dark:hover:bg-black/85 dark:hover:border-white/35"
          >
            GitHub
          </a>
        </div>
      </main>

      <footer className="border-t border-neutral-200/80 bg-white/75 backdrop-blur-xl transition-colors duration-300 dark:border-neutral-800/80 dark:bg-black/75">
        <div className="mx-auto flex h-11 max-w-5xl items-center justify-between gap-4 px-4 sm:px-6 text-xs text-neutral-500 dark:text-neutral-400">
          <p className="font-mono text-xs">{t('footer.license')}</p>
          <div className="flex shrink-0 items-center gap-4 sm:gap-5 text-xs">
            <a
              href={DOCKER_URL}
              target="_blank"
              rel="noreferrer"
              title={DOCKER_PULL_COUNT_TITLE}
              className="inline-flex items-center gap-1.5 text-neutral-600 transition-colors hover:text-neutral-950 dark:text-neutral-400 dark:hover:text-white"
            >
              <span>Docker Hub</span>
              {DOCKER_PULL_COUNT_LABEL && (
                <span className="rounded bg-neutral-900/6 px-1.5 py-0.5 font-mono text-[11px] leading-none text-neutral-600 dark:bg-white/10 dark:text-neutral-300">
                  {DOCKER_PULL_COUNT_LABEL} pulls
                </span>
              )}
            </a>
            <span className="text-neutral-300 dark:text-neutral-700">·</span>
            <a
              href={GITHUB_URL}
              target="_blank"
              rel="noreferrer"
              className="text-neutral-600 transition-colors hover:text-neutral-950 dark:text-neutral-400 dark:hover:text-white"
              aria-label="GitHub"
            >
              <GithubIcon className="h-3.5 w-3.5" />
            </a>
          </div>
        </div>
      </footer>
    </div>
  )
}
