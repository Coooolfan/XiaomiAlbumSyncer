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
import ExpressionPathHelp from '@/components/ExpressionPathHelp.vue'
import OptionCard from '@/components/OptionCard.vue'
import CronHelp from '@/components/CronHelp.vue'
import CronExpressionBuilder from '@/components/CronExpressionBuilder.vue'
import { parseCron } from '@/utils/cronBuilder'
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

const isICloud = computed(() => selectedAccount.value?.provider === 'ICLOUD')
const canSubscribeCloudEvents = computed(
  () => selectedAccount.value?.provider === 'XIAOMI' && form.value.syncMode === 'CURSOR',
)
watch(
  [
    isICloud,
    canSubscribeCloudEvents,
    () => form.value.config.checkSha1,
    () => form.value.config.subscribeCloudEvents,
  ],
  ([icloud, canSubscribe]) => {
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
  isICloud.value ? 'CURSOR' : hasRecordingAlbum.value ? 'FULL' : 'TIMELINE',
)

const syncModeCards = computed(() =>
  (
    [
      ['FULL', 'Full', 'pi-database'],
      ['TIMELINE', 'Timeline', 'pi-history'],
      ['CURSOR', 'Cursor', 'pi-bolt'],
    ] as const
  )
    .filter(([value]) => !isICloud.value || value !== 'TIMELINE')
    .map(([value, key, icon]) => ({
      value,
      icon,
      label: t(`cronform.advanced.syncMode${key}`),
      desc: t(`cronform.advanced.syncMode${key}Hint`),
      badge:
        value === 'CURSOR'
          ? ('beta' as const)
          : recommendedMode.value === value
            ? ('recommended' as const)
            : null,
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
const showExpressionHelp = ref(false)
const showCronHelp = ref(false)

const cronInputMode = ref<'visual' | 'raw'>('visual')
const cronInputModeOptions = computed(() => [
  { label: t('cronform.builder.modeVisual'), value: 'visual' },
  { label: t('cronform.builder.modeRaw'), value: 'raw' },
])
function onCronInputModeChange(mode: 'visual' | 'raw') {
  if (mode === 'raw') openCronHelp()
  else showCronHelp.value = false
}

function toggleCronHelp() {
  showCronHelp.value = !showCronHelp.value
  if (showCronHelp.value) showExpressionHelp.value = false
}

function toggleExpressionHelp() {
  showExpressionHelp.value = !showExpressionHelp.value
  if (showExpressionHelp.value) showCronHelp.value = false
}

function openCronHelp() {
  showCronHelp.value = true
  showExpressionHelp.value = false
}

function openExpressionHelp() {
  showExpressionHelp.value = true
  showCronHelp.value = false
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
      return
    }
    showExpressionHelp.value = false
    showCronHelp.value = false
  },
)
</script>

<template>
  <Dialog
    v-model:visible="visibleProxy"
    modal
    :class="[
      'transition-all duration-300',
      showExpressionHelp || showCronHelp ? 'w-full sm:w-250' : 'w-full sm:w-130',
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

    <div class="flex gap-8 items-stretch max-h-[65vh]">
      <div class="flex-1 min-w-0 overflow-x-hidden overflow-y-auto pr-1">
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
            </div>

            <div class="grid grid-cols-3 gap-4">
              <div class="flex items-center gap-2 text-[13px] text-slate-600 dark:text-slate-300">
                <Checkbox v-model="form.config.downloadImages" binary />
                <span>{{ t('cronform.toggle.downloadImages') }}</span>
              </div>
              <div class="flex items-center gap-2 text-[13px] text-slate-600 dark:text-slate-300">
                <Checkbox v-model="form.config.downloadVideos" binary />
                <span>{{ t('cronform.toggle.downloadVideos') }}</span>
              </div>
              <div class="flex items-center gap-2 text-[13px] text-slate-600 dark:text-slate-300">
                <Checkbox v-model="form.config.downloadAudios" binary />
                <span>{{ t('cronform.toggle.downloadAudios') }}</span>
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
            <OptionCard
              v-for="card in syncModeCards"
              :key="card.value"
              :icon="card.icon"
              :label="card.label"
              :desc="card.desc"
              :selected="form.syncMode === card.value"
              @click="selectSyncMode(card.value)"
            >
              <template v-if="card.badge" #badge>
                <Tag
                  :value="t(`cronform.badge.${card.badge}`)"
                  :severity="card.badge === 'beta' ? 'warn' : 'success'"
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
                      @click="toggleCronHelp"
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
                    @focus="openCronHelp"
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
                    @click="toggleExpressionHelp"
                  />
                  <span class="text-[13px] text-slate-500 dark:text-slate-400">{{
                    t('cronform.field.useExpressionPath')
                  }}</span>
                  <Checkbox
                    v-model="useExpressionPath"
                    binary
                    @update:model-value="
                      (checked: boolean) =>
                        checked ? openExpressionHelp() : (showExpressionHelp = false)
                    "
                  />
                </div>
              </div>
              <InputText
                v-model="form.config.targetPath"
                :placeholder="
                  useExpressionPath ? '/app/download/${album}/${fileName}' : '/app/download'
                "
                class="w-full"
                @focus="useExpressionPath && openExpressionHelp()"
              />
              <div v-if="formErrors.targetPath" class="text-[13px] text-red-600">
                {{ formErrors.targetPath }}
              </div>
              <div class="text-[13px] text-slate-500 dark:text-slate-400">
                {{
                  useExpressionPath
                    ? t('cronform.field.targetPathExpressionHint')
                    : t('cronform.field.targetPathHint')
                }}
              </div>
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
                <div class="space-y-1">
                  <div
                    class="flex items-center gap-2 text-[13px] text-slate-600 dark:text-slate-300"
                  >
                    <ToggleSwitch v-model="form.config.rewriteExifTime" />
                    <span>{{ t('cronform.advanced.rewriteExifTime') }}</span>
                  </div>
                  <div class="text-[13px] text-slate-500 dark:text-slate-400">
                    {{ t('cronform.advanced.rewriteExifTimeHint') }}
                  </div>
                </div>
                <div class="space-y-1">
                  <div
                    class="flex items-center gap-2 text-[13px] text-slate-600 dark:text-slate-300"
                  >
                    <ToggleSwitch v-model="form.config.skipExistingFile" />
                    <span>{{ t('cronform.advanced.skipExistingFile') }}</span>
                  </div>
                  <div class="text-[13px] text-slate-500 dark:text-slate-400">
                    {{ t('cronform.advanced.skipExistingFileHint') }}
                  </div>
                </div>
                <div class="space-y-1">
                  <div
                    class="flex items-center gap-2 text-[13px] text-slate-600 dark:text-slate-300"
                  >
                    <ToggleSwitch v-model="form.config.rewriteFileSystemTime" />
                    <span>{{ t('cronform.advanced.rewriteFileSystemTime') }}</span>
                  </div>
                  <div class="text-[13px] text-slate-500 dark:text-slate-400">
                    {{ t('cronform.advanced.rewriteFileSystemTimeHint') }}
                  </div>
                </div>
                <div v-if="isICloud" class="space-y-1">
                  <div
                    class="flex items-center gap-2 text-[13px] text-slate-600 dark:text-slate-300"
                  >
                    <ToggleSwitch v-model="form.config.checkSha1" />
                    <span>{{ t('cronform.advanced.checkSha1') }}</span>
                  </div>
                  <div class="text-[13px] text-slate-500 dark:text-slate-400">
                    {{ t('cronform.advanced.checkSha1Hint') }}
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
                <div class="text-[13px] text-slate-500 dark:text-slate-400 mb-4">
                  {{ t('cronform.concurrency.warning') }}
                </div>

                <div class="grid grid-cols-2 sm:grid-cols-3 gap-4">
                  <div class="space-y-2">
                    <label
                      class="block text-[13px] font-medium text-slate-500 dark:text-slate-400"
                      >{{ t('cronform.concurrency.fetchFromDbSize') }}</label
                    >
                    <InputNumber
                      v-model="form.config.fetchFromDbSize"
                      :min="1"
                      :max="20"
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
                      {{ t('cronform.concurrency.fetchFromDbSizeHint') }}
                    </div>
                    <div v-if="formErrors.concurrency" class="text-[13px] text-red-600">
                      {{ formErrors.concurrency }}
                    </div>
                  </div>

                  <div class="space-y-2">
                    <label
                      class="block text-[13px] font-medium text-slate-500 dark:text-slate-400"
                      >{{ t('cronform.concurrency.downloaders') }}</label
                    >
                    <InputNumber
                      v-model="form.config.downloaders"
                      :min="1"
                      :max="50"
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
                      {{ t('cronform.concurrency.downloadersHint') }}
                    </div>
                  </div>

                  <div class="space-y-2">
                    <label
                      class="block text-[13px] font-medium text-slate-500 dark:text-slate-400"
                      >{{ t('cronform.concurrency.fileTimeWorkers') }}</label
                    >
                    <InputNumber
                      v-model="form.config.fileTimeWorkers"
                      :min="1"
                      :max="50"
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
                      {{ t('cronform.concurrency.fileTimeWorkersHint') }}
                    </div>
                  </div>

                  <div class="space-y-2">
                    <label
                      class="block text-[13px] font-medium text-slate-500 dark:text-slate-400"
                      >{{ t('cronform.concurrency.verifiers') }}</label
                    >
                    <InputNumber
                      v-model="form.config.verifiers"
                      :min="1"
                      :max="50"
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
                      {{ t('cronform.concurrency.verifiersHint') }}
                    </div>
                  </div>

                  <div class="space-y-2">
                    <label
                      class="block text-[13px] font-medium text-slate-500 dark:text-slate-400"
                      >{{ t('cronform.concurrency.exifProcessors') }}</label
                    >
                    <InputNumber
                      v-model="form.config.exifProcessors"
                      :min="1"
                      :max="50"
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
                      {{ t('cronform.concurrency.exifProcessorsHint') }}
                    </div>
                  </div>
                </div>
              </Panel>
            </Panel>
          </div>
        </Transition>
      </div>

      <div
        v-if="showExpressionHelp || showCronHelp"
        class="flex-1 border-l border-slate-100 dark:border-slate-800 pl-8 hidden lg:block min-w-0 overflow-y-auto"
      >
        <ExpressionPathHelp v-if="showExpressionHelp" />
        <CronHelp v-if="showCronHelp" />
      </div>
    </div>

    <template #footer>
      <div class="flex items-center w-full mt-4">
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
            severity="primary"
            @click="emit('submit')"
          />
        </div>
      </div>
    </template>
  </Dialog>
</template>
