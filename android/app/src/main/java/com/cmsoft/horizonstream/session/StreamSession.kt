// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.cmsoft.horizonstream.session

import android.graphics.SurfaceTexture
import android.util.Log
import android.view.*
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.cmsoft.horizonstream.common.LogManager
import com.cmsoft.horizonstream.lib.*
import java.util.concurrent.Executors

sealed class StreamState
object StreamStateIdle: StreamState()
object StreamStateConnecting: StreamState()
object StreamStateConnected: StreamState()
data class StreamStateCreateError(val error: CreateError): StreamState()
data class StreamStateQuit(val reason: QuitReason, val reasonString: String?): StreamState()
data class StreamStateLoginPinRequest(val pinIncorrect: Boolean): StreamState()

class StreamSession(val connectInfo: ConnectInfo, val logManager: LogManager, val logVerbose: Boolean, val input: StreamInput)
{
	@Volatile
	var session: Session? = null
		private set

	private val _state = MutableLiveData<StreamState>(StreamStateIdle)
	val state: LiveData<StreamState> get() = _state
	private val _rumbleState = MutableLiveData<RumbleEvent>(RumbleEvent(0U, 0U))
	val rumbleState: LiveData<RumbleEvent> get() = _rumbleState
	private val _ledColor = MutableLiveData<LedColorEvent?>(null)
	val ledColor: LiveData<LedColorEvent?> get() = _ledColor

	private var surfaceTexture: SurfaceTexture? = null
	private var surface: Surface? = null

	init
	{
		input.controllerStateChangedCallback = {
			session?.setControllerState(it)
		}
	}

	@Synchronized
	fun shutdown()
	{
		val activeSession = session
		// Unpublish before destruction so new controller/focus callbacks
		// cannot discover a session that is being freed.
		session = null
		activeSession?.eventCallback = null
		// Joining waits for the session thread, which can sit in Takion/Senkusha
		// timeouts for tens of seconds when the PS5 isn't answering. Doing that
		// on the main thread made Android kill the app on exit (destroy timeout)
		// before the session could disconnect, leaving the PS5 holding a stale
		// Remote Play session. Finish it in the background instead.
		if(activeSession != null)
			teardownExecutor.execute {
				// stop() can also block on the session's state mutex while the PS5
				// is unresponsive, so it runs off the main thread too.
				try { activeSession.stop(); activeSession.dispose() }
				catch(e: Throwable) { Log.e("StreamSession", "Session teardown failed", e) }
			}
		_state.value = StreamStateIdle
		//surfaceTexture?.release()
	}

	/** True once the current session has shown its first video frame. */
	fun hasRenderedVideo(): Boolean = session?.hasRenderedVideo() ?: false

	fun pause()
	{
		shutdown()
	}

	@Synchronized
	fun resume()
	{
		if(session != null)
			return
		try
		{
			val session = Session(connectInfo, logManager.createNewFile().file.absolutePath, logVerbose)
			_state.value = StreamStateConnecting
			this.session = session
			session.eventCallback = { event ->
				if(this.session === session)
					eventCallback(event)
			}
			val surface = surface
			if(surface != null)
				session.setSurface(surface)
			// MediaCodec must have its final output Surface before the remote-play
			// session can deliver the first video access unit. In immersive mode the
			// Surface belongs to OpenXR, so starting first creates a race where the
			// decoder rejects the initial frames and can remain permanently black.
			session.start()
		}
		catch(e: CreateError)
		{
			_state.value = StreamStateCreateError(e)
		}
	}

	private fun eventCallback(event: Event)
	{
		when(event)
		{
			is ConnectedEvent -> _state.postValue(StreamStateConnected)
			is QuitEvent -> _state.postValue(
				StreamStateQuit(
					event.reason,
					event.reasonString
				)
			)
			is LoginPinRequestEvent -> _state.postValue(
				StreamStateLoginPinRequest(
					event.pinIncorrect
				)
			)
			is RumbleEvent -> _rumbleState.postValue(event)
			is LedColorEvent -> _ledColor.postValue(event)
		}
	}

	fun setSurface(surface: Surface?)
	{
		this.surface = surface
		session?.setSurface(surface)
	}

	fun attachToSurfaceView(surfaceView: SurfaceView)
	{
		surfaceView.holder.addCallback(object: SurfaceHolder.Callback {
			override fun surfaceCreated(holder: SurfaceHolder) { }

			override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int)
			{
				val surface = holder.surface
				this@StreamSession.surface = surface
				session?.setSurface(surface)
			}

			override fun surfaceDestroyed(holder: SurfaceHolder)
			{
				this@StreamSession.surface = null
				session?.setSurface(null)
			}
		})
	}

	fun attachToTextureView(textureView: TextureView)
	{
		textureView.surfaceTextureListener = object: TextureView.SurfaceTextureListener {
			override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int)
			{
				if(surfaceTexture != null)
					return
				surfaceTexture = surface
				this@StreamSession.surface = Surface(surfaceTexture)
				session?.setSurface(Surface(surface))
			}

			override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean
			{
				// return false if we want to keep the surface texture
				return surfaceTexture == null
			}

			override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) { }
			override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
		}

		val surfaceTexture = surfaceTexture
		if(surfaceTexture != null)
			textureView.setSurfaceTexture(surfaceTexture)
	}

	fun setLoginPin(pin: String)
	{
		session?.setLoginPin(pin)
	}

	companion object
	{
		// One thread, so old sessions finish disconnecting in order.
		private val teardownExecutor = Executors.newSingleThreadExecutor { runnable ->
			Thread(runnable, "chiaki-session-teardown").apply { isDaemon = true }
		}
	}
}
