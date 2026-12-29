export interface SettingSectionMeta {
  key: string
  labelKey: string
  icon: string
}

export const SETTING_SECTION_GROUPS: Array<{ labelKey: string; items: SettingSectionMeta[] }> = [
  {
    labelKey: 'nav.groups.general',
    items: [
      { key: 'system', labelKey: 'nav.sections.system', icon: 'pi pi-wrench' },
      { key: 'appearance', labelKey: 'nav.sections.appearance', icon: 'pi pi-palette' },
      { key: 'notify', labelKey: 'nav.sections.notify', icon: 'pi pi-bell' },
    ],
  },
  {
    labelKey: 'nav.groups.security',
    items: [
      { key: 'accounts', labelKey: 'nav.sections.accounts', icon: 'pi pi-user' },
      { key: 'password', labelKey: 'nav.sections.password', icon: 'pi pi-lock' },
      { key: 'passkey', labelKey: 'nav.sections.passkey', icon: 'pi pi-shield' },
      { key: 'oidc', labelKey: 'nav.sections.oidc', icon: 'pi pi-id-card' },
    ],
  },
  {
    labelKey: 'nav.groups.integrations',
    items: [{ key: 'mcp', labelKey: 'nav.sections.mcp', icon: 'pi pi-key' }],
  },
  {
    labelKey: 'nav.groups.data',
    items: [{ key: 'import', labelKey: 'nav.sections.import', icon: 'pi pi-download' }],
  },
  {
    labelKey: 'nav.groups.about',
    items: [{ key: 'about', labelKey: 'nav.sections.about', icon: 'pi pi-heart' }],
  },
]

export const SETTING_SECTION_ITEMS = SETTING_SECTION_GROUPS.flatMap((g) => g.items)

export const SETTING_SECTION_KEYS = new Set(SETTING_SECTION_ITEMS.map((i) => i.key))

export const GATEWAY_AUTH_HIDDEN_SECTIONS = new Set(['password', 'passkey', 'oidc'])

export const FNOS_HIDDEN_SECTIONS = new Set(['import', 'mcp'])

export function getVisibleSettingSectionGroups(gatewayAuth: boolean, isFnos = false) {
  if (!gatewayAuth && !isFnos) return SETTING_SECTION_GROUPS
  return SETTING_SECTION_GROUPS.map((group) => ({
    ...group,
    items: group.items.filter(
      (item) =>
        (!gatewayAuth || !GATEWAY_AUTH_HIDDEN_SECTIONS.has(item.key)) &&
        (!isFnos || !FNOS_HIDDEN_SECTIONS.has(item.key)),
    ),
  })).filter((group) => group.items.length > 0)
}

export function getVisibleSettingSectionItems(gatewayAuth: boolean, isFnos = false) {
  return getVisibleSettingSectionGroups(gatewayAuth, isFnos).flatMap((g) => g.items)
}

export function getVisibleSettingSectionKeys(gatewayAuth: boolean, isFnos = false) {
  return new Set(getVisibleSettingSectionItems(gatewayAuth, isFnos).map((i) => i.key))
}

export const DEFAULT_SETTING_SECTION = 'system'
