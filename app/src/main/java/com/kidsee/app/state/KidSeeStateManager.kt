package com.kidsee.app.state

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.widget.Toast
import com.kidsee.app.service.KidSeeAccessibilityService
import com.kidsee.app.service.KidSeeChildService
import com.kidsee.app.service.KidSeeDeviceAdmin
import com.kidsee.app.service.KidSeeMediaMonitorService
import com.kidsee.app.service.KidSeeOverlayLockService
import com.kidsee.app.service.ScreenCaptureService
import com.kidsee.app.service.VoiceMessageManager
import com.kidsee.core.data.local.KidSeePreferences
import com.kidsee.core.data.repository.KidSeeRepository
import com.kidsee.core.domain.model.ChildDevice
import com.kidsee.core.domain.model.CommandType
import com.kidsee.core.domain.model.DeviceCommand
import com.kidsee.core.domain.model.DeviceStatus
import com.kidsee.core.domain.model.DeviceType
import com.kidsee.core.domain.model.UserRole
import com.kidsee.core.domain.model.VoiceMessage
import com.kidsee.core.network.FirebaseClient
import com.kidsee.core.network.lan.LanDiscoveryManager
import com.kidsee.core.ui.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import java.util.Calendar
import java.util.Collections

class KidSeeStateManager(
    private val context: Context,
    val lanDiscoveryManager: LanDiscoveryManager = LanDiscoveryManager(context),
    val repository: KidSeeRepository = KidSeeRepository(
        KidSeePreferences(context),
        FirebaseClient(),
        lanDiscoveryManager
    )
) {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val voiceMessageManager = VoiceMessageManager(context)
    private val audioManager by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    private var heartbeatJob: Job? = null
    private var commandJob: Job? = null
    private var voiceJob: Job? = null
    private var scheduleJob: Job? = null

    @Volatile
    private var childServicesStarted: Boolean = false

    @Volatile
    private var networkCallbackRegistered: Boolean = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var currentPackage: String? = null
    private var currentAppLabel: String? = null
    private var isVideo: Boolean = false
    private var isScreenLocked: Boolean = false
    private var isRemoteLocked: Boolean = false
    private var isParentMuted: Boolean = false
    private var muteAudioFocusRequest: AudioFocusRequest? = null

    private val processedCommandIds = Collections.synchronizedSet(LinkedHashSet<String>())

    private val _currentDeviceState = MutableStateFlow<ChildDevice?>(null)
    val currentDeviceState: StateFlow<ChildDevice?> = _currentDeviceState.asStateFlow()

    var onStreamRequested: (() -> Unit)? = null

    fun init() {
        scope.launch {
            val role = repository.userRoleFlow.firstOrNull()
            if (role == UserRole.CHILD) {
                // Ensure boot fallback role is synchronized for existing child installs
                repository.saveRole(UserRole.CHILD)
                startChildServices()
                KidSeeChildService.start(context)
            }
        }
    }

    @Synchronized
    fun startChildServices(forceRestart: Boolean = false) {
        if (childServicesStarted && !forceRestart) {
            // Already active — just broadcast current state immediately
            _currentDeviceState.value?.let { lanDiscoveryManager.broadcastDevice(it) }
            return
        }
        stopChildServices()
        childServicesStarted = true

        // Synchronous initial state to avoid null state in server / broadcast
        val syncDeviceId = android.provider.Settings.Secure.getString(
            context.contentResolver,
            android.provider.Settings.Secure.ANDROID_ID
        ) ?: ("dev_" + Build.MODEL.hashCode().toString())

        val savedName = runBlocking { repository.deviceNameFlow.firstOrNull() }
        val savedFamilyId = runBlocking { repository.familyIdFlow.firstOrNull() } ?: "KID-7777"
        isRemoteLocked = runBlocking { repository.remoteLockedFlow.firstOrNull() } ?: false
        KidSeeAccessibilityService.isRemoteLocked = isRemoteLocked

        val initialName = if (!savedName.isNullOrBlank()) savedName else Build.MODEL
        val initialVolume = readCurrentVolumePercent()

        val syncInitial = ChildDevice(
            id = syncDeviceId,
            familyId = savedFamilyId,
            name = initialName,
            deviceType = detectDeviceType(),
            status = if (isScreenLocked) DeviceStatus.LOCKED else DeviceStatus.ONLINE,
            currentVolume = initialVolume,
            isScreenLocked = isScreenLocked,
            isRemoteLocked = isRemoteLocked,
            batteryPercent = getBatteryInfo().first,
            isCharging = getBatteryInfo().second,
            lastSeenTimestamp = System.currentTimeMillis()
        )
        _currentDeviceState.value = syncInitial

        // 0. Start LAN embedded server & broadcasting of child state
        lanDiscoveryManager.setFrameProvider { ScreenCaptureService.latestJpegFrame }
        lanDiscoveryManager.onCommandReceived = { command ->
            executeCommand(command)
        }
        lanDiscoveryManager.onVoiceMessageReceived = { audioBytes ->
            scope.launch(Dispatchers.IO) {
                try {
                    val file = File(context.cacheDir, "incoming_voice_${System.currentTimeMillis()}.m4a")
                    file.writeBytes(audioBytes)
                    withContext(Dispatchers.Main) {
                        voiceMessageManager.playVoiceMessage(
                            VoiceMessage(audioUrl = file.absolutePath, senderName = "Parent")
                        )
                    }
                } catch (e: Exception) {
                    Timber.e(e, "Error processing incoming voice note")
                }
            }
        }
        lanDiscoveryManager.startBroadcasting { _currentDeviceState.value }
        registerNetworkCallback()

        if (isRemoteLocked && !isScreenLocked && KidSeeAccessibilityService.instance == null) {
            KidSeeOverlayLockService.show(context, KidSeeOverlayLockService.MODE_REMOTE)
        }

        scope.launch {
            val deviceId = repository.deviceIdFlow.first()
            val familyId = repository.familyIdFlow.first()
            val persistedName = repository.deviceNameFlow.firstOrNull()
            val displayName = if (!persistedName.isNullOrBlank()) persistedName else Build.MODEL
            val deviceType = detectDeviceType()
            val batteryInfo = getBatteryInfo()
            val initialDevice = ChildDevice(
                id = deviceId,
                familyId = familyId,
                name = displayName,
                deviceType = deviceType,
                status = if (isScreenLocked) DeviceStatus.LOCKED else DeviceStatus.ONLINE,
                currentPackage = currentPackage,
                currentAppLabel = currentAppLabel,
                isVideoPlaying = isVideo,
                isAudioPlaying = false,
                currentVolume = readCurrentVolumePercent(),
                isScreenLocked = isScreenLocked,
                isRemoteLocked = isRemoteLocked,
                lastSeenTimestamp = System.currentTimeMillis(),
                batteryPercent = batteryInfo.first,
                isCharging = batteryInfo.second
            )
            _currentDeviceState.value = initialDevice
            lanDiscoveryManager.registerNsdService(initialDevice)
            lanDiscoveryManager.broadcastDevice(initialDevice)
        }

        // 1. Start Heartbeat Loop
        heartbeatJob = scope.launch {
            val deviceId = repository.deviceIdFlow.first()
            val deviceType = detectDeviceType()

            while (isActive) {
                val familyId = repository.familyIdFlow.first()
                val persistedName = repository.deviceNameFlow.firstOrNull()
                val displayName = if (!persistedName.isNullOrBlank()) persistedName else Build.MODEL

                val batteryInfo = getBatteryInfo()
                val mediaService = KidSeeMediaMonitorService.instance
                val volume = readCurrentVolumePercent()
                val isAudio = mediaService?.isMediaPlaying() ?: false

                val device = ChildDevice(
                    id = deviceId,
                    familyId = familyId,
                    name = displayName,
                    deviceType = deviceType,
                    status = if (isScreenLocked) DeviceStatus.LOCKED else DeviceStatus.ONLINE,
                    currentPackage = currentPackage,
                    currentAppLabel = currentAppLabel,
                    isVideoPlaying = isVideo,
                    isAudioPlaying = isAudio,
                    currentVolume = volume,
                    isScreenLocked = isScreenLocked,
                    isRemoteLocked = isRemoteLocked,
                    lastSeenTimestamp = System.currentTimeMillis(),
                    batteryPercent = batteryInfo.first,
                    isCharging = batteryInfo.second
                )

                _currentDeviceState.value = device
                repository.updateDeviceStatus(device)
                delay(5_000L) // 5s heartbeat
            }
        }

        // 2. Start Command Listener
        commandJob = scope.launch {
            val deviceId = repository.deviceIdFlow.first()
            repository.observeIncomingCommands(deviceId).collect { command ->
                executeCommand(command)
            }
        }

        // 3. Start Voice Message Listener
        voiceJob = scope.launch {
            val deviceId = repository.deviceIdFlow.first()
            repository.observeVoiceMessages(deviceId).collect { msg ->
                voiceMessageManager.playVoiceMessage(msg)
            }
        }

        // 4. Start Schedule Check Loop
        scheduleJob = scope.launch {
            val deviceId = repository.deviceIdFlow.first()
            while (isActive) {
                checkSchedule(deviceId)
                delay(60_000L) // Check every minute
            }
        }
    }

    @Synchronized
    fun stopChildServices() {
        childServicesStarted = false
        heartbeatJob?.cancel()
        commandJob?.cancel()
        voiceJob?.cancel()
        scheduleJob?.cancel()
        unregisterNetworkCallback()
        lanDiscoveryManager.stop()
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Timber.d("Network became available on child device — refreshing LAN presence")
                    _currentDeviceState.value?.let { dev ->
                        lanDiscoveryManager.registerNsdService(dev)
                        lanDiscoveryManager.broadcastDevice(dev)
                    }
                }
            }
            cm.registerNetworkCallback(request, cb)
            networkCallback = cb
            networkCallbackRegistered = true
        } catch (e: Exception) {
            Timber.w(e, "Failed to register ConnectivityManager.NetworkCallback")
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            networkCallback?.let { cm?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        networkCallback = null
        networkCallbackRegistered = false
    }

    suspend fun onChildActivityChanged(packageName: String, appLabel: String, isVideo: Boolean) {
        this.currentPackage = packageName
        this.currentAppLabel = appLabel
        this.isVideo = isVideo

        val current = _currentDeviceState.value ?: return
        val updated = current.copy(
            currentPackage = packageName,
            currentAppLabel = appLabel,
            isVideoPlaying = isVideo,
            status = if (isScreenLocked) DeviceStatus.LOCKED else DeviceStatus.ONLINE,
            isRemoteLocked = isRemoteLocked,
            lastSeenTimestamp = System.currentTimeMillis()
        )
        _currentDeviceState.value = updated
        repository.updateDeviceStatus(updated)
    }

    private fun readCurrentVolumePercent(): Int {
        if (isParentMuted) return 0
        val isMuted = try {
            audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
        } catch (_: Exception) {
            false
        }
        val currentVol = try {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        } catch (_: Exception) {
            -1
        }
        val maxVol = try {
            audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        } catch (_: Exception) {
            15
        }
        if (isMuted || currentVol == 0) return 0
        return if (currentVol > 0 && maxVol > 0) {
            ((currentVol * 100) / maxVol).coerceIn(0, 100)
        } else {
            KidSeeMediaMonitorService.instance?.getCurrentVolumePercent() ?: 50
        }
    }

    private suspend fun applyVolumePercent(requestedPercent: Int): Int {
        val level = requestedPercent.coerceIn(0, 100)
        return withContext(Dispatchers.Main) {
            val max = try {
                audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            } catch (_: Exception) {
                15
            }
            val isFixed = try {
                audioManager.isVolumeFixed
            } catch (_: Exception) {
                false
            }

            if (level == 0) {
                isParentMuted = true
                // 1. Try direct setStreamVolume to 0 (with UI first, silent fallback if SecurityException)
                try {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                } catch (e: Exception) {
                    Timber.w(e, "setStreamVolume(0, FLAG_SHOW_UI) failed, retrying with flags=0")
                    try {
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                    } catch (e2: Exception) {
                        Timber.w(e2, "setStreamVolume(0, 0) failed")
                    }
                }

                // 2. Mute stream explicitly via ADJUST_MUTE
                try {
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                } catch (e: Exception) {
                    Timber.w(e, "adjustStreamVolume(ADJUST_MUTE) failed")
                }

                // 3. Step down if volume is still > 0 and not muted (OEM / TV HAL quirk)
                try {
                    var safety = 0
                    while (safety < max &&
                        audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) > 0 &&
                        !audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
                    ) {
                        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
                        safety++
                    }
                } catch (_: Exception) {}

                // 4. Update active non-fixed MediaControllers
                try {
                    KidSeeMediaMonitorService.instance?.setVolume(0)
                } catch (_: Exception) {}

                // 5. Fallback for fixed-volume TVs/HDMI devices: acquire exclusive AudioFocus to silence playback
                val stillAudible = try {
                    isFixed || (!audioManager.isStreamMute(AudioManager.STREAM_MUSIC) &&
                        audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) > 0)
                } catch (_: Exception) {
                    isFixed
                }
                if (stillAudible) {
                    acquireMuteAudioFocus()
                }
                0
            } else {
                isParentMuted = false
                abandonMuteAudioFocus()

                // 1. Unmute stream if muted
                try {
                    if (audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                    }
                } catch (e: Exception) {
                    Timber.w(e, "adjustStreamVolume(ADJUST_UNMUTE) failed")
                }

                // 2. Round to nearest volume index (>= 1 for any non-zero percentage)
                val target = ((level * max + 50) / 100).coerceIn(1, max)
                try {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                } catch (e: Exception) {
                    Timber.w(e, "setStreamVolume($target, FLAG_SHOW_UI) failed, retrying with flags=0")
                    try {
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                    } catch (e2: Exception) {
                        Timber.w(e2, "setStreamVolume($target, 0) failed")
                    }
                }

                // 3. Step to exact index if OEM/TV ignored direct jump
                try {
                    var safety = 0
                    var current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    while (safety < max && current != target) {
                        val dir = if (current < target) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                        audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
                        val updated = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                        if (updated == current) break
                        current = updated
                        safety++
                    }
                } catch (_: Exception) {}

                // 4. Update active non-fixed MediaControllers
                try {
                    KidSeeMediaMonitorService.instance?.setVolume(level)
                } catch (_: Exception) {}

                val actualVol = try {
                    audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                } catch (_: Exception) {
                    target
                }
                if (isFixed && actualVol <= 0) {
                    level
                } else {
                    ((actualVol * 100) / max).coerceIn(1, 100)
                }
            }
        }
    }

    private fun acquireMuteAudioFocus() {
        try {
            if (muteAudioFocusRequest == null) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(attrs)
                    .setWillPauseWhenDucked(true)
                    .build()
                muteAudioFocusRequest = req
                audioManager.requestAudioFocus(req)
                Timber.d("Acquired exclusive AudioFocus mute fallback")
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed to request mute AudioFocus")
        }
    }

    private fun abandonMuteAudioFocus() {
        try {
            muteAudioFocusRequest?.let {
                audioManager.abandonAudioFocusRequest(it)
            }
            muteAudioFocusRequest = null
        } catch (_: Exception) {}
    }

    private fun executeCommand(command: DeviceCommand) {
        if (command.id.isNotBlank()) {
            synchronized(processedCommandIds) {
                if (!processedCommandIds.add(command.id)) {
                    Timber.v("Ignoring duplicate command id=${command.id} type=${command.type}")
                    return
                }
                if (processedCommandIds.size > 200) {
                    val iter = processedCommandIds.iterator()
                    if (iter.hasNext()) {
                        iter.next()
                        iter.remove()
                    }
                }
            }
        }

        Timber.d("Executing command on child: ${command.type} payload=${command.payload}")
        val mediaService = KidSeeMediaMonitorService.instance

        when (command.type) {
            CommandType.LOCK_SCREEN -> {
                isScreenLocked = true
                // 1. Instant lock via AccessibilityService (API 28+)
                KidSeeAccessibilityService.instance?.lockDeviceScreen()
                // 2. Hardware lock via DevicePolicyManager (if Device Admin granted)
                KidSeeDeviceAdmin.lockNow(context)
                // 3. Navigate to home screen to close active foreground child apps
                KidSeeAccessibilityService.instance?.goToHomeScreen()
                // 4. Pause any playing media immediately
                mediaService?.pauseMedia()
                // 5. Display fullscreen touch & key-blocking overlay
                KidSeeOverlayLockService.show(context, KidSeeOverlayLockService.MODE_SCREEN)

                val current = _currentDeviceState.value
                if (current != null) {
                    val updated = current.copy(
                        isScreenLocked = true,
                        status = DeviceStatus.LOCKED,
                        lastSeenTimestamp = System.currentTimeMillis()
                    )
                    _currentDeviceState.value = updated
                    scope.launch {
                        repository.updateDeviceStatus(updated)
                    }
                }
            }
            CommandType.UNLOCK_SCREEN -> {
                isScreenLocked = false
                if (isRemoteLocked && KidSeeAccessibilityService.instance == null) {
                    KidSeeOverlayLockService.show(context, KidSeeOverlayLockService.MODE_REMOTE)
                } else {
                    KidSeeOverlayLockService.hide(context)
                }

                val current = _currentDeviceState.value
                if (current != null) {
                    val updated = current.copy(
                        isScreenLocked = false,
                        status = DeviceStatus.ONLINE,
                        lastSeenTimestamp = System.currentTimeMillis()
                    )
                    _currentDeviceState.value = updated
                    scope.launch {
                        repository.updateDeviceStatus(updated)
                    }
                }
            }
            CommandType.LOCK_REMOTE -> {
                isRemoteLocked = true
                KidSeeAccessibilityService.isRemoteLocked = true
                scope.launch {
                    repository.saveRemoteLocked(true)
                    if (!isScreenLocked) {
                        if (KidSeeAccessibilityService.instance != null) {
                            withContext(Dispatchers.Main) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.remote_locked_toast),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        } else {
                            // Fallback key-consuming overlay when Accessibility Service is not enabled
                            KidSeeOverlayLockService.show(context, KidSeeOverlayLockService.MODE_REMOTE)
                        }
                    }
                    val current = _currentDeviceState.value
                    if (current != null) {
                        val updated = current.copy(
                            isRemoteLocked = true,
                            lastSeenTimestamp = System.currentTimeMillis()
                        )
                        _currentDeviceState.value = updated
                        repository.updateDeviceStatus(updated)
                    }
                }
            }
            CommandType.UNLOCK_REMOTE -> {
                isRemoteLocked = false
                KidSeeAccessibilityService.isRemoteLocked = false
                scope.launch {
                    repository.saveRemoteLocked(false)
                    if (!isScreenLocked) {
                        KidSeeOverlayLockService.hide(context)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                context,
                                context.getString(R.string.remote_unlocked_toast),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    val current = _currentDeviceState.value
                    if (current != null) {
                        val updated = current.copy(
                            isRemoteLocked = false,
                            lastSeenTimestamp = System.currentTimeMillis()
                        )
                        _currentDeviceState.value = updated
                        repository.updateDeviceStatus(updated)
                    }
                }
            }
            CommandType.MEDIA_PLAY -> mediaService?.playMedia()
            CommandType.MEDIA_PAUSE -> mediaService?.pauseMedia()
            CommandType.MEDIA_NEXT -> mediaService?.skipNext()
            CommandType.MEDIA_PREV -> mediaService?.skipPrevious()
            CommandType.RENAME_DEVICE -> {
                val newName = command.payload?.trim() ?: ""
                if (newName.isNotBlank()) {
                    scope.launch {
                        repository.saveDeviceName(newName)
                        val current = _currentDeviceState.value
                        if (current != null) {
                            val updated = current.copy(
                                name = newName,
                                lastSeenTimestamp = System.currentTimeMillis()
                            )
                            _currentDeviceState.value = updated
                            repository.updateDeviceStatus(updated)
                        }
                        Timber.d("Child renamed to: $newName")
                    }
                }
            }
            CommandType.VOLUME_SET -> {
                val requested = (command.payload?.toIntOrNull() ?: 50).coerceIn(0, 100)
                scope.launch {
                    applyVolumePercent(requested)
                    val current = _currentDeviceState.value
                    if (current != null) {
                        val updated = current.copy(
                            currentVolume = requested,
                            lastSeenTimestamp = System.currentTimeMillis()
                        )
                        _currentDeviceState.value = updated
                        repository.updateDeviceStatus(updated)
                    }
                }
            }
            CommandType.VOLUME_UP -> {
                scope.launch {
                    val cur = readCurrentVolumePercent()
                    val next = (cur + 10).coerceAtMost(100)
                    applyVolumePercent(next)
                    val current = _currentDeviceState.value
                    if (current != null) {
                        val updated = current.copy(
                            currentVolume = next,
                            lastSeenTimestamp = System.currentTimeMillis()
                        )
                        _currentDeviceState.value = updated
                        repository.updateDeviceStatus(updated)
                    }
                }
            }
            CommandType.VOLUME_DOWN -> {
                scope.launch {
                    val cur = readCurrentVolumePercent()
                    val next = (cur - 10).coerceAtLeast(0)
                    applyVolumePercent(next)
                    val current = _currentDeviceState.value
                    if (current != null) {
                        val updated = current.copy(
                            currentVolume = next,
                            lastSeenTimestamp = System.currentTimeMillis()
                        )
                        _currentDeviceState.value = updated
                        repository.updateDeviceStatus(updated)
                    }
                }
            }
            CommandType.SET_PIN -> {
                val pin = command.payload?.trim() ?: ""
                if (pin.isNotBlank()) {
                    scope.launch {
                        repository.saveParentPin(pin)
                        Timber.d("Synchronized Parent PIN on child to: $pin")
                    }
                }
            }
            CommandType.START_STREAM -> {
                onStreamRequested?.invoke()
            }
            CommandType.STOP_STREAM -> {
                ScreenCaptureService.stop(context)
            }
            CommandType.SET_FAMILY -> {
                val newFamilyId = command.payload?.trim() ?: ""
                if (newFamilyId.isNotBlank()) {
                    scope.launch {
                        repository.saveFamilyId(newFamilyId)
                        val current = _currentDeviceState.value
                        if (current != null) {
                            val updated = current.copy(familyId = newFamilyId)
                            _currentDeviceState.value = updated
                            repository.updateDeviceStatus(updated)
                            lanDiscoveryManager.registerNsdService(updated)
                        }
                        Timber.d("Child family ID updated to $newFamilyId")
                    }
                }
            }
            CommandType.CUSTOM -> {
                val payload = command.payload
                if (payload != null && payload.startsWith("SET_FAMILY:")) {
                    val newFamilyId = payload.removePrefix("SET_FAMILY:").trim()
                    if (newFamilyId.isNotBlank()) {
                        scope.launch {
                            repository.saveFamilyId(newFamilyId)
                            val current = _currentDeviceState.value
                            if (current != null) {
                                val updated = current.copy(familyId = newFamilyId)
                                _currentDeviceState.value = updated
                                repository.updateDeviceStatus(updated)
                                lanDiscoveryManager.registerNsdService(updated)
                            }
                            Timber.d("Child family ID updated to $newFamilyId")
                        }
                    }
                }
            }
            else -> {}
        }
    }

    private suspend fun checkSchedule(deviceId: String) {
        val rules = withTimeoutOrNull(3000L) {
            repository.observeSchedules(deviceId).first()
        } ?: return
        val calendar = Calendar.getInstance()
        val dayOfWeek = calendar.get(Calendar.DAY_OF_WEEK) // 1=Sun, 2=Mon...
        val dayOfWeekAdjusted = if (dayOfWeek == Calendar.SUNDAY) 7 else dayOfWeek - 1 // 1=Mon...7=Sun
        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        val minute = calendar.get(Calendar.MINUTE)

        val shouldLock = rules.any { it.isActiveAt(dayOfWeekAdjusted, hour, minute) }
        if (shouldLock && !isScreenLocked) {
            isScreenLocked = true
            KidSeeOverlayLockService.show(context, KidSeeOverlayLockService.MODE_SCREEN)
        } else if (!shouldLock && isScreenLocked) {
            isScreenLocked = false
            if (isRemoteLocked && KidSeeAccessibilityService.instance == null) {
                KidSeeOverlayLockService.show(context, KidSeeOverlayLockService.MODE_REMOTE)
            } else {
                KidSeeOverlayLockService.hide(context)
            }
        }
    }

    private fun detectDeviceType(): DeviceType {
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager
        return when (uiModeManager.currentModeType) {
            android.content.res.Configuration.UI_MODE_TYPE_TELEVISION -> DeviceType.TV
            else -> {
                val metrics = context.resources.displayMetrics
                val widthInches = metrics.widthPixels / metrics.xdpi
                val heightInches = metrics.heightPixels / metrics.ydpi
                val diagonal = Math.hypot(widthInches.toDouble(), heightInches.toDouble())
                if (diagonal >= 7.0) DeviceType.TABLET else DeviceType.PHONE
            }
        }
    }

    private fun getBatteryInfo(): Pair<Int, Boolean> {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: 100
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: 100
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val percent = if (level >= 0 && scale > 0) (level * 100) / scale else 100
        return Pair(percent, isCharging)
    }
}
