import { Link } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import { Languages, List, Moon, Sun } from 'lucide-react'
import { GITHUB_URL, GithubIcon } from './GithubIcon'

export const QQ_GROUP_URL = 'https://qm.qq.com/q/H2trW6JWM4'

type LanguageSwitchProps =
  | {
      kind: 'button'
      onClick: () => void
      ariaLabel: string
    }
  | {
      kind: 'link'
      to: string
      ariaLabel: string
    }

interface SiteHeaderProps {
  section?: 'home' | 'docs'
  containerClassName?: string
  languageSwitch: LanguageSwitchProps
  onToggleTheme: () => void
  onOpenDocsMenu?: () => void
}

const navItemClass =
  'inline-flex items-center gap-1.5 rounded-md px-2 py-1.5 text-sm text-neutral-600 transition-colors hover:bg-neutral-100 hover:text-neutral-950 sm:px-2.5 dark:text-neutral-400 dark:hover:bg-neutral-900 dark:hover:text-white'

export function SiteHeader({
  section = 'home',
  containerClassName = 'max-w-5xl px-4 sm:px-6',
  languageSwitch,
  onToggleTheme,
  onOpenDocsMenu,
}: SiteHeaderProps) {
  const { t } = useTranslation()
  const isDocs = section === 'docs'

  return (
    <header className="sticky top-0 z-40 border-b border-neutral-200/80 bg-white/75 backdrop-blur-xl transition-colors duration-300 dark:border-neutral-800/80 dark:bg-black/75">
      <div className={`mx-auto flex h-14 items-center justify-between gap-4 ${containerClassName}`}>
        <div className="flex items-center gap-3">
          <Link
            to="/"
            className="flex items-center gap-2.5 text-sm font-semibold tracking-tight text-neutral-900 transition-colors dark:text-white"
          >
            <img src="/logo.png" alt="Xiaomi Album Syncer" className="h-6 w-6 object-contain" />
            <span className="hidden font-mono sm:inline">Xiaomi Album Syncer</span>
          </Link>
          {isDocs && (
            <>
              <div className="hidden h-4 w-px bg-neutral-200 transition-colors duration-300 md:block dark:bg-neutral-800" />
              <span className="hidden text-sm text-neutral-500 transition-colors duration-300 md:block dark:text-neutral-400">
                {t('docs.title')}
              </span>
            </>
          )}
        </div>

        <nav aria-label="Main navigation" className="flex items-center gap-1 sm:gap-1.5">
          {!isDocs && (
            <Link to="/docs" className={navItemClass}>
              {t('nav.docs')}
            </Link>
          )}

          <a
            href={QQ_GROUP_URL}
            target="_blank"
            rel="noreferrer"
            className={navItemClass}
          >
            {t('nav.qqGroup')}
          </a>

          <a
            href={GITHUB_URL}
            target="_blank"
            rel="noreferrer"
            aria-label="GitHub"
            className={navItemClass}
          >
            <GithubIcon className="h-4 w-4" />
            <span className="hidden sm:inline">GitHub</span>
          </a>

          {languageSwitch.kind === 'link' ? (
            <Link
              to={languageSwitch.to}
              aria-label={languageSwitch.ariaLabel}
              className={`${navItemClass} font-mono text-[13px]`}
            >
              <Languages className="h-4 w-4" />
              <span>{t('nav.language')}</span>
            </Link>
          ) : (
            <button
              type="button"
              onClick={languageSwitch.onClick}
              aria-label={languageSwitch.ariaLabel}
              className={`${navItemClass} font-mono text-[13px]`}
            >
              <Languages className="h-4 w-4" />
              <span>{t('nav.language')}</span>
            </button>
          )}

          <button
            type="button"
            onClick={onToggleTheme}
            aria-label={t('nav.theme')}
            className="rounded-md p-2 text-neutral-600 transition-colors hover:bg-neutral-100 hover:text-neutral-950 dark:text-neutral-400 dark:hover:bg-neutral-900 dark:hover:text-white"
          >
            <Sun className="hidden h-4 w-4 dark:block" />
            <Moon className="h-4 w-4 dark:hidden" />
          </button>

          {onOpenDocsMenu && (
            <button
              type="button"
              onClick={onOpenDocsMenu}
              className={`${navItemClass} lg:hidden`}
            >
              <List className="h-4 w-4" />
              <span>{t('docs.menu')}</span>
            </button>
          )}
        </nav>
      </div>
    </header>
  )
}
