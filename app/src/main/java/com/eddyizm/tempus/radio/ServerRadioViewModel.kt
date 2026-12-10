package com.eddyizm.tempus.radio

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.eddyizm.tempus.util.Preferences

/**
 * Activity-scoped ViewModel holding the "Server radio stations" list.
 *
 * Scoped by `(serverId, activeMusicFolderId, dayOfYear)` so ordinary tab switches reuse the cached
 * stations, while server switches, music-folder changes, or a new day automatically invalidate and
 * reload cleanly without leaking stale in-flight responses.
 */
class ServerRadioViewModel @JvmOverloads constructor(
    application: Application,
    private val repository: ServerRadioRepository = ServerRadioRepository(),
    private val scopeProvider: () -> ScopeKey = { currentScopeKey() },
) : AndroidViewModel(application) {

    data class ScopeKey(
        val serverId: String?,
        val musicFolderId: String?,
        val date: ServerRadioDate,
    )

    private val stationsLiveData = MutableLiveData<List<ServerRadioStation>>()
    private var loadedScope: ScopeKey? = null
    private var hasLoadedValue: Boolean = false
    private var activeLoad: ServerRadioRepository.CancellableRequest? = null
    private var loadGeneration: Long = 0L

    fun getStations(): LiveData<List<ServerRadioStation>> {
        ensureLoaded(force = false)
        return stationsLiveData
    }

    fun reloadIfScopeChanged() {
        ensureLoaded(force = false)
    }

    fun refresh() {
        ensureLoaded(force = true)
    }

    private fun ensureLoaded(force: Boolean) {
        val targetScope = scopeProvider()
        if (!force && loadedScope == targetScope && hasLoadedValue) {
            return
        }

        activeLoad?.cancel()
        loadedScope = targetScope
        hasLoadedValue = false
        val generation = ++loadGeneration

        activeLoad = repository.loadStations(targetScope.date) { stations ->
            if (generation == loadGeneration && loadedScope == targetScope) {
                hasLoadedValue = true
                stationsLiveData.postValue(stations)
            }
        }
    }

    override fun onCleared() {
        activeLoad?.cancel()
        activeLoad = null
        super.onCleared()
    }

    companion object {
        fun currentScopeKey(): ScopeKey = ScopeKey(
            serverId = Preferences.getServerId(),
            musicFolderId = Preferences.getActiveMusicFolderId(),
            date = ServerRadioDate.today(),
        )
    }
}
