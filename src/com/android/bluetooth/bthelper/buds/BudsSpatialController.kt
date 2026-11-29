/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.bluetooth.bthelper.buds

import android.Manifest
import android.app.ActivityManager
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothLeAudio
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.DeadSystemRuntimeException
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import com.android.bluetooth.bthelper.buds.BudsSpatialProtocol as Protocol
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

internal class BudsSpatialController private constructor(private val context: Context) {
    data class State(
        val switches: Protocol.Switches,
        val ready: Boolean,
        val model: Protocol.Model? = null,
        val spatialSupported: Boolean = false,
    )

    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val audioManager = requireNotNull(context.getSystemService(AudioManager::class.java))
    private val spatializer = audioManager.spatializer
    private val preferences = context.getSharedPreferences("buds_spatial", Context.MODE_PRIVATE)
    private val batteryPreferences = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("buds_battery_metadata", Context.MODE_PRIVATE)
    private val worker = Handler(HandlerThread("BudsSpatial").apply { start() }.looper)
    private val published = ConcurrentHashMap<String, State>()
    // The worker owns the sessions, consumers, profile proxies and retry state.
    private val sessions = mutableMapOf<String, Session>()
    private val profiles = mutableMapOf<Int, BluetoothProfile>()
    // A full cleanup stays pending until the owned identity keys have also been cleared.
    private val batteryCleanup = mutableMapOf<String, Boolean>()
    private val retryBatteryCleanup = Runnable {
        runOnWorker { batteryCleanup.keys.toList().forEach { clearBattery(it) } }
    }
    private val disconnected = mutableSetOf<String>()
    private data class Retry(val delay: Long, val at: Long)
    private val retries = mutableMapOf<String, Retry>()
    private enum class SharedRecovery { RECONNECT, STANDALONE }
    private val sharedRecovery = mutableMapOf<String, SharedRecovery>()
    private val sdpRequested = mutableSetOf<String>()
    private val headTrackers = mutableMapOf<String, BudsHeadTracker>()
    private val reportingTrackers = mutableSetOf<String>()
    private val pollTrackers = Runnable { runOnWorker(::pollHeadTrackers) }

    init {
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_UUID)
            addAction(Intent.ACTION_USER_FOREGROUND)
            addAction(Intent.ACTION_USER_BACKGROUND)
        }
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                runOnWorker {
                    val device = intent.getParcelableExtra(
                        BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java,
                    )
                    val forgotten = device?.takeIf {
                        intent.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED &&
                            it.bondState == BluetoothDevice.BOND_NONE
                    }?.address
                    if (device != null) {
                        val address = device.address
                        val classic = intent.getIntExtra(
                            BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO,
                        ) != BluetoothDevice.TRANSPORT_LE
                        when (intent.action) {
                            BluetoothDevice.ACTION_ACL_DISCONNECTED -> if (classic) {
                                disconnected.add(address)
                                clearBattery(address)
                            }
                            BluetoothDevice.ACTION_ACL_CONNECTED -> if (classic) {
                                disconnected.remove(address)
                            }
                            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
                            BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED -> {
                                if (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) ==
                                    BluetoothProfile.STATE_CONNECTED
                                ) {
                                    disconnected.remove(address)
                                }
                            }
                        }
                    }
                    reconcileAfterBroadcast(forgotten)
                    notifySettings()
                }
            }
        }, filter, Manifest.permission.BLUETOOTH_PRIVILEGED, worker, Context.RECEIVER_EXPORTED)

        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                post {
                    profiles[profile] = proxy
                    reconcile()
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                post {
                    profiles.remove(profile)
                    reconcile()
                }
            }
        }
        post {
            adapter?.getProfileProxy(context, listener, BluetoothProfile.A2DP)
            adapter?.getProfileProxy(context, listener, BluetoothProfile.HEADSET)
            adapter?.getProfileProxy(context, listener, BluetoothProfile.LE_AUDIO)
        }
    }

    fun state(address: String): State? {
        if (!isCurrentUser()) return null
        val bluetooth = adapter ?: return null
        val device = bluetooth.bondedDevices.firstOrNull { it.address == address } ?: return null
        val connected = device.isConnected
        val cached = cached(address)
        val peerModel = published[address]?.model?.takeIf { connected }
        val model = peerModel ?: modelOf(device)
        val hasService = hasService(device, model?.transport ?: Protocol.Transport.BUDS)
        val verified = peerModel != null || hasService || cached != null
        return if (verified && (cached != null || model != null)) {
            State(
                cached?.switches ?: DISABLED_SPATIAL,
                ready = connected,
                model = model,
                spatialSupported = model?.supportsSpatialControl ?: (cached != null),
            )
        } else {
            null
        }
    }

    private fun reconcileAfterBroadcast(forgetAddress: String?) {
        if (forgetAddress != null) {
            sessions[forgetAddress]?.close(retry = false)
            published.remove(forgetAddress)
            clearBattery(forgetAddress, clearIdentity = true)
            disconnected.remove(forgetAddress)
            preferences.edit().remove(forgetAddress).apply()
            retries.remove(forgetAddress)
            sharedRecovery.remove(forgetAddress)
            sdpRequested.remove(forgetAddress)
        }
        reconcile()
    }

    private fun post(delayMillis: Long = 0, action: () -> Unit) {
        worker.postDelayed({ runOnWorker(action) }, delayMillis)
    }

    private fun runOnWorker(action: () -> Unit) {
        try {
            action()
        } catch (e: SecurityException) {
            stopSessions(e)
        } catch (e: IllegalStateException) {
            stopSessions(e)
        } catch (e: DeadSystemRuntimeException) {
            stopSessions(e)
        }
    }

    private fun stopSessions(error: RuntimeException) {
        Log.w(TAG, "Spatial control temporarily unavailable", error)
        sessions.values.toList().forEach { it.close(retry = false) }
        sharedRecovery.clear()
        batteryAddresses().forEach { clearBattery(it) }
        headTrackers.keys.toList().forEach(::removeHeadTracker)
        worker.removeCallbacks(pollTrackers)
    }

    fun request(address: String, tracking: Boolean, enabled: Boolean) {
        post {
            val current = state(address)?.takeIf { it.ready && it.spatialSupported }?.switches
                ?: return@post
            if (tracking && !current.spatial) return@post
            val target = if (tracking) current.copy(tracking = enabled)
                    else current.copy(spatial = enabled)
            if (target == current) return@post
            if (!spatializer.setBluetoothSpatialAudioState(
                    address, target.spatial, target.spatial && target.tracking
                )
            ) {
                Log.w(TAG, "Could not apply the requested spatial audio state")
                return@post
            }
            remember(address, target)
            notifySettings()
            reconcile()
            sessions[address]?.updatePose()
        }
    }

    private fun reconcile() {
        val active = isCurrentUser() && adapter?.isEnabled == true
        val connected = if (active) {
            profiles.values.flatMap { it.connectedDevices }
                .associateBy { it.address }
                .filterValues {
                    it.address !in disconnected &&
                        it.bondState == BluetoothDevice.BOND_BONDED && it.isConnected
                }
        } else {
            emptyMap()
        }
        sdpRequested.retainAll(connected.keys)
        retries.keys.retainAll(connected.keys)
        batteryAddresses().filter { address ->
            !active || address in batteryCleanup || address in disconnected ||
                (address !in connected && (address in sessions ||
                    adapter?.getRemoteDevice(address)?.isConnected != true))
        }.forEach { clearBattery(it) }
        val trackingEligible = mutableSetOf<String>()
        val demanded = mutableSetOf<String>()
        for ((address, device) in connected) {
            val model = modelOf(device)
            val saved = cached(address)?.switches
            val transport = model?.transport ?: Protocol.Transport.BUDS
            val hasStandaloneService = hasService(device, transport)
            val supportsShared = transport == Protocol.Transport.BUDS
            val supportsSpatial = model?.supportsSpatialControl ?: (saved != null)
            val batteryEnabled = model != null
            if (!supportsSpatial && !batteryEnabled) continue
            val trackingEnabled = saved?.spatial == true && saved.tracking
            // The virtual socket has no peer SDP record.
            if (!hasStandaloneService && (!supportsShared || !(trackingEnabled || batteryEnabled))) {
                if (model != null || saved != null) requestSdp(device)
                continue
            }
            if (trackingEnabled) {
                trackingEligible.add(address)
                headTrackers.getOrPut(address) { BudsHeadTracker(spatializer, address) }
            }
            if (!batteryEnabled && (address !in trackingEligible || address !in reportingTrackers)) continue

            demanded.add(address)
            val session = sessions[address]
            if (session != null) {
                session.updatePose()
                continue
            }
            if (SystemClock.elapsedRealtime() < (retries[address]?.at ?: 0L)) continue
            if (supportsShared && sharedRecovery[address] != SharedRecovery.STANDALONE &&
                startSession(device, transport, model, shared = true)
            ) continue
            if (!hasStandaloneService && !batteryEnabled) {
                sharedRecovery[address] = SharedRecovery.STANDALONE
                requestSdp(device)
                continue
            }
            sharedRecovery.remove(address)
            if (!startSession(device, transport, model, shared = false)) retryLater(address)
        }
        sessions.values.toList().forEach {
            if (it.address !in demanded) it.close(retry = false)
        }
        sharedRecovery.keys.retainAll(demanded)
        (headTrackers.keys - trackingEligible).forEach(::removeHeadTracker)
        scheduleTrackerPoll()
    }

    private fun startSession(
        device: BluetoothDevice,
        transport: Protocol.Transport,
        model: Protocol.Model?,
        shared: Boolean,
    ): Boolean {
        val socket = try {
            if (shared) {
                device.createRfcommSocketToServiceRecord(SHARED_SENSOR_UUID)
            } else {
                device.createInsecureRfcommSocketToServiceRecord(SERVICE_UUIDS.getValue(transport))
            }
        } catch (e: IOException) {
            val link = if (shared) "shared sensor" else "spatial control"
            Log.w(TAG, "Could not create $link socket", e)
            return false
        }
        val session = Session(device, socket, transport, model, shared)
        sessions[session.address] = session
        session.start()
        return true
    }

    private fun requestSdp(device: BluetoothDevice) {
        if (sdpRequested.add(device.address)) device.fetchUuidsWithSdp()
    }

    private fun removeHeadTracker(address: String) {
        reportingTrackers.remove(address)
        headTrackers.remove(address)?.let { runCatching { it.close() } }
    }

    private fun scheduleTrackerPoll() {
        if (headTrackers.isEmpty()) {
            worker.removeCallbacks(pollTrackers)
        } else if (!worker.hasCallbacks(pollTrackers)) {
            worker.postDelayed(pollTrackers, SENSOR_POLL_MS)
        }
    }

    private fun pollHeadTrackers() {
        if (!isCurrentUser()) {
            reconcile()
            return
        }
        val playingMusic = audioManager.isMusicActive
        var demandChanged = false
        for ((address, tracker) in headTrackers) {
            // Android can request sensor reports while its spatializer has no playing track.
            val changed = if (playingMusic && tracker.wantsReports()) reportingTrackers.add(address)
                    else reportingTrackers.remove(address)
            demandChanged = demandChanged || changed
        }
        if (demandChanged) reconcile()
        headTrackers.keys.forEach { sessions[it]?.updatePose() }
        scheduleTrackerPoll()
    }

    private fun retryLater(address: String) {
        val delay = (retries[address]?.let { it.delay * 2 } ?: RETRY_MS)
            .coerceAtMost(MAX_RETRY_MS)
        val retry = Retry(delay, SystemClock.elapsedRealtime() + delay)
        retries[address] = retry
        post(delay) {
            if (retries[address] === retry) reconcile()
        }
    }

    private fun hasService(device: BluetoothDevice, transport: Protocol.Transport): Boolean =
        device.uuids?.any { it.uuid == SERVICE_UUIDS.getValue(transport) } == true

    private fun modelOf(device: BluetoothDevice): Protocol.Model? =
        Protocol.Model.fromIdentifier(
            device.getMetadata(BluetoothDevice.METADATA_MODEL_NAME)?.decodeToString()
        ) ?: Protocol.Model.fromIdentifier(device.name)
            ?: Protocol.Model.BUDS.takeIf { hasService(device, Protocol.Transport.LEGACY) }

    private fun cached(address: String): State? {
        val value = preferences.getInt(address, -1)
        if (value < 0) return null
        return State(Protocol.Switches(value and 1 != 0, value and 2 != 0), ready = false)
    }

    private fun remember(address: String, switches: Protocol.Switches) {
        val value = (if (switches.spatial) 1 else 0) or (if (switches.tracking) 2 else 0)
        preferences.edit().putInt(address, value).apply()
    }

    private fun publishBattery(
        device: BluetoothDevice, model: Protocol.Model?, battery: Protocol.Battery,
    ) {
        val address = device.address
        if (batteryCleanup[address] == true && !clearBattery(address)) return
        if (battery.left == null && battery.right == null && battery.caseLevel == null) {
            clearBattery(address)
            return
        }

        batteryCleanup.remove(address)
        // Preserve the existing Android unknown marker for the Buds4 layout.
        val unknown = BluetoothDevice.BATTERY_LEVEL_UNKNOWN.takeIf { model == Protocol.Model.BUDS4 }
        val values = mapOf(
            BluetoothDevice.METADATA_UNTETHERED_LEFT_BATTERY to (battery.left ?: unknown)?.toString(),
            BluetoothDevice.METADATA_UNTETHERED_RIGHT_BATTERY to (battery.right ?: unknown)?.toString(),
            BluetoothDevice.METADATA_UNTETHERED_CASE_BATTERY to (battery.caseLevel ?: unknown)?.toString(),
            BluetoothDevice.METADATA_UNTETHERED_LEFT_CHARGING to battery.leftCharging?.toString()?.uppercase(),
            BluetoothDevice.METADATA_UNTETHERED_RIGHT_CHARGING to battery.rightCharging?.toString()?.uppercase(),
            BluetoothDevice.METADATA_UNTETHERED_CASE_CHARGING to battery.caseCharging?.toString()?.uppercase(),
        )
        var complete = true
        for ((key, value) in values) {
            val updated = if (value != null) {
                publishBatteryValue(device, key, value)
            } else {
                clearBatteryValue(device, key)
            }
            if (!updated) complete = false
        }
        if (complete && publishBatteryValue(device, BluetoothDevice.METADATA_IS_UNTETHERED_HEADSET, "TRUE")) {
            publishBatteryValue(
                device, BluetoothDevice.METADATA_DEVICE_TYPE, BluetoothDevice.DEVICE_TYPE_UNTETHERED_HEADSET,
            )
        }
    }

    private fun publishBatteryValue(device: BluetoothDevice, key: Int, value: String): Boolean {
        val entry = batteryKey(device.address, key)
        val bytes = value.encodeToByteArray()
        return runCatching {
            val current = device.getMetadata(key)
            val owned = batteryPreferences.getString(entry, null)
            if (current?.contentEquals(bytes) == true) {
                owned == null || owned == value || batteryPreferences.edit().remove(entry).commit()
            } else if (device.setMetadata(key, bytes)) {
                batteryPreferences.edit().putString(entry, value).commit()
            } else {
                false
            }
        }.getOrDefault(false)
    }

    private fun batteryKey(address: String, key: Int) = "$address/$key"

    private fun batteryAddresses(): Set<String> = batteryPreferences.all.keys
        .map { it.substringBefore('/') }
        .filter { BluetoothAdapter.checkBluetoothAddress(it) }
        .toSet()

    private fun clearBattery(address: String, clearIdentity: Boolean = false): Boolean {
        val removeIdentity = clearIdentity || batteryCleanup[address] == true
        val order = if (removeIdentity) FULL_BATTERY_CLEAR_ORDER else BATTERY_CLEAR_ORDER
        val keys = order.filter { batteryPreferences.contains(batteryKey(address, it)) }
        if (keys.isEmpty()) {
            batteryCleanup.remove(address)
            return true
        }
        batteryCleanup[address] = removeIdentity
        val bluetooth = adapter?.takeIf { it.isEnabled } ?: return false
        val device = bluetooth.getRemoteDevice(address)
        for (key in keys) {
            if (!clearBatteryValue(device, key)) {
                if (isCurrentUser() && !worker.hasCallbacks(retryBatteryCleanup)) {
                    worker.postDelayed(retryBatteryCleanup, RETRY_MS)
                }
                return false
            }
        }
        batteryCleanup.remove(address)
        return true
    }

    private fun clearBatteryValue(device: BluetoothDevice, key: Int): Boolean {
        val entry = batteryKey(device.address, key)
        val owned = batteryPreferences.getString(entry, null) ?: return true
        return runCatching {
            val current = device.getMetadata(key)
            when {
                current == null -> isCurrentUser()
                !current.contentEquals(owned.encodeToByteArray()) -> true
                else -> device.setMetadata(key, byteArrayOf())
            } && batteryPreferences.edit().remove(entry).commit()
        }.getOrDefault(false)
    }

    private fun notifySettings() {
        context.contentResolver.notifyChange(BudsSpatialProvider.URI, null)
    }

    private inner class Session(
        val device: BluetoothDevice,
        private val socket: BluetoothSocket,
        private val transport: Protocol.Transport,
        model: Protocol.Model?,
        private val shared: Boolean,
    ) {
        val address: String = device.address
        private val startedAt = SystemClock.elapsedRealtime()
        private val latestPose = AtomicReference<Pair<Protocol.Sample, Long>?>()
        private var peer: Protocol.Switches? = null
        private var sensorSupported = false
        private var attachStartedAt = 0L
        private var keepAliveAt = 0L
        private var lastPoseAt = 0L
        private var outputReady = false
        private var pending: Protocol.Switches? = null
        private var peerModel = model
        private var basicBattery: Protocol.Battery? = null
        private var sensorQueries = 0
        private var handshakeDeadline = 0L

        private fun wantsPose(): Boolean {
            val saved = cached(address)?.switches
            return saved?.spatial == true && saved.tracking && address in reportingTrackers
        }

        private val spatialSupported: Boolean
            get() = peerModel?.supportsSpatialControl ?: (cached(address) != null)

        fun start() {
            post(if (shared) SHARED_CONNECT_TIMEOUT_MS else HANDSHAKE_TIMEOUT_MS) {
                if (sessions[address] !== this || outputReady) return@post
                if (shared) recoverShared() else close()
            }
            Thread({
                try {
                    var loggedInvalidPose = false
                    socket.connect()
                    post {
                        if (sessions[address] !== this) return@post
                        outputReady = true
                        updatePose()
                    }
                    Protocol.read(socket.inputStream, transport.legacyHeader) { frame ->
                        if (frame.id == Protocol.SENSOR_EVENT &&
                            frame.payload.firstOrNull()?.toInt() == Protocol.POSE
                        ) {
                            val sample = Protocol.pose(frame.payload)
                            if (sample != null) {
                                val timestamp = SystemClock.elapsedRealtimeNanos()
                                if (latestPose.getAndSet(sample to timestamp) == null) {
                                    post { drainPose() }
                                }
                            } else if (!loggedInvalidPose) {
                                loggedInvalidPose = true
                                Log.d(TAG, "Invalid pose payload size=${frame.payload.size}")
                            }
                        } else if (!shared || frame.id == Protocol.STATUS ||
                            frame.id == Protocol.EXTENDED_STATUS
                        ) {
                            post { onFrame(frame) }
                        }
                    }
                } catch (e: IOException) {
                    Log.d(TAG, "Spatial control link ended", e)
                } catch (e: SecurityException) {
                    Log.w(TAG, "Spatial control socket permission unavailable", e)
                } catch (e: IllegalStateException) {
                    Log.d(TAG, "Bluetooth unavailable for spatial control", e)
                } catch (e: DeadSystemRuntimeException) {
                    Log.d(TAG, "Bluetooth service stopped during spatial control", e)
                } finally {
                    post {
                        if (sessions[address] !== this) return@post
                        if (shared) recoverShared(reconnect = true) else close()
                    }
                }
            }, "BudsSpatialRfcomm").start()
        }

        private fun querySpatialSensor() {
            if (!outputReady || !spatialSupported || sensorSupported || sensorQueries != 0) return
            sendSensorQuery()
        }

        private fun sendSensorQuery() {
            if (sessions[address] !== this || sensorSupported) return
            if (!wantsPose()) {
                sensorQueries = 0
                return
            }
            if (sensorQueries >= MAX_SENSOR_QUERIES || !control(Protocol.QUERY_SENSOR)) return
            sensorQueries++
            post(SENSOR_QUERY_RETRY_MS) { sendSensorQuery() }
        }

        private fun onFrame(frame: Protocol.Frame) {
            if (sessions[address] !== this || !isCurrentUser() || address in disconnected ||
                !device.isConnected || device.bondState != BluetoothDevice.BOND_BONDED
            ) return
            when (frame.id) {
                Protocol.STATUS -> {
                    val battery = Protocol.battery(frame, peerModel)
                    if (!shared && spatialSupported) {
                        send(Protocol.STATUS, byteArrayOf(0), response = true)
                    }
                    if (battery != null && sessions[address] === this) {
                        basicBattery = battery
                        publishBattery(device, peerModel, battery)
                    }
                }
                Protocol.EXTENDED_STATUS -> {
                    updatePeerModel(frame.payload)
                    Protocol.battery(frame, peerModel, basicBattery)?.let {
                        publishBattery(device, peerModel, it)
                    }
                    if (!shared) {
                        if (spatialSupported && pending == null) {
                            Protocol.initialState(frame.payload)?.let { acceptPeer(it) }
                        }
                        publishCurrent()
                    }
                }
                Protocol.ACK -> {
                    Protocol.acknowledgedState(frame.payload)?.let(::confirmSpatialRequest)
                }
                Protocol.SENSOR_EVENT -> {
                    if (frame.payload.size >= 2 &&
                        frame.payload[0].toInt() == Protocol.SENSOR_SUPPORTED &&
                        frame.payload[1].toInt() == 1
                    ) {
                        sensorSupported = true
                        updatePose()
                    }
                }
                Protocol.SENSOR_CONTROL -> {
                    if (attachStartedAt != 0L &&
                        frame.payload.firstOrNull()?.toInt() == Protocol.ATTACHED
                    ) {
                        Log.d(TAG, "Peer acknowledged sensor attach")
                    }
                }
            }
        }

        private fun updatePeerModel(payload: ByteArray) {
            val detected = Protocol.Model.fromStatus(payload, transport, peerModel) ?: return
            if (peerModel == detected) return
            basicBattery = null
            if (peerModel != null) clearBattery(address, clearIdentity = true)
            peerModel = detected.takeIf { it.transport == transport }
        }

        private fun syncPeerTracking(target: Protocol.Switches) {
            pending = target
            val payload = byteArrayOf(
                target.spatial.wireValue(), (target.spatial && target.tracking).wireValue(),
            )
            if (send(Protocol.SPATIAL, payload)) {
                Log.d(TAG, "Requested spatial=${target.spatial}, tracking=${target.tracking}")
                post(REQUEST_TIMEOUT_MS) {
                    if (sessions[address] === this && pending === target) {
                        Log.w(TAG, "Spatial control request timed out")
                        close()
                    }
                }
            }
        }

        private fun Protocol.Switches.matches(requested: Protocol.Switches): Boolean =
            spatial == requested.spatial && (!spatial || tracking == requested.tracking)

        private fun confirmSpatialRequest(state: Protocol.Switches) {
            val requested = pending ?: return
            if (!state.matches(requested)) return
            pending = null
            acceptPeer(state)
        }

        private fun acceptPeer(state: Protocol.Switches) {
            peer = state
            updatePose()
        }

        private fun publishCurrent() {
            if (sessions[address] !== this) return
            val state = State(
                cached(address)?.switches ?: DISABLED_SPATIAL,
                ready = device.isConnected,
                model = peerModel,
                spatialSupported = spatialSupported,
            )
            if (published.put(address, state) != state) notifySettings()
        }

        fun updatePose() {
            if (sessions[address] !== this) return
            if (!isCurrentUser() || !device.isConnected || device.bondState != BluetoothDevice.BOND_BONDED) {
                close(retry = false)
                return
            }
            val saved = cached(address)?.switches
            val demand = saved?.spatial == true && saved.tracking && address in reportingTrackers
            if (shared) {
                updateSharedPose(demand)
                return
            }
            if (demand && outputReady && !hasControlState()) {
                if (handshakeDeadline == 0L) {
                    val deadline = SystemClock.elapsedRealtime() + HANDSHAKE_TIMEOUT_MS
                    handshakeDeadline = deadline
                    post(HANDSHAKE_TIMEOUT_MS) {
                        if (sessions[address] === this && handshakeDeadline == deadline &&
                            wantsPose() && !hasControlState()
                        ) close()
                    }
                }
                querySpatialSensor()
            } else {
                handshakeDeadline = 0L
            }
            val reported = peer
            if (!sensorSupported || !demand || saved == null || reported == null || pending != null) {
                stopPose()
                return
            }
            if (!reported.matches(saved)) {
                stopPose()
                syncPeerTracking(saved)
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (attachStartedAt == 0L) {
                if (control(Protocol.ATTACH)) {
                    attachStartedAt = now
                    keepAliveAt = now
                    Log.d(TAG, "Requested sensor attach")
                }
            } else if (now - keepAliveAt >= KEEP_ALIVE_MS) {
                keepAliveAt = now
                control(Protocol.KEEP_ALIVE)
                if (now - maxOf(attachStartedAt, lastPoseAt) >= POSE_TIMEOUT_MS) {
                    Log.d(TAG, "Sensor pose stream timed out")
                    stopPose()
                }
            }
        }

        private fun updateSharedPose(demand: Boolean) {
            if (!outputReady) return
            val active = attachStartedAt != 0L
            val now = SystemClock.elapsedRealtime()
            if (demand != active) {
                // This is consumed by the local tap and cannot reach the peer.
                try {
                    socket.outputStream.write(
                        if (demand) Protocol.SHARED_POSE_ON else Protocol.SHARED_POSE_OFF,
                    )
                } catch (_: IOException) {
                    recoverShared(reconnect = true)
                    return
                }
                if (demand) attachStartedAt = now else stopPose()
            } else if (active && now - maxOf(attachStartedAt, lastPoseAt) >= POSE_TIMEOUT_MS) {
                Log.d(TAG, "Shared sensor pose stream timed out")
                recoverShared()
            }
        }

        private fun drainPose() {
            val (sample, timestamp) = latestPose.getAndSet(null) ?: return
            val timestampMs = timestamp / 1_000_000L
            if (sessions[address] !== this || attachStartedAt == 0L ||
                timestampMs < attachStartedAt
            ) return
            // Pose data can arrive before the attach acknowledgement.
            if (lastPoseAt == 0L) Log.d(TAG, "Received the first pose after sensor attach")
            lastPoseAt = timestampMs
            headTrackers[address]?.publish(sample, timestamp)
        }

        private fun stopPose() {
            if (attachStartedAt == 0L) return
            attachStartedAt = 0L
            lastPoseAt = 0L
            latestPose.set(null)
            headTrackers[address]?.resetPose()
            if (!shared) control(Protocol.DETACH)
        }

        private fun control(subcommand: Int) =
            send(Protocol.SENSOR_CONTROL, byteArrayOf(subcommand.toByte()))

        private fun send(id: Int, payload: ByteArray, response: Boolean = false): Boolean {
            if (shared || !outputReady || sessions[address] !== this) return false
            try {
                socket.outputStream.write(
                    Protocol.encode(id, payload, response, transport.legacyHeader)
                )
                return true
            } catch (e: IOException) {
                close()
                return false
            }
        }

        private fun hasControlState(): Boolean = sensorSupported && peer != null

        private fun recoverShared(reconnect: Boolean = false) {
            // Retry once if an established stream ended. A stalled stream goes to standalone.
            val established = if (wantsPose()) lastPoseAt != 0L else outputReady
            sharedRecovery[address] = if (reconnect && established && address !in sharedRecovery) {
                SharedRecovery.RECONNECT
            } else {
                SharedRecovery.STANDALONE
            }
            close(retry = false)
            // Let the current tracker poll finish before changing the tracker set.
            post { reconcile() }
        }

        fun close(retry: Boolean = true) {
            if (!sessions.remove(address, this)) return
            // Closing also aborts a pending connect or read on the socket thread.
            runCatching { socket.close() }
            if (attachStartedAt != 0L) headTrackers[address]?.resetPose()
            if (SystemClock.elapsedRealtime() - startedAt >= HEALTHY_SESSION_MS &&
                (hasControlState() || (outputReady && peerModel != null))
            ) retries.remove(address)
            if (retry) retryLater(address)
            if (published.remove(address) != null) runCatching { notifySettings() }
        }
    }

    private fun Boolean.wireValue(): Byte = if (this) 1 else 0

    companion object {
        private const val TAG = "BudsSpatial"
        private const val RETRY_MS = 5_000L
        private const val MAX_RETRY_MS = 60_000L
        private const val HEALTHY_SESSION_MS = 30_000L
        private const val SHARED_CONNECT_TIMEOUT_MS = 3_000L
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val MAX_SENSOR_QUERIES = 3
        private const val SENSOR_QUERY_RETRY_MS = 1_000L
        private const val REQUEST_TIMEOUT_MS = 3_000L
        private const val KEEP_ALIVE_MS = 2_000L
        private const val POSE_TIMEOUT_MS = 4_000L
        private const val SENSOR_POLL_MS = 250L
        private val SHARED_SENSOR_UUID = UUID.fromString("b09d868f-176c-43b2-9510-320f490e91c6")
        private val SERVICE_UUIDS = Protocol.Transport.entries.associateWith { UUID.fromString(it.service) }
        private val BATTERY_CLEAR_ORDER = listOf(
            BluetoothDevice.METADATA_UNTETHERED_CASE_CHARGING,
            BluetoothDevice.METADATA_UNTETHERED_RIGHT_CHARGING,
            BluetoothDevice.METADATA_UNTETHERED_LEFT_CHARGING,
            BluetoothDevice.METADATA_UNTETHERED_CASE_BATTERY,
            BluetoothDevice.METADATA_UNTETHERED_RIGHT_BATTERY,
            BluetoothDevice.METADATA_UNTETHERED_LEFT_BATTERY,
        )
        private val FULL_BATTERY_CLEAR_ORDER = listOf(
            BluetoothDevice.METADATA_DEVICE_TYPE,
            BluetoothDevice.METADATA_IS_UNTETHERED_HEADSET,
        ) + BATTERY_CLEAR_ORDER
        private val DISABLED_SPATIAL = Protocol.Switches(spatial = false, tracking = false)
        private var instance: BudsSpatialController? = null

        @Synchronized
        fun getInstance(context: Context): BudsSpatialController =
            instance ?: BudsSpatialController(context.applicationContext).also { instance = it }

        fun isCurrentUser() = UserHandle.myUserId() == ActivityManager.getCurrentUser()
    }
}
