import { defineStore } from 'pinia'
import { api } from '@/ApiInstance'
import { useAsyncList } from '@/stores/createAsyncList'
import type { ProviderAccountDto } from '@/__generated/model/dto'
import type { XiaomiAccountInput } from '@/__generated/model/static'

type Account = ProviderAccountDto['ProviderAccountController/DEFAULT_PROVIDER_ACCOUNT']

export const useAccountsStore = defineStore('accounts', () => {
  const {
    items: accounts,
    loading,
    loaded,
    error,
    fetch: fetchAccounts,
    refresh: refreshAccounts,
    reset,
  } = useAsyncList<Account>(() => api.providerAccountController.listAll())

  async function createAccount(body: XiaomiAccountInput) {
    const created = await api.providerAccountController.create({ body })
    await refreshAccounts()
    return created
  }

  async function updateAccount(id: number, body: XiaomiAccountInput) {
    const updated = await api.providerAccountController.update({ id, body })
    await refreshAccounts()
    return updated
  }

  async function deleteAccount(id: number) {
    await api.providerAccountController.delete({ id })
    await refreshAccounts()
  }

  return {
    accounts,
    loading,
    loaded,
    error,
    fetchAccounts,
    refreshAccounts,
    createAccount,
    updateAccount,
    deleteAccount,
    reset,
  }
})
