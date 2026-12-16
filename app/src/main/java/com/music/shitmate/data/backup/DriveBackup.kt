package com.music.shitmate.data.backup

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.edit
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.music.shitmate.data.stats.Backup
import com.music.shitmate.data.stats.ListeningAccountScope
import com.music.shitmate.data.stats.ListeningRecorder
import com.music.shitmate.data.stats.ListeningStats
import com.music.shitmate.data.stats.PeerListening
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** How often this phone syncs on its own. */
enum class BackupFrequency(val days: Long) {
    OFF(0),
    DAILY(1),
    WEEKLY(7),
    MONTHLY(30),
}

/**
 * Settings → Backup and Restore → Google Drive backup: this phone's listening and
 * settings kept in the listener's Drive under a device of its own, and every
 * other device's listening brought back down to add into the Replay. See
 * [ReplaySync] for how that merges without counting anything twice.
 *
 * Its own preference file rather than AppSettings', for two reasons. A restore
 * replaces AppSettings wholesale, and must not also sign this phone out of
 * Drive, change which device it is, or reset its schedule. And the grant and
 * the identity belong to this install: Auto Backup leaves the file out (see
 * backup_rules.xml), so a reinstall asks which device it is rather than
 * silently writing as one another phone may still be using.
 *
 * Runs started from the screen go on this object's own scope, so they begin
 * the moment the button is pressed and survive leaving the page; the schedule
 * goes through [DriveBackupWorker]. One [Mutex] keeps them from overlapping.
 */
object DriveBackup {

    data class Settings(
        /** The Google account syncing to, or null before one is connected. */
        val account: String? = null,
        val accountName: String? = null,
        val frequency: BackupFrequency = BackupFrequency.DAILY,
        /** Also over mobile data; off, the schedule waits for Wi-Fi. */
        val overCellular: Boolean = false,
        val lastSyncAt: Long = 0L,
        /** Why the last attempt failed, until one succeeds. */
        val lastError: String? = null,
        /** The grant has gone — revoked, or the account removed — and only the screen can ask again. */
        val needsSignIn: Boolean = false,
        val identity: DeviceIdentity = DeviceIdentity(installId = ""),
        /** Set when another phone restored as this one and it carried on under this name. */
        val forkedTo: String? = null,
    ) {
        /** Connected, but not yet told which device this phone is. */
        val needsDevice: Boolean get() = account != null && identity.deviceId == null
    }

    /** What is happening right now, for the progress bar. */
    sealed interface Progress {
        data object Idle : Progress
        data class Running(val step: ReplaySync.Step) : Progress
    }

    /** The devices in Drive, as last looked up. */
    sealed interface Devices {
        data object Unknown : Devices
        data object Checking : Devices
        data class Loaded(val list: List<RemoteDevice>) : Devices
        data class Failed(val message: String) : Devices
    }

    /** How the last run started from the screen went, shown on it once. */
    sealed interface Result {
        data class Synced(val uploaded: Int, val downloaded: Int) : Result
        data class Restored(val summary: Backup.Summary, val device: String) : Result
        data class Failed(val message: String, val restoring: Boolean) : Result
    }

    /** One-time Google Drive consent sheet waiting for an active Activity to launch. */
    data class PendingConsent(
        val email: String,
        val intent: PendingIntent,
    )

    /** The grant has gone; the run stops and the screen asks again. */
    class NeedsSignIn : Exception("Sign in to Google Drive again to continue")

    private const val PREFS = "shitmate_drive_backup"
    private const val KEY_ACCOUNT = "account"
    private const val KEY_ACCOUNT_NAME = "account_name"
    private const val KEY_FREQUENCY = "frequency"
    private const val KEY_CELLULAR = "over_cellular"
    private const val KEY_LAST_SYNC = "last_sync_at"
    private const val KEY_LAST_PULL = "last_pull_at"
    private const val KEY_LAST_ERROR = "last_error"
    private const val KEY_NEEDS_SIGN_IN = "needs_sign_in"
    private const val KEY_INSTALL_ID = "install_id"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_ADOPTED_AT = "adopted_manifest_at"
    private const val KEY_FORKED_TO = "forked_to"
    private const val KEY_USER_DISCONNECTED = "user_disconnected"

    private const val PERIODIC_WORK = "drive_sync"
    private const val CATCH_UP_WORK = "drive_sync_catch_up"
    internal const val KEY_PUSH = "push"

    /** Foreground sync cooldown so opening the app picks up other devices promptly. */
    private val FOREGROUND_SYNC_COOLDOWN_MS = TimeUnit.SECONDS.toMillis(30)
    /** Opening Library/Replay checks Drive if older than this. */
    private val REPLAY_OPEN_COOLDOWN_MS = TimeUnit.SECONDS.toMillis(15)
    /** Maximum cadence for background pushes during uninterrupted playback. */
    private val PLAYING_SYNC_INTERVAL_MS = TimeUnit.MINUTES.toMillis(2)
    /** Short debounce after playback stops/pauses so rapid skips coalesce. */
    private val STOP_SYNC_DEBOUNCE_MS = TimeUnit.SECONDS.toMillis(4)

    private lateinit var prefs: SharedPreferences
    private lateinit var appContext: Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val running = Mutex()
    private val consentDismissedThisSession = ConcurrentHashMap.newKeySet<String>()
    private val autoConnectAttempted = ConcurrentHashMap.newKeySet<String>()
    private val dirtyAccounts = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var lastWriteSyncAttemptAt = 0L
    private var stopDebounceJob: Job? = null
    private var accountConnectJob: Job? = null

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    private val _progress = MutableStateFlow<Progress>(Progress.Idle)
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    private val _devices = MutableStateFlow<Devices>(Devices.Unknown)
    val devices: StateFlow<Devices> = _devices.asStateFlow()

    private val _result = MutableStateFlow<Result?>(null)
    val result: StateFlow<Result?> = _result.asStateFlow()

    private val _pendingConsent = MutableStateFlow<PendingConsent?>(null)
    val pendingConsent: StateFlow<PendingConsent?> = _pendingConsent.asStateFlow()

    /**
     * Reads the settings and keeps the schedule in step with them. Off — no
     * account, no device, or no frequency — this never touches WorkManager on
     * launch. Also pulls & pushes promptly when the app comes to the front,
     * leaves to the background, or finishes playback.
     */
    fun init(app: Application) {
        appContext = app
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        migrateLegacyAccountPrefs(app)
        _settings.value = read()
        if (_settings.value.identity.installId.isEmpty()) {
            save { it.copy(identity = it.identity.copy(installId = UUID.randomUUID().toString())) }
        }
        ListeningStats.onLocalWrite = { writtenEmail ->
            val target = ListeningAccountScope.normalizeEmail(writtenEmail) ?: _settings.value.account
            if (target != null) {
                dirtyAccounts.add(target)
                onLocalListeningWritten(app, target)
            }
        }
        ListeningRecorder.onStoppedListener = {
            notifyPlaybackStopped(app)
        }
        scope.launch {
            var firstLook = true
            settings
                .map { Triple(it.account != null && !it.needsDevice, it.frequency, it.overCellular) }
                .distinctUntilChanged()
                .collect { (ready, frequency, cellular) ->
                    if (ready && frequency != BackupFrequency.OFF) {
                        schedule(app, frequency, cellular, replace = !firstLook)
                    } else if (!firstLook) {
                        WorkManager.getInstance(app).cancelUniqueWork(PERIODIC_WORK)
                    }
                    firstLook = false
                }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                val s = _settings.value
                val acct = s.account ?: return
                if (s.needsDevice || s.needsSignIn) return
                val lastPull = prefs.getLong(accountKey(acct, KEY_LAST_PULL), 0L)
                if (System.currentTimeMillis() - lastPull < FOREGROUND_SYNC_COOLDOWN_MS) return
                syncInBackground(app, push = true)
            }

            override fun onStop(owner: LifecycleOwner) {
                ListeningStats.flush()
                val s = _settings.value
                val acct = s.account ?: return
                if (s.needsDevice || s.needsSignIn) return
                if (acct in dirtyAccounts) {
                    enqueueCatchUpWork(app, s.overCellular, push = true)
                }
            }
        })
    }

    /** The legacy Google Drive account email stored before multi-account scoping, if any. */
    fun legacyConnectedEmail(): String? {
        if (!this::prefs.isInitialized) return null
        return ListeningAccountScope.normalizeEmail(prefs.getString(KEY_ACCOUNT, null))
    }

    fun dismissPendingConsent(email: String) {
        ListeningAccountScope.normalizeEmail(email)?.let { consentDismissedThisSession.add(it) }
        if (_pendingConsent.value?.email.equals(email, ignoreCase = true)) {
            _pendingConsent.value = null
        }
    }

    /**
     * Aligns listening storage and Drive sync with the active YouTube Music
     * Gmail account [rawEmail] (or signs out of Drive sync when null).
     */
    fun onAppAccountChanged(
        context: Context,
        rawEmail: String?,
        allowConsentPrompt: Boolean = true,
        clearUserOptOut: Boolean = false,
    ) {
        val app = context.applicationContext
        val email = ListeningAccountScope.normalizeEmail(rawEmail)
        ListeningStats.setAccount(email)
        if (!this::prefs.isInitialized) return

        val currentEmail = ListeningAccountScope.normalizeEmail(_settings.value.account)
        if (email != null && currentEmail == email && !clearUserOptOut) {
            val current = _settings.value
            when {
                accountConnectJob?.isActive == true -> return
                !current.needsSignIn && !current.needsDevice -> {
                    syncIfStale(app, maxAgeMs = FOREGROUND_SYNC_COOLDOWN_MS)
                    return
                }
                !current.needsSignIn && current.needsDevice -> {
                    chooseNewDevice(app)
                    return
                }
                current.needsSignIn && current.lastError != null && email in autoConnectAttempted -> return
            }
        }

        accountConnectJob?.cancel()
        _pendingConsent.value = null

        if (email == null) {
            _devices.value = Devices.Unknown
            _result.value = null
            save {
                Settings(
                    frequency = it.frequency,
                    overCellular = it.overCellular,
                    identity = DeviceIdentity(installId = it.identity.installId),
                )
            }
            return
        }

        if (clearUserOptOut) {
            prefs.edit { remove(accountKey(email, KEY_USER_DISCONNECTED)) }
            consentDismissedThisSession.remove(email)
            autoConnectAttempted.remove(email)
        }

        if (currentEmail != email) {
            _devices.value = Devices.Unknown
            _result.value = null
        }

        val identity = readIdentity(email)
        val lastSync = prefs.getLong(accountKey(email, KEY_LAST_SYNC), 0L)
        val forked = prefs.getString(accountKey(email, KEY_FORKED_TO), null)
        val userOptedOut = prefs.getBoolean(accountKey(email, KEY_USER_DISCONNECTED), false)

        if (userOptedOut) {
            save {
                Settings(
                    frequency = it.frequency,
                    overCellular = it.overCellular,
                    identity = identity,
                    lastSyncAt = lastSync,
                    forkedTo = forked,
                )
            }
            return
        }

        if (currentEmail != email) {
            save {
                Settings(
                    account = email,
                    frequency = it.frequency,
                    overCellular = it.overCellular,
                    lastSyncAt = lastSync,
                    needsSignIn = true,
                    identity = identity,
                    forkedTo = forked,
                )
            }
        }

        if (!DriveAuth.available(app)) {
            save {
                it.copy(
                    account = email,
                    needsSignIn = true,
                    lastError = "Google Play services is unavailable on this device.",
                    lastSyncAt = lastSync,
                    identity = identity,
                    forkedTo = forked,
                )
            }
            return
        }

        autoConnectAttempted.add(email)
        accountConnectJob = scope.launch {
            try {
                when (val outcome = DriveAuth.authorize(app, email)) {
                    is DriveAuth.Outcome.Granted -> {
                        signedIn(app, outcome.accessToken, expectedEmail = email)
                    }
                    is DriveAuth.Outcome.NeedsConsent -> {
                        save {
                            it.copy(
                                account = email,
                                accountName = if (currentEmail == email) it.accountName else null,
                                needsSignIn = true,
                                lastError = null,
                                lastSyncAt = lastSync,
                                identity = identity,
                                forkedTo = forked,
                            )
                        }
                        if (allowConsentPrompt && email !in consentDismissedThisSession) {
                            _pendingConsent.value = PendingConsent(email, outcome.intent)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = DriveAuth.describeError(app, e)
                save {
                    it.copy(
                        account = email,
                        accountName = if (currentEmail == email) it.accountName else null,
                        frequency = it.frequency,
                        overCellular = it.overCellular,
                        lastSyncAt = lastSync,
                        lastError = message,
                        needsSignIn = true,
                        identity = identity,
                        forkedTo = forked,
                    )
                }
            }
        }
    }

    /** Triggers a background sync when Replay/Library opens and data may be stale. */
    fun syncIfStale(context: Context, maxAgeMs: Long = REPLAY_OPEN_COOLDOWN_MS) {
        if (!this::prefs.isInitialized) return
        val s = _settings.value
        val acct = s.account ?: return
        if (s.needsDevice || s.needsSignIn) return
        val lastPull = prefs.getLong(accountKey(acct, KEY_LAST_PULL), 0L)
        if (System.currentTimeMillis() - lastPull < maxAgeMs && acct !in dirtyAccounts) return
        syncInBackground(context.applicationContext, push = true)
    }

    /** Triggers a debounced sync shortly after playback pauses or stops. */
    fun notifyPlaybackStopped(context: Context) {
        if (!this::prefs.isInitialized) return
        val s = _settings.value
        val acct = s.account ?: return
        if (s.needsDevice || s.needsSignIn) return
        if (acct !in dirtyAccounts) return
        val app = context.applicationContext
        stopDebounceJob?.cancel()
        stopDebounceJob = scope.launch {
            delay(STOP_SYNC_DEBOUNCE_MS)
            syncInBackground(app, push = true)
        }
    }

    private fun onLocalListeningWritten(app: Application, accountEmail: String) {
        val s = _settings.value
        if (s.account != accountEmail || s.needsDevice || s.needsSignIn) return
        val now = System.currentTimeMillis()
        if (now - lastWriteSyncAttemptAt < PLAYING_SYNC_INTERVAL_MS) return
        lastWriteSyncAttemptAt = now
        syncInBackground(app, push = true)
    }

    private fun syncInBackground(app: Context, push: Boolean) {
        scope.launch {
            when (val outcome = runSync(app, push = push)) {
                is RunOutcome.Failed -> if (outcome.retryable) {
                    enqueueCatchUpWork(app, _settings.value.overCellular, push = push)
                }
                else -> Unit
            }
        }
    }

    private fun enqueueCatchUpWork(context: Context, overCellular: Boolean, push: Boolean) {
        val request = OneTimeWorkRequestBuilder<DriveBackupWorker>()
            .setConstraints(constraints(overCellular))
            .setInputData(workDataOf(KEY_PUSH to push))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            CATCH_UP_WORK,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    // ---- Settings -----------------------------------------------------------

    fun setFrequency(frequency: BackupFrequency) = save { it.copy(frequency = frequency) }

    fun setOverCellular(on: Boolean) = save { it.copy(overCellular = on) }

    /** Renames this phone as other devices will list it; sent with the next sync. */
    fun rename(name: String) {
        val trimmed = name.trim().take(60)
        if (trimmed.isEmpty()) return
        save { it.copy(identity = it.identity.copy(deviceName = trimmed)) }
    }

    fun clearResult() {
        _result.value = null
    }

    fun dismissForkNotice() = save { it.copy(forkedTo = null) }

    // ---- Account ------------------------------------------------------------

    /**
     * The first half of connecting: a token straight away if this phone has
     * already granted one, or the consent sheet for the screen to show.
     */
    suspend fun beginSignIn(context: Context): DriveAuth.Outcome {
        val acct = _settings.value.account
        return if (acct != null) {
            try {
                DriveAuth.authorize(context, acct)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                DriveAuth.authorize(context, null)
            }
        } else {
            DriveAuth.authorize(context, null)
        }
    }

    /** Records an interactive Drive authorization failure so Settings/Replay surface it. */
    fun recordAuthError(context: Context, email: String?, error: Throwable) {
        val message = DriveAuth.describeError(context.applicationContext, error)
        ListeningAccountScope.normalizeEmail(email)?.let { consentDismissedThisSession.add(it) }
        if (email != null && _pendingConsent.value?.email.equals(email, ignoreCase = true)) {
            _pendingConsent.value = null
        }
        save {
            it.copy(
                account = it.account ?: ListeningAccountScope.normalizeEmail(email),
                needsSignIn = true,
                lastError = message,
            )
        }
    }

    /** The second half, once the sheet has been answered. */
    suspend fun finishSignIn(context: Context, data: Intent?) {
        when (val outcome = DriveAuth.fromIntent(context, data)) {
            is DriveAuth.Outcome.Granted -> signedIn(context, outcome.accessToken)
            is DriveAuth.Outcome.NeedsConsent -> error("Google Drive access wasn't granted")
        }
    }

    /**
     * Records whose Drive [token] is for, ensures this account's local/peer
     * Replay is scoped to that Gmail, auto-enrolls this device if needed, and
     * immediately syncs so every device on this Gmail matches.
     */
    suspend fun signedIn(context: Context, token: String, expectedEmail: String? = null) {
        val profile = DriveApi.profile(token)
        val email = ListeningAccountScope.normalizeEmail(profile.email)
            ?: error("Couldn't tell which Google account that was")
        val app = context.applicationContext
        if (this::prefs.isInitialized) {
            prefs.edit { remove(accountKey(email, KEY_USER_DISCONNECTED)) }
        }
        consentDismissedThisSession.remove(email)
        autoConnectAttempted.remove(email)
        if (_pendingConsent.value?.email.equals(email, ignoreCase = true) ||
            (expectedEmail != null && _pendingConsent.value?.email.equals(expectedEmail, ignoreCase = true))
        ) {
            _pendingConsent.value = null
        }

        // Only switch ListeningStats when no YouTube Music account is active or
        // it matches the connected Drive Gmail, so manual Drive backup on a
        // local-only install also scopes cleanly.
        val activeStatsEmail = ListeningStats.activeAccountEmail()
        if (activeStatsEmail == null || activeStatsEmail == email) {
            ListeningStats.setAccount(email)
            PeerListening.migrateLegacy(app, email)
        }

        val savedIdentity = readIdentity(email).let { id ->
            if (id.installId.isNotEmpty()) id else id.copy(installId = _settings.value.identity.installId)
        }
        val savedLastSync = if (this::prefs.isInitialized) prefs.getLong(accountKey(email, KEY_LAST_SYNC), 0L) else 0L
        val savedForked = if (this::prefs.isInitialized) prefs.getString(accountKey(email, KEY_FORKED_TO), null) else null

        save {
            it.copy(
                account = email,
                accountName = profile.name,
                needsSignIn = false,
                lastSyncAt = savedLastSync,
                lastError = null,
                identity = savedIdentity,
                forkedTo = savedForked,
            )
        }

        val loadedDevices = try {
            val list = ReplaySync.devices(token)
            _devices.value = Devices.Loaded(list)
            list
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _devices.value = Devices.Failed(e.message ?: e.javaClass.simpleName)
            null
        }

        if (_settings.value.identity.deviceId == null) {
            val installId = _settings.value.identity.installId
            val existingOwn = loadedDevices?.firstOrNull {
                installId.isNotEmpty() && it.manifest.ownerInstall == installId
            }
            if (existingOwn != null) {
                save {
                    it.copy(
                        identity = it.identity.copy(
                            deviceId = existingOwn.deviceId,
                            deviceName = existingOwn.name.ifBlank { it.identity.deviceName.ifBlank { deviceName() } },
                            adoptedManifestAt = null,
                        ),
                    )
                }
                syncNow(app)
            } else {
                // Automatically enroll this phone as a device partition for this
                // Gmail account so a second phone immediately merges and syncs.
                chooseNewDevice(app)
            }
        } else {
            syncNow(app)
        }
    }

    /** Forgets the account and withdraws the grant. Everything in Drive stays. */
    fun disconnect(context: Context) {
        val account = _settings.value.account ?: return
        if (this::prefs.isInitialized) {
            prefs.edit { putBoolean(accountKey(account, KEY_USER_DISCONNECTED), true) }
        }
        _pendingConsent.value = null
        save {
            Settings(
                frequency = it.frequency,
                overCellular = it.overCellular,
                identity = DeviceIdentity(installId = it.identity.installId),
            )
        }
        _devices.value = Devices.Unknown
        PeerListening.clearFor(account)
        ListeningStats.peersChanged(account)
        scope.launch { DriveAuth.revoke(context.applicationContext, account) }
    }

    // ---- Devices ------------------------------------------------------------

    /** Looks up the devices in Drive, for the device list and the chooser. */
    suspend fun refreshDevices(context: Context) {
        if (_settings.value.account == null) {
            _devices.value = Devices.Unknown
            return
        }
        _devices.value = Devices.Checking
        _devices.value = try {
            Devices.Loaded(withToken(context) { ReplaySync.devices(it) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Devices.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Backs this phone up as a device of its own. Its listening stays its own;
     * every other device's is added to the Replay alongside it.
     */
    fun chooseNewDevice(context: Context) {
        if (_settings.value.identity.deviceId != null) return
        save {
            it.copy(
                identity = it.identity.copy(
                    deviceId = UUID.randomUUID().toString(),
                    deviceName = it.identity.deviceName.ifBlank { deviceName() },
                    adoptedManifestAt = null,
                ),
            )
        }
        // First upload, and every other device's listening down, straight
        // away rather than whenever the schedule next comes round.
        syncNow(context)
    }

    /** Makes this phone [device]: see [ReplaySync.restoreAs]. */
    fun restoreAs(context: Context, device: RemoteDevice) {
        val app = context.applicationContext
        val accountEmail = _settings.value.account
        scope.launch {
            if (!running.tryLock()) return@launch
            var restored = false
            try {
                // A phone that has never synced has listening that is in no
                // device yet, so it is kept and added to what comes down.
                val keepLocal = _settings.value.identity.deviceId == null || !ReplaySync.hasSynced(app, accountEmail)
                val (identity, summary) = withToken(app) { token ->
                    ReplaySync.restoreAs(app, token, accountEmail, _settings.value.identity, device, keepLocal) { step ->
                        _progress.value = Progress.Running(step)
                    }
                }
                if (_settings.value.account == accountEmail) {
                    save { it.copy(identity = identity, forkedTo = null) }
                    _result.value = Result.Restored(summary, device.name)
                } else {
                    saveIdentity(accountEmail, identity, forkedTo = null)
                }
                restored = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: NeedsSignIn) {
                // Already marked on the settings; the screen asks.
            } catch (e: Exception) {
                _result.value = Result.Failed(e.message ?: e.javaClass.simpleName, restoring = true)
            } finally {
                _progress.value = Progress.Idle
                running.unlock()
            }
            // Then a sync at once: this phone takes ownership of the device in
            // Drive, and every other device's listening comes down. Run
            // directly rather than through syncNow, so the line on the page
            // keeps saying what the restore did.
            if (restored) runSync(app, push = true)
        }
    }

    /**
     * Deletes [device]'s backup from Drive: its listening leaves the Replay on
     * every other phone.
     *
     * This phone's own backup can go too. Its Replay keeps everything — only
     * the copy in Drive is deleted — and auto sync is switched off, or the
     * next run would simply upload it all again. Syncing by hand starts a
     * fresh backup under the same device.
     */
    fun remove(context: Context, device: RemoteDevice) {
        val app = context.applicationContext
        val accountEmail = _settings.value.account
        val mine = device.deviceId == _settings.value.identity.deviceId
        scope.launch {
            if (!running.tryLock()) return@launch
            try {
                withToken(app) { ReplaySync.remove(it, accountEmail, device) }
                if (mine) {
                    // Nothing is uploaded any more, so the next sync sends every month.
                    ReplaySync.clearSynced(app, accountEmail)
                    save {
                        it.copy(
                            frequency = BackupFrequency.OFF,
                            lastSyncAt = 0L,
                            lastError = null,
                            identity = it.identity.copy(adoptedManifestAt = null),
                        )
                    }
                }
                refreshDevices(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: NeedsSignIn) {
                // The screen asks.
            } catch (e: Exception) {
                _result.value = Result.Failed(e.message ?: e.javaClass.simpleName, restoring = false)
            } finally {
                running.unlock()
            }
        }
    }

    // ---- Running ------------------------------------------------------------

    /** Syncs now, on this object's scope so leaving the screen doesn't stop it. */
    fun syncNow(context: Context) {
        val app = context.applicationContext
        scope.launch {
            _result.value = when (val outcome = runSync(app, push = true)) {
                is RunOutcome.Done -> Result.Synced(outcome.uploaded, outcome.downloaded)
                is RunOutcome.Failed -> Result.Failed(outcome.message, restoring = false)
                RunOutcome.Busy, RunOutcome.NeedsSignIn, RunOutcome.NotReady -> null
            }
        }
    }

    internal sealed interface RunOutcome {
        data class Done(val uploaded: Int, val downloaded: Int) : RunOutcome
        data class Failed(val message: String, val retryable: Boolean) : RunOutcome
        data object NeedsSignIn : RunOutcome
        data object NotReady : RunOutcome
        data object Busy : RunOutcome
    }

    /** One sync; with [push] false, only other devices' listening comes down. */
    internal suspend fun runSync(context: Context, push: Boolean): RunOutcome {
        val s = _settings.value
        val targetAccount = ListeningAccountScope.normalizeEmail(s.account) ?: return RunOutcome.NeedsSignIn
        if (s.needsDevice) return RunOutcome.NotReady
        if (!running.tryLock()) return RunOutcome.Busy
        return try {
            val startingIdentity = _settings.value.identity
            val report = withToken(context, targetAccount) { token ->
                ReplaySync.sync(context, token, targetAccount, startingIdentity, push) { step ->
                    _progress.value = Progress.Running(step)
                }
            }
            val now = System.currentTimeMillis()
            if (push) dirtyAccounts.remove(targetAccount)
            prefs.edit {
                putLong(accountKey(targetAccount, KEY_LAST_PULL), now)
                if (push) putLong(accountKey(targetAccount, KEY_LAST_SYNC), now)
            }
            if (ListeningAccountScope.normalizeEmail(_settings.value.account) == targetAccount) {
                save {
                    it.copy(
                        identity = report.identity,
                        lastSyncAt = if (push) now else it.lastSyncAt,
                        lastError = null,
                        forkedTo = report.forkedTo ?: it.forkedTo,
                    )
                }
                _devices.value = Devices.Loaded(report.devices)
            } else {
                saveIdentity(targetAccount, report.identity, forkedTo = report.forkedTo)
            }
            RunOutcome.Done(report.uploaded, report.downloaded)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NeedsSignIn) {
            RunOutcome.NeedsSignIn
        } catch (e: Exception) {
            val message = e.message ?: e.javaClass.simpleName
            if (ListeningAccountScope.normalizeEmail(_settings.value.account) == targetAccount) {
                save { it.copy(lastError = message) }
            }
            // A refusal (quota full, say) won't change by asking again in a
            // minute; a dropped connection or a Drive hiccup might.
            RunOutcome.Failed(message, retryable = e is java.io.IOException && e !is DriveApi.DriveError)
        } finally {
            _progress.value = Progress.Idle
            running.unlock()
        }
    }

    /**
     * Whether the schedule is due. A sync made by hand counts, so pressing
     * the button the day before a weekly run doesn't make two.
     */
    internal fun scheduledRunDue(): Boolean {
        val s = _settings.value
        if (s.account == null || s.needsDevice || s.frequency == BackupFrequency.OFF) return false
        val period = TimeUnit.DAYS.toMillis(s.frequency.days)
        return System.currentTimeMillis() - s.lastSyncAt >= period / 2
    }

    // ---- Plumbing -----------------------------------------------------------

    /**
     * Runs [block] with a token for the connected account, minting a second
     * one if Drive refuses the first — tokens last an hour, and Play services
     * will hand back a cached one that has just run out.
     */
    private suspend fun <T> withToken(
        context: Context,
        expectedAccount: String? = _settings.value.account,
        block: suspend (String) -> T,
    ): T {
        val first = token(context, expectedAccount)
        return try {
            block(first)
        } catch (e: DriveApi.Unauthorized) {
            DriveAuth.clearToken(context, first)
            block(token(context, expectedAccount))
        }
    }

    private suspend fun token(context: Context, expectedAccount: String? = _settings.value.account): String {
        val account = expectedAccount ?: throw NeedsSignIn()
        return when (val outcome = DriveAuth.authorize(context, account)) {
            is DriveAuth.Outcome.Granted -> outcome.accessToken
            is DriveAuth.Outcome.NeedsConsent -> {
                if (ListeningAccountScope.normalizeEmail(_settings.value.account) ==
                    ListeningAccountScope.normalizeEmail(account)
                ) {
                    save { it.copy(needsSignIn = true) }
                }
                throw NeedsSignIn()
            }
        }
    }

    /** "Google Pixel 8", or "Pixel 8" alone where the model already names its maker. */
    internal fun deviceName(): String {
        val model = Build.MODEL.orEmpty()
        val maker = Build.MANUFACTURER.orEmpty().replaceFirstChar { it.titlecase() }
        return if (maker.isBlank() || model.startsWith(maker, ignoreCase = true)) model else "$maker $model"
    }

    private fun constraints(cellular: Boolean) = Constraints.Builder()
        .setRequiredNetworkType(if (cellular) NetworkType.CONNECTED else NetworkType.UNMETERED)
        .setRequiresBatteryNotLow(true)
        .setRequiresStorageNotLow(true)
        .build()

    private fun schedule(context: Context, frequency: BackupFrequency, cellular: Boolean, replace: Boolean) {
        val period = frequency.days * 24
        // Android batches the run with whatever else is waking the phone in
        // the last part of the period: a few hours for a daily sync, a day or
        // so for the longer ones.
        val flex = when (frequency) {
            BackupFrequency.DAILY -> 6L
            BackupFrequency.WEEKLY -> 24L
            else -> 72L
        }
        val request = PeriodicWorkRequestBuilder<DriveBackupWorker>(period, TimeUnit.HOURS, flex, TimeUnit.HOURS)
            .setConstraints(constraints(cellular))
            .setInputData(workDataOf(KEY_PUSH to true, KEY_PERIODIC to true))
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            if (replace) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    private fun accountKey(email: String?, suffix: String): String =
        "acct_${ListeningAccountScope.keyFor(email)}.$suffix"

    private fun migrateLegacyAccountPrefs(app: Application) {
        val legacyEmail = ListeningAccountScope.normalizeEmail(prefs.getString(KEY_ACCOUNT, null)) ?: return
        val legacyDeviceId = prefs.getString(KEY_DEVICE_ID, null) ?: return
        if (prefs.contains(accountKey(legacyEmail, KEY_DEVICE_ID))) return
        prefs.edit {
            putString(accountKey(legacyEmail, KEY_DEVICE_ID), legacyDeviceId)
            putString(accountKey(legacyEmail, KEY_DEVICE_NAME), prefs.getString(KEY_DEVICE_NAME, null))
            putString(accountKey(legacyEmail, KEY_ADOPTED_AT), prefs.getString(KEY_ADOPTED_AT, null))
            putLong(accountKey(legacyEmail, KEY_LAST_SYNC), prefs.getLong(KEY_LAST_SYNC, 0L))
            putLong(accountKey(legacyEmail, KEY_LAST_PULL), prefs.getLong(KEY_LAST_PULL, 0L))
            putString(accountKey(legacyEmail, KEY_FORKED_TO), prefs.getString(KEY_FORKED_TO, null))
        }
        PeerListening.migrateLegacy(app, legacyEmail)
    }

    private fun readIdentity(email: String?): DeviceIdentity {
        val installId = prefs.getString(KEY_INSTALL_ID, null).orEmpty()
        if (email == null) return DeviceIdentity(installId = installId)
        val deviceId = prefs.getString(accountKey(email, KEY_DEVICE_ID), null)
        return DeviceIdentity(
            installId = installId,
            deviceId = deviceId,
            deviceName = prefs.getString(accountKey(email, KEY_DEVICE_NAME), null).orEmpty(),
            adoptedManifestAt = prefs.getString(accountKey(email, KEY_ADOPTED_AT), null),
        )
    }

    private fun saveIdentity(email: String?, identity: DeviceIdentity, forkedTo: String?) {
        if (!this::prefs.isInitialized || email == null) return
        prefs.edit {
            putString(accountKey(email, KEY_DEVICE_ID), identity.deviceId)
            putString(accountKey(email, KEY_DEVICE_NAME), identity.deviceName)
            putString(accountKey(email, KEY_ADOPTED_AT), identity.adoptedManifestAt)
            putString(accountKey(email, KEY_FORKED_TO), forkedTo)
        }
    }

    private fun read(): Settings {
        val account = ListeningAccountScope.normalizeEmail(prefs.getString(KEY_ACCOUNT, null))
        val overCellular = if (prefs.contains(KEY_CELLULAR)) prefs.getBoolean(KEY_CELLULAR, true) else true
        return Settings(
            account = account,
            accountName = prefs.getString(KEY_ACCOUNT_NAME, null),
            frequency = prefs.getString(KEY_FREQUENCY, null)
                ?.let { name -> BackupFrequency.entries.firstOrNull { it.name == name } }
                ?: BackupFrequency.DAILY,
            overCellular = overCellular,
            lastSyncAt = if (account != null) prefs.getLong(accountKey(account, KEY_LAST_SYNC), 0L) else 0L,
            lastError = prefs.getString(KEY_LAST_ERROR, null),
            needsSignIn = prefs.getBoolean(KEY_NEEDS_SIGN_IN, false),
            identity = readIdentity(account),
            forkedTo = if (account != null) prefs.getString(accountKey(account, KEY_FORKED_TO), null) else null,
        )
    }

    private fun save(change: (Settings) -> Settings) {
        _settings.update(change)
        if (!this::prefs.isInitialized) return
        val s = _settings.value
        val account = ListeningAccountScope.normalizeEmail(s.account)
        prefs.edit {
            putString(KEY_ACCOUNT, account)
            putString(KEY_ACCOUNT_NAME, s.accountName)
            putString(KEY_FREQUENCY, s.frequency.name)
            putBoolean(KEY_CELLULAR, s.overCellular)
            putString(KEY_LAST_ERROR, s.lastError)
            putBoolean(KEY_NEEDS_SIGN_IN, s.needsSignIn)
            putString(KEY_INSTALL_ID, s.identity.installId)
            if (account != null) {
                putLong(accountKey(account, KEY_LAST_SYNC), s.lastSyncAt)
                putString(accountKey(account, KEY_DEVICE_ID), s.identity.deviceId)
                putString(accountKey(account, KEY_DEVICE_NAME), s.identity.deviceName)
                putString(accountKey(account, KEY_ADOPTED_AT), s.identity.adoptedManifestAt)
                putString(accountKey(account, KEY_FORKED_TO), s.forkedTo)
            }
        }
    }

    internal const val KEY_PERIODIC = "periodic"
}

/**
 * The scheduled half of [DriveBackup]: a full sync daily, weekly or monthly as
 * chosen, or — queued when the app opens/backgrounds — a catch-up sync.
 */
class DriveBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val push = inputData.getBoolean(DriveBackup.KEY_PUSH, true)
        val periodic = inputData.getBoolean(DriveBackup.KEY_PERIODIC, false)
        if (periodic && !DriveBackup.scheduledRunDue()) return Result.success()
        return when (val outcome = DriveBackup.runSync(applicationContext, push)) {
            is DriveBackup.RunOutcome.Failed ->
                if (outcome.retryable && runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
            // Busy: the screen is already running one. NeedsSignIn / NotReady:
            // the screen asks, and no retry will help.
            else -> Result.success()
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
    }
}
