/*
 * SPDX-FileCopyrightText: 2015 The CyanogenMod Project
 * SPDX-FileCopyrightText: 2017-2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.lineage.visualizer

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.MediaMetadata
import android.media.audiofx.Visualizer
import android.media.session.PlaybackState
import android.os.Handler
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import android.view.View
import com.android.internal.graphics.ColorUtils
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.media.NotificationMediaManager
import com.android.systemui.plugins.statusbar.StatusBarStateController
import com.android.systemui.res.R
import com.android.systemui.settings.UserTracker
import com.android.systemui.shade.NotificationShadeWindowView
import com.android.systemui.shade.domain.interactor.ShadeInteractor
import com.android.systemui.statusbar.StatusBarState
import com.android.systemui.statusbar.policy.KeyguardStateController
import dagger.Lazy
import java.util.concurrent.Executor
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import lineageos.providers.LineageSettings

/**
 * Lockscreen music visualizer: shows the spectrum of the playing music along the bottom of the
 * lockscreen, colored after the album art or the wallpaper. The audio output is only captured
 * while the bars are on screen, so the device can still sleep during offloaded playback.
 */
@SysUISingleton
class VisualizerController
@Inject
constructor(
    private val context: Context,
    private val shadeWindowView: Lazy<NotificationShadeWindowView>,
    private val mediaManager: NotificationMediaManager,
    private val statusBarStateController: StatusBarStateController,
    private val keyguardStateController: KeyguardStateController,
    private val userTracker: UserTracker,
    private val shadeInteractor: Lazy<ShadeInteractor>,
    @Application private val applicationScope: CoroutineScope,
    @Main private val mainHandler: Handler,
    @Main private val mainExecutor: Executor,
    @Background private val bgHandler: Handler,
) : CoreStartable {

    private val resolver = context.contentResolver
    private val wallpaperManager = context.getSystemService(WallpaperManager::class.java)
    private val audioManager = context.getSystemService(AudioManager::class.java)

    private var view: VisualizerView? = null

    // Only touched on the background thread
    private var visualizer: Visualizer? = null
    private var visualizerSession = 0

    // Audio session of a playing media player, 0 if there is none
    private var musicSession = 0
    // The output mix stays silent while music plays: the music bypasses it. On the spatializer
    // output used for headphones only the spatialized (multichannel) tracks go through the
    // output mix effects, the stereo music is mixed in after them. Capture the session of the
    // player instead, until the audio devices change.
    private var mixSilent = false
    private var silentSince = 0L
    // Session the visualizer is linked to, 0 for the output mix
    private var linkedSession = 0

    private var enabled = false
    private var screenOn = true
    // The primary media session reports playing
    private var sessionPlaying = false
    // Some media player is actually rendering audio. Players like Yandex Music post their
    // notification before they start playing and never repost it, so the notification based
    // media manager never promotes their session: rely on the audio playback state as well.
    private var audioPlaying = false
    private val playing
        get() = sessionPlaying || audioPlaying
    private var artwork: Bitmap? = null
    private var linked = false
    private var shadeExpansion = 0f

    private val settingsObserver =
        object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                readEnabled()
                update()
            }
        }

    private val screenReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                screenOn = intent.action == Intent.ACTION_SCREEN_ON
                update()
            }
        }

    private val mediaListener =
        object : NotificationMediaManager.MediaListener {
            override fun onPrimaryMetadataOrStateChanged(metadata: MediaMetadata?, state: Int) {
                sessionPlaying = state == PlaybackState.STATE_PLAYING
                val art =
                    metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                        ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                if (DEBUG) Log.d(TAG, "media: state=$state art=${art != null}")
                if (art !== artwork) {
                    artwork = art
                    updateColor()
                }
                update()
            }
        }

    private val stateListener =
        object : StatusBarStateController.StateListener {
            override fun onStateChanged(newState: Int) = update()

            override fun onDozingChanged(isDozing: Boolean) = update()
        }

    private val keyguardCallback =
        object : KeyguardStateController.Callback {
            // Also called when the keyguard gets occluded
            override fun onKeyguardShowingChanged() = update()
        }

    private val wallpaperListener =
        WallpaperManager.OnColorsChangedListener { _, _ -> if (artwork == null) updateColor() }

    private val userCallback =
        object : UserTracker.Callback {
            override fun onUserChanged(newUser: Int, userContext: Context) {
                readEnabled()
                updateColor()
                update()
            }
        }

    private val playbackCallback =
        object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
                val music = configs.filter(::isMusicPlaying)
                val session = music.firstOrNull { it.sessionId > 0 }?.sessionId ?: 0
                if (session != musicSession) {
                    if (DEBUG) Log.d(TAG, "music session $musicSession -> $session")
                    musicSession = session
                    relink()
                }
                val active = music.isNotEmpty()
                if (active != audioPlaying) {
                    audioPlaying = active
                    update()
                }
            }
        }

    private val deviceCallback =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(devices: Array<AudioDeviceInfo>) = onDevicesChanged()

            override fun onAudioDevicesRemoved(devices: Array<AudioDeviceInfo>) =
                onDevicesChanged()
        }

    private fun onDevicesChanged() {
        // The music may go through the output mix on the new route
        silentSince = 0L
        if (mixSilent) {
            if (DEBUG) Log.d(TAG, "audio devices changed, back to the output mix")
            mixSilent = false
            relink()
        }
    }

    private fun isMusicPlaying(config: AudioPlaybackConfiguration) =
        config.playerState == AudioPlaybackConfiguration.PLAYER_STATE_STARTED &&
            config.audioAttributes.usage.let {
                it == AudioAttributes.USAGE_MEDIA || it == AudioAttributes.USAGE_UNKNOWN
            }

    private val captureListener =
        object : Visualizer.OnDataCaptureListener {
            override fun onWaveFormDataCapture(v: Visualizer, waveform: ByteArray, rate: Int) {}

            override fun onFftDataCapture(v: Visualizer, fft: ByteArray, samplingRate: Int) {
                // Called on the background thread the visualizer was created on
                if (v !== visualizer) return
                val data = fft.copyOf()
                val session = visualizerSession
                mainHandler.post { onFftData(session, data) }
            }
        }

    private fun onFftData(session: Int, fft: ByteArray) {
        if (session != linkedSession) return
        view?.onFftData(fft)
        if (session != 0 || !playing || musicSession == 0) {
            silentSince = 0L
            return
        }
        if (fft.any { it > 1 || it < -1 }) {
            silentSince = 0L
            return
        }
        val now = SystemClock.uptimeMillis()
        if (silentSince == 0L) {
            silentSince = now
        } else if (now - silentSince >= SILENT_MIX_MS) {
            if (DEBUG) Log.d(TAG, "output mix silent, linking to session $musicSession")
            silentSince = 0L
            mixSilent = true
            relink()
        }
    }

    private fun targetSession() = if (mixSilent) musicSession else 0

    /** Moves a linked visualizer to the session it should capture. */
    private fun relink() {
        if (!linked) return
        val session = targetSession()
        if (session == linkedSession) return
        linkedSession = session
        silentSince = 0L
        bgHandler.post { link(session) }
    }

    override fun start() {
        // The shade window is set up by other CoreStartables, look it up once they are done
        mainHandler.post { attach() }
    }

    private fun attach() {
        view = shadeWindowView.get().findViewById(R.id.lockscreen_visualizer)
        if (view == null) {
            Log.w(TAG, "No visualizer view in the shade window")
            return
        }
        resolver.registerContentObserver(
            LineageSettings.Secure.getUriFor(LineageSettings.Secure.LOCKSCREEN_VISUALIZER_ENABLED),
            false,
            settingsObserver,
            UserHandle.USER_ALL,
        )
        context.registerReceiver(
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            null,
            mainHandler,
        )
        statusBarStateController.addCallback(stateListener)
        keyguardStateController.addCallback(keyguardCallback)
        userTracker.addCallback(userCallback, mainExecutor)
        runCatching { wallpaperManager?.addOnColorsChangedListener(wallpaperListener, mainHandler) }
            .onFailure { Log.w(TAG, "Unable to track the wallpaper colors", it) }
        mediaManager.addCallback(mediaListener)
        audioManager?.let {
            it.registerAudioPlaybackCallback(playbackCallback, mainHandler)
            it.registerAudioDeviceCallback(deviceCallback, mainHandler)
            val music = it.activePlaybackConfigurations.filter(::isMusicPlaying)
            audioPlaying = music.isNotEmpty()
            musicSession = music.firstOrNull { c -> c.sessionId > 0 }?.sessionId ?: 0
        }
        // The shade is translucent: fade the bars out while it is pulled down over them
        applicationScope.launch {
            shadeInteractor.get().anyExpansion.collect { expansion ->
                val wasOpen = shadeExpansion >= 1f
                shadeExpansion = expansion
                view?.transitionAlpha = (1f - expansion * SHADE_FADE_SPEED).coerceIn(0f, 1f)
                if ((expansion >= 1f) != wasOpen) update()
            }
        }
        readEnabled()
        updateColor()
        update()
    }

    private fun readEnabled() {
        enabled =
            LineageSettings.Secure.getIntForUser(
                resolver,
                LineageSettings.Secure.LOCKSCREEN_VISUALIZER_ENABLED,
                0,
                UserHandle.USER_CURRENT,
            ) != 0
    }

    /** On the lockscreen, not the shade pulled down over it from the notifications. */
    private fun onKeyguard() = statusBarStateController.state == StatusBarState.KEYGUARD

    private fun shouldShow() =
        enabled &&
            playing &&
            screenOn &&
            onKeyguard() &&
            shadeExpansion < 1f &&
            !statusBarStateController.isDozing &&
            !keyguardStateController.isOccluded

    private fun update() {
        val v = view ?: return
        val show = shouldShow()
        if (DEBUG) {
            Log.d(TAG, "update: show=$show enabled=$enabled session=$sessionPlaying audio=$audioPlaying screenOn=$screenOn " +
                "session=$linkedSession music=$musicSession mixSilent=$mixSilent " +
                "state=${statusBarStateController.state} " +
                "dozing=${statusBarStateController.isDozing} " +
                "occluded=${keyguardStateController.isOccluded} linked=$linked")
        }
        if (show) {
            v.visibility = View.VISIBLE
            if (!linked) {
                linked = true
                val session = targetSession()
                linkedSession = session
                silentSince = 0L
                bgHandler.post { link(session) }
            }
            v.start()
        } else if (linked) {
            // Without a screen there is nothing to fade
            v.stop(animate = screenOn) {
                if (!shouldShow()) {
                    linked = false
                    bgHandler.post(::unlink)
                    v.visibility = View.GONE
                }
            }
        } else {
            v.visibility = View.GONE
        }
    }

    private fun link(session: Int) {
        if (visualizer != null) {
            if (visualizerSession == session) return
            unlink()
        }
        visualizer = createVisualizer(session)
        if (visualizer == null && session != 0) {
            // The player may be gone already, show what the output mix has
            visualizer = createVisualizer(0)
            mainHandler.post { if (linkedSession == session) linkedSession = 0 }
        }
    }

    /** Session 0 is the output mix. */
    private fun createVisualizer(session: Int): Visualizer? {
        visualizerSession = session
        return try {
            Visualizer(session).apply {
                enabled = false
                captureSize = Visualizer.getCaptureSizeRange()[0]
                setDataCaptureListener(captureListener, Visualizer.getMaxCaptureRate(), false, true)
                enabled = true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unable to start the visualizer on session $session", e)
            null
        }
    }

    private fun unlink() {
        visualizer?.let {
            it.enabled = false
            it.release()
        }
        visualizer = null
        visualizerSession = 0
    }

    /** Colors the bars after the album art, or the lockscreen wallpaper without one. */
    private fun updateColor() {
        val art = artwork
        bgHandler.post {
            val colors =
                runCatching {
                        if (art != null && !art.isRecycled) {
                            WallpaperColors.fromBitmap(art)
                        } else {
                            wallpaperManager?.getWallpaperColors(WallpaperManager.FLAG_LOCK)
                                ?: wallpaperManager?.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
                        }
                    }
                    .onFailure { Log.w(TAG, "Unable to get the colors", it) }
                    .getOrNull()
            val color = lighten(colors?.primaryColor?.toArgb() ?: Color.WHITE)
            mainHandler.post {
                // A newer artwork arrived meanwhile
                if (art === artwork) view?.setColor(color)
            }
        }
    }

    /**
     * Mixes the color with white: the bars stand out from the album art they are colored after
     * and from the dark lockscreen.
     */
    private fun lighten(color: Int) = ColorUtils.blendARGB(color, Color.WHITE, WHITE_AMOUNT)

    companion object {
        private const val TAG = "VisualizerController"
        // adb shell setprop log.tag.VisualizerController DEBUG
        private val DEBUG = Log.isLoggable(TAG, Log.DEBUG)
        private const val WHITE_AMOUNT = 0.45f
        private const val SHADE_FADE_SPEED = 2f
        private const val SILENT_MIX_MS = 1500L
    }
}
