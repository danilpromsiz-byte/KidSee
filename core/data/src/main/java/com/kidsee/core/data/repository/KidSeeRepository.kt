package com.kidsee.core.data.repository

import com.kidsee.core.data.local.KidSeePreferences
import com.kidsee.core.domain.model.ChildDevice
import com.kidsee.core.domain.model.DeviceCommand
import com.kidsee.core.domain.model.ScheduleRule
import com.kidsee.core.domain.model.UserRole
import com.kidsee.core.domain.model.VoiceMessage
import com.kidsee.core.network.FirebaseClient
import com.kidsee.core.network.lan.LanDiscoveryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

class KidSeeRepository(
    private val preferences: KidSeePreferences,
    private val firebaseClient: FirebaseClient = FirebaseClient(),
    val lanDiscoveryManager: LanDiscoveryManager? = null
) {
    private val backgroundScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    constructor(preferences: KidSeePreferences) : this(preferences, FirebaseClient(), null)
    constructor(preferences: KidSeePreferences, lanDiscoveryManager: LanDiscoveryManager) : this(preferences, FirebaseClient(), lanDiscoveryManager)

    val userRoleFlow = preferences.roleFlow
    val familyIdFlow = preferences.familyIdFlow
    val deviceIdFlow = preferences.deviceIdFlow
    val deviceNameFlow = preferences.deviceNameFlow
    val isSetupCompleteFlow = preferences.isSetupCompleteFlow
    val parentPinFlow = preferences.parentPinFlow
    val biometricEnabledFlow = preferences.biometricEnabledFlow
    val lockTypeFlow = preferences.lockTypeFlow
    val parentPatternFlow = preferences.parentPatternFlow
    val updateAvailableVersionFlow = preferences.updateAvailableVersionFlow
    val remoteLockedFlow = preferences.remoteLockedFlow
    val languageFlow = preferences.languageFlow

    suspend fun saveRole(role: UserRole) {
        preferences.setUserRole(role)
    }

    suspend fun saveLanguage(langCode: String) {
        preferences.setLanguage(langCode)
    }

    suspend fun saveParentPin(pin: String) {
        preferences.setParentPin(pin)
    }

    suspend fun saveBiometricEnabled(enabled: Boolean) {
        preferences.setBiometricEnabled(enabled)
    }

    suspend fun saveLockType(lockType: String) {
        preferences.setLockType(lockType)
    }

    suspend fun saveParentPattern(pattern: String) {
        preferences.setParentPattern(pattern)
    }

    suspend fun saveUpdateAvailableVersion(version: String) {
        preferences.setUpdateAvailableVersion(version)
    }

    suspend fun saveRemoteLocked(locked: Boolean) {
        preferences.setRemoteLocked(locked)
    }

    suspend fun saveFamilyId(familyId: String) {
        preferences.setFamilyId(familyId)
    }

    suspend fun saveDeviceId(deviceId: String) {
        preferences.setDeviceId(deviceId)
    }

    suspend fun saveDeviceName(name: String) {
        preferences.setDeviceName(name)
    }

    suspend fun completeSetup() {
        preferences.setSetupComplete(true)
    }

    // --- Devices (Merges local LAN discovery + Firebase) ---

    suspend fun updateDeviceStatus(device: ChildDevice) {
        preferences.saveOrUpdateDevice(device)
        lanDiscoveryManager?.broadcastDevice(device)
        backgroundScope.launch {
            withTimeoutOrNull(2500L) {
                firebaseClient.updateDeviceStatus(device)
            }
        }
    }

    suspend fun saveOrUpdateDevice(device: ChildDevice) {
        preferences.saveOrUpdateDevice(device)
    }

    suspend fun removeDevice(deviceId: String) {
        preferences.removeDevice(deviceId)
        lanDiscoveryManager?.forgetDevice(deviceId)
    }

    fun observeFamilyDevices(familyId: String): Flow<List<ChildDevice>> {
        val savedFlow = preferences.savedDevicesFlow
        val lanFlow = lanDiscoveryManager?.discoveredDevicesFlow ?: flowOf(emptyList())
        val fbFlow = firebaseClient.observeFamilyDevices(familyId).onStart { emit(emptyList()) }

        return combine(savedFlow, lanFlow, fbFlow) { savedList, lanList, fbList ->
            val map = LinkedHashMap<String, ChildDevice>()
            // Previously saved / paired devices (marked offline by default until live report)
            for (d in savedList) {
                map[d.id] = d.copy(status = com.kidsee.core.domain.model.DeviceStatus.OFFLINE)
            }
            // Remote Firebase devices
            for (d in fbList) {
                map[d.id] = d
            }
            // Real-time LAN devices take precedence and update immediately
            for (d in lanList) {
                map[d.id] = d
            }
            map.values.toList()
        }
    }

    fun observeSingleDevice(familyId: String, deviceId: String): Flow<ChildDevice?> {
        val lanFlow = lanDiscoveryManager?.discoveredDevicesFlow ?: flowOf(emptyList())
        val fbFlow = firebaseClient.observeSingleDevice(familyId, deviceId).onStart { emit(null) }

        return combine(lanFlow, fbFlow) { lanList, fbDevice ->
            val lanDevice = lanList.find { it.id == deviceId }
            lanDevice ?: fbDevice
        }
    }

    // --- Commands ---

    suspend fun sendCommand(command: DeviceCommand) {
        val identified = if (command.id.isBlank()) {
            command.copy(id = UUID.randomUUID().toString())
        } else {
            command
        }
        // Dispatch via local Wi-Fi immediately so LAN control is never blocked by cloud/Firebase timeouts
        lanDiscoveryManager?.sendCommand(identified)
        backgroundScope.launch {
            withTimeoutOrNull(2500L) {
                firebaseClient.sendCommand(identified)
            }
        }
    }

    fun observeIncomingCommands(deviceId: String): Flow<DeviceCommand> {
        val lanFlow = lanDiscoveryManager?.incomingCommandsFlow ?: emptyFlow()
        val fbFlow = firebaseClient.observeIncomingCommands(deviceId)
        return merge(lanFlow, fbFlow)
    }

    // --- Voice Messages ---

    suspend fun sendVoiceMessage(message: VoiceMessage) {
        firebaseClient.sendVoiceMessage(message)
    }

    fun observeVoiceMessages(deviceId: String): Flow<VoiceMessage> {
        return firebaseClient.observeVoiceMessages(deviceId)
    }

    // --- Scheduling ---

    suspend fun saveScheduleRule(rule: ScheduleRule) {
        firebaseClient.saveScheduleRule(rule)
    }

    fun observeSchedules(deviceId: String): Flow<List<ScheduleRule>> {
        return firebaseClient.observeSchedules(deviceId)
    }
}
