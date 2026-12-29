<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import Button from 'primevue/button'
import Tag from 'primevue/tag'
import ProviderTag from '@/components/ProviderTag.vue'
import Textarea from 'primevue/textarea'
import InputText from 'primevue/inputtext'
import Dialog from 'primevue/dialog'
import DataTable from 'primevue/datatable'
import Column from 'primevue/column'
import ICloudLoginForm from '@/components/settings/ICloudLoginForm.vue'
import SettingSection from '@/components/settings/SettingSection.vue'
import OptionCard from '@/components/OptionCard.vue'
import { useToast } from 'primevue/usetoast'
import { useConfirm } from 'primevue/useconfirm'
import type { ProviderAccountDto } from '@/__generated/model/dto'
import type { QrLoginSessionView } from '@/__generated/model/static'
import type { QrLoginStatus } from '@/__generated/model/enums'
import { storeToRefs } from 'pinia'
import { api } from '@/ApiInstance'
import { useAccountsStore } from '@/stores/accounts'
import { useAlbumsStore } from '@/stores/albums'
import { useCrontabsStore } from '@/stores/crontabs'
import { formatErrorMessage } from '@/utils/error'

// 类型定义
type Account = ProviderAccountDto['ProviderAccountController/DEFAULT_PROVIDER_ACCOUNT']

const accountsStore = useAccountsStore()
const albumsStore = useAlbumsStore()
const crontabsStore = useCrontabsStore()

const { accounts, loading } = storeToRefs(accountsStore)
const authStateSeverity: Record<string, 'success' | 'secondary' | 'warn' | 'danger'> = {
  READY: 'success',
  UNVERIFIED: 'secondary',
  MFA_REQUIRED: 'warn',
  SESSION_EXPIRED: 'danger',
}
const saving = ref(false)
const showDialog = ref(false)
const isEditMode = ref(false)
const isInsecureContext = ref(false)
const dialogStep = ref<'provider' | 'method' | 'qr' | 'manual' | 'icloud'>('provider')
const slideDir = ref<'slide-left' | 'slide-right'>('slide-left')

// 表单数据
const form = ref({
  id: 0,
  userId: '',
  nickname: '',
  passToken: '',
  authState: '',
})

// 扫码登录
const qrSession = ref<QrLoginSessionView | null>(null)
const qrStatus = ref<QrLoginStatus | 'CREATING'>('CREATING')
const qrError = ref('')
let qrTimer: ReturnType<typeof setTimeout> | undefined
// 每次开始/停止轮询自增，使过期的异步回调自行作废
let qrSeq = 0

const { t } = useI18n()

const dialogHeader = computed(() => {
  if (dialogStep.value === 'icloud') return t('tokens.account.providerIcloud')
  if (isEditMode.value) return t('tokens.account.edit')
  if (dialogStep.value === 'qr') return t('tokens.account.qrTitle')
  if (dialogStep.value === 'manual') return t('tokens.account.methodManualTitle')
  if (dialogStep.value === 'method') return t('tokens.account.providerXiaomi')
  return t('tokens.account.add')
})
const toast = useToast()
const confirm = useConfirm()

onMounted(() => {
  try {
    isInsecureContext.value = typeof window !== 'undefined' && !window.isSecureContext
  } catch {
    isInsecureContext.value = false
  }
  accountsStore.fetchAccounts()
})

onUnmounted(() => {
  stopQrPolling()
})

watch([showDialog, dialogStep], ([visible, step]) => {
  if (!visible || step !== 'qr') stopQrPolling()
})

function stopQrPolling() {
  qrSeq++
  clearTimeout(qrTimer)
  qrTimer = undefined
}

function selectXiaomi() {
  slideDir.value = 'slide-left'
  dialogStep.value = 'method'
}

function selectQr() {
  slideDir.value = 'slide-left'
  dialogStep.value = 'qr'
  refreshQrSession()
}

function selectManual() {
  slideDir.value = 'slide-left'
  dialogStep.value = 'manual'
}

function goBack() {
  slideDir.value = 'slide-right'
  dialogStep.value = ['method', 'icloud'].includes(dialogStep.value) ? 'provider' : 'method'
}

async function refreshQrSession() {
  stopQrPolling()
  qrSession.value = null
  qrStatus.value = 'CREATING'
  qrError.value = ''
  const seq = qrSeq
  try {
    const session = await api.qrLoginController.create()
    if (seq !== qrSeq) return
    qrSession.value = session
    qrStatus.value = 'WAITING'
    scheduleQrPoll(session.sessionId, seq)
  } catch (e) {
    if (seq !== qrSeq) return
    qrStatus.value = 'FAILED'
    qrError.value = formatErrorMessage(e)
  }
}

// 上一次查询结束后再安排下一次，避免慢请求叠加
function scheduleQrPoll(sessionId: string, seq: number) {
  qrTimer = setTimeout(async () => {
    try {
      const result = await api.qrLoginController.status({ sessionId })
      if (seq !== qrSeq) return
      qrStatus.value = result.status
      if (result.status === 'WAITING') {
        scheduleQrPoll(sessionId, seq)
        return
      }

      stopQrPolling()
      if (result.status === 'SUCCESS') {
        toast.add({
          severity: 'success',
          summary: t('common.toast.success'),
          detail: t('tokens.account.qrLoggedIn', { name: result.nickname || result.userId }),
          life: 3000,
        })
        showDialog.value = false
        await Promise.all([
          accountsStore.refreshAccounts(),
          albumsStore.refreshAlbums(),
          crontabsStore.refreshCrontabs(),
        ])
      } else if (result.status === 'FAILED') {
        qrError.value = result.error ?? ''
      }
    } catch (e) {
      if (seq !== qrSeq) return
      stopQrPolling()
      qrStatus.value = 'FAILED'
      qrError.value = formatErrorMessage(e)
    }
  }, 2000)
}

function openAddDialog() {
  isEditMode.value = false
  form.value = { id: 0, userId: '', nickname: '', passToken: '', authState: '' }
  slideDir.value = 'slide-left'
  dialogStep.value = 'provider'
  showDialog.value = true
}

function openEditDialog(account: Account) {
  isEditMode.value = true
  form.value = {
    id: account.id,
    userId: account.userId,
    nickname: account.nickname,
    passToken: '',
    authState: account.authState,
  }
  dialogStep.value = account.provider === 'ICLOUD' ? 'icloud' : 'manual'
  showDialog.value = true
}

async function onSave() {
  if (!form.value.userId.trim()) {
    toast.add({
      severity: 'warn',
      summary: t('common.toast.warn'),
      detail: t('tokens.account.enterUserId'),
      life: 2500,
    })
    return
  }
  if (!isEditMode.value && !form.value.passToken.trim()) {
    toast.add({
      severity: 'warn',
      summary: t('common.toast.warn'),
      detail: t('tokens.account.enterPassToken'),
      life: 2500,
    })
    return
  }

  const finalNickname = form.value.nickname.trim() || form.value.userId.trim()

  try {
    saving.value = true
    if (isEditMode.value) {
      await accountsStore.updateAccount(form.value.id, {
        userId: form.value.userId.trim(),
        nickname: finalNickname,
        passToken: form.value.passToken.trim() || undefined,
      })
      toast.add({
        severity: 'success',
        summary: t('common.toast.success'),
        detail: t('tokens.account.updated'),
        life: 2000,
      })
    } else {
      await accountsStore.createAccount({
        userId: form.value.userId.trim(),
        nickname: finalNickname,
        passToken: form.value.passToken.trim(),
      })
      toast.add({
        severity: 'success',
        summary: t('common.toast.success'),
        detail: t('tokens.account.added'),
        life: 2000,
      })
    }
    showDialog.value = false
    await Promise.all([albumsStore.refreshAlbums(), crontabsStore.refreshCrontabs()])
  } catch (e) {
    const detail = formatErrorMessage(e, t('common.toast.saveFailed'))
    toast.add({ severity: 'error', summary: t('common.toast.error'), detail, life: 3000 })
  } finally {
    saving.value = false
  }
}

async function onICloudCompleted(accountId: number, renamedOnly?: boolean) {
  showDialog.value = false
  if (renamedOnly) {
    toast.add({
      severity: 'success',
      summary: t('common.toast.success'),
      detail: t('tokens.account.updated'),
      life: 2000,
    })
    return
  }
  toast.add({
    severity: 'success',
    summary: t('common.toast.success'),
    detail: t('tokens.icloud.connected'),
    life: 3000,
  })
  try {
    await Promise.all([
      albumsStore.refreshAlbumsForAccount(accountId),
      crontabsStore.refreshCrontabs(),
    ])
  } catch (e) {
    toast.add({
      severity: 'error',
      summary: t('common.toast.error'),
      detail: formatErrorMessage(e),
      life: 5000,
    })
  }
}

function confirmDelete(account: Account) {
  confirm.require({
    message: t('tokens.account.confirmDelete', { name: account.nickname || account.userId }),
    header: t('tokens.account.confirmDeleteTitle'),
    acceptClass: 'p-button-danger',
    rejectLabel: t('common.action.cancel'),
    acceptLabel: t('tokens.account.confirmDeleteAccept'),
    accept: async () => {
      try {
        await accountsStore.deleteAccount(account.id)
        toast.add({
          severity: 'success',
          summary: t('common.toast.success'),
          detail: t('tokens.account.deleted'),
          life: 2000,
        })
        await Promise.all([albumsStore.refreshAlbums(), crontabsStore.refreshCrontabs()])
      } catch (e) {
        const detail = formatErrorMessage(e, t('tokens.account.deleteFailed'))
        toast.add({ severity: 'error', summary: t('common.toast.error'), detail, life: 3000 })
      }
    },
  })
}
</script>

<template>
  <SettingSection :title="t('tokens.account.title')" :description="t('tokens.account.description')">
    <template #actions>
      <Button
        :label="t('tokens.account.add')"
        icon="pi pi-plus"
        size="small"
        severity="primary"
        @click="openAddDialog"
      />
    </template>

    <div
      v-if="isInsecureContext"
      class="mb-4 rounded-md bg-red-50 dark:bg-red-950/40 text-red-700 dark:text-red-300 text-[13px] px-3 py-2 ring-1 ring-red-200 dark:ring-red-900/70"
    >
      {{ t('tokens.account.insecureWarning') }}
    </div>

    <div class="sm:hidden">
      <div v-if="loading" class="py-6 text-center text-sm text-slate-500 dark:text-slate-400">
        <i class="pi pi-spin pi-spinner mr-2"></i>
      </div>
      <div
        v-else-if="accounts.length === 0"
        class="py-6 text-center text-sm text-slate-500 dark:text-slate-400"
      >
        {{ t('tokens.account.empty') }}
      </div>
      <div v-else class="space-y-2.5">
        <div
          v-for="item in accounts"
          :key="item.id"
          class="rounded-xl border border-slate-200/80 bg-white/70 p-3 dark:border-slate-700/80 dark:bg-slate-900/50"
        >
          <div class="flex items-start justify-between gap-2">
            <div class="min-w-0 flex-1">
              <div class="truncate text-sm font-medium text-slate-800 dark:text-slate-100">
                {{ item.nickname }}
              </div>
              <div class="mt-0.5 truncate font-mono text-xs text-slate-500 dark:text-slate-400">
                {{ item.userId }}
              </div>
            </div>
            <div class="flex shrink-0 items-center gap-1">
              <Button
                icon="pi pi-pencil"
                text
                rounded
                size="small"
                severity="secondary"
                @click="openEditDialog(item)"
              />
              <Button
                icon="pi pi-trash"
                text
                rounded
                size="small"
                severity="danger"
                @click="confirmDelete(item)"
              />
            </div>
          </div>
          <div class="mt-2.5 flex flex-wrap items-center gap-2">
            <ProviderTag :provider="item.provider" full-name />
            <Tag
              :value="t(`tokens.account.authStates.${item.authState}`)"
              :severity="authStateSeverity[item.authState] ?? 'secondary'"
            />
          </div>
        </div>
      </div>
    </div>

    <div class="hidden w-full overflow-x-auto sm:block">
      <DataTable :value="accounts" :loading="loading" size="small" class="text-sm">
        <template #empty>{{ t('tokens.account.empty') }}</template>
        <Column field="nickname" :header="t('tokens.account.nickname')"></Column>
        <Column field="userId" :header="t('tokens.account.userId')"></Column>
        <Column :header="t('tokens.account.provider')">
          <template #body="{ data }">
            <ProviderTag :provider="data.provider" full-name />
          </template>
        </Column>
        <Column :header="t('tokens.account.authStatus')">
          <template #body="{ data }">
            <Tag
              :value="t(`tokens.account.authStates.${data.authState}`)"
              :severity="authStateSeverity[data.authState] ?? 'secondary'"
            />
          </template>
        </Column>
        <Column :header="t('tokens.table.actions')" :style="{ width: '10rem' }">
          <template #body="slotProps">
            <div class="flex gap-2">
              <Button
                icon="pi pi-pencil"
                text
                rounded
                severity="secondary"
                @click="openEditDialog(slotProps.data)"
              />
              <Button
                icon="pi pi-trash"
                text
                rounded
                severity="danger"
                @click="confirmDelete(slotProps.data)"
              />
            </div>
          </template>
        </Column>
      </DataTable>
    </div>
  </SettingSection>

  <!-- 添加/编辑 弹窗 -->
  <Dialog v-model:visible="showDialog" modal :header="dialogHeader" class="w-full sm:w-[480px]">
    <div class="-mx-1 overflow-x-hidden px-1">
      <Transition :name="slideDir" mode="out-in">
        <!-- 渠道选择 -->
        <div v-if="dialogStep === 'provider'" key="provider" class="flex flex-col gap-3 pt-2">
          <OptionCard
            icon="pi-cloud"
            :label="t('tokens.account.providerXiaomi')"
            :desc="t('tokens.account.providerXiaomiDesc')"
            @click="selectXiaomi"
          />
          <OptionCard
            icon="pi-apple"
            :label="t('tokens.account.providerIcloud')"
            :desc="t('tokens.account.providerIcloudDesc')"
            @click="dialogStep = 'icloud'"
          />
        </div>

        <!-- 添加方式选择 -->
        <div v-else-if="dialogStep === 'method'" key="method" class="flex flex-col gap-3 pt-2">
          <OptionCard
            icon="pi-qrcode"
            :label="t('tokens.account.methodQrTitle')"
            :desc="t('tokens.account.methodQrDesc')"
            @click="selectQr"
          />
          <OptionCard
            icon="pi-key"
            :label="t('tokens.account.methodManualTitle')"
            :desc="t('tokens.account.methodManualDesc')"
            @click="selectManual"
          />
          <div
            class="rounded-md bg-slate-50 dark:bg-slate-800 text-[13px] text-slate-500 dark:text-slate-400 px-3 py-2"
          >
            {{ t('tokens.account.adpHint') }}
          </div>
        </div>

        <!-- 扫码登录 -->
        <div v-else-if="dialogStep === 'qr'" key="qr" class="flex flex-col items-center gap-4 pt-2">
          <div
            class="w-[240px] h-[240px] flex items-center justify-center rounded-lg bg-slate-100 dark:bg-slate-800 overflow-hidden"
          >
            <i
              v-if="qrStatus === 'CREATING'"
              class="pi pi-spin pi-spinner text-3xl text-slate-500 dark:text-slate-400"
            ></i>
            <img
              v-else-if="qrSession"
              :src="qrSession.qrUrl"
              :alt="t('tokens.account.qrTitle')"
              class="w-full h-full object-contain"
              :class="{ 'opacity-30': qrStatus === 'EXPIRED' }"
            />
            <i v-else class="pi pi-exclamation-triangle text-3xl text-red-400"></i>
          </div>

          <div class="text-center text-sm">
            <p v-if="qrStatus === 'CREATING'" class="text-slate-500 dark:text-slate-400">
              {{ t('tokens.account.qrGenerating') }}
            </p>
            <template v-else-if="qrStatus === 'WAITING'">
              <p class="font-medium text-slate-700 dark:text-slate-200">
                {{ t('tokens.account.qrWaiting') }}
              </p>
              <p class="text-[13px] text-slate-500 dark:text-slate-400 mt-1">
                {{ t('tokens.account.qrTip') }}
              </p>
            </template>
            <p v-else-if="qrStatus === 'EXPIRED'" class="text-amber-600 dark:text-amber-400">
              {{ t('tokens.account.qrExpired') }}
            </p>
            <p v-else-if="qrStatus === 'FAILED'" class="text-red-600 dark:text-red-400">
              {{ t('tokens.account.qrFailed') }}<template v-if="qrError">：{{ qrError }}</template>
            </p>
          </div>
        </div>

        <ICloudLoginForm
          v-else-if="dialogStep === 'icloud'"
          key="icloud"
          :account-id="isEditMode ? form.id : undefined"
          :apple-id="form.userId"
          :nickname="form.nickname"
          :initial-state="isEditMode ? form.authState : undefined"
          @completed="onICloudCompleted"
        />

        <!-- PassToken 表单 -->
        <div v-else key="manual" class="flex flex-col gap-4 pt-2">
          <div class="flex flex-col gap-3 sm:flex-row">
            <div class="flex-1">
              <label class="block text-sm font-medium text-slate-700 dark:text-slate-200 mb-1">{{
                t('tokens.account.userId')
              }}</label>
              <InputText
                v-model="form.userId"
                :placeholder="t('tokens.account.userIdPlaceholder')"
                class="w-full"
              />
            </div>
            <div class="flex-1">
              <label class="block text-sm font-medium text-slate-700 dark:text-slate-200 mb-1">{{
                t('tokens.account.nickname')
              }}</label>
              <InputText
                v-model="form.nickname"
                :placeholder="t('tokens.account.nicknamePlaceholder')"
                class="w-full"
              />
            </div>
          </div>

          <div>
            <label class="block text-sm font-medium text-slate-700 dark:text-slate-200 mb-1">{{
              t('tokens.account.passToken')
            }}</label>
            <Textarea
              v-model="form.passToken"
              rows="5"
              :placeholder="
                isEditMode
                  ? t('tokens.account.passTokenPlaceholderEdit')
                  : t('tokens.account.passTokenPlaceholder')
              "
              class="w-full"
            />
            <p v-if="isEditMode" class="text-[13px] text-slate-500 dark:text-slate-400 mt-1">
              {{ t('tokens.account.passTokenNote') }}
            </p>
          </div>

          <div v-if="isInsecureContext" class="text-[13px] text-red-600 dark:text-red-300">
            {{ t('tokens.account.insecureShort') }}
          </div>
        </div>
      </Transition>
    </div>

    <template #footer>
      <div class="flex items-center w-full sm:mt-2">
        <Button
          v-if="!isEditMode && dialogStep !== 'provider'"
          :label="t('common.action.back')"
          icon="pi pi-arrow-left"
          severity="secondary"
          text
          @click="goBack"
        />
        <div class="flex items-center justify-end gap-2 flex-1">
          <Button
            :label="t('common.action.cancel')"
            severity="secondary"
            text
            @click="showDialog = false"
          />
          <Button
            v-if="dialogStep === 'qr' && (qrStatus === 'EXPIRED' || qrStatus === 'FAILED')"
            :label="t('tokens.account.qrRetry')"
            severity="primary"
            @click="refreshQrSession"
          />
          <Button
            v-else-if="dialogStep === 'manual'"
            :label="t('common.action.save')"
            severity="primary"
            :loading="saving"
            @click="onSave"
          />
        </div>
      </div>
    </template>
  </Dialog>
</template>
