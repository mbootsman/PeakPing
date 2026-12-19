package nl.marcel.peakping

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

data class BackupStatus(
    val enabled: Boolean = false,
    val fileName: String = "",
    val lastSuccess: Long = 0L,
    val failed: Boolean = false,
)

/**
 * Automatic backup of the saved pins to a user-chosen document (Storage Access Framework),
 * which survives uninstalling the app. Process-wide, so a write isn't cancelled when the
 * UI goes away. Once enabled, the app's own pins are the source of truth and the file is
 * overwritten on every change; callers must therefore merge [readExisting] before [enable].
 */
object PinBackup {
    const val DEFAULT_FILE_NAME = "peakping_locations.json"

    private const val KEY_URI = "backup_uri"
    private const val KEY_NAME = "backup_name"
    private const val KEY_LAST_SUCCESS = "backup_last_success"
    /** Set before each write and cleared on success, so an interrupted write is retried. */
    private const val KEY_DIRTY = "backup_dirty"
    private const val MAX_FILE_BYTES = 10 * 1024 * 1024
    private const val URI_FLAGS =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    // One write at a time, in order, so an older list can never replace a newer one.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val writeCount = AtomicInteger()

    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences

    private val _status = MutableStateFlow(BackupStatus())
    val status: StateFlow<BackupStatus> = _status.asStateFlow()

    private val uri: Uri? get() = prefs.getString(KEY_URI, null)?.let(Uri::parse)

    /** Restores the backup state and retries a write that failed or was interrupted. */
    fun init(context: Context, pins: List<SavedPin>) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences("peakping_prefs", Context.MODE_PRIVATE)
        val current = uri ?: return
        // Android's own cloud restore can bring back this setting without the file permission.
        val hasAccess = appContext.contentResolver.persistedUriPermissions
            .any { it.uri == current && it.isWritePermission }
        _status.value = BackupStatus(
            enabled = true,
            fileName = prefs.getString(KEY_NAME, null) ?: DEFAULT_FILE_NAME,
            lastSuccess = prefs.getLong(KEY_LAST_SUCCESS, 0L),
            failed = !hasAccess,
        )
        if (hasAccess && prefs.getBoolean(KEY_DIRTY, false)) write(pins)
    }

    /**
     * Pins already in [uri]; empty for a new file.
     * @throws IOException if the file can't be read or holds something other than PeakPing pins.
     */
    suspend fun readExisting(uri: Uri): List<SavedPin> = withContext(dispatcher) {
        val bytes = try {
            appContext.contentResolver.openInputStream(uri)?.use { it.readNBytes(MAX_FILE_BYTES + 1) }
        } catch (e: Exception) {
            throw IOException("Could not read backup", e)
        } ?: throw IOException("Could not open backup")
        if (bytes.size > MAX_FILE_BYTES) throw IOException("File too large")
        val text = bytes.decodeToString()
        if (text.isBlank()) emptyList()
        else pinsFromJsonOrNull(text) ?: throw IOException("Not a PeakPing backup")
    }

    /** Starts backing up to [newUri]. Throws [SecurityException] if lasting access isn't offered. */
    suspend fun enable(newUri: Uri) {
        val resolver = appContext.contentResolver
        val name = withContext(dispatcher) {
            resolver.takePersistableUriPermission(newUri, URI_FLAGS)
            displayName(newUri)
        }
        uri?.takeIf { it != newUri }?.let(::releaseAccess)
        prefs.edit()
            .putString(KEY_URI, newUri.toString())
            .putString(KEY_NAME, name)
            .remove(KEY_LAST_SUCCESS)
            .apply()
        _status.value = BackupStatus(enabled = true, fileName = name)
    }

    /** Stops backing up; the existing file is left in place. */
    fun disable() {
        uri?.let(::releaseAccess)
        prefs.edit()
            .remove(KEY_URI).remove(KEY_NAME).remove(KEY_LAST_SUCCESS).remove(KEY_DIRTY)
            .apply()
        _status.value = BackupStatus()
    }

    /** Queues a write of the full list. No-op while backup is off. */
    fun write(pins: List<SavedPin>) {
        val target = uri ?: return
        val writeId = writeCount.incrementAndGet()
        prefs.edit().putBoolean(KEY_DIRTY, true).apply()
        scope.launch {
            if (uri != target) return@launch
            val ok = try {
                val stream = appContext.contentResolver.openOutputStream(target, "wt")
                    ?: throw IOException("Could not open backup")
                stream.use { it.write(pins.toJson().toByteArray()) }
                true
            } catch (_: Exception) {
                // Providers are other apps and can throw anything: missing file, revoked access…
                false
            }
            if (uri != target) return@launch
            if (ok) {
                val now = System.currentTimeMillis()
                prefs.edit().apply {
                    putLong(KEY_LAST_SUCCESS, now)
                    if (writeCount.get() == writeId) putBoolean(KEY_DIRTY, false)
                }.apply()
                _status.update { it.copy(lastSuccess = now, failed = false) }
            } else {
                _status.update { it.copy(failed = true) }
            }
        }
    }

    private fun releaseAccess(uri: Uri) {
        try {
            appContext.contentResolver.releasePersistableUriPermission(uri, URI_FLAGS)
        } catch (_: SecurityException) {
            // Access was already gone.
        }
    }

    private fun displayName(uri: Uri): String = try {
        appContext.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: Exception) {
        null
    } ?: DEFAULT_FILE_NAME
}
