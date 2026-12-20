<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import Button from 'primevue/button'
import InputText from 'primevue/inputtext'
import Dialog from 'primevue/dialog'
import DataTable from 'primevue/datatable'
import Column from 'primevue/column'
import ToggleSwitch from 'primevue/toggleswitch'
import Tag from 'primevue/tag'
import SettingSection from '@/components/settings/SettingSection.vue'
import { useToast } from 'primevue/usetoast'
import { useConfirm } from 'primevue/useconfirm'
import { api } from '@/ApiInstance'
import { formatErrorMessage } from '@/utils/error'
import type {
  AuthSettingsResponse,
  OidcBindingInfo,
  OidcConfigView,
} from '@/__generated/model/static'

const route = useRoute()
const router = useRouter()
const { t, locale } = useI18n()
const toast = useToast()
const confirm = useConfirm()

const loading = ref(false)
const savingConfig = ref(false)
const testingDiscovery = ref(false)
const updatingSwitch = ref(false)
const isInsecureContext = ref(false)

const authSettings = ref<AuthSettingsResponse | null>(null)
const configView = ref<OidcConfigView | null>(null)
const bindings = ref<OidcBindingInfo[]>([])

// 表单状态
const displayName = ref('OIDC')
const issuerUrl = ref('')
const clientId = ref('')
const clientSecret = ref('')
const clearSecretRequested = ref(false)
const scopes = ref('openid profile email')
const redirectUri = ref('')

// 绑定弹窗
const showBindDialog = ref(false)
const bindPassword = ref('')
const bindName = ref('')
const bindingInProgress = ref(false)

// 重命名弹窗
const showRenameDialog = ref(false)
const renameBindingId = ref<number | null>(null)
const renameName = ref('')
const renaming = ref(false)

const isFirstBinding = computed(() => bindings.value.length === 0)

const effectiveCallbackUrl = computed(() => {
  if (redirectUri.value.trim()) return redirectUri.value.trim()
  if (typeof window !== 'undefined' && window.location?.origin) {
    return `${window.location.origin}/api/oidc/callback`
  }
  return configView.value?.suggestedRedirectUri ?? ''
})

const canEnableOidc = computed(() => {
  const s = authSettings.value
  return Boolean(s && s.oidcConfigured && s.oidcBindingCount > 0)
})

const isProviderSaved = computed(() => Boolean(authSettings.value?.oidcConfigured))

function formatDate(timestamp: number | null | undefined): string {
  if (!timestamp) return '-'
  return new Date(timestamp).toLocaleString(locale.value, {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  })
}

function formatIdentity(binding: OidcBindingInfo): string {
  if (binding.email && binding.username && binding.email !== binding.username) {
    return `${binding.username} (${binding.email})`
  }
  return binding.email || binding.username || binding.subject
}

function applyConfigView(view: OidcConfigView) {
  configView.value = view
  displayName.value = view.displayName
  issuerUrl.value = view.issuerUrl
  clientId.value = view.clientId
  clientSecret.value = ''
  clearSecretRequested.value = false
  scopes.value = view.scopes
  redirectUri.value = view.redirectUri
}

async function loadAll() {
  loading.value = true
  try {
    const [settings, cfg, list] = await Promise.all([
      api.authController.getAuthSettings(),
      api.oidcController.getConfig(),
      api.oidcController.listBindings(),
    ])
    authSettings.value = settings
    applyConfigView(cfg)
    bindings.value = [...list]
  } catch (e) {
    const detail = formatErrorMessage(e)
    toast.add({ severity: 'error', summary: t('common.toast.fetchFailed'), detail, life: 3000 })
  } finally {
    loading.value = false
  }
}

function consumeBindCallbackFeedback() {
  const status = typeof route.query.oidcBind === 'string' ? route.query.oidcBind : null
  const errCode = typeof route.query.oidcBindError === 'string' ? route.query.oidcBindError : null
  const errDetail =
    typeof route.query.oidcBindErrorDetail === 'string' ? route.query.oidcBindErrorDetail : null

  if (!status && !errCode) return

  if (status === 'success') {
    toast.add({
      severity: 'success',
      summary: t('common.toast.success'),
      detail: t('tokens.oidc.bindSuccess'),
      life: 3000,
    })
  } else if (status === 'updated') {
    toast.add({
      severity: 'info',
      summary: t('common.toast.success'),
      detail: t('tokens.oidc.bindUpdated'),
      life: 3000,
    })
  } else if (errCode) {
    let detail: string
    switch (errCode) {
      case 'session_expired':
      case 'session_mismatch':
        detail = t('tokens.oidc.bindErrorSession')
        break
      case 'invalid_state':
      case 'state_expired':
        detail = t('tokens.oidc.bindErrorState')
        break
      case 'provider_error':
        detail = errDetail
          ? `${t('tokens.oidc.bindErrorProvider')}: ${errDetail}`
          : t('tokens.oidc.bindErrorProvider')
        break
      default:
        detail = errDetail
          ? `${t('tokens.oidc.bindErrorFailed')}: ${errDetail}`
          : t('tokens.oidc.bindErrorFailed')
        break
    }
    toast.add({ severity: 'error', summary: t('common.toast.error'), detail, life: 4500 })
  }

  const nextQuery = { ...route.query }
  delete nextQuery.oidcBind
  delete nextQuery.oidcBindError
  delete nextQuery.oidcBindErrorDetail
  router.replace({ query: nextQuery })
}

async function onToggleOidcLogin(enabled: boolean) {
  if (!authSettings.value || updatingSwitch.value) return
  updatingSwitch.value = true
  try {
    authSettings.value = await api.authController.updateAuthSettings({
      body: {
        passwordLoginEnabled: authSettings.value.passwordLoginEnabled,
        passkeyLoginEnabled: authSettings.value.passkeyLoginEnabled,
        oidcLoginEnabled: enabled,
      },
    })
    toast.add({
      severity: 'success',
      summary: t('common.toast.success'),
      detail: t('tokens.oidc.switchUpdated'),
      life: 2000,
    })
  } catch (e) {
    const detail = formatErrorMessage(e)
    toast.add({ severity: 'error', summary: t('common.toast.error'), detail, life: 3500 })
    await loadAll()
  } finally {
    updatingSwitch.value = false
  }
}

async function onTestDiscovery() {
  if (!issuerUrl.value.trim()) {
    toast.add({
      severity: 'warn',
      summary: t('common.toast.warn'),
      detail: t('tokens.oidc.needConfigBeforeBind'),
      life: 2500,
    })
    return
  }
  testingDiscovery.value = true
  try {
    const result = await api.oidcController.testDiscovery({
      body: { issuerUrl: issuerUrl.value.trim() },
    })
    toast.add({
      severity: 'success',
      summary: t('common.toast.success'),
      detail: t('tokens.oidc.testDiscoverySuccess', { issuer: result.issuer }),
      life: 3500,
    })
  } catch (e) {
    const detail = formatErrorMessage(e)
    toast.add({
      severity: 'error',
      summary: t('tokens.oidc.testDiscoveryFailed'),
      detail,
      life: 4000,
    })
  } finally {
    testingDiscovery.value = false
  }
}

async function onSaveConfig() {
  savingConfig.value = true
  try {
    const secretPayload = clearSecretRequested.value
      ? ''
      : clientSecret.value.trim()
        ? clientSecret.value.trim()
        : undefined
    const saved = await api.oidcController.updateConfig({
      body: {
        displayName: displayName.value.trim(),
        issuerUrl: issuerUrl.value.trim(),
        clientId: clientId.value.trim(),
        clientSecret: secretPayload,
        scopes: scopes.value.trim(),
        redirectUri: redirectUri.value.trim(),
      },
    })
    applyConfigView(saved)
    const [settings, list] = await Promise.all([
      api.authController.getAuthSettings(),
      api.oidcController.listBindings(),
    ])
    authSettings.value = settings
    bindings.value = [...list]
    toast.add({
      severity: 'success',
      summary: t('common.toast.success'),
      detail: t('tokens.oidc.configSaved'),
      life: 2500,
    })
  } catch (e) {
    const detail = formatErrorMessage(e)
    toast.add({
      severity: 'error',
      summary: t('tokens.oidc.configSaveFailed'),
      detail,
      life: 3500,
    })
  } finally {
    savingConfig.value = false
  }
}

function requestClearSecret() {
  clearSecretRequested.value = true
  clientSecret.value = ''
}

async function copyCallbackUrl() {
  if (!effectiveCallbackUrl.value) return
  try {
    await navigator.clipboard.writeText(effectiveCallbackUrl.value)
    toast.add({
      severity: 'success',
      summary: t('common.toast.success'),
      detail: t('tokens.oidc.callbackCopied'),
      life: 2000,
    })
  } catch (e) {
    const detail = formatErrorMessage(e)
    toast.add({ severity: 'error', summary: t('common.toast.error'), detail, life: 2500 })
  }
}

function openBindDialog() {
  if (!isProviderSaved.value) {
    toast.add({
      severity: 'warn',
      summary: t('common.toast.warn'),
      detail: t('tokens.oidc.needConfigBeforeBind'),
      life: 2500,
    })
    return
  }
  bindPassword.value = ''
  bindName.value = ''
  showBindDialog.value = true
}

async function doStartBind() {
  if (isFirstBinding.value && !bindPassword.value) {
    toast.add({
      severity: 'warn',
      summary: t('common.toast.warn'),
      detail: t('tokens.oidc.enterPassword'),
      life: 2500,
    })
    return
  }

  bindingInProgress.value = true
  try {
    const resp = await api.oidcController.startBind({
      body: {
        password: isFirstBinding.value ? bindPassword.value : undefined,
        name: bindName.value.trim() || undefined,
      },
    })
    window.location.assign(resp.authorizationUrl)
  } catch (e) {
    const msg = formatErrorMessage(e)
    const detail = msg.includes('Auth failed') ? t('tokens.passkey.wrongPassword') : msg
    toast.add({ severity: 'error', summary: t('common.toast.error'), detail, life: 3500 })
    bindingInProgress.value = false
  }
}

function openRenameDialog(binding: OidcBindingInfo) {
  renameBindingId.value = binding.id
  renameName.value = binding.name
  showRenameDialog.value = true
}

async function doRename() {
  if (renameBindingId.value === null) return
  if (!renameName.value.trim()) {
    toast.add({
      severity: 'warn',
      summary: t('common.toast.warn'),
      detail: t('tokens.passkey.nameRequired'),
      life: 2500,
    })
    return
  }

  renaming.value = true
  try {
    await api.oidcController.renameBinding({
      bindingId: renameBindingId.value,
      body: { name: renameName.value.trim() },
    })
    toast.add({
      severity: 'success',
      summary: t('common.toast.success'),
      detail: t('tokens.passkey.nameUpdated'),
      life: 2000,
    })
    showRenameDialog.value = false
    bindings.value = [...(await api.oidcController.listBindings())]
  } catch (e) {
    const detail = formatErrorMessage(e)
    toast.add({
      severity: 'error',
      summary: t('tokens.passkey.updateFailed'),
      detail,
      life: 3000,
    })
  } finally {
    renaming.value = false
  }
}

function confirmDelete(binding: OidcBindingInfo) {
  confirm.require({
    message: t('tokens.oidc.confirmDelete', { name: binding.name }),
    header: t('tokens.passkey.confirmDeleteTitle'),
    icon: 'pi pi-exclamation-triangle',
    rejectLabel: t('common.action.cancel'),
    acceptLabel: t('common.action.delete'),
    rejectProps: { severity: 'secondary', text: true },
    acceptProps: { severity: 'danger' },
    accept: () => doDelete(binding.id),
  })
}

async function doDelete(bindingId: number) {
  try {
    await api.oidcController.deleteBinding({ bindingId })
    toast.add({
      severity: 'success',
      summary: t('common.toast.success'),
      detail: t('tokens.oidc.deleted'),
      life: 2000,
    })
    await loadAll()
  } catch (e) {
    const detail = formatErrorMessage(e)
    toast.add({
      severity: 'error',
      summary: t('tokens.oidc.deleteFailed'),
      detail,
      life: 3500,
    })
  }
}

onMounted(async () => {
  try {
    isInsecureContext.value = typeof window !== 'undefined' && !window.isSecureContext
  } catch {
    isInsecureContext.value = false
  }
  await loadAll()
  consumeBindCallbackFeedback()
})
</script>

<template>
  <div class="space-y-6">
    <SettingSection :title="t('tokens.oidc.title')" :description="t('tokens.oidc.description')">
      <!-- 独立开关 -->
      <div
        v-if="authSettings"
        class="mb-5 rounded-lg border border-slate-200/80 dark:border-slate-700/80 bg-slate-50/60 dark:bg-slate-800/40 px-3.5 py-3"
      >
        <div class="flex items-center justify-between gap-4">
          <div class="min-w-0">
            <div class="text-sm font-medium text-slate-800 dark:text-slate-100">
              {{ t('tokens.oidc.loginSwitchLabel') }}
            </div>
            <div class="mt-0.5 text-xs text-slate-500 dark:text-slate-400">
              {{ t('tokens.oidc.loginSwitchDesc') }}
            </div>
          </div>
          <ToggleSwitch
            :modelValue="authSettings.oidcLoginEnabled"
            :disabled="updatingSwitch || (!authSettings.oidcLoginEnabled && !canEnableOidc)"
            @update:modelValue="onToggleOidcLogin"
          />
        </div>
        <div
          v-if="!canEnableOidc && !authSettings.oidcLoginEnabled"
          class="mt-2 text-xs text-slate-500 dark:text-slate-400"
        >
          {{ t('tokens.oidc.loginSwitchPrereq') }}
        </div>
      </div>

      <!-- 提供商配置 -->
      <div class="space-y-4">
        <div class="text-sm font-semibold text-slate-800 dark:text-slate-100">
          {{ t('tokens.oidc.providerSectionTitle') }}
        </div>

        <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
          <div>
            <label class="block text-sm font-medium text-slate-700 dark:text-slate-200 mb-1">
              {{ t('tokens.oidc.displayName') }}
            </label>
            <InputText
              v-model="displayName"
              :placeholder="t('tokens.oidc.displayNamePlaceholder')"
              class="w-full"
            />
          </div>

          <div>
            <label class="block text-sm font-medium text-slate-700 dark:text-slate-200 mb-1">
              {{ t('tokens.oidc.scopes') }}
            </label>
            <InputText
              v-model="scopes"
              :placeholder="t('tokens.oidc.scopesPlaceholder')"
              class="w-full"
            />
          </div>
        </div>

        <div>
          <label class="block text-sm font-medium text-slate-700 dark:text-slate-200 mb-1">
            {{ t('tokens.oidc.issuerUrl') }}
          </label>
          <div class="flex gap-2">
            <InputText
              v-model="issuerUrl"
              :placeholder="t('tokens.oidc.issuerUrlPlaceholder')"
              class="flex-1"
            />
            <Button
              :label="t('tokens.oidc.testDiscovery')"
              severity="secondary"
              size="small"
              :loading="testingDiscovery"
              @click="onTestDiscovery"
            />
          </div>
          <p class="mt-1 text-xs text-slate-500 dark:text-slate-400">
            {{ t('tokens.oidc.issuerUrlHint') }}
          </p>
        </div>

        <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
          <div>
            <label class="block text-sm font-medium text-slate-700 dark:text-slate-200 mb-1">
              {{ t('tokens.oidc.clientId') }}
            </label>
            <InputText
              v-model="clientId"
              :placeholder="t('tokens.oidc.clientIdPlaceholder')"
              class="w-full"
            />
          </div>

          <div>
            <label class="block text-sm font-medium text-slate-700 dark:text-slate-200 mb-1">
              {{ t('tokens.oidc.clientSecret') }}
            </label>
            <div class="flex gap-2">
              <InputText
                v-model="clientSecret"
                type="password"
                :placeholder="
                  configView?.hasClientSecret && !clearSecretRequested
                    ? t('tokens.oidc.clientSecretSavedPlaceholder')
                    : t('tokens.oidc.clientSecretPlaceholder')
                "
                class="flex-1"
                @input="clearSecretRequested = false"
              />
              <Button
                v-if="configView?.hasClientSecret && !clearSecretRequested"
                :label="t('tokens.oidc.clearSecret')"
                severity="secondary"
                text
                size="small"
                @click="requestClearSecret"
              />
            </div>
            <p v-if="clearSecretRequested" class="mt-1 text-xs text-amber-600 dark:text-amber-400">
              {{ t('tokens.oidc.secretClearedHint') }}
            </p>
          </div>
        </div>

        <div>
          <label class="block text-sm font-medium text-slate-700 dark:text-slate-200 mb-1">
            {{ t('tokens.oidc.callbackUrl') }}
          </label>
          <div class="flex gap-2">
            <InputText
              :modelValue="effectiveCallbackUrl"
              readonly
              class="flex-1 font-mono text-xs"
            />
            <Button
              :label="t('tokens.oidc.copyCallback')"
              icon="pi pi-copy"
              severity="secondary"
              size="small"
              @click="copyCallbackUrl"
            />
          </div>
          <p class="mt-1 text-xs text-slate-500 dark:text-slate-400">
            {{ t('tokens.oidc.callbackUrlHint') }}
          </p>
        </div>

        <div>
          <label class="block text-sm font-medium text-slate-700 dark:text-slate-200 mb-1">
            {{ t('tokens.oidc.customRedirectUri') }}
          </label>
          <InputText
            v-model="redirectUri"
            :placeholder="t('tokens.oidc.customRedirectUriPlaceholder')"
            class="w-full"
          />
        </div>
      </div>

      <template #footer>
        <Button
          :label="t('tokens.oidc.saveConfig')"
          size="small"
          :loading="savingConfig"
          @click="onSaveConfig"
        />
      </template>
    </SettingSection>

    <!-- 已绑定身份 -->
    <div class="border-t border-slate-200/80 dark:border-slate-800/80 pt-5">
      <SettingSection :title="t('tokens.oidc.bindingsSectionTitle')">
        <DataTable
          :value="bindings"
          :loading="loading"
          class="text-sm"
          stripedRows
          :pt="{
            table: { class: 'min-w-full' },
            column: { bodyCell: { class: 'py-2' } },
          }"
        >
          <template #empty>
            <div class="text-center text-slate-500 dark:text-slate-400 py-4">
              {{ t('tokens.oidc.bindingsEmpty') }}
            </div>
          </template>

          <Column field="name" :header="t('common.field.name')" class="font-medium" />
          <Column :header="t('tokens.oidc.colAccount')">
            <template #body="{ data }">
              <span class="font-mono text-xs text-slate-600 dark:text-slate-300">
                {{ formatIdentity(data) }}
              </span>
            </template>
          </Column>
          <Column :header="t('tokens.oidc.colStatus')">
            <template #body="{ data }">
              <Tag
                :value="
                  data.matchesCurrentIssuer
                    ? t('tokens.oidc.statusMatched')
                    : t('tokens.oidc.statusMismatch')
                "
                :severity="data.matchesCurrentIssuer ? 'success' : 'warn'"
              />
            </template>
          </Column>
          <Column :header="t('tokens.table.createdAt')">
            <template #body="{ data }">
              {{ formatDate(data.createdAt) }}
            </template>
          </Column>
          <Column :header="t('tokens.passkey.colLastUsed')">
            <template #body="{ data }">
              {{ formatDate(data.lastUsedAt) }}
            </template>
          </Column>
          <Column :header="t('tokens.table.actions')" style="width: 110px">
            <template #body="{ data }">
              <div class="flex gap-1">
                <Button
                  icon="pi pi-pencil"
                  severity="secondary"
                  text
                  rounded
                  size="small"
                  v-tooltip.top="t('tokens.passkey.rename')"
                  @click="openRenameDialog(data)"
                />
                <Button
                  icon="pi pi-trash"
                  severity="danger"
                  text
                  rounded
                  size="small"
                  v-tooltip.top="t('common.action.delete')"
                  @click="confirmDelete(data)"
                />
              </div>
            </template>
          </Column>
        </DataTable>

        <template #footer>
          <Button
            :label="t('tokens.oidc.bindAction')"
            icon="pi pi-plus"
            size="small"
            :disabled="!isProviderSaved"
            @click="openBindDialog"
          />
        </template>
      </SettingSection>
    </div>
  </div>

  <!-- 绑定对话框 -->
  <Dialog
    v-model:visible="showBindDialog"
    modal
    :header="t('tokens.oidc.bindDialogTitle')"
    class="w-full sm:w-105"
  >
    <div class="space-y-4">
      <p class="text-sm text-slate-600 dark:text-slate-300">
        {{ isFirstBinding ? t('tokens.oidc.bindFirstDesc') : t('tokens.oidc.bindAdditionalDesc') }}
      </p>

      <div v-if="isFirstBinding">
        <label class="text-sm font-medium text-slate-700 dark:text-slate-200 block mb-1">
          {{ t('tokens.passkey.currentPassword') }}
        </label>
        <InputText
          v-model="bindPassword"
          type="password"
          :placeholder="t('tokens.passkey.passwordPlaceholder')"
          class="w-full"
          @keyup.enter="doStartBind"
        />
      </div>

      <div>
        <label class="text-sm font-medium text-slate-700 dark:text-slate-200 block mb-1">
          {{ t('tokens.oidc.bindNameLabel') }}
        </label>
        <InputText
          v-model="bindName"
          :placeholder="t('tokens.oidc.bindNamePlaceholder')"
          class="w-full"
          @keyup.enter="doStartBind"
        />
      </div>

      <div
        v-if="isFirstBinding && isInsecureContext"
        class="rounded-md bg-red-50 dark:bg-red-950/40 text-red-700 dark:text-red-300 text-[13px] px-3 py-2 ring-1 ring-red-200 dark:ring-red-900/70"
      >
        {{ t('tokens.passkey.insecurePassword') }}
      </div>
    </div>

    <template #footer>
      <div class="flex items-center justify-end gap-2 w-full">
        <Button
          :label="t('common.action.cancel')"
          severity="secondary"
          text
          @click="showBindDialog = false"
        />
        <Button
          :label="t('tokens.oidc.bindContinue')"
          :loading="bindingInProgress"
          @click="doStartBind"
        />
      </div>
    </template>
  </Dialog>

  <!-- 重命名对话框 -->
  <Dialog
    v-model:visible="showRenameDialog"
    modal
    :header="t('tokens.oidc.renameTitle')"
    class="w-full sm:w-96"
  >
    <div>
      <label class="text-sm font-medium text-slate-700 dark:text-slate-200 block mb-1">
        {{ t('tokens.passkey.newName') }}
      </label>
      <InputText
        v-model="renameName"
        :placeholder="t('tokens.passkey.newNamePlaceholder')"
        class="w-full"
        @keyup.enter="doRename"
      />
    </div>

    <template #footer>
      <div class="flex items-center justify-end gap-2 w-full">
        <Button
          :label="t('common.action.cancel')"
          severity="secondary"
          text
          @click="showRenameDialog = false"
        />
        <Button :label="t('common.action.save')" :loading="renaming" @click="doRename" />
      </div>
    </template>
  </Dialog>
</template>
