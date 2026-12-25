import { useEffect } from 'react'
import { useLocation } from 'react-router-dom'
import { useTranslation } from 'react-i18next'
import { detectLocale } from '../i18n'
import { getPreferredDocsLocale } from '../features/docs/registry'
import { applySeoToDocument, getHomeSeo, getSeoForPath } from './seo'

export function SeoManager() {
  const { pathname } = useLocation()
  const { i18n } = useTranslation()

  useEffect(() => {
    if (window.location.pathname === '/') void i18n.changeLanguage(detectLocale())
  }, [i18n])

  useEffect(() => {
    const seo = pathname === '/'
      ? getHomeSeo(getPreferredDocsLocale(i18n.language))
      : getSeoForPath(pathname)
    applySeoToDocument(seo)
  }, [pathname, i18n.language])

  return null
}
