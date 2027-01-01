<template>
  <div class="h-full overflow-y-auto pr-2 text-sm text-slate-600 dark:text-slate-300 space-y-5">
    <div class="space-y-2">
      <h3 class="font-medium text-slate-900 dark:text-slate-100">
        {{ t('help.expression.title') }}
      </h3>
      <i18n-t keypath="help.expression.intro" tag="p">
        <template #token>
          <code class="bg-slate-100 dark:bg-slate-800 px-1.5 py-0.5 rounded text-xs font-mono"
            >${...}</code
          >
        </template>
      </i18n-t>
      <p v-if="isUgos">{{ t('ugos.pathHint') }}</p>
      <ul v-else class="list-disc list-inside space-y-1.5 pl-1 text-[13px]">
        <i18n-t
          v-for="noteKey in ['fallbackNote', 'overrideNote']"
          :key="noteKey"
          :keypath="`help.expression.${noteKey}`"
          tag="li"
        >
          <template #field>
            <code class="bg-slate-100 dark:bg-slate-800 px-1.5 py-0.5 rounded text-xs font-mono">{{
              t('cronform.field.targetPath')
            }}</code>
          </template>
        </i18n-t>
      </ul>
    </div>

    <div class="space-y-2">
      <h3 class="font-medium text-slate-900 dark:text-slate-100">
        {{ t('help.expression.tokensTitle') }}
      </h3>

      <div class="space-y-3">
        <div>
          <h4 class="text-[13px] font-semibold text-slate-700 dark:text-slate-200 mb-2">
            {{ t('help.expression.basicTitle') }}
          </h4>
          <div class="grid grid-cols-2 gap-2.5 text-[13px]">
            <div
              v-for="token in basicTokens"
              :key="token"
              class="p-2 bg-slate-50 dark:bg-slate-900/40 rounded border border-slate-100 dark:border-slate-800"
            >
              <div class="font-mono text-blue-600 mb-0.5">{{ '${' + token + '}' }}</div>
              <div class="text-slate-500 dark:text-slate-400 text-[13px]">
                {{ t(`help.expression.token.${token}`) }}
              </div>
            </div>
          </div>
        </div>

        <div>
          <h4 class="text-[13px] font-semibold text-slate-700 dark:text-slate-200 mb-2">
            {{ t('help.expression.timeTitle') }}
          </h4>
          <div class="grid grid-cols-2 gap-2.5 text-[13px]">
            <div
              v-for="item in patternTokens"
              :key="item.key"
              class="p-2 bg-slate-50 dark:bg-slate-900/40 rounded border border-slate-100 dark:border-slate-800 col-span-2"
            >
              <div class="font-mono text-purple-600 mb-0.5">{{ item.label }}</div>
              <i18n-t
                :keypath="`help.expression.token.${item.key}`"
                tag="div"
                class="text-slate-500 dark:text-slate-400 text-[13px]"
              >
                <template #example>{{ item.example }}</template>
              </i18n-t>
            </div>
            <div
              v-for="token in epochTokens"
              :key="token"
              class="p-2 bg-slate-50 dark:bg-slate-900/40 rounded border border-slate-100 dark:border-slate-800"
            >
              <div class="font-mono text-blue-600 mb-0.5">{{ '${' + token + '}' }}</div>
              <div class="text-slate-500 dark:text-slate-400 text-[13px]">
                {{ t(`help.expression.token.${token}`) }}
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>

    <div class="space-y-2">
      <h3 class="font-medium text-slate-900 dark:text-slate-100">
        {{ t('help.expression.tipsTitle') }}
      </h3>
      <p>{{ t('help.expression.tipsIntro') }}</p>
      <ul class="list-disc list-inside space-y-1.5 pl-1 text-[13px]">
        <i18n-t keypath="help.expression.tipRecording" tag="li">
          <template #token>
            <code class="bg-slate-100 dark:bg-slate-800 px-1.5 py-0.5 rounded text-xs font-mono"
              >${assetId}</code
            >
          </template>
        </i18n-t>
        <i18n-t keypath="help.expression.tipOverwrite" tag="li">
          <template #misconfig>
            <span class="font-bold">{{ t('help.expression.misconfig') }}</span>
          </template>
        </i18n-t>
      </ul>
    </div>

    <div v-if="examples.length" class="space-y-2">
      <h3 class="font-medium text-slate-900 dark:text-slate-100">
        {{ t('help.expression.examplesTitle') }}
      </h3>
      <div class="space-y-3 text-[13px]">
        <div v-for="example in examples" :key="example.key">
          <div class="text-slate-500 dark:text-slate-400 mb-1">
            {{ t(`help.expression.examples.${example.key}`) }}
          </div>
          <code class="block w-full bg-slate-800 text-slate-200 p-2 rounded break-all">
            {{ example.code }}
          </code>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { storeToRefs } from 'pinia'
import { usePlatformStore } from '@/stores/platform'

const props = defineProps<{ ugosRoot?: string }>()
const { t } = useI18n()
const { isFnos, isUgos } = storeToRefs(usePlatformStore())

const basicTokens = [
  'album',
  'fileName',
  'fileStem',
  'fileExt',
  'assetType',
  'recordingTypeId',
  'recordingType',
  'title',
  'assetId',
  'size',
  'checksum',
  'crontabName',
  'crontabId',
  'historyId',
] as const

const patternTokens = [
  { key: 'takenPattern', label: '${taken_<pattern>}', example: '${taken_yyyy-MM}' },
  { key: 'downloadPattern', label: '${download_<pattern>}', example: '${download_yyyyMMdd}' },
] as const

const epochTokens = [
  'takenEpochMillis',
  'downloadEpochMillis',
  'takenEpochSeconds',
  'downloadEpochSeconds',
] as const

const examples = computed(() =>
  isUgos.value
    ? props.ugosRoot
      ? [
          { key: 'albumMonth', code: props.ugosRoot + '/${album}/${download_yyyyMM}/${fileName}' },
          {
            key: 'typeDate',
            code: props.ugosRoot + '/${assetType}/${taken_yyyy/MM}/${fileStem}.${fileExt}',
          },
        ]
      : []
    : isFnos.value
      ? [
          { key: 'albumMonth', code: '/vol1/1000/Photos/${album}/${download_YYYYMM}/${fileName}' },
          {
            key: 'typeDate',
            code: '/vol1/1000/Photos/${assetType}/${taken_yyyy/MM}/${fileStem}.${fileExt}',
          },
          { key: 'audioKeepNameFnos', code: '/vol1/1000/Recordings/${fileName}' },
        ]
      : [
          { key: 'albumMonth', code: '/data/${album}/${download_YYYYMM}/${fileName}' },
          { key: 'typeDate', code: '/data/${assetType}/${taken_yyyy/MM}/${fileStem}.${fileExt}' },
          { key: 'audioKeepName', code: 'Recordings/${fileName}' },
        ],
)
</script>
