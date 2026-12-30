import type TrimApp from '@trimjs/web-app'
import type { AppAuthMethod, AppAuthParams, AppAuthResult } from '@trimjs/web-app'
import { BASE_URL } from '@/ApiInstance'
import type { AppLocale } from '@/i18n'

const FNOS_APP_NAME = 'com.coooolfan.xas'
const AUTH_CALLBACK_MESSAGE_TYPE = 'xas:fnos-auth-callback'
const AUTH_CALLBACK_TIMEOUT_MS = 5 * 60 * 1000
const READY_TIMEOUT_MS = 3000

export type FnosTheme = 'light' | 'dark'

export interface FnosBridgeCallbacks {
  onThemeChange?: (theme: FnosTheme) => void
  onLanguageChange?: (locale: AppLocale) => void
}

export interface FnosPickFolderResult {
  status: 'success' | 'cancel' | 'error'
  paths: string[]
  error?: string
}

export interface FnosAuthorizeFolderResult {
  status: 'success' | 'cancel' | 'error'
  error?: string
}

let sdkInstance: TrimApp | null = null
let sdkInitPromise: Promise<TrimApp | null> | null = null
let fnosActive = false
let listenersAttached = false

function normalizeHostLocale(language?: string | null): AppLocale | null {
  if (!language) return null
  const normalized = language.trim().toLowerCase()
  if (!normalized) return null
  return normalized.startsWith('zh') ? 'zh-CN' : 'en-US'
}

function normalizeHostTheme(theme?: string | null): FnosTheme | null {
  if (theme === 'dark' || theme === 'light') return theme
  return null
}

function createAuthState(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return `${Date.now()}-${Math.random().toString(36).slice(2)}`
}

async function ensureSdk(): Promise<TrimApp | null> {
  if (!fnosActive || typeof window === 'undefined') return null
  if (sdkInstance) return sdkInstance
  if (sdkInitPromise) return sdkInitPromise

  sdkInitPromise = (async () => {
    try {
      const { TrimApp: TrimAppCtor } = await import('@trimjs/web-app')
      const instance = new TrimAppCtor({ appName: FNOS_APP_NAME })
      await Promise.race([
        instance.ready().catch(() => {}),
        new Promise<void>((resolve) => window.setTimeout(resolve, READY_TIMEOUT_MS)),
      ])
      sdkInstance = instance
      return instance
    } catch (error) {
      console.warn('Failed to initialize fnOS JS SDK:', error)
      return null
    } finally {
      sdkInitPromise = null
    }
  })()

  return sdkInitPromise
}

export async function initFnosBridge(callbacks: FnosBridgeCallbacks = {}): Promise<void> {
  fnosActive = true
  const sdk = await ensureSdk()
  if (!sdk) return

  try {
    const config = await sdk.getPlatformConfig()
    const hostTheme = normalizeHostTheme(config?.theme)
    if (hostTheme) {
      callbacks.onThemeChange?.(hostTheme)
    }
    const hostLocale = normalizeHostLocale(config?.language)
    if (hostLocale) {
      callbacks.onLanguageChange?.(hostLocale)
    }
  } catch (error) {
    console.warn('Failed to read fnOS platform config:', error)
  }

  if (sdk.isWeb === true && sdk.isStandaloneWeb === false && !listenersAttached) {
    listenersAttached = true
    try {
      await sdk.$on('os/theme', (theme: string) => {
        const nextTheme = normalizeHostTheme(theme)
        if (nextTheme) callbacks.onThemeChange?.(nextTheme)
      })
    } catch (error) {
      console.warn('Failed to subscribe to fnOS os/theme:', error)
    }
    try {
      await sdk.$on('os/language', (language: string) => {
        const nextLocale = normalizeHostLocale(language)
        if (nextLocale) callbacks.onLanguageChange?.(nextLocale)
      })
    } catch (error) {
      console.warn('Failed to subscribe to fnOS os/language:', error)
    }
  }
}

export function syncFnosWindowTitle(title: string): void {
  if (!fnosActive || !title) return
  void ensureSdk().then((sdk) => {
    if (!sdk) return
    void sdk.setTitle(title).catch(() => {})
  })
}

export function handleFnosExternalLink(event: MouseEvent, url: string): void {
  if (!fnosActive) return
  event.preventDefault()
  void ensureSdk().then(async (sdk) => {
    if (sdk) {
      try {
        await sdk.openURL(url, '_blank')
        return
      } catch (error) {
        console.warn('fnOS openURL failed, falling back to window.open:', error)
      }
    }
    window.open(url, '_blank', 'noopener,noreferrer')
  })
}

export async function openFnosFileManager(dirPath: string): Promise<boolean> {
  if (!fnosActive || !dirPath) return false
  const sdk = await ensureSdk()
  if (!sdk) return false
  try {
    await sdk.openFileManager(dirPath)
    return true
  } catch (error) {
    console.warn('Failed to open fnOS file manager:', error)
    return false
  }
}

export async function openFnosAppSetting(): Promise<boolean> {
  if (!fnosActive) return false
  const sdk = await ensureSdk()
  if (!sdk) return false
  try {
    await sdk.openAppSetting()
    return true
  } catch (error) {
    console.warn('Failed to open fnOS app setting:', error)
    return false
  }
}

async function runStandaloneAppAuth<TMethod extends AppAuthMethod>(
  sdk: TrimApp,
  method: TMethod,
  params: Omit<AppAuthParams<TMethod>, 'appName' | 'redirectUri' | 'state'>,
): Promise<AppAuthResult | null> {
  const state = createAuthState()
  const redirectUri = `${BASE_URL}/fnos-auth-callback.html`

  return new Promise<AppAuthResult | null>((resolve) => {
    let settled = false
    const timer = window.setTimeout(() => {
      cleanup()
      resolve(null)
    }, AUTH_CALLBACK_TIMEOUT_MS)

    const onMessage = (event: MessageEvent) => {
      if (event.origin !== window.location.origin) return
      const payload = event.data as { type?: string; href?: string } | null
      if (
        !payload ||
        payload.type !== AUTH_CALLBACK_MESSAGE_TYPE ||
        typeof payload.href !== 'string'
      ) {
        return
      }
      const parsed = sdk.parseAppAuthCallback(payload.href)
      if (parsed.state && parsed.state !== state) return
      cleanup()
      resolve(parsed)
    }

    const cleanup = () => {
      if (settled) return
      settled = true
      window.clearTimeout(timer)
      window.removeEventListener('message', onMessage)
    }

    window.addEventListener('message', onMessage)

    const fullParams = {
      ...params,
      appName: FNOS_APP_NAME,
      redirectUri,
      state,
    } as AppAuthParams<TMethod>

    void sdk
      .openAppAuth(method, fullParams, {
        target: '_blank',
        features: 'width=750,height=630',
      })
      .catch((error) => {
        console.warn(`fnOS openAppAuth(${method}) failed:`, error)
        cleanup()
        resolve({ status: 'error' })
      })
  })
}

async function runFolderAuth<TMethod extends AppAuthMethod, TData>(
  method: TMethod,
  standaloneParams: Omit<AppAuthParams<TMethod>, 'appName' | 'redirectUri' | 'state'>,
  hostCall: (
    sdk: TrimApp,
  ) => Promise<{ code?: number; msg?: string; data?: unknown } | null | undefined>,
  extractStandalone: (result: AppAuthResult) => TData | null,
  extractHost: (data: unknown) => TData | null,
): Promise<
  { status: 'success'; data: TData } | { status: 'cancel' } | { status: 'error'; error?: string }
> {
  const sdk = await ensureSdk()
  if (!sdk) {
    return { status: 'error', error: 'SDK unavailable' }
  }

  try {
    if (sdk.isStandaloneWeb) {
      const result = await runStandaloneAppAuth(sdk, method, standaloneParams)
      if (!result || result.status === 'cancel') return { status: 'cancel' }
      if (result.status === 'error') return { status: 'error', error: result.error }
      const data = extractStandalone(result)
      return data !== null ? { status: 'success', data } : { status: 'cancel' }
    }

    const resp = await hostCall(sdk)
    if (!resp) return { status: 'cancel' }
    if (resp.code !== 0) return { status: 'error', error: resp.msg }
    const data = extractHost(resp.data)
    return data !== null ? { status: 'success', data } : { status: 'cancel' }
  } catch (error) {
    return {
      status: 'error',
      error: error instanceof Error ? error.message : String(error),
    }
  }
}

export async function pickFnosSharedFolder(): Promise<FnosPickFolderResult> {
  const sidebarGroup: Array<'myFiles' | 'otherShare' | 'favorites'> = [
    'myFiles',
    'otherShare',
    'favorites',
  ]

  const res = await runFolderAuth(
    'pickSharedFile',
    { sidebarGroup },
    (sdk) => sdk.pickSharedFile({ sidebarGroup }),
    (result) => {
      const paths = (result.path ?? []).filter(
        (p): p is string => typeof p === 'string' && p.length > 0,
      )
      return paths.length > 0 ? paths : null
    },
    (data) => {
      const paths = Array.isArray(data)
        ? data.filter((p): p is string => typeof p === 'string' && p.length > 0)
        : []
      return paths.length > 0 ? paths : null
    },
  )

  return res.status === 'success' ? { status: 'success', paths: res.data } : { ...res, paths: [] }
}

export async function authorizeFnosSharedFolder(
  targetPath: string,
): Promise<FnosAuthorizeFolderResult> {
  const res = await runFolderAuth(
    'authorizeSharedFile',
    { path: targetPath },
    (sdk) => sdk.authorizeSharedFile(targetPath),
    () => true,
    (data) => ((Array.isArray(data) ? data.length > 0 : Boolean(data)) ? true : null),
  )

  return res.status === 'success' ? { status: 'success' } : res
}

export function normalizePosixPath(path: string): string {
  const trimmed = path.trim()
  if (!trimmed) return ''
  const withoutTrailing = trimmed.replace(/\/+$/, '')
  return withoutTrailing || '/'
}

export function isPathWithinAuthorizedFolders(
  targetPath: string,
  authorizedFolders: ReadonlyArray<string>,
): boolean {
  const normalizedTarget = normalizePosixPath(targetPath)
  if (!normalizedTarget.startsWith('/')) return false
  return authorizedFolders.some((folder) => {
    const normalizedFolder = normalizePosixPath(folder)
    if (!normalizedFolder) return false
    if (normalizedFolder === '/') return true
    return (
      normalizedTarget === normalizedFolder || normalizedTarget.startsWith(`${normalizedFolder}/`)
    )
  })
}

export function extractParentDirectory(filePath: string): string {
  const normalized = normalizePosixPath(filePath)
  if (!normalized || normalized === '/') return '/'
  const lastSlash = normalized.lastIndexOf('/')
  if (lastSlash <= 0) return '/'
  return normalized.slice(0, lastSlash)
}
