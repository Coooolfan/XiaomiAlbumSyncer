<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import Button from 'primevue/button'
import InputText from 'primevue/inputtext'
import Dialog from 'primevue/dialog'
import ToggleSwitch from 'primevue/toggleswitch'
import SettingSection from '@/components/settings/SettingSection.vue'
import { useToast } from 'primevue/usetoast'
import { api } from '@/ApiInstance'
import { formatErrorMessage } from '@/utils/error'
import type { AuthSettingsResponse } from '@/__generated/model/static'

const oldPassword = ref('')
const newPassword = ref('')
const confirmPassword = ref('')
const updatingPassword = ref(false)
const showPasswordConfirmVisible = ref(false)
const isInsecureContext = ref(false)

const authSettings = ref<AuthSettingsResponse | null>(null)
const updatingSwitch = ref(false)

const toast = useToast()
const { t } = useI18n()

onMounted(async () => {
  try {
    isInsecureContext.value = typeof window !== 'undefined' && !window.isSecureContext
  } catch {
    isInsecureContext.value = false
  }
  await loadAuthSettings()
})

async function loadAuthSettings() {
  try {
    authSettings.value = await api.authController.getAuthSettings()
  } catch (e) {
    const detail = formatErrorMessage(e)
    toast.add({ severity: 'error', summary: t('common.toast.fetchFailed'), detail, life: 3000 })
  }
}

async function onTogglePasswordLogin(enabled: boolean) {
  if (!authSettings.value || updatingSwitch.value) return
  updatingSwitch.value = true
  try {
    authSettings.value = await api.authController.updateAuthSettings({
      body: {
        passwordLoginEnabled: enabled,
        passkeyLoginEnabled: authSettings.value.passkeyLoginEnabled,
        oidcLoginEnabled: authSettings.value.oidcLoginEnabled,
      },
    })
    toast.add({
      severity: 'success',
      summary: t('common.toast.success'),
      detail: t('settings.password.switchUpdated'),
      life: 2000,
    })
  } catch (e) {
    const detail = formatErrorMessage(e)
    toast.add({ severity: 'error', summary: t('common.toast.error'), detail, life: 3500 })
    await loadAuthSettings()
  } finally {
    updatingSwitch.value = false
  }
}

async function onUpdatePassword() {
  if (!oldPassword.value || !newPassword.value || !confirmPassword.value) {
    toast.add({
      severity: 'warn',
      summary: t('common.toast.warn'),
      detail: t('settings.password.fieldsRequired'),
      life: 2500,
    })
    return
  }
  if (newPassword.value !== confirmPassword.value) {
    toast.add({
      severity: 'warn',
      summary: t('common.toast.warn'),
      detail: t('settings.password.mismatch'),
      life: 2500,
    })
    return
  }
  try {
    updatingPassword.value = true
    await api.systemConfigController.updatePassword({
      body: { oldPassword: oldPassword.value, password: newPassword.value },
    })
    toast.add({
      severity: 'success',
      summary: t('common.toast.success'),
      detail: t('settings.password.updated'),
      life: 2000,
    })
    oldPassword.value = ''
    newPassword.value = ''
    confirmPassword.value = ''
  } catch (e) {
    const detail = formatErrorMessage(e, t('settings.password.updateFailed'))
    toast.add({ severity: 'error', summary: t('common.toast.error'), detail, life: 3000 })
  } finally {
    updatingPassword.value = false
  }
}

function requestUpdatePassword() {
  showPasswordConfirmVisible.value = true
}

async function confirmUpdatePassword() {
  showPasswordConfirmVisible.value = false
  await onUpdatePassword()
}
</script>

<template>
  <SettingSection
    :title="t('nav.sections.password')"
    :description="t('settings.password.description')"
  >
    <div
      v-if="authSettings"
      class="mb-4 rounded-lg border border-slate-200/80 dark:border-slate-700/80 bg-slate-50/60 dark:bg-slate-800/40 px-3.5 py-3"
    >
      <div class="flex items-center justify-between gap-4">
        <div class="min-w-0">
          <div class="text-sm font-medium text-slate-800 dark:text-slate-100">
            {{ t('settings.password.loginSwitchLabel') }}
          </div>
          <div class="mt-0.5 text-xs text-slate-500 dark:text-slate-400">
            {{ t('settings.password.loginSwitchDesc') }}
          </div>
        </div>
        <ToggleSwitch
          :modelValue="authSettings.passwordLoginEnabled"
          :disabled="updatingSwitch"
          @update:modelValue="onTogglePasswordLogin"
        />
      </div>
      <div
        v-if="authSettings.passwordForcedByEnv"
        class="mt-2.5 rounded-md bg-amber-50 dark:bg-amber-950/35 text-amber-700 dark:text-amber-300 text-xs px-2.5 py-1.5 ring-1 ring-amber-200 dark:ring-amber-900/60"
      >
        {{ t('settings.password.forcedByEnvHint') }}
      </div>
    </div>

    <InputText
      v-model="oldPassword"
      :type="'password'"
      :placeholder="t('settings.password.currentPlaceholder')"
      class="w-full"
    />
    <InputText
      v-model="newPassword"
      :type="'password'"
      :placeholder="t('settings.password.newPlaceholder')"
      class="w-full mt-2"
    />
    <InputText
      v-model="confirmPassword"
      :type="'password'"
      :placeholder="t('settings.password.confirmPlaceholder')"
      class="w-full mt-2"
    />
    <div
      v-if="isInsecureContext"
      class="mt-3 rounded-md bg-red-50 dark:bg-red-950/40 text-red-700 dark:text-red-300 text-[13px] px-3 py-2 ring-1 ring-red-200 dark:ring-red-900/70"
    >
      {{ t('settings.password.insecureWarning') }}
    </div>

    <template #footer>
      <Button
        :label="t('settings.password.updateButton')"
        size="small"
        :loading="updatingPassword"
        @click="requestUpdatePassword"
      />
    </template>
  </SettingSection>

  <!-- 更新密码 确认 -->
  <Dialog
    v-model:visible="showPasswordConfirmVisible"
    modal
    :header="t('settings.password.dialogHeader')"
    class="w-full sm:w-105"
  >
    <div class="text-sm text-slate-700 dark:text-slate-200">
      {{ t('settings.password.confirmMessage') }}
      <span v-if="isInsecureContext" class="text-red-600 dark:text-red-300 font-medium">
        {{ t('settings.password.insecureConfirmNote') }}
      </span>
    </div>
    <template #footer>
      <div class="flex items-center justify-end gap-2 w-full">
        <Button
          :label="t('common.action.cancel')"
          severity="secondary"
          text
          @click="showPasswordConfirmVisible = false"
        />
        <Button
          :label="t('common.action.confirm')"
          severity="warning"
          :loading="updatingPassword"
          @click="confirmUpdatePassword"
        />
      </div>
    </template>
  </Dialog>
</template>
