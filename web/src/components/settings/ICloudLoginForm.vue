<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import InputText from 'primevue/inputtext'
import Select from 'primevue/select'
import Button from 'primevue/button'
import Message from 'primevue/message'
import { api } from '@/ApiInstance'
import { useAccountsStore } from '@/stores/accounts'
import { formatErrorMessage } from '@/utils/error'

const props = defineProps<{
  accountId?: number
  appleId?: string
  nickname?: string
  initialState?: string
}>()
const emit = defineEmits<{ completed: [accountId: number, renamedOnly?: boolean] }>()
const { t } = useI18n()
const accounts = useAccountsStore()
const appleId = ref(props.appleId ?? '')
const nickname = ref(props.nickname ?? '')
const password = ref('')
const domain = ref('cn')
const originalDomain = ref('cn')
const code = ref('')
const accountId = ref(props.accountId)
const accountState = ref(props.accountId ? (props.initialState ?? '') : 'LOGIN')
const view = ref<'loading' | 'mfa' | 'form'>(
  props.accountId
    ? props.initialState === 'MFA_REQUIRED'
      ? 'mfa'
      : props.initialState
        ? 'form'
        : 'loading'
    : 'form',
)
const busy = ref(false)
const resending = ref(false)
const error = ref('')
const info = ref('')
const regions = [
  { label: t('tokens.icloud.global'), value: 'com' },
  { label: t('tokens.icloud.china'), value: 'cn' },
]

const isEditMode = computed(() => !!accountId.value)
const isRenameOnly = computed(
  () =>
    isEditMode.value &&
    accountState.value === 'READY' &&
    !password.value &&
    domain.value === originalDomain.value,
)
const submitLabel = computed(() => {
  if (isRenameOnly.value) return t('common.action.save')
  if (isEditMode.value) return t('tokens.icloud.restart')
  return t('tokens.icloud.login')
})

onMounted(async () => {
  if (!props.accountId) return
  try {
    const result = await api.icloudAccountController.status({ id: props.accountId })
    domain.value = result.domain
    originalDomain.value = result.domain
    accountState.value = result.state
    view.value = result.state === 'MFA_REQUIRED' ? 'mfa' : 'form'
  } catch (e) {
    error.value = formatErrorMessage(e)
    view.value = 'form'
  }
})

async function submit() {
  busy.value = true
  error.value = ''
  info.value = ''
  const renameOnly = isRenameOnly.value
  try {
    const result =
      view.value === 'mfa' && accountId.value
        ? await api.icloudAccountController.verify({
            id: accountId.value,
            body: { code: code.value },
          })
        : await api.icloudAccountController.login({
            body: {
              appleId: appleId.value,
              password: password.value,
              nickname: nickname.value,
              domain: domain.value,
              accountId: accountId.value,
            },
          })
    accountId.value = result.accountId
    accountState.value = result.state
    originalDomain.value = result.domain
    domain.value = result.domain
    view.value = result.state === 'MFA_REQUIRED' ? 'mfa' : 'form'
    password.value = ''
    await accounts.refreshAccounts()
    if (result.state === 'READY') emit('completed', result.accountId, renameOnly)
  } catch (e) {
    error.value = formatErrorMessage(e)
  } finally {
    busy.value = false
  }
}

async function resendCode() {
  if (!accountId.value) return
  resending.value = true
  error.value = ''
  info.value = ''
  try {
    const result = await api.icloudAccountController.login({
      body: {
        appleId: appleId.value,
        password: '',
        nickname: nickname.value,
        domain: domain.value,
        accountId: accountId.value,
      },
    })
    accountState.value = result.state
    code.value = ''
    await accounts.refreshAccounts()
    if (result.state === 'READY') {
      emit('completed', result.accountId, false)
      return
    }
    info.value = t('tokens.icloud.codeResent')
  } catch (e) {
    error.value = formatErrorMessage(e)
  } finally {
    resending.value = false
  }
}
</script>

<template>
  <div v-if="view === 'loading'" class="flex items-center justify-center py-10">
    <i class="pi pi-spin pi-spinner text-2xl text-slate-500 dark:text-slate-400"></i>
  </div>
  <form v-else class="flex flex-col gap-4 pt-2" @submit.prevent="submit">
    <Message v-if="error" severity="error" :closable="false">{{ error }}</Message>
    <Message v-else-if="info" severity="info" :closable="false">{{ info }}</Message>
    <template v-if="view === 'mfa'">
      <p class="text-sm">{{ t('tokens.icloud.codeHint') }}</p>
      <label for="icloud-code">{{ t('tokens.icloud.code') }}</label>
      <InputText
        id="icloud-code"
        v-model="code"
        inputmode="numeric"
        autocomplete="one-time-code"
        maxlength="6"
        required
        :disabled="busy || resending"
      />
      <Button
        type="submit"
        :label="t('tokens.icloud.verify')"
        :loading="busy"
        :disabled="resending"
      />
      <div class="flex items-center justify-between gap-2">
        <Button
          type="button"
          :label="t('tokens.icloud.resendCode')"
          severity="secondary"
          text
          :loading="resending"
          :disabled="busy"
          @click="resendCode"
        />
        <Button
          type="button"
          :label="t('tokens.icloud.editCredentials')"
          text
          :disabled="busy || resending"
          @click="
            () => {
              error = ''
              info = ''
              view = 'form'
            }
          "
        />
      </div>
    </template>
    <template v-else>
      <label for="icloud-id">{{ t('tokens.icloud.appleId') }}</label>
      <InputText
        id="icloud-id"
        v-model="appleId"
        autocomplete="username"
        required
        :disabled="isEditMode || busy"
      />
      <label for="icloud-password">{{ t('tokens.icloud.password') }}</label>
      <InputText
        id="icloud-password"
        v-model="password"
        type="password"
        autocomplete="current-password"
        :required="!isEditMode"
        :placeholder="isEditMode ? t('tokens.icloud.passwordPlaceholderEdit') : ''"
        :disabled="busy"
      />
      <label for="icloud-nickname">{{ t('tokens.account.nickname') }}</label>
      <InputText id="icloud-nickname" v-model="nickname" :disabled="busy" />
      <label for="icloud-region">{{ t('tokens.icloud.region') }}</label>
      <Select
        id="icloud-region"
        v-model="domain"
        :options="regions"
        option-label="label"
        option-value="value"
        :disabled="busy"
      />
      <p class="text-sm text-slate-500">
        {{ isEditMode ? t('tokens.icloud.editHint') : t('tokens.icloud.loginHint') }}
      </p>
      <Button type="submit" :label="submitLabel" :loading="busy" />
      <Button
        v-if="accountState === 'MFA_REQUIRED' && accountId"
        type="button"
        :label="t('tokens.icloud.backToVerify')"
        text
        :disabled="busy"
        @click="
          () => {
            error = ''
            info = ''
            view = 'mfa'
          }
        "
      />
    </template>
  </form>
</template>
