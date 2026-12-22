import { defineStore } from 'pinia'
import { api } from '@/ApiInstance'
import { useAsyncList } from '@/stores/createAsyncList'
import type { AlbumDto } from '@/__generated/model/dto'

type Album = AlbumDto['AlbumsController/DEFAULT_ALBUM']

function sortAlbums(list: ReadonlyArray<Album>): ReadonlyArray<Album> {
  return [...list].sort((a, b) => {
    if (a.shadow === b.shadow) return 0
    return a.shadow ? 1 : -1
  })
}

export const useAlbumsStore = defineStore('albums', () => {
  const {
    items: albums,
    loading,
    loaded,
    error,
    fetch: fetchAlbums,
    refresh: refreshAlbums,
    reset,
  } = useAsyncList<Album>(() => api.albumsController.listAlbums(), sortAlbums)

  async function refreshAlbumsForAccount(accountId: number) {
    const refreshedList = await api.albumsController.refreshAlbums({ accountId })
    const otherAccountAlbums = albums.value.filter((a) => a.account.id !== accountId)
    albums.value = sortAlbums([...otherAccountAlbums, ...refreshedList])
    loaded.value = true
    return albums.value.filter((a) => a.account.id === accountId)
  }

  return {
    albums,
    loading,
    loaded,
    error,
    fetchAlbums,
    refreshAlbums,
    refreshAlbumsForAccount,
    reset,
  }
})
