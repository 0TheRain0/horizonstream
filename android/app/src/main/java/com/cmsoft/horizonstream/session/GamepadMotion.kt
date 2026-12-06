package com.cmsoft.horizonstream.session

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.input.InputManager
import android.os.Handler
import android.util.Log
import android.view.InputDevice
import com.cmsoft.horizonstream.lib.ControllerState
import kotlin.math.sqrt

/**
 * Reads the gyro and accelerometer of a paired gamepad (DualSense, DualShock 4)
 * through InputDevice.getSensorManager() and turns them into Remote Play motion.
 *
 * Horizon OS exposes the DualSense motion sensors on the same InputDevice as the
 * gamepad. Linux reports them in the controller's own frame, which is the frame
 * the PlayStation expects, so values pass through in rad/s and g. Orientation is
 * estimated with the same Madgwick filter as chiaki's lib/src/orientation.c.
 */
class GamepadMotion(
	private val inputManager: InputManager,
	private val handler: Handler,
	private val onUpdate: () -> Unit
) {
	private var deviceId = -1
	private var sensorManager: SensorManager? = null
	private val tracker = OrientationTracker()

	/** True while a gamepad's sensors are registered; headset sensors are then ignored. */
	@Volatile var active = false
		private set

	@Synchronized
	fun applyTo(state: ControllerState) {
		if(!active)
			return
		tracker.applyTo(state)
	}

	private val listener = object: SensorEventListener {
		private var gyro = floatArrayOf(0f, 0f, 0f)

		override fun onSensorChanged(event: SensorEvent) {
			synchronized(this@GamepadMotion) {
				when(event.sensor.type) {
					Sensor.TYPE_GYROSCOPE -> {
						gyro = floatArrayOf(event.values[0], event.values[1], event.values[2])
						return
					}
					Sensor.TYPE_ACCELEROMETER -> tracker.update(
						gyro[0], gyro[1], gyro[2],
						event.values[0] / SensorManager.GRAVITY_EARTH,
						event.values[1] / SensorManager.GRAVITY_EARTH,
						event.values[2] / SensorManager.GRAVITY_EARTH,
						event.timestamp)
					else -> return
				}
			}
			onUpdate()
		}

		override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
	}

	/** Registers the first non-Quest gamepad that has a gyro, if it isn't already. */
	@Synchronized
	fun refresh() {
		if(active && InputDevice.getDevice(deviceId) != null)
			return
		stop()
		for(id in InputDevice.getDeviceIds()) {
			val device = InputDevice.getDevice(id) ?: continue
			if(device.vendorId == 0x2833 || !device.supportsSource(InputDevice.SOURCE_GAMEPAD))
				continue
			val sensors = device.sensorManager
			val gyro = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: continue
			val accel = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: continue
			sensors.registerListener(listener, gyro, SAMPLING_PERIOD_US, handler)
			sensors.registerListener(listener, accel, SAMPLING_PERIOD_US, handler)
			sensorManager = sensors
			deviceId = id
			tracker.reset()
			active = true
			Log.i(TAG, "Using motion sensors of gamepad ${device.name} ($id)")
			return
		}
	}

	@Synchronized
	fun stop() {
		sensorManager?.unregisterListener(listener)
		sensorManager = null
		deviceId = -1
		active = false
	}

	fun onDeviceRemoved(id: Int) {
		// onUpdate takes the StreamInput lock, so call it without holding ours.
		val removed = synchronized(this) {
			if(id == deviceId) { stop(); true } else false
		}
		if(removed)
			onUpdate()
	}

	companion object {
		private const val TAG = "GamepadMotion"
		private const val SAMPLING_PERIOD_US = 4000
	}
}

/** Kotlin port of chiaki's ChiakiOrientationTracker (lib/src/orientation.c). */
private class OrientationTracker {
	private var gx = 0f; private var gy = 0f; private var gz = 0f
	private var ax = 0f; private var ay = 1f; private var az = 0f
	// Madgwick works with a 90 degree rotation around X.
	private var qw = COS_1_4_PI; private var qx = SIN_1_4_PI; private var qy = 0f; private var qz = 0f
	private var lastTimestampNs = 0L
	private var samples = 0L

	fun reset() {
		gx = 0f; gy = 0f; gz = 0f
		ax = 0f; ay = 1f; az = 0f
		qw = COS_1_4_PI; qx = SIN_1_4_PI; qy = 0f; qz = 0f
		lastTimestampNs = 0L
		samples = 0L
	}

	fun update(gx: Float, gy: Float, gz: Float, ax: Float, ay: Float, az: Float, timestampNs: Long) {
		this.gx = gx; this.gy = gy; this.gz = gz
		this.ax = ax; this.ay = ay; this.az = az
		samples++
		val previous = lastTimestampNs
		lastTimestampNs = timestampNs
		if(samples <= 1 || timestampNs <= previous)
			return
		val dt = ((timestampNs - previous) / 1_000_000_000.0).toFloat().coerceAtMost(0.1f)
		madgwick(gx, gy, gz, ax, ay, az, if(samples < WARMUP_SAMPLES) BETA_WARMUP else BETA_DEFAULT, dt)
	}

	fun applyTo(state: ControllerState) {
		state.gyroX = gx; state.gyroY = gy; state.gyroZ = gz
		state.accelX = ax; state.accelY = ay; state.accelZ = az
		// Undo the Madgwick rotation: -90 degrees around X.
		state.orientW = COS_NEG_1_4_PI * qw - SIN_NEG_1_4_PI * qx
		state.orientX = COS_NEG_1_4_PI * qx + SIN_NEG_1_4_PI * qw
		state.orientY = COS_NEG_1_4_PI * qy - SIN_NEG_1_4_PI * qz
		state.orientZ = COS_NEG_1_4_PI * qz + SIN_NEG_1_4_PI * qy
	}

	private fun madgwick(gx: Float, gy: Float, gz: Float, axIn: Float, ayIn: Float, azIn: Float, beta: Float, dt: Float) {
		var q0 = qw; var q1 = qx; var q2 = qy; var q3 = qz
		var qDot1 = 0.5f * (-q1 * gx - q2 * gy - q3 * gz)
		var qDot2 = 0.5f * (q0 * gx + q2 * gz - q3 * gy)
		var qDot3 = 0.5f * (q0 * gy - q1 * gz + q3 * gx)
		var qDot4 = 0.5f * (q0 * gz + q1 * gy - q2 * gx)

		if(!(axIn == 0f && ayIn == 0f && azIn == 0f)) {
			var norm = 1f / sqrt(axIn * axIn + ayIn * ayIn + azIn * azIn)
			val ax = axIn * norm; val ay = ayIn * norm; val az = azIn * norm
			val _2q0 = 2f * q0; val _2q1 = 2f * q1; val _2q2 = 2f * q2; val _2q3 = 2f * q3
			val _4q0 = 4f * q0; val _4q1 = 4f * q1; val _4q2 = 4f * q2
			val _8q1 = 8f * q1; val _8q2 = 8f * q2
			val q0q0 = q0 * q0; val q1q1 = q1 * q1; val q2q2 = q2 * q2; val q3q3 = q3 * q3
			var s0 = _4q0 * q2q2 + _2q2 * ax + _4q0 * q1q1 - _2q1 * ay
			var s1 = _4q1 * q3q3 - _2q3 * ax + 4f * q0q0 * q1 - _2q0 * ay - _4q1 + _8q1 * q1q1 + _8q1 * q2q2 + _4q1 * az
			var s2 = 4f * q0q0 * q2 + _2q0 * ax + _4q2 * q3q3 - _2q3 * ay - _4q2 + _8q2 * q1q1 + _8q2 * q2q2 + _4q2 * az
			var s3 = 4f * q1q1 * q3 - _2q1 * ax + 4f * q2q2 * q3 - _2q2 * ay
			norm = s0 * s0 + s1 * s1 + s2 * s2 + s3 * s3
			if(norm > 0.000001f) {
				norm = 1f / sqrt(norm)
				s0 *= norm; s1 *= norm; s2 *= norm; s3 *= norm
				qDot1 -= beta * s0
				qDot2 -= beta * s1
				qDot3 -= beta * s2
				qDot4 -= beta * s3
			}
		}

		q0 += qDot1 * dt; q1 += qDot2 * dt; q2 += qDot3 * dt; q3 += qDot4 * dt
		val norm = 1f / sqrt(q0 * q0 + q1 * q1 + q2 * q2 + q3 * q3)
		qw = fuzz(q0 * norm, qw)
		qx = fuzz(q1 * norm, qx)
		qy = fuzz(q2 * norm, qy)
		qz = fuzz(q3 * norm, qz)
	}

	// Input fuzz filter, like the kernel input system's, as in chiaki.
	private fun fuzz(cur: Float, prev: Float): Float = when {
		cur < prev + ORIENT_FUZZ / 2f && cur > prev - ORIENT_FUZZ / 2f -> prev
		cur < prev + ORIENT_FUZZ && cur > prev - ORIENT_FUZZ ->
			FUZZ_PREV_WEIGHT * prev + (1f - FUZZ_PREV_WEIGHT) * cur
		cur < prev + ORIENT_FUZZ * 2f && cur > prev - ORIENT_FUZZ * 2f ->
			FUZZ_PREV_WEIGHT_2X * prev + (1f - FUZZ_PREV_WEIGHT_2X) * cur
		else -> cur
	}

	companion object {
		private const val SIN_1_4_PI = 0.7071067811865475f
		private const val SIN_NEG_1_4_PI = -0.7071067811865475f
		private const val COS_1_4_PI = 0.7071067811865476f
		private const val COS_NEG_1_4_PI = 0.7071067811865476f
		private const val WARMUP_SAMPLES = 30L
		private const val BETA_WARMUP = 20f
		private const val BETA_DEFAULT = 0.05f
		private const val ORIENT_FUZZ = 0.0007f
		private const val FUZZ_PREV_WEIGHT = 0.75f
		private const val FUZZ_PREV_WEIGHT_2X = 0.6f
	}
}
