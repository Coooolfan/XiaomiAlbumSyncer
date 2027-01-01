import { ref } from 'vue'
import { i18n } from '@/i18n'

export const isUgosHost =
  typeof document !== 'undefined' &&
  document.head.querySelector<HTMLMetaElement>('meta[name="xas-host"]')?.content === 'ugos'
export const ugosError = ref('')

let token: Promise<string> | undefined

async function requestToken(): Promise<string> {
  const [{ default: UGOSCore }, { default: cloudWindow }] = await Promise.all([
    import('@ugreen-nas/core'),
    import('@ugreen-nas/core/cloudWindow'),
  ])
  await UGOSCore.init()
  const info = await cloudWindow.useCapacity('getThirdToken')
  if (typeof info?.third_token !== 'string' || !info.third_token.trim()) throw new Error()
  return info.third_token
}

async function initToken() {
  let timeout: number | undefined
  try {
    return await Promise.race([
      requestToken(),
      new Promise<never>((_, reject) => {
        timeout = window.setTimeout(reject, 15000)
      }),
    ])
  } catch {
    ugosError.value = i18n.global.t('ugos.initFailed')
    throw new Error(ugosError.value)
  } finally {
    window.clearTimeout(timeout)
  }
}

export async function ugosFetch(uri: string, init: RequestInit) {
  const url = new URL(uri, window.location.origin)
  if (!isUgosHost || url.origin !== window.location.origin || !url.pathname.startsWith('/api/')) {
    throw new Error(i18n.global.t('ugos.gatewayFailed'))
  }
  const headers = new Headers(init.headers)
  token ??= initToken()
  headers.set('Ugreen-Ttk', await token)
  const controller =
    !init.signal && url.pathname === '/api/auth/methods' ? new AbortController() : undefined
  const timeout = controller && window.setTimeout(() => controller.abort(), 15000)
  const response = await fetch(url, {
    ...init,
    headers,
    mode: 'same-origin',
    redirect: 'error',
    signal: controller?.signal ?? init.signal,
  }).finally(() => window.clearTimeout(timeout))
  if (response.status === 401 || response.status === 403) {
    ugosError.value = i18n.global.t(response.status === 403 ? 'ugos.adminOnly' : 'ugos.expired')
    throw new Error(ugosError.value)
  }
  return response
}
