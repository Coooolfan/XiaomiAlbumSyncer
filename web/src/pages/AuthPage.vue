<script setup lang="ts">
import { onMounted, ref, computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import Card from 'primevue/card'
import Password from 'primevue/password'
import Button from 'primevue/button'
import Divider from 'primevue/divider'
import SelectButton from 'primevue/selectbutton'
import { storeToRefs } from 'pinia'
import { api } from '../ApiInstance'
import { isWebAuthnSupported, authenticateWithPasskey } from '@/utils/passkey'
import { usePreferencesStore } from '@/stores/preferences'
import { usePlatformStore } from '@/stores/platform'
import { formatErrorMessage } from '@/utils/error'
import type { AppLocale } from '@/i18n'
import type { AuthMethodsResponse } from '@/__generated/model/static'

const route = useRoute()
const router = useRouter()
const { t } = useI18n()
const { locale } = storeToRefs(usePreferencesStore())
const platformStore = usePlatformStore()

const languageOptions: Array<{ label: string; value: AppLocale }> = [
  { label: '中文', value: 'zh-CN' },
  { label: 'English', value: 'en-US' },
]

const checkingInit = ref(true)
const authMethods = ref<AuthMethodsResponse>({
  init: true,
  passwordEnabled: true,
  passwordForcedByEnv: false,
  passkeyEnabled: false,
  passkeyAvailable: false,
  oidcAvailable: false,
  oidcDisplayName: 'OIDC',
  platform: 'standalone',
  gatewayAuth: false,
})

const password = ref('')
const confirmPassword = ref('')
const submitting = ref(false)
const errorMsg = ref<string | null>(null)

// Passkey / OIDC 登录状态
const webAuthnSupported = ref(false)
const passkeyLoading = ref(false)
const oidcLoading = ref(false)

const isInit = computed(() => authMethods.value.init)
const showPasskeyButton = computed(
  () => isInit.value && webAuthnSupported.value && authMethods.value.passkeyAvailable,
)
const showOidcButton = computed(() => isInit.value && authMethods.value.oidcAvailable)
const showExternalButtons = computed(() => showPasskeyButton.value || showOidcButton.value)
const showPasswordForm = computed(() => !isInit.value || authMethods.value.passwordEnabled)
const hasAnyAvailableMethod = computed(() => showPasswordForm.value || showExternalButtons.value)

const modeTitle = computed(() => (isInit.value ? t('auth.login') : t('auth.initTitle')))
const submitLabel = computed(() => {
  if (!isInit.value) return t('auth.password.setAndEnter')
  return showExternalButtons.value ? t('auth.password.signIn') : t('auth.login')
})

// 是否处于安全上下文
const isSecureCtx = typeof window !== 'undefined' && window.isSecureContext

const OIDC_ERROR_KEYS = {
  unbound: 'auth.error.oidcUnbound',
  disabled: 'auth.error.oidcDisabled',
  invalid_state: 'auth.error.oidcInvalidState',
  state_expired: 'auth.error.oidcInvalidState',
  provider_error: 'auth.error.oidcProviderError',
} as const

function consumeOidcQueryError() {
  const errCode = typeof route.query.oidcError === 'string' ? route.query.oidcError : null
  const errDetail =
    typeof route.query.oidcErrorDetail === 'string' ? route.query.oidcErrorDetail : null
  if (!errCode) return

  const key =
    errCode in OIDC_ERROR_KEYS
      ? OIDC_ERROR_KEYS[errCode as keyof typeof OIDC_ERROR_KEYS]
      : 'auth.error.oidcFailed'
  const appendDetail = !(errCode in OIDC_ERROR_KEYS) || errCode === 'provider_error'
  errorMsg.value = appendDetail && errDetail ? `${t(key)}: ${errDetail}` : t(key)

  const nextQuery = { ...route.query }
  delete nextQuery.oidcError
  delete nextQuery.oidcErrorDetail
  router.replace({ query: nextQuery })
}

async function checkAuthMethods() {
  checkingInit.value = true
  try {
    const resp = await api.authController.getAuthMethods()
    platformStore.applyPlatformInfo(resp)
    if (resp.gatewayAuth) {
      await router.replace('/dashboard/schedule')
      return
    }
    authMethods.value = { ...resp, oidcDisplayName: resp.oidcDisplayName || 'OIDC' }
    if (resp.init) {
      webAuthnSupported.value = isWebAuthnSupported()
    }
  } catch (e) {
    // 后端未准备好或接口异常时，默认为未初始化，允许用户设置密码
    authMethods.value = { ...authMethods.value, init: false, passwordEnabled: true }
    errorMsg.value = formatErrorMessage(e)
  } finally {
    checkingInit.value = false
  }
}

async function handlePasswordSubmit() {
  errorMsg.value = null

  if (!password.value || (!isInit.value && !confirmPassword.value)) {
    errorMsg.value = t('auth.error.incompletePassword')
    return
  }
  if (!isInit.value && password.value !== confirmPassword.value) {
    errorMsg.value = t('auth.error.passwordMismatch')
    return
  }

  submitting.value = true
  try {
    if (!isInit.value) {
      await api.systemConfigController.initConfig({ body: { password: password.value } })
    }
    await api.tokenController.login({ password: password.value })
    router.replace('/dashboard/schedule')
  } catch (e) {
    console.error('Auth error:', e)
    const msg = formatErrorMessage(e)
    if (msg.includes('Auth failed')) {
      errorMsg.value = t('auth.error.wrongPassword')
    } else if (msg.includes('Password login is disabled')) {
      errorMsg.value = t('auth.error.passwordDisabled')
    } else {
      errorMsg.value = msg
    }
  } finally {
    submitting.value = false
  }
}

async function handlePasskeyLogin() {
  errorMsg.value = null
  passkeyLoading.value = true

  try {
    await authenticateWithPasskey()
    router.replace('/dashboard/schedule')
  } catch (e) {
    console.error('Passkey auth error:', e)
    const msg = formatErrorMessage(e)
    if (msg.includes('The operation either timed out or was not allowed')) {
      errorMsg.value = t('auth.error.passkeyCancelled')
    } else if (msg.includes('No Passkey registered')) {
      errorMsg.value = t('auth.error.noPasskey')
    } else {
      errorMsg.value = msg
    }
  } finally {
    passkeyLoading.value = false
  }
}

async function handleOidcLogin() {
  errorMsg.value = null
  oidcLoading.value = true
  try {
    const resp = await api.oidcController.startLogin()
    window.location.assign(resp.authorizationUrl)
  } catch (e) {
    console.error('OIDC auth start error:', e)
    errorMsg.value = formatErrorMessage(e)
    oidcLoading.value = false
  }
}

onMounted(async () => {
  await checkAuthMethods()
  consumeOidcQueryError()
})
</script>

<template>
  <div class="min-h-screen flex items-center justify-center p-4 relative z-10">
    <transition
      enter-active-class="transition ease-out duration-500"
      enter-from-class="opacity-0 translate-y-4 scale-[0.98]"
      enter-to-class="opacity-100 translate-y-0 scale-100"
    >
      <Card
        v-if="!checkingInit"
        class="w-full max-w-md shadow-xl ring-1 ring-black/5 dark:ring-white/10 rounded-2xl overflow-hidden bg-white/80 dark:bg-slate-900/80 backdrop-blur"
      >
        <template #title>
          <div class="flex items-center justify-between gap-3">
            <div class="min-w-0 text-xl font-semibold tracking-tight">
              {{ modeTitle }}
            </div>
            <SelectButton
              v-model="locale"
              :options="languageOptions"
              optionLabel="label"
              optionValue="value"
              size="small"
              :allowEmpty="false"
              :aria-label="t('appearance.language')"
              class="shrink-0"
            />
          </div>
        </template>

        <template #content>
          <div class="space-y-6">
            <!-- Passkey / OIDC 登录按钮 -->
            <div v-if="showExternalButtons" class="space-y-3">
              <Button
                v-if="showPasskeyButton"
                :label="t('auth.passkey.signIn')"
                icon="pi pi-shield"
                class="w-full !py-3 !text-base !font-semibold"
                :loading="passkeyLoading"
                @click="handlePasskeyLogin"
              />

              <Button
                v-if="showOidcButton"
                :label="t('auth.oidc.signIn', { provider: authMethods.oidcDisplayName })"
                icon="pi pi-id-card"
                :severity="showPasskeyButton ? 'secondary' : undefined"
                class="w-full !py-3 !text-base !font-semibold"
                :loading="oidcLoading"
                @click="handleOidcLogin"
              />

              <Divider v-if="showPasswordForm">
                <span class="text-[13px] text-slate-500 dark:text-slate-400">{{
                  t('auth.passkey.orPassword')
                }}</span>
              </Divider>
            </div>

            <div v-if="!isInit" class="text-sm text-slate-500 dark:text-slate-400">
              {{ t('auth.firstUseHint') }}
            </div>

            <div
              v-if="isInit && authMethods.passwordForcedByEnv"
              class="text-sm text-amber-700 dark:text-amber-300 bg-amber-50 dark:bg-amber-950/35 border border-amber-200 dark:border-amber-900/60 rounded-md p-2"
            >
              {{ t('auth.passwordForcedHint') }}
            </div>

            <template v-if="showPasswordForm">
              <div class="space-y-2">
                <label class="text-sm font-medium text-slate-700 dark:text-slate-200">{{
                  t('auth.password.label')
                }}</label>
                <Password
                  v-model="password"
                  :feedback="false"
                  toggleMask
                  :input-class="'w-full p-inputtext p-component'"
                  class="w-full"
                  :placeholder="t('auth.password.placeholder')"
                  @keyup.enter="handlePasswordSubmit"
                />
              </div>

              <div v-if="!isInit" class="space-y-2">
                <label class="text-sm font-medium text-slate-700 dark:text-slate-200">{{
                  t('auth.password.confirmLabel')
                }}</label>
                <Password
                  v-model="confirmPassword"
                  :feedback="false"
                  toggleMask
                  :input-class="'w-full p-inputtext p-component'"
                  class="w-full"
                  :placeholder="t('auth.password.confirmPlaceholder')"
                  @keyup.enter="handlePasswordSubmit"
                />
              </div>
            </template>

            <div
              v-if="!hasAnyAvailableMethod"
              class="text-sm text-amber-700 dark:text-amber-300 bg-amber-50 dark:bg-amber-950/35 border border-amber-200 dark:border-amber-900/60 rounded-md p-3"
            >
              {{ t('auth.noAvailableMethods') }}
            </div>

            <transition
              enter-active-class="transition ease-out duration-300"
              enter-from-class="opacity-0 -translate-y-1"
              enter-to-class="opacity-100 translate-y-0"
              leave-active-class="transition ease-in duration-200"
              leave-from-class="opacity-100"
              leave-to-class="opacity-0"
            >
              <div
                v-if="errorMsg"
                class="text-sm text-red-600 dark:text-red-300 bg-red-50 dark:bg-red-950/40 border border-red-100 dark:border-red-900/70 rounded-md p-2"
              >
                {{ errorMsg }}
              </div>
            </transition>

            <Button
              v-if="showPasswordForm"
              :label="submitLabel"
              class="w-full !py-3 !text-base !font-semibold transition-transform hover:scale-[1.01] active:scale-[0.99]"
              :loading="submitting"
              :severity="isInit && showExternalButtons ? 'secondary' : undefined"
              @click="handlePasswordSubmit"
            />

            <!-- WebAuthn 不支持提示（仅在 Passkey 已启用且存在凭据时提醒） -->
            <div
              v-if="isInit && authMethods.passkeyAvailable && !webAuthnSupported"
              class="text-sm text-amber-700 dark:text-amber-300 bg-amber-50 dark:bg-amber-950/35 border border-amber-200 dark:border-amber-900/60 rounded-md p-2"
            >
              {{ t('auth.passkey.unsupported') }}
            </div>

            <div
              v-if="!isSecureCtx && showPasswordForm"
              class="text-sm text-red-700 dark:text-red-300 bg-red-50 dark:bg-red-950/40 border border-red-200 dark:border-red-900/70 rounded-md p-2"
            >
              {{ t('auth.insecureContextWarning') }}
            </div>

            <div
              v-if="showPasswordForm"
              class="text-center text-sm text-slate-500 dark:text-slate-400"
            >
              <template v-if="isInit">{{ t('auth.resetPasswordHint') }}</template>
              <template v-else>{{ t('auth.alreadyInitializedHint') }}</template>
            </div>
          </div>
        </template>
      </Card>
    </transition>

    <transition
      enter-active-class="transition ease-out duration-500"
      enter-from-class="opacity-0"
      enter-to-class="opacity-100"
    >
      <div v-if="checkingInit" class="flex items-center gap-3 text-slate-500 dark:text-slate-400">
        <span
          class="inline-block h-2 w-2 rounded-full bg-slate-300 dark:bg-slate-600 animate-pulse"
        ></span>
        <span
          class="inline-block h-2 w-2 rounded-full bg-slate-300 dark:bg-slate-600 animate-pulse [animation-delay:120ms]"
        ></span>
        <span
          class="inline-block h-2 w-2 rounded-full bg-slate-300 dark:bg-slate-600 animate-pulse [animation-delay:240ms]"
        ></span>
        <span class="text-sm">{{ t('common.status.loading') }}</span>
      </div>
    </transition>
  </div>
</template>

<style scoped>
:deep(.p-password) {
  width: 100%;
}

:deep(.p-password-input) {
  width: 100%;
}
</style>
