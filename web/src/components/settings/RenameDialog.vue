<script setup lang="ts">
import { ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import Button from 'primevue/button'
import Dialog from 'primevue/dialog'
import InputText from 'primevue/inputtext'
import { useToast } from 'primevue/usetoast'
import { formatErrorMessage } from '@/utils/error'

const props = defineProps<{
  header: string
  initialName: string
  onSave: (name: string) => Promise<void>
}>()

const visible = defineModel<boolean>('visible', { required: true })
const name = ref('')
const saving = ref(false)
const { t } = useI18n()
const toast = useToast()

watch(visible, (open) => {
  if (open) name.value = props.initialName
})

async function submit() {
  const trimmed = name.value.trim()
  if (!trimmed) {
    toast.add({
      severity: 'warn',
      summary: t('common.toast.warn'),
      detail: t('tokens.passkey.nameRequired'),
      life: 2500,
    })
    return
  }

  saving.value = true
  try {
    await props.onSave(trimmed)
    toast.add({
      severity: 'success',
      summary: t('common.toast.success'),
      detail: t('tokens.passkey.nameUpdated'),
      life: 2000,
    })
    visible.value = false
  } catch (e) {
    toast.add({
      severity: 'error',
      summary: t('tokens.passkey.updateFailed'),
      detail: formatErrorMessage(e),
      life: 3000,
    })
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Dialog v-model:visible="visible" modal :header="header" class="w-full sm:w-96">
    <div>
      <label class="text-sm font-medium text-slate-700 dark:text-slate-200 block mb-1">
        {{ t('tokens.passkey.newName') }}
      </label>
      <InputText
        v-model="name"
        :placeholder="t('tokens.passkey.newNamePlaceholder')"
        class="w-full"
        @keyup.enter="submit"
      />
    </div>

    <template #footer>
      <div class="flex items-center justify-end gap-2 w-full">
        <Button
          :label="t('common.action.cancel')"
          severity="secondary"
          text
          @click="visible = false"
        />
        <Button :label="t('common.action.save')" :loading="saving" @click="submit" />
      </div>
    </template>
  </Dialog>
</template>
