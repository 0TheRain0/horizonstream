package com.cmsoft.horizonstream.session

import android.graphics.Color
import android.hardware.lights.Light
import android.hardware.lights.LightState
import android.hardware.lights.LightsManager
import android.hardware.lights.LightsRequest
import android.os.CombinedVibration
import android.os.VibrationEffect
import android.util.Log
import android.view.InputDevice

/**
 * Sends PlayStation feedback to a paired gamepad (DualSense, DualShock 4):
 * rumble through InputDevice.getVibratorManager() and the light bar colour
 * through InputDevice.getLightsManager(). Horizon OS exposes both for a
 * Bluetooth DualSense. The headset itself has no vibration motor.
 */
class GamepadFeedback
{
	private var lightsSession: LightsManager.LightsSession? = null
	private var lightsDeviceId = -1

	private fun findGamepad(): InputDevice? = InputDevice.getDeviceIds()
		.asSequence()
		.mapNotNull { InputDevice.getDevice(it) }
		.firstOrNull { it.vendorId != 0x2833 && it.supportsSource(InputDevice.SOURCE_GAMEPAD) }

	/**
	 * Applies a Remote Play rumble state (left = strong motor, right = weak).
	 * Returns false when no gamepad with motors is connected, so the caller
	 * can fall back to the device vibrator.
	 */
	fun rumble(left: Int, right: Int): Boolean
	{
		val device = findGamepad() ?: return false
		val manager = device.vibratorManager
		val ids = manager.vibratorIds
		if(ids.isEmpty())
			return false
		manager.cancel()
		if(left <= 0 && right <= 0)
			return true

		fun effect(amplitude: Int) =
			VibrationEffect.createOneShot(RUMBLE_DURATION_MS, amplitude.coerceIn(1, 255))
		val vibration = if(ids.size >= 2) {
			// Android numbers a gamepad's strong (low frequency) motor first.
			CombinedVibration.startParallel().apply {
				if(left > 0) addVibrator(ids[0], effect(left))
				if(right > 0) addVibrator(ids[1], effect(right))
			}.combine()
		} else {
			CombinedVibration.createParallel(effect(maxOf(left, right)))
		}
		manager.vibrate(vibration)
		return true
	}

	/** Sets the gamepad's RGB light bar to the colour the PlayStation asks for. */
	fun setLedColor(red: Int, green: Int, blue: Int)
	{
		val color = Color.rgb(red, green, blue)
		val device = findGamepad() ?: return
		val manager = device.lightsManager
		val lights = manager.lights.filter { it.hasRgbControl() && it.type != Light.LIGHT_TYPE_PLAYER_ID }
		if(lights.isEmpty())
			return
		if(lightsSession == null || lightsDeviceId != device.id) {
			lightsSession?.close()
			lightsSession = manager.openSession()
			lightsDeviceId = device.id
			Log.i(TAG, "Controlling light bar of ${device.name}")
		}
		val state = LightState.Builder().setColor(color).build()
		val request = LightsRequest.Builder().apply {
			lights.forEach { addLight(it, state) }
		}.build()
		try {
			lightsSession?.requestLights(request)
		} catch(e: Exception) {
			Log.w(TAG, "Light bar request failed: ${e.message}")
		}
	}

	/** Stops rumble and hands the light bar back to the system. */
	fun release()
	{
		findGamepad()?.vibratorManager?.cancel()
		lightsSession?.close()
		lightsSession = null
		lightsDeviceId = -1
	}

	companion object
	{
		private const val TAG = "GamepadFeedback"
		// Remote Play sends a new rumble state whenever it changes; hold each
		// one long enough to bridge updates, and cancel on the next state.
		private const val RUMBLE_DURATION_MS = 3000L
	}
}
