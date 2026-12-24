<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from 'vue'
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
const callbackDraft = ref<string | null>(null)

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

const defaultCallbackUrl = computed(() => {
  if (typeof window !== 'undefined' && window.location?.origin) {
    return `${window.location.origin}/api/oidc/callback`
  }
  return configView.value?.suggestedRedirectUri ?? ''
})

const redirectUri = computed(() => {
  const saved = configView.value?.redirectUri ?? ''
  if (callbackDraft.value === null) return saved
  const draft = callbackDraft.value.trim()
  return !saved && draft === defaultCallbackUrl.value ? '' : draft
})

const effectiveCallbackUrl = computed(() => redirectUri.value || defaultCallbackUrl.value)

async function editCallbackUrl() {
  callbackDraft.value = effectiveCallbackUrl.value
  await nextTick()
  document.getElementById('oidc-callback')?.focus()
}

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
  callbackDraft.value = null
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
        redirectUri: redirectUri.value,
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
      <template #actions>
        <span
          v-if="authSettings"
          v-tooltip.bottom="t('tokens.oidc.loginSwitchDesc')"
          class="flex h-7 items-center"
        >
          <ToggleSwitch
            :aria-label="t('tokens.oidc.loginSwitchLabel')"
            :modelValue="authSettings.oidcLoginEnabled"
            :disabled="updatingSwitch || (!authSettings.oidcLoginEnabled && !canEnableOidc)"
            @update:modelValue="onToggleOidcLogin"
          />
        </span>
      </template>

      <p
        v-if="authSettings && !canEnableOidc && !authSettings.oidcLoginEnabled"
        class="mb-4 text-xs text-slate-500 dark:text-slate-400"
      >
        {{ t('tokens.oidc.loginSwitchPrereq') }}
      </p>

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
          <label
            for="oidc-callback"
            class="block text-sm font-medium text-slate-700 dark:text-slate-200 mb-1"
          >
            {{ t('tokens.oidc.callbackUrl') }}
          </label>
          <div class="flex flex-wrap gap-2">
            <InputText
              id="oidc-callback"
              :modelValue="callbackDraft ?? effectiveCallbackUrl"
              :placeholder="defaultCallbackUrl"
              :readonly="callbackDraft === null || savingConfig"
              class="min-w-0 flex-auto basis-full sm:basis-0 font-mono text-xs"
              @update:modelValue="callbackDraft = $event ?? ''"
              @keydown.esc="callbackDraft = null"
            />
            <Button
              :label="t('tokens.oidc.copyCallback')"
              icon="pi pi-copy"
              severity="secondary"
              size="small"
              @click="copyCallbackUrl"
            />
            <Button
              v-if="callbackDraft === null"
              :label="t('common.action.edit')"
              icon="pi pi-pencil"
              severity="secondary"
              size="small"
              :disabled="savingConfig || loading"
              @click="editCallbackUrl"
            />
            <template v-else>
              <Button
                :label="t('tokens.oidc.resetCallback')"
                severity="secondary"
                size="small"
                :disabled="savingConfig || !redirectUri"
                @click="callbackDraft = ''"
              />
              <Button
                :label="t('common.action.cancel')"
                severity="secondary"
                text
                size="small"
                :disabled="savingConfig"
                @click="callbackDraft = null"
              />
            </template>
          </div>
          <p class="mt-1 text-xs text-slate-500 dark:text-slate-400">
            {{
              callbackDraft === null
                ? t('tokens.oidc.callbackUrlHint')
                : t('tokens.oidc.editCallbackHint')
            }}
          </p>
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
          class="bindings text-sm"
          size="small"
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

          <Column :header="t('tokens.oidc.colAccount')">
            <template #body="{ data }">
              <div class="font-medium [overflow-wrap:anywhere]">{{ data.name }}</div>
              <div class="text-xs text-slate-500 dark:text-slate-400 [overflow-wrap:anywhere]">
                {{ formatIdentity(data) }}
              </div>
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
              <span class="date-label">{{ t('tokens.table.createdAt') }} </span>
              <span class="text-xs tabular-nums">{{ formatDate(data.createdAt) }}</span>
            </template>
          </Column>
          <Column :header="t('tokens.passkey.colLastUsed')">
            <template #body="{ data }">
              <span class="date-label">{{ t('tokens.passkey.colLastUsed') }} </span>
              <span class="text-xs tabular-nums">{{ formatDate(data.lastUsedAt) }}</span>
            </template>
          </Column>
          <Column :header="t('tokens.table.actions')">
            <template #body="{ data }">
              <div class="flex gap-1">
                <Button
                  icon="pi pi-pencil"
                  :aria-label="t('tokens.passkey.rename')"
                  severity="secondary"
                  text
                  rounded
                  size="small"
                  v-tooltip.top="t('tokens.passkey.rename')"
                  @click="openRenameDialog(data)"
                />
                <Button
                  icon="pi pi-trash"
                  :aria-label="t('common.action.delete')"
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

<style scoped>
.bindings {
  container-type: inline-size;
}

.bindings :deep(:is(th, td):not(:first-child)) {
  width: 1%;
  white-space: nowrap;
}

.date-label {
  display: none;
}

@container (max-width: 44rem) {
  .bindings :deep(:is(th, td):not(:first-child)) {
    width: auto;
  }

  .bindings :deep(thead) {
    display: none;
  }

  .bindings :deep(tbody tr) {
    display: grid;
    grid-template-columns: minmax(0, 1fr) auto;
    align-items: center;
  }

  .bindings :deep(tbody tr td) {
    grid-column: 1 / -1;
    padding-block: 0.25rem;
    border: none;
  }

  .bindings :deep(td:first-child:not(:only-child)) {
    grid-column: 1;
  }

  .bindings :deep(td:last-child:not(:only-child)) {
    grid-area: 1 / 2;
  }

  .date-label {
    display: inline-block;
    min-width: 6em;
    font-size: 0.75rem;
    opacity: 0.7;
  }
}
</style>
