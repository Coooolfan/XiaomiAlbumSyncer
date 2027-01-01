import { createRouter, createWebHashHistory } from 'vue-router'
import type { RouteRecordRaw } from 'vue-router'
import { i18n } from '@/i18n'
import { usePlatformStore } from '@/stores/platform'
import { syncFnosWindowTitle } from '@/utils/fnosBridge'

const routes: RouteRecordRaw[] = [
  {
    path: '/',
    name: 'auth',
    component: () => import('../pages/AuthPage.vue'),
    meta: { titleKey: 'meta.title.auth' },
  },
  {
    path: '/dashboard',
    component: () => import('../layout/DashboardLayout.vue'),
    children: [
      { path: '', name: 'dashboard', redirect: { name: 'dashboard-setting' } },
      {
        path: 'setting',
        name: 'dashboard-setting',
        component: () => import('../pages/DashboardSettingPage.vue'),
        meta: { titleKey: 'meta.title.settings' },
      },
      {
        path: 'schedule',
        name: 'dashboard-schedule',
        component: () => import('../pages/DashboardSchedulePage.vue'),
        meta: { titleKey: 'meta.title.schedule' },
      },
    ],
  },
  {
    path: '/:pathMatch(.*)*',
    redirect: '/',
  },
]

const router = createRouter({
  history: createWebHashHistory(import.meta.env.BASE_URL),
  routes,
})

router.beforeEach(async (to) => {
  const platformStore = usePlatformStore()
  if (!platformStore.loaded) {
    await platformStore.ensureLoaded()
  }
  if (platformStore.ugosBlocked) return false
  if (platformStore.gatewayAuth && to.name === 'auth') {
    return { name: 'dashboard-schedule', replace: true }
  }
})

export function syncDocumentTitle(titleKey?: unknown): void {
  const platformStore = usePlatformStore()
  if (platformStore.isFnos) {
    const fnosTitle = i18n.global.t('meta.appNameFnos')
    document.title = fnosTitle
    syncFnosWindowTitle(fnosTitle)
    return
  }
  if (typeof titleKey === 'string') {
    document.title = i18n.global.t(titleKey)
  }
}

router.afterEach((to) => {
  syncDocumentTitle(to.meta?.titleKey)
})

export default router
