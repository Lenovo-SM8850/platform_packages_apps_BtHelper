/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.bluetooth.bthelper.buds

import android.Manifest
import android.app.ActivityManager
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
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

internal class BudsSpatialController(private val context: Context) {
    data class State(val switches: Protocol.Switches, val ready: Boolean)

    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val spatializer = requireNotNull(context.getSystemService(AudioManager::class.java))
        .spatializer
    private val preferences = context.getSharedPreferences("buds_spatial", Context.MODE_PRIVATE)
    private val worker = Handler(HandlerThread("BudsSpatial").apply { start() }.looper)
    private val published = ConcurrentHashMap<String, State>()
    // The worker owns the sessions, profile proxies and retry state.
    private val sessions = mutableMapOf<String, Session>()
    private val profiles = mutableMapOf<Int, BluetoothProfile>()
    private val attempts = mutableMapOf<String, Int>()
    private val sdpRequested = mutableSetOf<String>()

    init {
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothLeAudio.ACTION_LE_AUDIO_CONNECTION_STATE_CHANGED)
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
                    val restarted = device?.address?.takeIf {
                        intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) ==
                            BluetoothProfile.STATE_CONNECTED
                    }
                    reconcileAfterBroadcast(forgotten, restarted)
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
            adapter?.getProfileProxy(context, listener, BluetoothProfile.LE_AUDIO)
        }
    }

    fun state(address: String): State? {
        val bluetooth = adapter ?: return null
        val device = bluetooth.bondedDevices.firstOrNull { it.address == address } ?: return null
        published[address]?.takeIf { device.isConnected }?.let { return it }
        cached(address)?.let { return it }
        // Keep the controls disabled until the peer reports its state.
        return if (isSupportedModel(device) && hasSpatialService(device)) {
            State(Protocol.Switches(spatial = false, tracking = false), ready = false)
        } else {
            null
        }
    }

    private fun reconcileAfterBroadcast(forgetAddress: String?, restartAddress: String?) {
        if (forgetAddress != null) {
            sessions[forgetAddress]?.close(retry = false)
            published.remove(forgetAddress)
            preferences.edit().remove(forgetAddress).apply()
            attempts.remove(forgetAddress)
            sdpRequested.remove(forgetAddress)
            notifySettings()
        }
        if (restartAddress != null && sessions[restartAddress] == null) {
            attempts.remove(restartAddress)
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
    }

    fun request(address: String, tracking: Boolean, enabled: Boolean) {
        post {
            reconcile()
            val session = sessions[address] ?: return@post
            val switches = session.committed ?: return@post
            if (!session.ready || session.pending != null || (tracking && !switches.spatial)) {
                return@post
            }
            val target = if (tracking) switches.copy(tracking = enabled)
                    else switches.copy(spatial = enabled)
            if (target == switches) return@post
            session.pending = target
            session.publish(switches, ready = false)
            val payload = byteArrayOf(
                target.spatial.wireValue(), (target.spatial && target.tracking).wireValue(),
            )
            if (session.send(Protocol.SPATIAL, payload)) {
                Log.d(TAG, "Requested spatial=${target.spatial}, tracking=${target.tracking}")
                post(REQUEST_TIMEOUT_MS) {
                    // ACKs carry no transaction ID. Reopen before accepting another request.
                    if (sessions[address] === session && session.pending === target) {
                        Log.w(TAG, "Spatial control request timed out")
                        session.close()
                    }
                }
            }
        }
    }

    private fun reconcile() {
        val connected = if (isCurrentUser() && adapter?.isEnabled == true) {
            profiles.values.flatMap { it.connectedDevices }.associateBy { it.address }
        } else {
            emptyMap()
        }
        sessions.values.toList().forEach {
            if (it.address !in connected || it.device.bondState != BluetoothDevice.BOND_BONDED) {
                it.close(retry = false)
            }
        }
        attempts.keys.retainAll(connected.keys)
        sdpRequested.retainAll(connected.keys)
        for ((address, device) in connected) {
            if (address in sessions || (attempts[address] ?: 0) >= MAX_ATTEMPTS ||
                device.bondState != BluetoothDevice.BOND_BONDED ||
                (cached(address) == null && !isSupportedModel(device))
            ) continue
            if (!hasSpatialService(device)) {
                if (sdpRequested.add(address)) device.fetchUuidsWithSdp()
                continue
            }
            attempts[address] = (attempts[address] ?: 0) + 1
            try {
                val socket = device.createInsecureRfcommSocketToServiceRecord(SERVICE_UUID)
                sessions[address] = Session(device, socket).also { it.start() }
            } catch (e: IOException) {
                Log.w(TAG, "Could not create spatial control socket", e)
                post(RETRY_MS, ::reconcile)
            }
        }
    }

    private fun hasSpatialService(device: BluetoothDevice): Boolean =
        device.uuids?.any { it.uuid == SERVICE_UUID } == true

    private fun isSupportedModel(device: BluetoothDevice): Boolean {
        val model = device.getMetadata(BluetoothDevice.METADATA_MODEL_NAME)?.decodeToString()
        return model in MODEL_IDENTIFIERS || device.name in MODEL_IDENTIFIERS
    }

    private fun cached(address: String): State? {
        val value = preferences.getInt(address, -1)
        if (value < 0) return null
        return State(Protocol.Switches(value and 1 != 0, value and 2 != 0), ready = false)
    }

    private fun remember(address: String, switches: Protocol.Switches) {
        val value = (if (switches.spatial) 1 else 0) or (if (switches.tracking) 2 else 0)
        preferences.edit().putInt(address, value).apply()
    }

    private fun notifySettings() {
        context.contentResolver.notifyChange(BudsSpatialProvider.URI, null)
    }

    private inner class Session(val device: BluetoothDevice, private val socket: BluetoothSocket) {
        val address: String = device.address
        private val headTracker = BudsHeadTracker(spatializer, address)
        private val latestPose = AtomicReference<Pair<Protocol.Sample, Long>?>()
        private var peer: Protocol.Switches? = null
        private var sensorSupported = false
        private var attachStartedAt = 0L
        private var keepAliveAt = 0L
        private var lastPoseAt = 0L
        private var outputReady = false
        var ready = false
            private set
        var committed: Protocol.Switches? = null
            private set
        var pending: Protocol.Switches? = null

        private val tick = Runnable { runOnWorker { tick() } }

        fun start() {
            post(HANDSHAKE_TIMEOUT_MS) {
                if (sessions[address] === this && committed == null) close()
            }
            Thread({
                try {
                    var loggedInvalidPose = false
                    socket.connect()
                    post {
                        if (sessions[address] === this) {
                            outputReady = true
                            control(Protocol.QUERY_SENSOR)
                        }
                    }
                    Protocol.read(socket.inputStream) { frame ->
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
                        } else {
                            post { onFrame(frame) }
                        }
                    }
                } catch (e: IOException) {
                    Log.d(TAG, "Spatial control link ended", e)
                } catch (e: SecurityException) {
                    Log.w(TAG, "Spatial control socket permission unavailable", e)
                } catch (e: IllegalStateException) {
                    Log.d(TAG, "Bluetooth unavailable for spatial control", e)
                } finally {
                    post {
                        if (sessions[address] === this) close()
                    }
                }
            }, "BudsSpatialRfcomm").start()
        }

        private fun onFrame(frame: Protocol.Frame) {
            if (sessions[address] !== this || !isCurrentUser()) return
            when (frame.id) {
                Protocol.STATUS -> send(Protocol.STATUS, byteArrayOf(0), response = true)
                Protocol.EXTENDED_STATUS -> {
                    if (pending == null) Protocol.initialState(frame.payload)?.let { acceptPeer(it) }
                }
                Protocol.ACK -> {
                    if (pending != null) {
                        Protocol.acknowledgedState(frame.payload)?.let { acceptPeer(it) }
                    }
                }
                Protocol.SENSOR_EVENT -> {
                    if (frame.payload.size >= 2 &&
                        frame.payload[0].toInt() == Protocol.SENSOR_SUPPORTED &&
                        frame.payload[1].toInt() == 1
                    ) {
                        sensorSupported = true
                        if (committed == null) peer?.let { acceptPeer(it) }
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

        private fun acceptPeer(state: Protocol.Switches) {
            peer = state
            if (!sensorSupported || !outputReady || !device.isConnected) return
            val requested = pending
            val previous = committed ?: cached(address)?.switches
            val savedTracking = if (state.spatial) state.tracking
                    else requested?.tracking ?: previous?.tracking ?: state.tracking
            val next = state.copy(tracking = savedTracking)
            pending = null
            if (!spatializer.setBluetoothSpatialAudioState(
                    address, state.spatial, state.spatial && state.tracking
                )
            ) {
                // Retain recognition with the last saved state until the renderer accepts the update.
                if (previous == null) remember(address, next)
                close(retry = false)
                notifySettings()
                return
            }
            if (committed == null || requested != null) {
                Log.d(TAG, "Peer reported spatial=${state.spatial}, tracking=${state.tracking}")
            }
            remember(address, next)
            committed = next
            attempts.remove(address)
            publish(next, ready = true)
            worker.removeCallbacks(tick)
            tick()
        }

        fun publish(switches: Protocol.Switches, ready: Boolean) {
            this.ready = ready
            if (published.put(address, State(switches, ready)) != State(switches, ready)) {
                notifySettings()
            }
        }

        private fun tick() {
            if (sessions[address] !== this) return
            if (!isCurrentUser() || !device.isConnected || device.bondState != BluetoothDevice.BOND_BONDED) {
                close(retry = false)
                return
            }
            val settings = committed
            val wantsPose = settings?.spatial == true && settings.tracking && headTracker.wantsReports()
            val now = SystemClock.elapsedRealtime()
            if (wantsPose) {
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
            } else {
                stopPose()
                if (settings?.spatial != true || !settings.tracking) headTracker.close()
            }
            if (sessions[address] === this) worker.postDelayed(tick, SENSOR_POLL_MS)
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
            headTracker.publish(sample, timestamp)
        }

        private fun stopPose() {
            if (attachStartedAt == 0L) return
            attachStartedAt = 0L
            lastPoseAt = 0L
            latestPose.set(null)
            headTracker.resetPose()
            control(Protocol.DETACH)
        }

        private fun control(subcommand: Int) =
            send(Protocol.SENSOR_CONTROL, byteArrayOf(subcommand.toByte()))

        fun send(id: Int, payload: ByteArray, response: Boolean = false): Boolean {
            if (!outputReady || sessions[address] !== this) return false
            try {
                socket.outputStream.write(Protocol.encode(id, payload, response))
                return true
            } catch (e: IOException) {
                close()
                return false
            }
        }

        fun close(retry: Boolean = true) {
            if (!sessions.remove(address, this)) return
            worker.removeCallbacks(tick)
            if (attachStartedAt != 0L && outputReady) {
                runCatching {
                    socket.outputStream.write(Protocol.encode(
                        Protocol.SENSOR_CONTROL, byteArrayOf(Protocol.DETACH.toByte())
                    ))
                }
            }
            runCatching { socket.close() }
            runCatching { headTracker.close() }
            if (published.remove(address) != null) runCatching { notifySettings() }
            if (retry) post(RETRY_MS, ::reconcile)
        }
    }

    private fun Boolean.wireValue(): Byte = if (this) 1 else 0

    companion object {
        private const val TAG = "BudsSpatial"
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_MS = 5_000L
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val REQUEST_TIMEOUT_MS = 3_000L
        private const val KEEP_ALIVE_MS = 2_000L
        private const val POSE_TIMEOUT_MS = 4_000L
        private const val SENSOR_POLL_MS = 250L
        private val SERVICE_UUID = UUID.fromString("2e73a4ad-332d-41fc-90e2-16bef06523f2")
        private val MODEL_IDENTIFIERS = setOf(
            "Galaxy Buds4", "Galaxy Buds4 Pro", "SM-R540", "SM-R640",
            "Buds4", "Buds4 Pro", "R540", "R640", "355", "356", "359", "360", "361",
        )

        fun isCurrentUser() = UserHandle.myUserId() == ActivityManager.getCurrentUser()
    }
}
