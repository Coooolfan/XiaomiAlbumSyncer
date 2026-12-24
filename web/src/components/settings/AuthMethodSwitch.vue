<script setup lang="ts">
import { ref } from 'vue'
import { useI18n } from 'vue-i18n'
import ToggleSwitch from 'primevue/toggleswitch'
import { useToast } from 'primevue/usetoast'
import { api } from '@/ApiInstance'
import { formatErrorMessage } from '@/utils/error'
import type { AuthSettingsResponse } from '@/__generated/model/static'

const props = defineProps<{
  field: 'passwordLoginEnabled' | 'passkeyLoginEnabled' | 'oidcLoginEnabled'
  label: string
  tooltip: string
  successDetail: string
  disabled?: boolean
  checked?: boolean
  onReload?: () => Promise<void>
}>()

const settings = defineModel<AuthSettingsResponse | null>({ required: true })
const updating = ref(false)
const { t } = useI18n()
const toast = useToast()

async function onToggle(enabled: boolean) {
  if (!settings.value || props.disabled || updating.value) return
  updating.value = true
  try {
    settings.value = await api.authController.updateAuthSettings({
      body: {
        passwordLoginEnabled: settings.value.passwordLoginEnabled,
        passkeyLoginEnabled: settings.value.passkeyLoginEnabled,
        oidcLoginEnabled: settings.value.oidcLoginEnabled,
        [props.field]: enabled,
      },
    })
    toast.add({
      severity: 'success',
      summary: t('common.toast.success'),
      detail: props.successDetail,
      life: 2000,
    })
  } catch (e) {
    toast.add({
      severity: 'error',
      summary: t('common.toast.error'),
      detail: formatErrorMessage(e),
      life: 3500,
    })
    if (props.onReload) {
      await props.onReload()
    } else {
      settings.value = await api.authController.getAuthSettings().catch(() => settings.value)
    }
  } finally {
    updating.value = false
  }
}
</script>

<template>
  <span v-if="settings" v-tooltip.bottom="tooltip" class="flex h-7 items-center">
    <ToggleSwitch
      :aria-label="label"
      :modelValue="checked ?? settings[field]"
      :disabled="updating || disabled"
      @update:modelValue="onToggle"
    />
  </span>
</template>
