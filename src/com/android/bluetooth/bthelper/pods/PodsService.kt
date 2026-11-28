/*
 * SPDX-FileCopyrightText: Federico Dossena
 * SPDX-FileCopyrightText: The MoKee Open Source Project
 * SPDX-FileCopyrightText: Matthias Urhahn
 * SPDX-FileCopyrightText: LibrePods Contributors
 * SPDX-FileCopyrightText: TheParasiteProject
 * SPDX-License-Identifier: GPL-3.0-or-later
 * License-Filename: LICENSE
 */

@file:OptIn(ExperimentalEncodingApi::class)

package com.android.bluetooth.bthelper.pods

import android.Manifest
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothAdapter.OnMetadataChangedListener
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.AudioManager
import android.media.Spatializer
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.graphics.drawable.toBitmap
import com.android.bluetooth.bthelper.Constants
import com.android.bluetooth.bthelper.Constants.ACTION_ASI_UPDATE_BLUETOOTH_DATA
import com.android.bluetooth.bthelper.Constants.ACTION_BATTERY_LEVEL_CHANGED
import com.android.bluetooth.bthelper.Constants.ACTION_HF_INDICATORS_VALUE_CHANGED
import com.android.bluetooth.bthelper.Constants.COMPANION_TYPE_NONE
import com.android.bluetooth.bthelper.Constants.EXTRA_HF_INDICATORS_IND_ID
import com.android.bluetooth.bthelper.Constants.EXTRA_HF_INDICATORS_IND_VALUE
import com.android.bluetooth.bthelper.Constants.HF_INDICATOR_BATTERY_LEVEL_STATUS
import com.android.bluetooth.bthelper.Constants.PACKAGE_ASI
import com.android.bluetooth.bthelper.R
import com.android.bluetooth.bthelper.getSharedPreferences
import com.android.bluetooth.bthelper.getUriAllowlist
import com.android.bluetooth.bthelper.setSingleDevice
import com.android.bluetooth.bthelper.pods.AccessoryControls.Control
import com.android.bluetooth.bthelper.utils.AACPManager
import com.android.bluetooth.bthelper.utils.AirPodsNotifications
import com.android.bluetooth.bthelper.utils.AirPodsParser
import com.android.bluetooth.bthelper.utils.BLEManager
import com.android.bluetooth.bthelper.utils.BluetoothConnectionManager
import com.android.bluetooth.bthelper.utils.BluetoothSocketManager
import com.android.bluetooth.bthelper.utils.DeviceIdentificationSdp
import com.android.bluetooth.bthelper.utils.DeviceInformationGatt
import com.android.bluetooth.bthelper.utils.KeyStorageManager
import com.android.bluetooth.bthelper.utils.PodsBatteryMetadata
import com.android.bluetooth.bthelper.utils.PodsUuidListener
import com.android.bluetooth.bthelper.utils.UuidReceiver
import com.android.bluetooth.bthelper.utils.clearLegacySettingsSlice
import com.android.bluetooth.bthelper.utils.models.AirPods5
import com.android.bluetooth.bthelper.utils.models.AirPodsPro2Clone
import com.android.bluetooth.bthelper.utils.models.Constants.Capability
import com.android.bluetooth.bthelper.utils.models.IPods
import com.android.bluetooth.bthelper.utils.models.RegularPods
import com.android.bluetooth.bthelper.utils.models.RegularPodsMetadata
import com.android.bluetooth.bthelper.utils.models.SinglePods
import com.android.bluetooth.bthelper.utils.models.SinglePodsMetadata
import com.android.bluetooth.bthelper.utils.publishDeviceSettingsDiscovery
import com.android.bluetooth.bthelper.utils.setBatteryThresholdMetadata
import com.android.bluetooth.bthelper.utils.setMetadataBoolean
import com.android.bluetooth.bthelper.utils.setMetadataString
import com.android.bluetooth.bthelper.utils.setPodsIconMetadata
import com.android.bluetooth.bthelper.utils.setMetadataValue
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintWriter
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * This is the class that does most of the work. It has 3 functions:
 * - Detect when AirPods are detected
 * - Receive beacons from AirPods and decode them
 */
class PodsService :
    Service(),
    PodsUuidListener,
    AACPManager.PacketCallback,
    BLEManager.AirPodsStatusListener,
    OnMetadataChangedListener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var bluetoothSocketManager: BluetoothSocketManager? = null
    private val availableDevices = linkedMapOf<String, BluetoothDevice>()
    private var activeSocket: BluetoothSocket? = null
    private var activeSession = 0L
    private var reconnectJob: Job? = null
    private var discoveryPublished = false
    private val batteryMetadata = PodsBatteryMetadata()
    private var lastWidgetBattery = BluetoothDevice.BATTERY_LEVEL_UNKNOWN

    @Volatile private var currentDevice: BluetoothDevice? = null

    @Volatile private var initialMetadataSet = false
    private var publishedModel: IPods? = null
    private var reportedModel: IPods? = null
    private var accessoryModel: IPods? = null
    private var sdpModel: IPods? = null
    private var gattModel: IPods? = null
    private var deviceInformationGatt: DeviceInformationGatt? = null
    private val sdpReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != DeviceIdentificationSdp.ACTION_RECORD ||
                intent.getParcelableExtra(BluetoothDevice.EXTRA_UUID, ParcelUuid::class.java) !=
                    DeviceIdentificationSdp.uuid
            ) return
            val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                ?: return
            acceptSdpRecord(device, intent)
        }
    }
    private var hasSplitBattery = false
    private var batterySourceSocket: BluetoothSocket? = null
    private var airohaService = false
    private val airohaEarbuds = object : RegularPods() {
        override val model = "AirPods-compatible earbuds (Airoha)"
    }
    @Volatile private var hasVerifiedModel = false
    @Volatile private var profileModel: IPods? = null
    private val supportsMotion: Boolean
        get() = when (val model = profileModel) {
            is RegularPods -> Capability.HEAD_GESTURES in model.capabilities
            is SinglePods -> Capability.HEAD_GESTURES in model.capabilities
            else -> false
        }
    private val genericEarbuds = RegularPods()
    private val genericHeadphones = SinglePods()
    private var publishedAsVerified = false

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var batteryNotif = AirPodsNotifications.BatteryNotification()
    val handler = Handler(Looper.getMainLooper())

    private class HeadTrackingStream(val service: Int) {
        private val intervalUs = if (service == 0x4f) 40_000 else 20_000
        private var startAttempts = 0
        private var nextStartAtMs = 0L
        private var startSent = false
        var receivedMotion = false

        fun startIfDue(socket: BluetoothSocket) {
            if (receivedMotion || startAttempts >= MAX_MOTION_START_ATTEMPTS) return
            val now = SystemClock.elapsedRealtime()
            if (now < nextStartAtMs) return
            startAttempts++
            nextStartAtMs = now + MOTION_START_RETRY_MS
            val sent = when (service) {
                0x4f -> AACPManager.setMotionServiceInterval(socket, service, intervalUs)
                else -> AACPManager.sendStartHeadTracking(socket, service == 0x10, intervalUs)
            }
            startSent = startSent || sent
            Log.d(TAG, "Motion start service=$service, attempt=$startAttempts, sent=$sent")
        }

        fun stop(socket: BluetoothSocket): Boolean {
            if (!startSent && !receivedMotion) return true
            return when (service) {
                0x4f -> AACPManager.setMotionServiceInterval(socket, 0x10, 0)
                else -> AACPManager.sendStopHeadTracking(socket, service == 0x10)
            }
        }
    }

    private var headTrackingStream: HeadTrackingStream? = null
    private var headTrackingSocket: BluetoothSocket? = null
    private var platformTracker: PodsHeadTracker? = null
    private var platformTracking = false
    private var platformTrackerJob: Job? = null

    var uuidReceiver: UuidReceiver? = null
    var bleManager: BLEManager? = null
    var keyStorageManager: KeyStorageManager? = null

    val shutdownFilter =
        IntentFilter().apply {
            addAction(Intent.ACTION_SHUTDOWN)
            setPriority(IntentFilter.SYSTEM_HIGH_PRIORITY)
        }
    val shutdownReceiver: BroadcastReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SHUTDOWN) {
                    stopSelf()
                }
            }
        }

    override fun onDeviceStatusChanged(
        currStatus: BLEManager.AirPodsStatus,
        prevStatus: BLEManager.AirPodsStatus?,
    ) {
        if (!currStatus.shortFormat && currStatus.connectionState == Constants.STATE_DISCONNECTED) {
            bluetoothSocketManager?.connectToSocket(currentDevice)
        }
        publishBleStatus(currStatus)
    }

    override fun onBroadcastFromNewAddress(status: BLEManager.AirPodsStatus) {}

    override fun onLidStateChanged(status: BLEManager.AirPodsStatus?, lidOpen: Boolean) {}

    override fun onEarStateChanged(
        status: BLEManager.AirPodsStatus,
        leftInEar: Boolean,
        rightInEar: Boolean,
    ) = Unit

    override fun onBatteryChanged(status: BLEManager.AirPodsStatus) {}

    @Synchronized
    private fun publishBleStatus(status: BLEManager.AirPodsStatus) {
        val device = currentDevice ?: return
        if (status.shortFormat && hasVerifiedModel) return
        if (!status.shortFormat && status.model != null && !hasVerifiedModel) {
            reportedModel = status.model
            hasVerifiedModel = true
        } else {
            status.model?.let { reportedModel = it }
        }
        hasSplitBattery = hasSplitBattery || status.model?.isSingle == false ||
            status.leftBattery >= 0 || status.rightBattery >= 0 || status.caseBattery >= 0
        if (batterySourceSocket == null || batterySourceSocket !== BluetoothConnectionManager.currentSocket) {
            batteryNotif.setBatteryDirect(
                leftLevel = status.leftBattery,
                leftCharging = status.isLeftCharging,
                rightLevel = status.rightBattery,
                rightCharging = status.isRightCharging,
                caseLevel = status.caseBattery,
                caseCharging = status.isCaseCharging,
            )
        }
        updatePodsStatus(device, publishBattery = true)
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    @Synchronized
    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>) {
        val source = when {
            hasVerifiedModel -> "verified BLE"
            sdpModel != null -> "SDP DIP"
            accessoryModel != null -> "AACP device information"
            gattModel != null -> "GATT DIS"
            reportedModel != null -> "identity-bound short BLE"
            publishedModel === airohaEarbuds -> "paired service UUIDs + AACP split battery"
            else -> "unknown"
        }
        val controls = AccessoryControls.state.value
        writer.println("Model: ${publishedModel?.model} (source=$source, Airoha service=$airohaService)")
        writer.println("AACP connected=${controls.connected}, battery=${batterySourceSocket != null}, declared=${controls.declared}, learned=${controls.learned}, mode=${controls.mode}, verified BLE=$hasVerifiedModel")
    }

    @Synchronized
    override fun onBatteryInfoReceived(batteryInfo: ByteArray) {
        val device = currentDevice ?: return
        val socket = BluetoothConnectionManager.currentSocket ?: return
        if (socket.remoteDevice != device) return
        if (!batteryNotif.setBattery(batteryInfo)) return
        batterySourceSocket = socket
        hasSplitBattery = hasSplitBattery || batteryNotif.hasSplitBattery
        updatePodsStatus(device, publishBattery = true)

    }

    override fun onEarDetectionReceived(earDetection: ByteArray) = Unit

    override fun onConversationAwarenessReceived(conversationAwareness: ByteArray) = Unit

    override fun onControlCommandReceived(controlCommand: ByteArray) = Unit

    override fun onOwnershipChangeReceived(owns: Boolean) = Unit

    override fun onOwnershipToFalseRequest(sender: String, reasonReverseTapped: Boolean) = Unit

    override fun onShowNearbyUI(sender: String) = Unit

    @Synchronized
    override fun onHeadTrackingReceived(socket: BluetoothSocket, packet: ByteArray) {
        if (activeSocket !== socket || headTrackingSocket !== socket) return
        val stream = headTrackingStream ?: return
        val motion = PodsHeadTracker.decodeMotion(packet, stream.service) ?: return
        stream.receivedMotion = true
        platformTracker?.publish(motion)
    }

    override fun onProximityKeysReceived(proximityKeys: ByteArray) {
        val address = currentDevice?.address ?: return
        val keys = AACPManager.parseProximityKeysResponse(proximityKeys)
        val keyStorageManager = this.keyStorageManager ?: return
        getSharedPreferences().edit {
            for (key in keys) {
                if (key.value.size != 16) continue
                val (iv, encryptedValue) = keyStorageManager.encrypt(key.value)
                val prefix = "${address}_${key.key.name}"
                putString("${prefix}_encrypted", Base64.encode(encryptedValue))
                putString("${prefix}_iv", Base64.encode(iv))
            }
            apply()
        }
    }

    override fun onStemPressReceived(stemPress: ByteArray) = Unit

    override fun onAudioSourceReceived(audioSource: ByteArray) = Unit

    override fun onConnectedDevicesReceived(connectedDevices: List<AACPManager.ConnectedDevice>) = Unit

    @Synchronized
    override fun onUnknownPacketReceived(socket: BluetoothSocket, packet: ByteArray) {
        val device = currentDevice ?: return
        if (BluetoothConnectionManager.currentSocket !== socket || socket.remoteDevice != device) return
        val model = AirPodsParser.parseDeviceInformation(packet) ?: return
        if (model !is AirPods5 && (hasVerifiedModel || accessoryModel != null)) return
        if (accessoryModel === model) return
        accessoryModel = model
        updatePodsStatus(device)
        refreshHeadTrackingStream()
    }

    @Synchronized
    private fun acceptSdpRecord(device: BluetoothDevice, intent: Intent) {
        if (currentDevice != device || device.bondState != BluetoothDevice.BOND_BONDED ||
            hasVerifiedModel || sdpModel != null
        ) return
        val model = DeviceIdentificationSdp.model(intent)
        if (model == null) {
            maybeProbeGatt(device)
            return
        }
        sdpModel = model
        deviceInformationGatt?.close()
        updatePodsStatus(device)
    }

    @Synchronized
    private fun maybeProbeGatt(device: BluetoothDevice) {
        if (deviceInformationGatt != null || hasVerifiedModel || sdpModel != null || accessoryModel != null) return
        val probe = DeviceInformationGatt(this, handler, ::acceptGattModel)
        deviceInformationGatt = probe
        probe.probe(device)
    }

    @Synchronized
    private fun acceptGattModel(device: BluetoothDevice, model: IPods) {
        if (currentDevice != device || device.bondState != BluetoothDevice.BOND_BONDED ||
            hasVerifiedModel || sdpModel != null || accessoryModel != null
        ) return
        gattModel = model
        updatePodsStatus(device)
    }

    private val adapterStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    availableDevices.clear()
                    detachDevice()
                    stopSelf()
                }
            }
        }
    }

    @Synchronized
    private fun onAacpLink(socket: BluetoothSocket, connected: Boolean) {
        val device = currentDevice ?: return
        if (socket.remoteDevice != device) return
        if (connected) {
            if (BluetoothConnectionManager.currentSocket !== socket || device.bondState != BluetoothDevice.BOND_BONDED) return
            reconnectJob?.cancel()
            activeSocket = socket
            activeSession = AccessoryControls.link(device.address) { control, _ ->
                control == Control.ALTERNATE_HEAD_TRACKING_PACKETS &&
                    BluetoothConnectionManager.currentSocket === socket &&
                    device.bondState == BluetoothDevice.BOND_BONDED
            } ?: return
            if (!discoveryPublished) discoveryPublished = device.publishDeviceSettingsDiscovery()
            startPlatformHeadTrackerUpdates()
        } else if (activeSocket === socket) {
            activeSocket = null
            activeSession = 0L
            AccessoryControls.link(device.address, null)
            AACPManager.disconnected()
            batterySourceSocket = null
            stopPlatformHeadTrackerUpdates()
            val manager = bluetoothSocketManager ?: return
            reconnectJob = serviceScope.launch(Dispatchers.Main) {
                delay(750)
                if (bluetoothSocketManager === manager && bluetoothAdapter?.isEnabled == true && device.isConnected) {
                    manager.connectToSocket(device)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()

        platformTracker =
            getSystemService(AudioManager::class.java)?.spatializer
                ?.takeIf { it.immersiveAudioLevel != Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE }
                ?.let(::PodsHeadTracker)

        keyStorageManager = KeyStorageManager()
        uuidReceiver = UuidReceiver(this)

        bluetoothAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

        AACPManager.setPacketCallback(this)

        registerReceiver(adapterStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), RECEIVER_EXPORTED)
        registerReceiver(shutdownReceiver, shutdownFilter, RECEIVER_NOT_EXPORTED)
        registerReceiver(sdpReceiver, IntentFilter(DeviceIdentificationSdp.ACTION_RECORD), RECEIVER_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val device =
            intent?.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                ?: return START_NOT_STICKY

        when (intent.action) {
            Constants.ACTION_CONNECTED -> {
                if (device.bondState != BluetoothDevice.BOND_BONDED || bluetoothAdapter?.isEnabled != true) return START_NOT_STICKY
                availableDevices[device.address] = device
                if (currentDevice == null) attachDevice(device)
                else if (currentDevice == device) bluetoothSocketManager?.connectToSocket(device)
            }
            Constants.ACTION_DISCONNECTED -> {
                availableDevices.remove(device.address)
                if (currentDevice == device) {
                    detachDevice()
                    val replacement = availableDevices.values.firstOrNull { it.bondState == BluetoothDevice.BOND_BONDED && it.isConnected }
                    if (replacement == null) stopSelfResult(startId) else attachDevice(replacement)
                }
            }
        }
        return START_NOT_STICKY
    }

    @Synchronized
    private fun attachDevice(device: BluetoothDevice) {
        currentDevice = device
        val services = device.uuids
        airohaService = services != null && Constants.PODS_UUID in services && AIROHA_SERVICE in services
        AccessoryControls.begin(device.address, getSharedPreferences(), false) { timer, delay ->
            handler.postDelayed(timer, delay)
        }
        bluetoothAdapter?.addOnMetadataChangedListener(device, mainExecutor, this)
        // Listen before the first read so a concurrent Fast Pair registration is observed.
        updatePodsStatus(device)
        bluetoothSocketManager = BluetoothSocketManager(
            serviceScope,
            { socket, connected -> handler.post { onAacpLink(socket, connected) } },
            { socket, packet ->
                handler.post {
                    if (activeSocket === socket && BluetoothConnectionManager.currentSocket === socket &&
                        currentDevice?.bondState == BluetoothDevice.BOND_BONDED
                    ) AACPManager.receivePacket(socket, packet)
                }
            },
        )
        bleManager = BLEManager(this, keyStorageManager!!).also { it.setAirPodsStatusListener(this) }
        bluetoothSocketManager?.connectToSocket(device)
        connect()
        bleManager?.startScanning(device)
        if (!DeviceIdentificationSdp.request(device)) maybeProbeGatt(device)
    }

    @Synchronized
    private fun detachDevice() {
        val device = currentDevice ?: return
        stopPlatformHeadTrackerUpdates()
        currentDevice = null
        lastWidgetBattery = BluetoothDevice.BATTERY_LEVEL_UNKNOWN
        discoveryPublished = false
        AccessoryControls.end(device.address)
        activeSocket = null
        activeSession = 0L
        reconnectJob?.cancel()
        reconnectJob = null
        bluetoothSocketManager?.disconnect()
        bluetoothSocketManager = null
        AACPManager.disconnected()
        bleManager?.stopScanning()
        bleManager = null
        bluetoothAdapter?.removeOnMetadataChangedListener(device, this)
        deviceInformationGatt?.close()
        deviceInformationGatt = null
        uuidReceiver?.onDestroy()
        initialMetadataSet = false
        publishedModel = null
        reportedModel = null
        accessoryModel = null
        sdpModel = null
        gattModel = null
        profileModel = null
        hasVerifiedModel = false
        publishedAsVerified = false
        hasSplitBattery = false
        batterySourceSocket = null
        batteryNotif = AirPodsNotifications.BatteryNotification()
    }

    fun connect() {
        currentDevice?.let { uuidReceiver?.onCreate(this, it) }
    }

    override fun onPodsDetected(device: BluetoothDevice?) {
        if (device == null) return
        connectToA2dpProfile(device)
    }

    private fun connectToA2dpProfile(device: BluetoothDevice) {
        val bluetoothAdapter = bluetoothAdapter ?: return
        val socketManager = bluetoothSocketManager ?: return

        bluetoothAdapter.getProfileProxy(
            this,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.A2DP && bluetoothSocketManager === socketManager &&
                        device in proxy.connectedDevices
                    ) socketManager.connectToSocket(device)
                    bluetoothAdapter.closeProfileProxy(profile, proxy)
                }

                override fun onServiceDisconnected(profile: Int) {}
            },
            BluetoothProfile.A2DP,
        )
    }

    override fun onDestroy() {
        detachDevice()
        synchronized(this) { platformTracker = null }
        unregisterReceiver(shutdownReceiver)
        unregisterReceiver(adapterStateReceiver)
        AACPManager.setPacketCallback(null)
        handler.removeCallbacksAndMessages(null)
        unregisterReceiver(sdpReceiver)
        bluetoothAdapter = null
        uuidReceiver?.onDestroy()
        uuidReceiver = null
        keyStorageManager = null

        serviceScope.cancel()

        super.onDestroy()
    }

    private fun startPlatformHeadTrackerUpdates() {
        if (platformTracker == null || platformTrackerJob != null) return
        platformTrackerJob = serviceScope.launch(Dispatchers.Main) {
            while (true) {
                refreshPlatformHeadTracker()
                delay(300)
            }
        }
    }

    private fun stopPlatformHeadTrackerUpdates() {
        platformTrackerJob?.cancel()
        platformTrackerJob = null
        platformTracking = false
        platformTracker?.close()
        refreshHeadTrackingStream()
    }

    @Synchronized
    private fun refreshPlatformHeadTracker() {
        val tracker = platformTracker ?: return
        val device = currentDevice
        if (device == null || device.bondState != BluetoothDevice.BOND_BONDED ||
            !supportsMotion ||
            activeSocket?.remoteDevice != device
        ) {
            platformTracking = false
            tracker.close()
        } else {
            val reporting = tracker.open(device.address) && tracker.isReporting()
            if (reporting != platformTracking) {
                platformTracking = reporting
                tracker.resetPose()
            }
        }
        refreshHeadTrackingStream()
    }

    private fun refreshHeadTrackingStream() {
        val socket = activeSocket?.takeIf { BluetoothConnectionManager.currentSocket === it }
        if (headTrackingSocket !== socket) {
            headTrackingSocket = socket
            headTrackingStream = null
            platformTracker?.resetPose()
        }
        val device = currentDevice
        if (socket == null || device == null || socket.remoteDevice != device) return
        val service = when {
            !platformTracking || !supportsMotion -> null
            profileModel is AirPods5 -> 0x4f
            AccessoryControls.state.value.value(Control.ALTERNATE_HEAD_TRACKING_PACKETS) == 1 -> 0x10
            else -> 0x0e
        }
        val stream = headTrackingStream
        if (stream?.service != service) {
            if (stream != null && !stream.stop(socket)) return
            headTrackingStream = service?.let(::HeadTrackingStream)
            platformTracker?.resetPose()
        }
        headTrackingStream?.startIfDue(socket)
    }

    private fun resToFile(resId: Int): File? {
        val drawable = ContextCompat.getDrawable(this, resId) ?: return null

        val iconDir = File(filesDir, "icons")
        if (!iconDir.exists()) {
            iconDir.mkdirs()
        }

        val iconFile = File(iconDir, resources.getResourceEntryName(resId) + ".png")
        if (iconFile.exists()) {
            return iconFile
        }

        try {
            val drawableWidth = drawable.intrinsicWidth
            val drawableHeight = drawable.intrinsicHeight
            if (drawableWidth <= 0 || drawableHeight <= 0) {
                Log.e(TAG, "Drawable has invalid intrinsic dimensions.")
                FileOutputStream(iconFile).use { out ->
                    drawable.toBitmap().compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                return iconFile
            }

            val squareSize = maxOf(drawableWidth, drawableHeight)

            val paddedBitmap = Bitmap.createBitmap(squareSize, squareSize, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(paddedBitmap)

            canvas.drawColor(Color.TRANSPARENT)

            val offsetX = (squareSize - drawableWidth) / 2f
            val offsetY = (squareSize - drawableHeight) / 2f

            drawable.setBounds(
                offsetX.toInt(),
                offsetY.toInt(),
                offsetX.toInt() + drawableWidth,
                offsetY.toInt() + drawableHeight,
            )
            drawable.draw(canvas)

            FileOutputStream(iconFile).use { out ->
                paddedBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }

            paddedBitmap.recycle()
        } catch (e: Exception) {
            Log.e(TAG, "Error processing icon bitmap", e)
            return null
        }

        return iconFile
    }

    // Convert internal resource address to URI
    private fun getIconUri(resId: Int): Uri? {
        val iconFile = resToFile(resId) ?: return null

        val uri = FileProvider.getUriForFile(this, Constants.AUTHORITY_FILE, iconFile)

        getUriAllowlist().forEach { pkg ->
            grantUriPermission(
                pkg,
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            )
        }

        return uri
    }

    private fun restoreInitialMetadata(device: BluetoothDevice, key: Int) {
        when (key) {
            BluetoothDevice.METADATA_COMPANION_APP -> {
                device.setMetadataString(
                    BluetoothDevice.METADATA_COMPANION_APP,
                    Constants.AUTHORITY_BTHELPER,
                )
            }
            BluetoothDevice.METADATA_SOFTWARE_VERSION -> {
                device.setMetadataString(
                    BluetoothDevice.METADATA_SOFTWARE_VERSION,
                    COMPANION_TYPE_NONE,
                )
            }
            BluetoothDevice.METADATA_ENHANCED_SETTINGS_UI_URI -> device.clearLegacySettingsSlice()
        }
    }

    private fun setInitialMetadata(device: BluetoothDevice): Boolean {
        val sliceCleared = device.clearLegacySettingsSlice()
        val companionSet = device.setMetadataString(
            BluetoothDevice.METADATA_COMPANION_APP,
            Constants.AUTHORITY_BTHELPER,
        )
        return device.setMetadataString(BluetoothDevice.METADATA_SOFTWARE_VERSION, COMPANION_TYPE_NONE) &&
            companionSet && sliceCleared
    }

    private fun setRegularPodsMetadata(
        device: BluetoothDevice,
        metadata: RegularPodsMetadata,
    ): Boolean {
        var ret =
            device.setMetadataString(
                BluetoothDevice.METADATA_MANUFACTURER_NAME,
                metadata.manufacturer,
            )
        ret = device.setMetadataString(BluetoothDevice.METADATA_MODEL_NAME, metadata.model) && ret
        ret =
            device.setMetadataValue(
                BluetoothDevice.METADATA_DEVICE_TYPE,
                BluetoothDevice.DEVICE_TYPE_UNTETHERED_HEADSET.toByteArray(),
            ) && ret
        ret = device.setMetadataBoolean(BluetoothDevice.METADATA_IS_UNTETHERED_HEADSET, true) && ret
        ret =
            device.setBatteryThresholdMetadata(
                BluetoothDevice.METADATA_MAIN_LOW_BATTERY_THRESHOLD,
                metadata.lowBattThreshold,
            ) && ret
        ret =
            device.setBatteryThresholdMetadata(
                BluetoothDevice.METADATA_UNTETHERED_LEFT_LOW_BATTERY_THRESHOLD,
                metadata.lowBattThreshold,
            ) && ret
        ret =
            device.setBatteryThresholdMetadata(
                BluetoothDevice.METADATA_UNTETHERED_RIGHT_LOW_BATTERY_THRESHOLD,
                metadata.lowBattThreshold,
            ) && ret
        ret =
            device.setBatteryThresholdMetadata(
                BluetoothDevice.METADATA_UNTETHERED_CASE_LOW_BATTERY_THRESHOLD,
                metadata.lowBattThreshold,
            ) && ret
        ret =
            setRegularPodsIconMetadata(
                device,
                metadata.drawable,
                metadata.leftDrawable,
                metadata.rightDrawable,
                metadata.caseDrawable,
            ) && ret
        return ret
    }

    private fun setRegularPodsIconMetadata(
        device: BluetoothDevice,
        drawable: Int,
        leftDrawable: Int,
        rightDrawable: Int,
        caseDrawable: Int,
    ): Boolean {
        val main = setRegularPodsIcon(device, BluetoothDevice.METADATA_MAIN_ICON, drawable)
        val left = setRegularPodsIcon(device, BluetoothDevice.METADATA_UNTETHERED_LEFT_ICON, leftDrawable)
        val right = setRegularPodsIcon(device, BluetoothDevice.METADATA_UNTETHERED_RIGHT_ICON, rightDrawable)
        val case = setRegularPodsIcon(device, BluetoothDevice.METADATA_UNTETHERED_CASE_ICON, caseDrawable)
        return main && left && right && case
    }

    private fun setRegularPodsIcon(device: BluetoothDevice, key: Int, drawable: Int): Boolean {
        val uri = if (drawable == 0) null else getIconUri(drawable) ?: return false
        return device.setPodsIconMetadata(key, uri)
    }

    private fun setSinglePodsMetadata(
        device: BluetoothDevice,
        metadata: SinglePodsMetadata,
    ): Boolean {
        var ret =
            device.setMetadataString(
                BluetoothDevice.METADATA_MANUFACTURER_NAME,
                metadata.manufacturer,
            )
        ret =
            device.setMetadataValue(
                BluetoothDevice.METADATA_DEVICE_TYPE,
                BluetoothDevice.DEVICE_TYPE_HEADSET.toByteArray(),
            ) && ret
        ret = device.setMetadataBoolean(BluetoothDevice.METADATA_IS_UNTETHERED_HEADSET, false) && ret
        ret = device.setMetadataString(BluetoothDevice.METADATA_MODEL_NAME, metadata.model) && ret
        ret =
            device.setBatteryThresholdMetadata(
                BluetoothDevice.METADATA_MAIN_LOW_BATTERY_THRESHOLD,
                metadata.lowBattThreshold,
            ) && ret
        return setRegularPodsIconMetadata(device, metadata.drawable, 0, 0, 0) && ret
    }

    @Synchronized
    override fun onMetadataChanged(device: BluetoothDevice, key: Int, value: ByteArray?) {
        if (currentDevice != device) return
        if (key == Constants.METADATA_FAST_PAIR_CUSTOMIZED_FIELDS) {
            // Treat the callback as a signal. It may describe an older payload than key 25 now has.
            if (profileModel != null || activeSession != 0L) {
                discoveryPublished = device.publishDeviceSettingsDiscovery()
            }
            return
        }
        if (initialMetadataSet) {
            restoreInitialMetadata(device, key)
        }
    }

    // Set metadata (icon, battery, charging status, etc.) for current device
    // and send broadcast that device status has changed
    @Synchronized
    private fun updatePodsStatus(device: BluetoothDevice, publishBattery: Boolean = false) {
        val model = when {
            accessoryModel is AirPods5 -> accessoryModel
            hasVerifiedModel -> reportedModel
            else -> sdpModel ?: accessoryModel ?: gattModel ?: reportedModel
        }
        if (model !== profileModel) {
            profileModel = model
            AccessoryControls.declare(device.address, AccessoryControls.profile(model))
            refreshHeadTrackingStream()
        }
        val presentation = model ?: when {
            airohaService && batterySourceSocket != null && hasSplitBattery -> airohaEarbuds
            hasSplitBattery -> genericEarbuds
            batterySourceSocket != null -> genericHeadphones
            // Remove artwork left by the retired manual override when no model is known.
            publishedModel == null && device.getMetadata(BluetoothDevice.METADATA_MODEL_NAME)
                ?.decodeToString() == "AirPods Pro 2 Compatible" -> genericEarbuds
            else -> null
        }
        if (!initialMetadataSet) initialMetadataSet = setInitialMetadata(device)
        if ((model != null || activeSession != 0L) && !discoveryPublished) {
            discoveryPublished = device.publishDeviceSettingsDiscovery()
        }
        if (presentation == null) return

        val verified = hasVerifiedModel && !airohaService
        if (publishedModel !== presentation || publishedAsVerified != verified) {
            val manufacturer = if (verified) presentation.manufacturer else genericEarbuds.manufacturer
            val published = when (presentation) {
                is RegularPods -> setRegularPodsMetadata(device, RegularPodsMetadata(
                    manufacturer = manufacturer,
                    model = if (airohaService && model != null && presentation !is AirPodsPro2Clone) {
                        "${presentation.model} (compatible)"
                    } else presentation.model,
                    lowBattThreshold = presentation.lowBattThreshold,
                    drawable = presentation.drawable,
                    leftDrawable = presentation.leftDrawable,
                    rightDrawable = presentation.rightDrawable,
                    caseDrawable = presentation.caseDrawable,
                ))
                is SinglePods -> setSinglePodsMetadata(device, SinglePodsMetadata(
                    manufacturer = manufacturer,
                    model = presentation.model,
                    lowBattThreshold = presentation.lowBattThreshold,
                    drawable = if (model == null) 0 else presentation.drawable,
                ))
                else -> false
            }
            if (published) {
                publishedModel = presentation
                publishedAsVerified = verified
                getSharedPreferences().setSingleDevice(presentation.isSingle)
            }
        }
        if (!publishBattery) return

        val batteries = batteryNotif.getBattery()
        val splitBattery = if (batterySourceSocket != null && batterySourceSocket === BluetoothConnectionManager.currentSocket) {
            batteryNotif.hasSplitBattery
        } else {
            model?.let { !it.isSingle } ?: hasSplitBattery
        }
        val batteryUnified = batteryMetadata.publish(device, batteries, splitBattery)
        if (batteryUnified != lastWidgetBattery) {
            lastWidgetBattery = batteryUnified
            if (batteryUnified in 0..100) notifyBatteryWidget(batteryUnified, device)
        }
    }

    // Keep the widget's nested HF payload private to its explicit receiver. SettingsLib
    // observes metadata; Bluetooth itself owns global HFP and battery change broadcasts.
    private fun notifyBatteryWidget(batteryUnified: Int, device: BluetoothDevice) {
        // Update battery status for this device
        val intent: Intent =
            Intent(ACTION_HF_INDICATORS_VALUE_CHANGED).apply {
                putExtra(EXTRA_HF_INDICATORS_IND_ID, HF_INDICATOR_BATTERY_LEVEL_STATUS)
                putExtra(EXTRA_HF_INDICATORS_IND_VALUE, batteryUnified)
                putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            }
        // Update Android Settings Intelligence's battery widget
        val statusIntent: Intent =
            Intent(ACTION_ASI_UPDATE_BLUETOOTH_DATA).apply {
                setPackage(PACKAGE_ASI)
                putExtra(ACTION_BATTERY_LEVEL_CHANGED, intent)
            }
        sendBroadcastAsUser(statusIntent, UserHandle.ALL)
    }

    companion object {
        private val AIROHA_SERVICE = ParcelUuid.fromString("00000000-0000-0000-0099-aabbccddeeff")
        private const val MOTION_START_RETRY_MS = 1_200L
        private const val MAX_MOTION_START_ATTEMPTS = 3
        const val TAG: String = "PodsService"
    }
}
