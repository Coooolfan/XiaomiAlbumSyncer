<script setup lang="ts">
import { computed, ref, toRef, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import Dialog from 'primevue/dialog'
import InputText from 'primevue/inputtext'
import Textarea from 'primevue/textarea'
import ToggleSwitch from 'primevue/toggleswitch'
import Checkbox from 'primevue/checkbox'
import Select from 'primevue/select'
import SelectButton from 'primevue/selectbutton'
import MultiSelect from 'primevue/multiselect'
import InputNumber from 'primevue/inputnumber'
import Panel from 'primevue/panel'

import Button from 'primevue/button'
import Message from 'primevue/message'
import Tag from 'primevue/tag'
import ProviderTag from '@/components/ProviderTag.vue'
import UgosAlbumPicker from '@/components/UgosAlbumPicker.vue'
import ExpressionPathHelp from '@/components/ExpressionPathHelp.vue'
import OptionCard from '@/components/OptionCard.vue'
import CronHelp from '@/components/CronHelp.vue'
import CronExpressionBuilder from '@/components/CronExpressionBuilder.vue'
import { useFnosTargetPath } from '@/composables/useFnosTargetPath'
import { useUgosTargetPath } from '@/composables/useUgosTargetPath'
import { openFnosAppSetting } from '@/utils/fnosBridge'
import { parseCron } from '@/utils/cronBuilder'
import { DEFAULT_DOWNLOAD_PATH } from '@/utils/crontabForm'
import type { CloudProvider, CrontabSyncMode } from '@/__generated/model/enums'
import type { LocalCronForm } from '@/utils/crontabForm'

const props = defineProps<{
  visible: boolean
  isEditing: boolean
  saving: boolean
  form: LocalCronForm
  formErrors: Record<string, string>
  timeZones: ReadonlyArray<string>
  accountOptions: ReadonlyArray<{ label: string; value: number; provider?: CloudProvider }>
  formAlbumOptions: ReadonlyArray<{ label: string; value: number; recording?: boolean }>
  targetPathMountWarning: boolean
  defaultTargetPath?: string
  validateCronForm: (fields?: readonly string[]) => boolean
}>()

const emit = defineEmits<{
  (e: 'update:visible', value: boolean): void
  (e: 'submit'): void
}>()

const { t } = useI18n()

const visibleProxy = computed({
  get: () => props.visible,
  set: (value: boolean) => emit('update:visible', value),
})

const form = toRef(props, 'form')
const formErrors = toRef(props, 'formErrors')
const accountOptions = computed(() => [...props.accountOptions])
const selectedAccount = computed(() =>
  accountOptions.value.find((account) => account.value === form.value.accountId),
)
const formAlbumOptions = computed(() => [...props.formAlbumOptions])
const timeZones = computed(() => [...props.timeZones])

const steps = ['basic', 'scope', 'mode', 'schedule'] as const
type Step = (typeof steps)[number]
const step = ref<Step>('basic')
const slideDir = ref<'slide-left' | 'slide-right'>('slide-left')
const stepIndex = computed(() => steps.indexOf(step.value))
const isLastStep = computed(() => stepIndex.value === steps.length - 1)

const stepTitle = computed(() => t(`cronform.step.${step.value}`))

const stepFields: Partial<Record<Step, readonly string[]>> = {
  basic: ['name', 'accountId'],
  schedule: ['expression', 'timeZone', 'targetPath'],
}

const hasRecordingAlbum = computed(() =>
  form.value.albumIds.some((id) => formAlbumOptions.value.find((o) => o.value === id)?.recording),
)
const hasRecordingWithOtherAlbums = computed(
  () =>
    hasRecordingAlbum.value &&
    form.value.albumIds.some(
      (id) => !formAlbumOptions.value.find((o) => o.value === id)?.recording,
    ),
)

const isICloud = computed(() => selectedAccount.value?.provider === 'ICLOUD')
const canSubscribeCloudEvents = computed(
  () => selectedAccount.value?.provider === 'XIAOMI' && form.value.syncMode === 'CURSOR',
)
watch(
  [
    isICloud,
    hasRecordingAlbum,
    canSubscribeCloudEvents,
    () => form.value.config.checkSha1,
    () => form.value.config.subscribeCloudEvents,
  ],
  ([icloud, recording, canSubscribe], oldValues) => {
    if (recording && form.value.syncMode !== 'FULL') {
      form.value.syncMode = 'FULL'
    } else if (oldValues?.[1] && !recording && !props.isEditing && form.value.syncMode === 'FULL') {
      form.value.syncMode = 'CURSOR'
    }
    if (icloud && form.value.syncMode === 'TIMELINE') form.value.syncMode = 'CURSOR'
    if (!icloud && form.value.config.checkSha1) {
      form.value.config = { ...form.value.config, checkSha1: false }
    }
    if (!canSubscribe && form.value.config.subscribeCloudEvents) {
      form.value.config = { ...form.value.config, subscribeCloudEvents: false }
    }
  },
  { immediate: true },
)

const recommendedMode = computed<CrontabSyncMode>(() =>
  hasRecordingAlbum.value ? 'FULL' : 'CURSOR',
)

const syncModeCards = computed(() =>
  (
    [
      ['CURSOR', 'Cursor', 'pi-bolt'],
      ['TIMELINE', 'Timeline', 'pi-history'],
      ['FULL', 'Full', 'pi-database'],
    ] as const
  )
    .filter(([value]) => !isICloud.value || value !== 'TIMELINE')
    .map(([value, key, icon]) => ({
      value,
      icon,
      label: t(`cronform.advanced.syncMode${key}`),
      desc: t(`cronform.advanced.syncMode${key}Hint`),
      recommended: recommendedMode.value === value,
      disabled: hasRecordingAlbum.value && value !== 'FULL',
    })),
)

function goToStep(target: Step) {
  slideDir.value = steps.indexOf(target) > stepIndex.value ? 'slide-left' : 'slide-right'
  step.value = target
}

function nextStep() {
  const fields = stepFields[step.value]
  if (fields && !props.validateCronForm(fields)) return
  if (!isLastStep.value) goToStep(steps[stepIndex.value + 1]!)
}

function goBack() {
  if (stepIndex.value > 0) goToStep(steps[stepIndex.value - 1]!)
}

function selectSyncMode(mode: CrontabSyncMode) {
  if (hasRecordingAlbum.value && mode !== 'FULL') return
  form.value.syncMode = mode
  nextStep()
}

watch(formErrors, (errors) => {
  const keys = Object.keys(errors)
  if (!keys.length) return
  const target = steps.find((s) => keys.some((key) => stepFields[s]?.includes(key)))
  if (target && target !== step.value) goToStep(target)
})

// 仅切换路径输入的提示和帮助内容，提交时由 targetPath 本身是否含插值决定
const useExpressionPath = ref(false)
const targetPathOptions = {
  getTargetPath: () => form.value.config.targetPath,
  setTargetPath: (path: string) => {
    form.value.config = { ...form.value.config, targetPath: path }
  },
  isEditing: () => props.isEditing,
  visible: () => props.visible,
  useExpressionPath,
}

const {
  isFnos,
  pickingFolder: fnosPickingFolder,
  authorizingFolder: fnosAuthorizingFolder,
  displayPath: fnosDisplayPath,
  fixedPathUnauthorized: fnosFixedPathUnauthorized,
  pickFolder: handleFnosPickFolder,
  reauthorizePath: handleFnosReauthorizePath,
  authorizeParentFolder: handleFnosAuthorizeParentFolder,
  onDialogOpen: onFnosDialogOpen,
  onDialogClose: onFnosDialogClose,
} = useFnosTargetPath(targetPathOptions)

const {
  isUgos,
  ugosFolders,
  ugosRoot,
  validUgosPath,
  ugosSubfolder,
  selectUgosFolder,
  onDialogOpen: onUgosDialogOpen,
} = useUgosTargetPath(targetPathOptions)

const targetPathPlaceholder = computed(() => {
  if (isUgos.value) return t('ugos.pickFolder')
  const base = (props.defaultTargetPath ?? DEFAULT_DOWNLOAD_PATH).replace(/\/+$/, '') || '/'
  const suffix = '/${album}/${fileName}'
  if (base === '/') return useExpressionPath.value ? suffix : base
  return useExpressionPath.value ? `${base}${suffix}` : base
})
const activeHelp = ref<'cron' | 'expression' | null>(null)

const cronInputMode = ref<'visual' | 'raw'>('visual')
const cronInputModeOptions = computed(() => [
  { label: t('cronform.builder.modeVisual'), value: 'visual' },
  { label: t('cronform.builder.modeRaw'), value: 'raw' },
])
function onCronInputModeChange(mode: 'visual' | 'raw') {
  activeHelp.value = mode === 'raw' ? 'cron' : activeHelp.value === 'cron' ? null : activeHelp.value
}

function toggleHelp(kind: 'cron' | 'expression') {
  activeHelp.value = activeHelp.value === kind ? null : kind
}

function openHelp(kind: 'cron' | 'expression') {
  activeHelp.value = kind
}

const downloadToggles = ['downloadImages', 'downloadVideos', 'downloadAudios'] as const

const advancedToggles = computed(
  () =>
    [
      'rewriteExifTime',
      'skipExistingFile',
      'rewriteFileSystemTime',
      ...(isICloud.value ? (['checkSha1'] as const) : []),
    ] as const,
)

const concurrencyFields = [
  { key: 'fetchFromDbSize', max: 20, showConcurrencyError: true },
  { key: 'downloaders', max: 50 },
  { key: 'fileTimeWorkers', max: 50 },
  { key: 'verifiers', max: 50 },
  { key: 'exifProcessors', max: 50 },
] as const

function concurrencyHint(key: (typeof concurrencyFields)[number]['key']) {
  if (isUgos.value && key === 'downloaders') return t('cronform.concurrency.manualDownloadsHint')
  if (isUgos.value && key === 'exifProcessors') return t('cronform.concurrency.ugosExifHint')
  return t(`cronform.concurrency.${key}Hint`)
}

function closeDialog() {
  visibleProxy.value = false
}

watch(
  () => props.visible,
  (val) => {
    if (val) {
      step.value = 'basic'
      slideDir.value = 'slide-left'
      useExpressionPath.value = form.value.config.targetPath.includes('${')
      cronInputMode.value = parseCron(form.value.config.expression) ? 'visual' : 'raw'
      onFnosDialogOpen()
      onUgosDialogOpen()
      return
    }
    activeHelp.value = null
    onFnosDialogClose()
  },
  { immediate: true },
)
</script>

<template>
  <Dialog
    v-model:visible="visibleProxy"
    modal
    :class="[
      'transition-all duration-300',
      activeHelp ? 'w-full sm:w-130 lg:w-250' : 'w-full sm:w-130',
    ]"
  >
    <template #header>
      <div class="flex items-center gap-3 min-w-0">
        <span class="font-semibold truncate">{{
          props.isEditing ? t('cronform.title.edit') : t('cronform.title.create')
        }}</span>
        <div class="flex items-center gap-1.5 shrink-0">
          <span
            v-for="(s, i) in steps"
            :key="s"
            class="h-1.5 rounded-full transition-all duration-200"
            :class="[
              i === stepIndex
                ? 'w-4 bg-slate-700 dark:bg-slate-200'
                : i < stepIndex
                  ? 'w-1.5 bg-slate-400 dark:bg-slate-500'
                  : 'w-1.5 bg-slate-300 dark:bg-slate-600',
            ]"
          />
        </div>
        <span class="text-[13px] text-slate-500 dark:text-slate-400 truncate">{{ stepTitle }}</span>
      </div>
    </template>

    <div class="flex gap-8" :class="isUgos ? 'items-start' : 'items-stretch sm:max-h-[65vh]'">
      <div
        class="min-w-0 flex-1"
        :class="{ 'overflow-x-hidden sm:overflow-y-auto sm:pr-1': !isUgos }"
      >
        <Transition :name="slideDir" mode="out-in">
          <!-- 基本信息 -->
          <div v-if="step === 'basic'" key="basic" class="space-y-4 pt-2">
            <div class="space-y-2">
              <label class="block text-[13px] font-medium text-slate-500 dark:text-slate-400">{{
                t('common.field.name')
              }}</label>
              <InputText
                v-model="form.name"
                :placeholder="t('cronform.field.namePlaceholder')"
                class="w-full"
                autofocus
              />
              <div v-if="formErrors.name" class="text-[13px] text-red-600">
                {{ formErrors.name }}
              </div>
            </div>

            <div class="space-y-2">
              <label class="block text-[13px] font-medium text-slate-500 dark:text-slate-400">{{
                t('common.field.description')
              }}</label>
              <Textarea
                v-model="form.description"
                rows="3"
                autoResize
                :placeholder="t('common.field.optional')"
                class="w-full"
              />
            </div>

            <div class="space-y-2">
              <label class="block text-[13px] font-medium text-slate-500 dark:text-slate-400">{{
                t('cronform.field.account')
              }}</label>
              <Select
                v-model="form.accountId"
                :options="accountOptions"
                optionLabel="label"
                optionValue="value"
                :placeholder="t('cronform.field.accountPlaceholder')"
                class="w-full"
                :disabled="props.isEditing"
              >
                <template #value="slotProps">
                  <div v-if="selectedAccount" class="flex min-w-0 items-center gap-2">
                    <span class="truncate">{{ selectedAccount.label }}</span>
                    <ProviderTag :provider="selectedAccount.provider" class="shrink-0 text-xs" />
                  </div>
                  <span v-else>{{ slotProps.placeholder }}</span>
                </template>
                <template #option="{ option }">
                  <div class="flex min-w-0 items-center gap-2">
                    <span class="truncate">{{ option.label }}</span>
                    <ProviderTag :provider="option.provider" class="shrink-0 text-xs" />
                  </div>
                </template>
              </Select>
              <div v-if="formErrors.accountId" class="text-[13px] text-red-600">
                {{ formErrors.accountId }}
              </div>
              <div v-if="props.isEditing" class="text-[13px] text-slate-500 dark:text-slate-400">
                {{ t('cronform.field.accountLockedHint') }}
              </div>
            </div>
          </div>

          <!-- 同步范围 -->
          <div v-else-if="step === 'scope'" key="scope" class="space-y-4 pt-2">
            <div class="space-y-2">
              <UgosAlbumPicker v-if="isUgos" v-model="form.albumIds" :options="formAlbumOptions" />
              <template v-else>
                <label class="block text-[13px] font-medium text-slate-500 dark:text-slate-400">{{
                  t('cronform.field.albums')
                }}</label>
                <MultiSelect
                  v-model="form.albumIds"
                  :options="formAlbumOptions"
                  display="chip"
                  optionLabel="label"
                  optionValue="value"
                  :placeholder="t('cronform.field.albumsPlaceholder')"
                  class="w-full"
                  filter
                />
              </template>
              <Message
                v-if="hasRecordingWithOtherAlbums"
                severity="warn"
                variant="simple"
                icon="pi pi-exclamation-triangle"
              >
                <div class="text-[13px]">
                  {{ t('cronform.advanced.recordingFullOnlyHint') }}
                </div>
              </Message>
            </div>

            <div class="grid grid-cols-3 gap-2 sm:gap-4">
              <div
                v-for="field in downloadToggles"
                :key="field"
                class="flex items-center gap-2 text-[13px] text-slate-600 dark:text-slate-300"
              >
                <Checkbox v-model="form.config[field]" binary />
                <span>{{ t(`cronform.toggle.${field}`) }}</span>
              </div>
            </div>

            <Message severity="info" variant="simple" icon="pi pi-info-circle">
              <i18n-t keypath="cronform.notice.text" tag="div" class="text-[13px]">
                <template #records>
                  <span class="font-semibold">{{ t('cronform.notice.records') }}</span>
                </template>
                <template #independent>
                  <span class="font-semibold">{{ t('cronform.notice.independent') }}</span>
                </template>
                <template #impact>
                  <span class="font-semibold">{{ t('cronform.notice.impact') }}</span>
                </template>
                <template #sameAsset>
                  <span class="font-semibold">{{ t('cronform.notice.sameAsset') }}</span>
                </template>
                <template #status>
                  <span class="font-semibold">{{ t('cronform.notice.status') }}</span>
                </template>
                <template #judged>
                  <span class="font-semibold">{{ t('cronform.notice.judged') }}</span>
                </template>
              </i18n-t>
            </Message>
          </div>

          <!-- 同步模式 -->
          <div v-else-if="step === 'mode'" key="mode" class="flex flex-col gap-3 pt-2">
            <Message
              v-if="hasRecordingWithOtherAlbums"
              severity="warn"
              variant="simple"
              icon="pi pi-exclamation-triangle"
            >
              <div class="text-[13px]">
                {{ t('cronform.advanced.recordingFullOnlyHint') }}
              </div>
            </Message>
            <OptionCard
              v-for="card in syncModeCards"
              :key="card.value"
              :icon="card.icon"
              :label="card.label"
              :desc="card.desc"
              :selected="form.syncMode === card.value"
              :disabled="card.disabled"
              @click="selectSyncMode(card.value)"
            >
              <template v-if="card.recommended" #badge>
                <Tag
                  :value="t('cronform.badge.recommended')"
                  severity="success"
                  class="text-xs! px-1.5! py-0!"
                />
              </template>
            </OptionCard>
          </div>

          <!-- 调度与存储 -->
          <div v-else key="schedule" class="space-y-4 pt-2">
            <div class="flex items-center gap-2 text-[13px] text-slate-600 dark:text-slate-300">
              <Checkbox v-model="form.enabled" binary />
              <span>{{ t('cronform.toggle.enabled') }}</span>
            </div>

            <div v-if="form.enabled" class="space-y-4">
              <div class="space-y-2">
                <div class="flex items-center justify-between">
                  <label class="block text-[13px] font-medium text-slate-500 dark:text-slate-400">{{
                    t('cronform.field.expression')
                  }}</label>
                  <div class="flex items-center gap-2">
                    <SelectButton
                      v-model="cronInputMode"
                      :options="cronInputModeOptions"
                      optionLabel="label"
                      optionValue="value"
                      :allowEmpty="false"
                      size="small"
                      @update:model-value="onCronInputModeChange"
                    />
                    <Button
                      v-if="cronInputMode === 'raw'"
                      icon="pi pi-question-circle"
                      variant="text"
                      severity="secondary"
                      size="small"
                      class="w-6! h-6!"
                      @click="toggleHelp('cron')"
                    />
                  </div>
                </div>
                <CronExpressionBuilder
                  v-if="cronInputMode === 'visual'"
                  v-model="form.config.expression"
                />
                <template v-else>
                  <InputText
                    v-model="form.config.expression"
                    placeholder="0 0 23 * * ?"
                    class="w-full"
                    @focus="openHelp('cron')"
                  />
                  <div class="text-[13px] text-slate-500 dark:text-slate-400">
                    {{ t('cronform.field.expressionHint') }}<br />{{
                      t('cronform.field.expressionExample')
                    }}
                  </div>
                </template>

                <div v-if="formErrors.expression" class="text-[13px] text-red-600">
                  {{ formErrors.expression }}
                </div>
              </div>
              <div class="space-y-2">
                <label class="block text-[13px] font-medium text-slate-500 dark:text-slate-400">{{
                  t('cronform.field.timeZone')
                }}</label>
                <Select
                  v-model="form.config.timeZone"
                  :options="timeZones"
                  placeholder="Asia/Shanghai"
                  filter
                  class="w-full"
                />
                <div v-if="formErrors.timeZone" class="text-[13px] text-red-600">
                  {{ formErrors.timeZone }}
                </div>
              </div>

              <div
                v-if="canSubscribeCloudEvents"
                class="rounded-lg border border-slate-200 bg-slate-50/60 px-3.5 py-3 dark:border-slate-700 dark:bg-slate-800/40"
              >
                <div class="flex items-center justify-between gap-3">
                  <label
                    for="cron-subscribe-cloud-events"
                    class="flex items-center gap-2 text-[13px] font-medium text-slate-700 dark:text-slate-200 cursor-pointer select-none"
                  >
                    <i class="pi pi-cloud text-xs text-slate-500 dark:text-slate-400" />
                    <span>{{ t('cronform.toggle.subscribeCloudEvents') }}</span>
                  </label>
                  <ToggleSwitch
                    v-model="form.config.subscribeCloudEvents"
                    inputId="cron-subscribe-cloud-events"
                  />
                </div>
                <p class="mt-1.5 text-xs leading-relaxed text-slate-500 dark:text-slate-400">
                  {{ t('cronform.toggle.subscribeCloudEventsHint') }}
                </p>
              </div>
            </div>

            <div class="space-y-2 border-t border-slate-100 pt-4 dark:border-slate-800">
              <div class="flex items-center justify-between">
                <label class="block text-[13px] font-medium text-slate-500 dark:text-slate-400">{{
                  t('cronform.field.targetPath')
                }}</label>
                <div class="flex items-center gap-2">
                  <Button
                    v-if="useExpressionPath"
                    icon="pi pi-question-circle"
                    variant="text"
                    severity="secondary"
                    rounded
                    size="small"
                    class="w-6! h-6!"
                    @click="toggleHelp('expression')"
                  />
                  <span class="text-[13px] text-slate-500 dark:text-slate-400">{{
                    t('cronform.field.useExpressionPath')
                  }}</span>
                  <Checkbox
                    v-model="useExpressionPath"
                    binary
                    @update:model-value="
                      (checked: boolean) =>
                        checked
                          ? openHelp('expression')
                          : activeHelp === 'expression' && (activeHelp = null)
                    "
                  />
                </div>
              </div>
              <div v-if="isUgos" class="flex items-center gap-2">
                <Select
                  :model-value="ugosRoot"
                  :options="ugosFolders.options"
                  option-label="label"
                  option-value="path"
                  :placeholder="t('ugos.pickFolder')"
                  :aria-label="t('ugos.pickFolder')"
                  :disabled="!ugosFolders.paths.length"
                  class="min-w-0 flex-1"
                  @update:model-value="selectUgosFolder"
                />
                <Button
                  icon="pi pi-refresh"
                  severity="secondary"
                  outlined
                  :aria-label="t('common.action.refresh')"
                  :loading="ugosFolders.loading"
                  @click="ugosFolders.refresh()"
                />
              </div>
              <div
                v-if="isFnos && !useExpressionPath"
                class="flex flex-col gap-2 sm:flex-row sm:items-center"
              >
                <button
                  type="button"
                  :title="form.config.targetPath || undefined"
                  class="flex min-w-0 flex-1 items-center gap-2 rounded-md border border-slate-300 bg-slate-50/70 px-3 py-2 text-left text-sm transition-colors hover:border-slate-400 dark:border-slate-700 dark:bg-slate-800/50 dark:hover:border-slate-600"
                  @click="handleFnosPickFolder"
                >
                  <i class="pi pi-folder shrink-0 text-slate-500 dark:text-slate-400" />
                  <span
                    class="min-w-0 flex-1 break-all sm:truncate"
                    :class="
                      fnosDisplayPath
                        ? 'text-slate-800 dark:text-slate-100'
                        : 'text-slate-400 dark:text-slate-500'
                    "
                  >
                    {{ fnosDisplayPath || t('cronform.fnos.pickFolderPlaceholder') }}
                  </span>
                </button>
                <Button
                  :label="t('cronform.fnos.pickFolder')"
                  icon="pi pi-folder-open"
                  severity="secondary"
                  outlined
                  size="small"
                  class="w-full shrink-0 sm:w-auto"
                  :loading="fnosPickingFolder"
                  @click="handleFnosPickFolder"
                />
              </div>
              <InputText
                v-else-if="isUgos && !useExpressionPath && (ugosRoot || !form.config.targetPath)"
                v-model="ugosSubfolder"
                :disabled="!ugosRoot"
                :placeholder="t('ugos.subfolder')"
                :aria-label="t('ugos.subfolder')"
                class="w-full"
              />
              <InputText
                v-else
                v-model="form.config.targetPath"
                :placeholder="targetPathPlaceholder"
                class="w-full"
                @focus="useExpressionPath && openHelp('expression')"
              />
              <Message
                v-if="isUgos && !ugosFolders.loading && !ugosFolders.paths.length"
                severity="warn"
                variant="simple"
              >
                {{ ugosFolders.failed ? t('ugos.loadFailed') : t('ugos.noFolders') }}
              </Message>
              <div
                v-else-if="
                  isUgos && form.config.targetPath && !validUgosPath && !ugosFolders.loading
                "
                class="text-[13px] text-red-600"
              >
                {{ t('ugos.invalidPath') }}
              </div>
              <div
                v-else-if="formErrors.targetPath && (!isUgos || !ugosRoot)"
                class="text-[13px] text-red-600"
              >
                {{ formErrors.targetPath }}
              </div>
              <div v-if="isUgos" class="text-[13px] text-slate-500 dark:text-slate-400">
                {{ t('ugos.pathHint') }}
              </div>
              <div v-else class="text-[13px] text-slate-500 dark:text-slate-400">
                {{
                  useExpressionPath
                    ? isFnos
                      ? t('cronform.fnos.targetPathExpressionHint')
                      : t('cronform.field.targetPathExpressionHint')
                    : isFnos
                      ? t('cronform.fnos.targetPathHint')
                      : t('cronform.field.targetPathHint')
                }}
              </div>
              <Message
                v-if="fnosFixedPathUnauthorized"
                severity="warn"
                variant="simple"
                icon="pi pi-exclamation-triangle"
              >
                <div class="flex flex-wrap items-center justify-between gap-2 text-[13px]">
                  <span>{{ t('cronform.fnos.pathUnauthorizedWarning') }}</span>
                  <Button
                    :label="t('cronform.fnos.reauthorize')"
                    icon="pi pi-lock-open"
                    severity="warn"
                    text
                    size="small"
                    class="shrink-0 !py-0.5"
                    :loading="fnosAuthorizingFolder"
                    @click="handleFnosReauthorizePath"
                  />
                </div>
              </Message>
              <Message
                v-if="isFnos && useExpressionPath"
                severity="info"
                variant="simple"
                icon="pi pi-info-circle"
              >
                <div class="space-y-2 text-[13px]">
                  <div>{{ t('cronform.fnos.expressionAuthHint') }}</div>
                  <div class="flex flex-wrap items-center gap-2">
                    <Button
                      :label="t('cronform.fnos.authorizeParentFolder')"
                      icon="pi pi-folder-plus"
                      severity="secondary"
                      outlined
                      size="small"
                      :loading="fnosPickingFolder"
                      @click="handleFnosAuthorizeParentFolder"
                    />
                    <Button
                      :label="t('cronform.fnos.openAppSetting')"
                      icon="pi pi-cog"
                      severity="secondary"
                      text
                      size="small"
                      @click="openFnosAppSetting"
                    />
                  </div>
                </div>
              </Message>
              <Message
                v-if="props.targetPathMountWarning"
                severity="warn"
                variant="simple"
                icon="pi pi-exclamation-triangle"
              >
                <div class="text-[13px]">
                  {{ t('cronform.field.targetPathMountWarning') }}
                </div>
              </Message>
            </div>

            <div
              class="flex items-center gap-2 text-[13px] text-slate-600 dark:text-slate-300 pt-1"
            >
              <Checkbox v-model="form.config.notify" binary />
              <span>{{ t('cronform.toggle.notify') }}</span>
            </div>

            <Panel :header="t('cronform.advanced.title')" toggleable collapsed>
              <div class="grid grid-cols-1 sm:grid-cols-2 gap-4">
                <div v-for="field in advancedToggles" :key="field" class="space-y-1">
                  <div
                    class="flex items-center gap-2 text-[13px] text-slate-600 dark:text-slate-300"
                  >
                    <ToggleSwitch v-model="form.config[field]" />
                    <span>{{ t(`cronform.advanced.${field}`) }}</span>
                  </div>
                  <div class="text-[13px] text-slate-500 dark:text-slate-400">
                    {{ t(`cronform.advanced.${field}Hint`) }}
                  </div>
                </div>
              </div>

              <div v-if="form.config.rewriteExifTime" class="space-y-2 mt-3">
                <label class="block text-[13px] font-medium text-slate-500 dark:text-slate-400">{{
                  t('cronform.advanced.exifTimeZone')
                }}</label>
                <Select
                  v-model="form.config.rewriteExifTimeZone"
                  :options="timeZones"
                  placeholder="Asia/Shanghai"
                  filter
                  class="w-full"
                />
                <div class="text-[13px] text-slate-500 dark:text-slate-400">
                  {{ t('cronform.advanced.exifTimeZoneHint') }}
                </div>
              </div>

              <Panel :header="t('cronform.concurrency.title')" toggleable collapsed class="mt-4">
                <div v-if="isUgos" class="mb-4 space-y-1 text-[13px]">
                  <div class="flex items-center gap-2 text-slate-700 dark:text-slate-200">
                    <ToggleSwitch
                      v-model="form.config.adaptiveDownloads"
                      inputId="cron-adaptive-downloads"
                      class="shrink-0"
                    />
                    <label for="cron-adaptive-downloads" class="cursor-pointer font-medium">
                      {{ t('cronform.concurrency.adaptiveDownloads') }}
                    </label>
                  </div>
                  <p class="text-slate-500 dark:text-slate-400">
                    {{ t('cronform.concurrency.adaptiveDownloadsHint') }}
                  </p>
                </div>
                <div v-else class="text-[13px] text-slate-500 dark:text-slate-400 mb-4">
                  {{ t('cronform.concurrency.warning') }}
                </div>

                <div
                  class="grid grid-cols-1 gap-4"
                  :class="isUgos ? 'sm:grid-cols-2' : 'sm:grid-cols-3'"
                >
                  <div v-for="field in concurrencyFields" :key="field.key" class="space-y-2">
                    <label
                      :for="`cron-${field.key}`"
                      class="block text-[13px] font-medium text-slate-500 dark:text-slate-400"
                    >
                      {{
                        isUgos && field.key === 'downloaders'
                          ? t('cronform.concurrency.manualDownloads')
                          : t(`cronform.concurrency.${field.key}`)
                      }}
                    </label>
                    <InputNumber
                      v-model="form.config[field.key]"
                      :inputId="`cron-${field.key}`"
                      :disabled="
                        isUgos && field.key === 'downloaders' && form.config.adaptiveDownloads
                      "
                      :allowEmpty="!isUgos"
                      :min="1"
                      :max="field.max"
                      showButtons
                      buttonLayout="horizontal"
                      inputClass="w-12 text-center"
                      class="w-full"
                    >
                      <template>
                        <span class="pi pi-plus" />
                      </template>
                      <template>
                        <span class="pi pi-minus" />
                      </template>
                    </InputNumber>
                    <div class="text-[13px] text-slate-500 dark:text-slate-400">
                      {{ concurrencyHint(field.key) }}
                    </div>
                    <div
                      v-if="'showConcurrencyError' in field && formErrors.concurrency"
                      class="text-[13px] text-red-600"
                    >
                      {{ formErrors.concurrency }}
                    </div>
                  </div>
                </div>
              </Panel>
            </Panel>
          </div>
        </Transition>
      </div>

      <div
        v-if="activeHelp"
        class="hidden min-w-0 flex-1 border-l border-slate-100 pl-8 dark:border-slate-800 lg:block"
        :class="isUgos ? 'sticky top-0' : 'overflow-y-auto'"
      >
        <ExpressionPathHelp
          v-if="activeHelp === 'expression'"
          :ugos-root="ugosRoot || ugosFolders.paths[0]"
        />
        <CronHelp v-if="activeHelp === 'cron'" />
      </div>
    </div>

    <template #footer>
      <div class="flex w-full items-center sm:mt-2" :class="{ 'flex-wrap gap-y-2': isUgos }">
        <Button
          v-if="stepIndex > 0"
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
            @click="closeDialog"
          />
          <Button
            v-if="!isLastStep"
            :label="t('common.action.next')"
            icon="pi pi-arrow-right"
            iconPos="right"
            severity="primary"
            @click="nextStep"
          />
          <Button
            v-else
            :label="props.isEditing ? t('common.action.save') : t('common.action.create')"
            :loading="props.saving"
            :disabled="isUgos && !validUgosPath"
            severity="primary"
            @click="emit('submit')"
          />
        </div>
      </div>
    </template>
  </Dialog>
</template>
