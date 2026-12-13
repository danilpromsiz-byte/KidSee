package com.kidsee.app

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.kidsee.app.service.KidSeeChildService
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import com.kidsee.app.service.ScreenCaptureService
import com.kidsee.app.service.VoiceMessageManager
import com.kidsee.app.ui.child.ChildActiveScreen
import com.kidsee.app.ui.components.AddDeviceDialog
import com.kidsee.app.ui.components.PinCodeDialog
import com.kidsee.app.ui.components.SettingsDialog
import com.kidsee.app.ui.components.UpdateDialog
import com.kidsee.app.ui.onboarding.ChildSetupScreen
import com.kidsee.app.ui.onboarding.OnboardingScreen
import com.kidsee.app.ui.parent.DeviceDetailScreen
import com.kidsee.app.ui.parent.ParentDashboardScreen
import com.kidsee.app.ui.parent.ParentLockScreen
import com.kidsee.app.util.AppUpdateManager
import com.kidsee.app.util.BiometricHelper
import com.kidsee.app.util.UpdateState
import com.kidsee.core.domain.model.ChildDevice
import com.kidsee.core.domain.model.CommandType
import com.kidsee.core.domain.model.DeviceCommand
import com.kidsee.core.domain.model.UserRole
import com.kidsee.core.network.lan.LanDiscoveryManager
import com.kidsee.core.ui.R
import com.kidsee.core.ui.components.KidSeeMascot
import com.kidsee.core.ui.theme.KidSeeTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import com.kidsee.core.ui.util.LocaleHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import timber.log.Timber

class MainActivity : AppCompatActivity() {

    companion object {
        const val ACTION_PIP_PLAY_PAUSE = "com.kidsee.app.PIP_PLAY_PAUSE"
        const val ACTION_PIP_LOCK = "com.kidsee.app.PIP_LOCK"
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapContext(newBase))
    }

    private var isInPipMode by mutableStateOf(false)
    private var selectedDevice by mutableStateOf<ChildDevice?>(null)
    private val appUpdateManager by lazy { AppUpdateManager(this) }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            Toast.makeText(this, R.string.screen_stream_started_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private val recordAudioLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            Toast.makeText(this, R.string.mic_permission_granted, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, R.string.mic_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    fun startScreenCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpm != null) {
            try {
                mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
            } catch (e: Exception) {
                Timber.e(e, "Failed to launch screen capture intent")
            }
        }
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val device = selectedDevice ?: return
            when (intent?.action) {
                ACTION_PIP_PLAY_PAUSE -> {
                    val cmdType = if (device.isVideoPlaying) CommandType.MEDIA_PAUSE else CommandType.MEDIA_PLAY
                    sendCommand(device.id, cmdType)
                }
                ACTION_PIP_LOCK -> {
                    val cmdType = if (device.isScreenLocked) CommandType.UNLOCK_SCREEN else CommandType.LOCK_SCREEN
                    sendCommand(device.id, cmdType)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Disable platform default focus highlight rectangle on Android TV & API 26+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.decorView.defaultFocusHighlightEnabled = false
        }

        val filter = IntentFilter().apply {
            addAction(ACTION_PIP_PLAY_PAUSE)
            addAction(ACTION_PIP_LOCK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(pipReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(pipReceiver, filter)
        }

        (application as KidSeeApp).stateManager.onStreamRequested = {
            runOnUiThread {
                startScreenCapture()
            }
        }

        setContent {
            KidSeeTheme {
                KidSeeMainContent()
            }
        }
    }

    override fun onResume() {
        super.onResume()
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(pipReceiver)
    }

    @Composable
    private fun KidSeeMainContent() {
        val app = KidSeeApp.instance
        val repository = app.stateManager.repository
        val scope = rememberCoroutineScope()

        val roleState by repository.userRoleFlow.collectAsState(initial = null)
        val isSetupComplete by repository.isSetupCompleteFlow.collectAsState(initial = false)
        val parentPin by repository.parentPinFlow.collectAsState(initial = "1234")
        val biometricEnabled by repository.biometricEnabledFlow.collectAsState(initial = true)
        val lockType by repository.lockTypeFlow.collectAsState(initial = "PIN")
        val parentPattern by repository.parentPatternFlow.collectAsState(initial = "")
        val updateAvailableVersion by repository.updateAvailableVersionFlow.collectAsState(initial = "")
        val familyId by repository.familyIdFlow.collectAsState(initial = "KID-7777")
        val persistedLanguage = remember { LocaleHelper.getPersistedLanguage(this@MainActivity) }
        var activeLanguage by rememberSaveable { mutableStateOf(persistedLanguage) }
        val currentLanguageFlow by repository.languageFlow.collectAsState(initial = persistedLanguage)

        LaunchedEffect(currentLanguageFlow) {
            if (activeLanguage != currentLanguageFlow) {
                activeLanguage = currentLanguageFlow
            }
        }

        val childState by app.stateManager.currentDeviceState.collectAsState()
        val updateState by appUpdateManager.updateState.collectAsState()

        val isBiometricSupported = remember {
            BiometricHelper.canAuthenticate(this@MainActivity)
        }

        val localizedContext = remember(activeLanguage) {
            LocaleHelper.getLocalizedContext(this@MainActivity, activeLanguage)
        }

        fun launchBiometricPrompt(onSuccess: () -> Unit) {
            BiometricHelper.showBiometricPrompt(
                activity = this@MainActivity,
                title = localizedContext.getString(R.string.biometric_prompt_title),
                subtitle = localizedContext.getString(R.string.biometric_prompt_subtitle),
                negativeButtonText = localizedContext.getString(R.string.biometric_prompt_use_pin),
                onSuccess = onSuccess
            )
        }

        CompositionLocalProvider(
            LocalContext provides localizedContext,
            LocalConfiguration provides localizedContext.resources.configuration
        ) {
            var isParentUnlocked by rememberSaveable { mutableStateOf(false) }
            var showUpdateDialog by remember { mutableStateOf(false) }
            var showSettingsDialog by remember { mutableStateOf(false) }
            var showAddDeviceDialog by remember { mutableStateOf(false) }
            var showPinDialog by remember { mutableStateOf(false) }
            var pinPromptTitle by remember { mutableStateOf(localizedContext.getString(R.string.enter_parent_pin_title)) }
            var pinPromptDescription by remember { mutableStateOf(localizedContext.getString(R.string.enter_parent_pin_desc)) }
            var pinExpectedValue by remember { mutableStateOf<String?>(null) }
            var pinSuccessCallback by remember { mutableStateOf<((String) -> Unit)?>(null) }

            fun changeLanguage(langCode: String, recreateActivity: Boolean = false) {
                activeLanguage = langCode
                LocaleHelper.persistLanguage(this@MainActivity, langCode)
                LocaleHelper.applyLanguage(this@MainActivity, langCode, recreateActivity = recreateActivity)
                scope.launch {
                    repository.saveLanguage(langCode)
                }
            }


            if (showUpdateDialog || updateState is UpdateState.UpdateAvailable) {
                UpdateDialog(
                    updateState = updateState,
                    onDismiss = {
                        showUpdateDialog = false
                        appUpdateManager.resetUpdateState()
                    },
                    onUpdateClick = { _ ->
                        showUpdateDialog = false
                        appUpdateManager.openGooglePlay()
                    }
                )
            }

            // Add Device Dialog
            if (showAddDeviceDialog) {
                AddDeviceDialog(
                    familyId = familyId,
                    onUpdateFamilyId = { newFamilyId ->
                        scope.launch {
                            repository.saveFamilyId(newFamilyId)
                        }
                    },
                    onRescan = {
                        app.stateManager.lanDiscoveryManager.rescan()
                    },
                    onDismiss = { showAddDeviceDialog = false }
                )
            }

            // Settings Dialog
            if (showSettingsDialog) {
                SettingsDialog(
                    currentVersion = appUpdateManager.getCurrentVersionName(),
                    updateState = updateState,
                    familyId = familyId,
                    currentLanguage = activeLanguage,
                    isBiometricSupported = isBiometricSupported,
                    isBiometricEnabled = biometricEnabled,
                    lockType = lockType,
                    parentPattern = parentPattern,
                    onToggleBiometric = { enabled ->
                        scope.launch { repository.saveBiometricEnabled(enabled) }
                    },
                    onLockTypeChanged = { newType ->
                        scope.launch { repository.saveLockType(newType) }
                    },
                    onSavePattern = { newPattern ->
                        scope.launch {
                            repository.saveParentPattern(newPattern)
                            repository.saveLockType("PATTERN")
                        }
                    },
                    onCheckUpdate = {
                        if (updateState is UpdateState.UpdateAvailable) {
                            showSettingsDialog = false
                            showUpdateDialog = true
                        } else {
                            scope.launch {
                                appUpdateManager.checkForUpdates(isManual = true)
                            }
                        }
                    },
                    onUpdateFamilyId = { newFamilyId ->
                        scope.launch {
                            repository.saveFamilyId(newFamilyId)
                            Toast.makeText(this@MainActivity, localizedContext.getString(R.string.family_code_updated_toast, newFamilyId), Toast.LENGTH_SHORT).show()
                        }
                    },
                    onChangePin = {
                        showSettingsDialog = false
                        pinPromptTitle = localizedContext.getString(R.string.enter_current_pin_title)
                        pinPromptDescription = localizedContext.getString(R.string.enter_current_pin_desc)
                        pinExpectedValue = parentPin
                        pinSuccessCallback = {
                            // After verifying old PIN, prompt for new PIN
                            pinPromptTitle = localizedContext.getString(R.string.enter_new_pin_title)
                            pinPromptDescription = localizedContext.getString(R.string.enter_new_pin_desc)
                            pinExpectedValue = null // accept any 4 digits
                            pinSuccessCallback = { newPin ->
                                scope.launch {
                                    repository.saveParentPin(newPin)
                                    sendCommand("", CommandType.SET_PIN, newPin)
                                    Toast.makeText(this@MainActivity, localizedContext.getString(R.string.pin_updated_toast), Toast.LENGTH_SHORT).show()
                                }
                            }
                            showPinDialog = true
                        }
                        showPinDialog = true
                    },
                    onSwitchRole = {
                        showSettingsDialog = false
                        scope.launch {
                            val newRole = if (roleState == UserRole.PARENT) UserRole.CHILD else UserRole.PARENT
                            repository.saveRole(newRole)
                            if (newRole == UserRole.CHILD) {
                                app.stateManager.startChildServices()
                            } else {
                                app.stateManager.stopChildServices()
                            }
                        }
                    },
                    onLanguageChanged = { langCode ->
                        changeLanguage(langCode, recreateActivity = false)
                    },
                    onDismiss = { showSettingsDialog = false }
                )
            }

            // PIN Code Protection Dialog
            if (showPinDialog) {
                PinCodeDialog(
                    correctPin = pinExpectedValue,
                    title = pinPromptTitle,
                    description = pinPromptDescription,
                    canDismiss = true,
                    onSuccess = { enteredPin ->
                        showPinDialog = false
                        val cb = pinSuccessCallback
                        pinSuccessCallback = null
                        cb?.invoke(enteredPin)
                    },
                    onDismiss = {
                        showPinDialog = false
                        pinSuccessCallback = null
                    }
                )
            }

            LaunchedEffect(roleState, isSetupComplete) {
                if (roleState == UserRole.PARENT) {
                    KidSeeChildService.stop(this@MainActivity)
                    app.stateManager.lanDiscoveryManager.startListening()
                    app.stateManager.lanDiscoveryManager.rescan()
                } else if (roleState == UserRole.CHILD) {
                    KidSeeChildService.start(this@MainActivity)
                    app.stateManager.startChildServices()
                }
            }

            // Automatically persist all discovered family devices into saved devices history
            LaunchedEffect(familyId) {
                app.stateManager.lanDiscoveryManager.discoveredDevicesFlow.collect { list ->
                    for (d in list) {
                        repository.saveOrUpdateDevice(d)
                    }
                }
            }

            val familyDevicesFlow = remember(familyId) {
                repository.observeFamilyDevices(familyId)
            }

            val isTv = isAndroidTv()
            val voiceMessageManager = remember { VoiceMessageManager(this@MainActivity) }

            // Intercept system Back press when in Child Detail screen to return to devices dashboard
            BackHandler(enabled = selectedDevice != null && !isInPipMode) {
                selectedDevice = null
            }

            if (isInPipMode) {
                val familyDevices by familyDevicesFlow.collectAsState(initial = emptyList())
                val activeDevice = selectedDevice?.let { sel ->
                    familyDevices.find { it.id == sel.id } ?: sel
                }
                PipScreenView(
                    device = activeDevice,
                    lanDiscoveryManager = app.stateManager.lanDiscoveryManager
                )
            } else if (roleState == null) {
                OnboardingScreen(
                    currentLanguage = activeLanguage,
                    onLanguageChanged = { langCode ->
                        changeLanguage(langCode, recreateActivity = false)
                    },
                    onRoleSelected = { role ->
                        scope.launch {
                            repository.saveRole(role)
                            if (role == UserRole.CHILD) {
                                app.stateManager.startChildServices()
                            }
                        }
                    },
                    onParentRegistered = { pin ->
                        scope.launch {
                            repository.saveParentPin(pin)
                            repository.saveRole(UserRole.PARENT)
                            isParentUnlocked = true
                        }
                    }
                )
            } else if (roleState == UserRole.CHILD) {
                if (!isSetupComplete) {
                    ChildSetupScreen(
                        onSetupComplete = {
                            scope.launch {
                                repository.completeSetup()
                                app.stateManager.startChildServices()
                            }
                        }
                    )
                } else {
                    ChildActiveScreen(
                        device = childState,
                        onSettingsClick = {
                            pinPromptTitle = localizedContext.getString(R.string.enter_parent_pin_title)
                            pinPromptDescription = localizedContext.getString(R.string.enter_parent_pin_desc)
                            pinExpectedValue = parentPin
                            pinSuccessCallback = { showSettingsDialog = true }
                            showPinDialog = true
                        },
                        onStartStreamClick = {
                            startScreenCapture()
                        }
                    )
                }
            } else {
                // Parent Mode
                if (!isParentUnlocked) {
                    ParentLockScreen(
                        correctPin = parentPin,
                        correctPattern = parentPattern,
                        lockType = lockType,
                        isBiometricAvailable = isBiometricSupported,
                        isBiometricEnabled = biometricEnabled,
                        onBiometricRequest = {
                            launchBiometricPrompt {
                                isParentUnlocked = true
                            }
                        },
                        onUnlock = { isParentUnlocked = true }
                    )
                } else {
                    val familyDevices by familyDevicesFlow.collectAsState(initial = emptyList())
                    val activeDevice = selectedDevice?.let { sel ->
                        familyDevices.find { it.id == sel.id } ?: sel
                    }
                    if (activeDevice != null) {
                        DeviceDetailScreen(
                            device = activeDevice,
                            lanDiscoveryManager = app.stateManager.lanDiscoveryManager,
                            onRequestStream = {
                                sendCommand(activeDevice.id, CommandType.START_STREAM)
                                Toast.makeText(
                                    this@MainActivity,
                                    localizedContext.getString(R.string.btn_request_stream),
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            onReconnect = {
                                app.stateManager.lanDiscoveryManager.reconnectDevice(activeDevice.id)
                                scope.launch {
                                    app.stateManager.lanDiscoveryManager.rescan()
                                }
                                Toast.makeText(
                                    this@MainActivity,
                                    localizedContext.getString(R.string.reconnecting_device),
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            onBackClick = { selectedDevice = null },
                            onPipClick = { enterPictureInPicture() },
                            onLockToggle = {
                                val cmdType = if (activeDevice.isScreenLocked) CommandType.UNLOCK_SCREEN else CommandType.LOCK_SCREEN
                                sendCommand(activeDevice.id, cmdType)
                                selectedDevice = activeDevice.copy(isScreenLocked = !activeDevice.isScreenLocked)
                            },
                            onRemoteLockToggle = {
                                val cmdType = if (activeDevice.isRemoteLocked) CommandType.UNLOCK_REMOTE else CommandType.LOCK_REMOTE
                                sendCommand(activeDevice.id, cmdType)
                                selectedDevice = activeDevice.copy(isRemoteLocked = !activeDevice.isRemoteLocked)
                            },
                            onMediaPlay = { sendCommand(activeDevice.id, CommandType.MEDIA_PLAY) },
                            onMediaPause = { sendCommand(activeDevice.id, CommandType.MEDIA_PAUSE) },
                            onMediaNext = { sendCommand(activeDevice.id, CommandType.MEDIA_NEXT) },
                            onMediaPrev = { sendCommand(activeDevice.id, CommandType.MEDIA_PREV) },
                            onVolumeChanged = { vol ->
                                sendCommand(activeDevice.id, CommandType.VOLUME_SET, vol.toString())
                                selectedDevice = activeDevice.copy(currentVolume = vol)
                            },
                            onRenameDevice = { newName ->
                                val updated = activeDevice.copy(name = newName)
                                selectedDevice = updated
                                scope.launch {
                                    app.stateManager.repository.saveOrUpdateDevice(updated)
                                    sendCommand(activeDevice.id, CommandType.RENAME_DEVICE, newName)
                                }
                                Toast.makeText(
                                    this@MainActivity,
                                    localizedContext.getString(R.string.rename_device_toast),
                                    Toast.LENGTH_SHORT
                                ).show()
                            },
                            onPushToTalkStart = {
                                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                    recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                } else {
                                    scope.launch {
                                        voiceMessageManager.startRecording()
                                    }
                                }
                            },
                            onPushToTalkStop = {
                                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                    scope.launch {
                                        val file = voiceMessageManager.stopRecording()
                                        if (file != null && file.exists() && file.length() > 0) {
                                            val bytes = file.readBytes()
                                            val ok = app.stateManager.lanDiscoveryManager.sendVoiceAudio(activeDevice.id, bytes)
                                            if (ok) {
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    localizedContext.getString(R.string.voice_sent_toast),
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                        }
                                    }
                                }
                            }
                        )
                    } else {
                        ParentDashboardScreen(
                            devicesFlow = familyDevicesFlow,
                            currentFamilyId = familyId,
                            onAdoptDevice = { device ->
                                sendCommand(device.id, CommandType.SET_FAMILY, familyId)
                                sendCommand(device.id, CommandType.SET_PIN, parentPin)
                                scope.launch {
                                    repository.saveOrUpdateDevice(device.copy(familyId = familyId))
                                }
                                Toast.makeText(this@MainActivity, localizedContext.getString(R.string.device_linked_toast, device.name), Toast.LENGTH_SHORT).show()
                            },
                            onDeleteDevice = { device ->
                                scope.launch {
                                    repository.removeDevice(device.id)
                                }
                            },
                            onDeviceClick = { device ->
                                selectedDevice = device
                                scope.launch { repository.saveOrUpdateDevice(device) }
                            },
                            onDevicePipClick = { device ->
                                selectedDevice = device
                                scope.launch { repository.saveOrUpdateDevice(device) }
                                enterPictureInPicture()
                            },
                            onLockToggle = { device ->
                                val cmdType = if (device.isScreenLocked) CommandType.UNLOCK_SCREEN else CommandType.LOCK_SCREEN
                                sendCommand(device.id, cmdType)
                            },
                            onAddDeviceClick = {
                                showAddDeviceDialog = true
                            },
                            onRescanClick = {
                                app.stateManager.lanDiscoveryManager.rescan()
                                Toast.makeText(this@MainActivity, localizedContext.getString(R.string.searching_wifi_network), Toast.LENGTH_SHORT).show()
                            },
                            hasUpdateAvailable = updateAvailableVersion.isNotBlank() || updateState is UpdateState.UpdateAvailable,
                            onLockClick = {
                                isParentUnlocked = false
                            },
                            onSettingsClick = {
                                showSettingsDialog = true
                            },
                            isTv = isTv
                        )
                    }
                }
            }
        }
    }

    private fun sendCommand(deviceId: String, type: CommandType, payload: String? = null) {
        val app = KidSeeApp.instance
        val command = DeviceCommand(
            targetDeviceId = deviceId,
            type = type,
            payload = payload
        )
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            app.stateManager.repository.sendCommand(command)
        }
    }

    private fun enterPictureInPicture() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val playPauseIntent = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_PIP_PLAY_PAUSE), PendingIntent.FLAG_IMMUTABLE
            )
            val lockIntent = PendingIntent.getBroadcast(
                this, 1, Intent(ACTION_PIP_LOCK), PendingIntent.FLAG_IMMUTABLE
            )

            val actions = listOf(
                RemoteAction(
                    Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                    "Pause", "Pause child video", playPauseIntent
                ),
                RemoteAction(
                    Icon.createWithResource(this, android.R.drawable.ic_lock_lock),
                    "Lock", "Lock child screen", lockIntent
                )
            )

            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .setActions(actions)
                .build()

            enterPictureInPictureMode(params)
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPipMode = isInPictureInPictureMode
    }

    // Android TV Remote Control / D-pad Key Handling
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val device = selectedDevice
        if (device != null) {
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    sendCommand(device.id, CommandType.MEDIA_PAUSE)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    sendCommand(device.id, CommandType.MEDIA_PLAY)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_NEXT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    sendCommand(device.id, CommandType.MEDIA_NEXT)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    sendCommand(device.id, CommandType.MEDIA_PREV)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP,
                KeyEvent.KEYCODE_DPAD_UP -> {
                    sendCommand(device.id, CommandType.VOLUME_UP)
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN,
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    sendCommand(device.id, CommandType.VOLUME_DOWN)
                    return true
                }
                KeyEvent.KEYCODE_PROG_RED -> {
                    val cmdType = if (device.isScreenLocked) CommandType.UNLOCK_SCREEN else CommandType.LOCK_SCREEN
                    sendCommand(device.id, cmdType)
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun isAndroidTv(): Boolean {
        val uiModeManager = getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        return uiModeManager.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    @Composable
    private fun PipScreenView(
        device: ChildDevice?,
        lanDiscoveryManager: LanDiscoveryManager?
    ) {
        var frameBitmap by remember { mutableStateOf<Bitmap?>(null) }
        LaunchedEffect(device?.id, lanDiscoveryManager) {
            val devId = device?.id ?: return@LaunchedEffect
            while (isActive) {
                val bytes = withContext(Dispatchers.IO) {
                    lanDiscoveryManager?.fetchScreenFrame(devId)
                }
                if (bytes != null && bytes.isNotEmpty()) {
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp != null) frameBitmap = bmp
                }
                delay(120)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            val bmp = frameBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                KidSeeMascot(size = 48.dp)
            }
        }
    }
}
