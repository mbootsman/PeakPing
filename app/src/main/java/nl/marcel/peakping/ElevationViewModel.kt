package nl.marcel.peakping

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.IOException

class ElevationViewModel(application: Application) : AndroidViewModel(application) {

    init {
        LocationRepository.init(application)
    }

    /** Live position/elevation, shared with the floating overlay via [LocationRepository]. */
    val gpsState: StateFlow<GpsState> = LocationRepository.gpsState

    private val _pulseEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val pulseEvent: SharedFlow<Unit> = _pulseEvent.asSharedFlow()

    private val prefs = application.getSharedPreferences("peakping_prefs", Context.MODE_PRIVATE)

    private val _themeMode = MutableStateFlow(
        ThemeMode.valueOf(prefs.getString("theme_mode", ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name)
    )
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    fun setThemeMode(mode: ThemeMode) {
        _themeMode.value = mode
        prefs.edit().putString("theme_mode", mode.name).apply()
    }

    private val _unitSystem = MutableStateFlow(
        UnitSystem.valueOf(prefs.getString("unit_system", UnitSystem.METRIC.name) ?: UnitSystem.METRIC.name)
    )
    val unitSystem: StateFlow<UnitSystem> = _unitSystem.asStateFlow()

    fun setUnitSystem(system: UnitSystem) {
        _unitSystem.value = system
        prefs.edit().putString("unit_system", system.name).apply()
    }

    private val _showLabels = MutableStateFlow(prefs.getBoolean("show_labels", true))
    val showLabels: StateFlow<Boolean> = _showLabels.asStateFlow()

    fun setShowLabels(show: Boolean) {
        _showLabels.value = show
        prefs.edit().putBoolean("show_labels", show).apply()
    }

    private val _floatingWindowEnabled = MutableStateFlow(FloatingWindowService.isRunning)
    val floatingWindowEnabled: StateFlow<Boolean> = _floatingWindowEnabled.asStateFlow()

    fun setFloatingWindowEnabled(enabled: Boolean) {
        _floatingWindowEnabled.value = enabled
    }

    fun syncFloatingWindowState() {
        _floatingWindowEnabled.value = FloatingWindowService.isRunning
    }

    val updateInterval: StateFlow<UpdateInterval> = LocationRepository.updateInterval

    fun setUpdateInterval(interval: UpdateInterval) = LocationRepository.setUpdateInterval(interval)

    val hasBarometer: Boolean get() = LocationRepository.hasBarometer

    // ── Saved pins ────────────────────────────────────────────────────────────

    private val _savedPins = MutableStateFlow(
        pinsFromJson(prefs.getString("saved_pins", "[]") ?: "[]")
    )
    val savedPins: StateFlow<List<SavedPin>> = _savedPins.asStateFlow()

    private val _saveEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val saveEvent: SharedFlow<Unit> = _saveEvent.asSharedFlow()

    fun saveCurrentLocation(label: String) {
        val state = gpsState.value
        if (!state.locked) return
        val now = System.currentTimeMillis()
        val pin = SavedPin(
            id           = now,
            label        = label.ifBlank { state.locationName.ifEmpty { formatLat(state.lat) } },
            lat          = state.lat,
            lon          = state.lon,
            elevationM   = state.elevation,
            locationName = state.locationName,
            savedAt      = now,
        )
        val updated = _savedPins.value + pin
        updatePins(updated)
        _saveEvent.tryEmit(Unit)
        val backup = backupStatus.value
        if (!backup.enabled) {
            if (!prefs.getBoolean("backup_hint_hidden", false)) _backupNotice.value = BackupNotice(
                "Location saved in the app only. Turn on automatic backup to keep your locations if you uninstall PeakPing.",
                offerSetup = true,
                canHide = true
            )
        } else if (backup.failed) {
            showBackupFailed()
        }
    }

    private fun updatePins(updated: List<SavedPin>) {
        _savedPins.value = updated
        prefs.edit().putString("saved_pins", updated.toJson()).apply()
        PinBackup.write(updated)
    }

    fun renamePin(id: Long, newLabel: String) {
        val updated = _savedPins.value.map { if (it.id == id) it.copy(label = newLabel) else it }
        updatePins(updated)
    }

    fun deletePin(id: Long) {
        val updated = _savedPins.value.filter { it.id != id }
        updatePins(updated)
    }

    /** Merges imported pins, skipping any whose id already exists. Returns count of newly added pins. */
    fun importPins(imported: List<SavedPin>): Int {
        val existingIds = _savedPins.value.map { it.id }.toSet()
        val newPins = imported.filter { it.id !in existingIds }
        if (newPins.isEmpty()) return 0
        val updated = _savedPins.value + newPins
        updatePins(updated)
        return newPins.size
    }

    // ── Automatic backup ──────────────────────────────────────────────────────

    val backupStatus: StateFlow<BackupStatus> = PinBackup.status

    private val _backupNotice = MutableStateFlow<BackupNotice?>(null)
    val backupNotice: StateFlow<BackupNotice?> = _backupNotice.asStateFlow()

    private val _showBackupSetup = MutableStateFlow(false)
    val showBackupSetup: StateFlow<Boolean> = _showBackupSetup.asStateFlow()

    init {
        PinBackup.init(application, _savedPins.value)
        viewModelScope.launch {
            backupStatus.map { it.failed }.distinctUntilChanged().collect { failed ->
                if (failed) showBackupFailed()
            }
        }
    }

    private fun showBackupFailed() {
        _backupNotice.value = BackupNotice(
            "Automatic backup isn't working. Choose the backup file again.",
            offerSetup = true
        )
    }

    fun requestBackupSetup() { _showBackupSetup.value = true }

    fun dismissBackupSetup() { _showBackupSetup.value = false }

    fun dismissBackupNotice(notice: BackupNotice) {
        _backupNotice.compareAndSet(notice, null)
    }

    /** Stops the "backup is off" hint after saving. Messages about a failing backup still appear. */
    fun hideBackupHint(notice: BackupNotice) {
        prefs.edit().putBoolean("backup_hint_hidden", true).apply()
        dismissBackupNotice(notice)
    }

    /** Merges the pins already in [uri] before backing up to it, so a fresh install can't wipe a backup. */
    fun enableBackup(uri: Uri) {
        viewModelScope.launch {
            _backupNotice.value = try {
                val existing = PinBackup.readExisting(uri)
                PinBackup.enable(uri)
                val added = importPins(existing)
                // Also covers the case where the import changed nothing.
                if (added == 0) PinBackup.write(_savedPins.value)
                BackupNotice(
                    if (added == 0) "Automatic backup is on"
                    else "Automatic backup is on. $added location(s) restored."
                )
            } catch (_: IOException) {
                BackupNotice("That file can't be read or isn't a PeakPing backup. Nothing was changed.", offerSetup = true)
            } catch (_: SecurityException) {
                BackupNotice("That storage location doesn't support automatic backup. Choose another one.", offerSetup = true)
            }
        }
    }

    fun disableBackup() = PinBackup.disable()

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    private var updatesStarted = false

    fun startUpdates() {
        if (updatesStarted) return
        updatesStarted = LocationRepository.acquire()
    }

    fun stopUpdates() {
        if (!updatesStarted) return
        LocationRepository.release()
        updatesStarted = false
    }

    fun ping() {
        // Trigger the pulse animation; GPS + baro listeners keep data fresh
        _pulseEvent.tryEmit(Unit)
    }

    override fun onCleared() {
        super.onCleared()
        stopUpdates()
    }
}
