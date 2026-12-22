<template>
  <div class="h-full overflow-y-auto pr-2 text-sm text-slate-600 dark:text-slate-300 space-y-5">
    <div class="space-y-2">
      <h3 class="font-medium text-slate-900 dark:text-slate-100">{{ t('help.cron.title') }}</h3>
      <p>
        {{ t('help.cron.intro') }}<span class="font-bold">{{ t('help.cron.notUnix') }}</span>
      </p>
    </div>

    <div class="space-y-2">
      <h3 class="font-medium text-slate-900 dark:text-slate-100">
        {{ t('help.cron.fieldsTitle') }}
      </h3>
      <div class="overflow-x-auto">
        <table class="w-full text-[13px] text-left">
          <thead
            class="text-slate-500 dark:text-slate-400 font-medium border-b border-slate-100 dark:border-slate-800"
          >
            <tr>
              <th class="py-1.5">{{ t('help.cron.fieldTable.field') }}</th>
              <th class="py-1.5">{{ t('help.cron.fieldTable.allowed') }}</th>
              <th class="py-1.5">{{ t('help.cron.fieldTable.special') }}</th>
            </tr>
          </thead>
          <tbody class="divide-y divide-slate-50 dark:divide-slate-800/60">
            <tr
              v-for="row in fieldRows"
              :key="row.fieldKey"
              :class="row.muted ? 'text-slate-500 dark:text-slate-400' : ''"
            >
              <td :class="row.muted ? 'py-1' : 'py-1.5'">
                {{ t(`help.cron.fieldTable.${row.fieldKey}`) }}
              </td>
              <td :class="row.muted ? 'py-1' : 'py-1.5'">
                {{ row.allowedKey ? t(`help.cron.fieldTable.${row.allowedKey}`) : row.allowed }}
              </td>
              <td :class="[row.muted ? 'py-1' : 'py-1.5', 'font-mono']">{{ row.special }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <div class="space-y-2">
      <h3 class="font-medium text-slate-900 dark:text-slate-100">
        {{ t('help.cron.specialTitle') }}
      </h3>
      <div class="grid grid-cols-2 gap-2.5 text-[13px]">
        <div
          v-for="item in specialSymbols"
          :key="item.key"
          class="p-2 bg-slate-50 dark:bg-slate-900/40 rounded border border-slate-100 dark:border-slate-800"
        >
          <div class="font-mono text-blue-600 mb-0.5">{{ item.symbol }}</div>
          <div class="text-slate-500 dark:text-slate-400 text-[13px]">
            {{ t(`help.cron.special.${item.key}`) }}
          </div>
        </div>
      </div>
    </div>

    <div class="space-y-2">
      <h3 class="font-medium text-slate-900 dark:text-slate-100">
        {{ t('help.cron.examplesTitle') }}
      </h3>
      <div class="space-y-3 text-[13px]">
        <div v-for="example in examples" :key="example.key">
          <div class="text-slate-500 dark:text-slate-400 mb-1">
            {{ t(`help.cron.examples.${example.key}`) }}
          </div>
          <code class="block w-full bg-slate-800 text-slate-200 p-2 rounded">
            {{ example.code }}
          </code>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { useI18n } from 'vue-i18n'

const { t } = useI18n()

const fieldRows: ReadonlyArray<{
  fieldKey: string
  allowed?: string
  allowedKey?: string
  special: string
  muted?: boolean
}> = [
  { fieldKey: 'second', allowed: '0-59', special: ', - * /' },
  { fieldKey: 'minute', allowed: '0-59', special: ', - * /' },
  { fieldKey: 'hour', allowed: '0-23', special: ', - * /' },
  { fieldKey: 'day', allowed: '1-31', special: ', - * ? / L W' },
  { fieldKey: 'month', allowedKey: 'monthValue', special: ', - * /' },
  { fieldKey: 'week', allowedKey: 'weekValue', special: ', - * ? / L #' },
  { fieldKey: 'yearOptional', allowedKey: 'yearValue', special: ', - * /', muted: true },
]

const specialSymbols = [
  { symbol: '*', key: 'asterisk' },
  { symbol: '?', key: 'question' },
  { symbol: '-', key: 'dash' },
  { symbol: ',', key: 'comma' },
  { symbol: '/', key: 'slash' },
  { symbol: 'L', key: 'l' },
] as const

const examples = [
  { key: 'daily', code: '0 0 23 * * ?' },
  { key: 'every30Minutes', code: '0 */30 * * * ?' },
  { key: 'monday', code: '0 0 1 ? * MON' },
  { key: 'monthly', code: '0 0 1 1 * ?' },
] as const
</script>
