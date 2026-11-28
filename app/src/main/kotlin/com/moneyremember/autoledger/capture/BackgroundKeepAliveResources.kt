package com.moneyremember.autoledger.capture

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Snapshot of enhanced background protection (ported from dsh-Go's AndroidBackgroundResources pattern).
 * Both protections are strictly local, non-Root, require zero Wi-Fi/Shizuku, and never upload any data.
 */
data class BackgroundProtectionStatus(
    val silentAudioEnabled: Boolean = false,
    val silentAudioActive: Boolean = false,
    val silentAudioFailed: Boolean = false,
    val locationGuardEnabled: Boolean = false,
    val locationGuardActive: Boolean = false,
    val locationGuardFailed: Boolean = false,
    val hasCoarseLocation: Boolean = false,
    val hasBackgroundLocation: Boolean = false,
    val systemLocationEnabled: Boolean = true,
    val wakeLockHeld: Boolean = false
) {
    val isAnyEnhancedProtectionActive: Boolean
        get() = silentAudioActive || locationGuardActive
}

/**
 * Plays an inaudible all-zero static PCM buffer on a native AudioFlinger loop (`MODE_STATIC`).
 *
 * - Requests ZERO audio focus (never interrupts music, videos, WeChat voice, or phone calls).
 * - Requires ZERO extra runtime permissions.
 * - On Xiaomi HyperOS / MIUI and other Chinese OEMs, `ProcessManager` checks active media playback
 *   UIDs before terminating processes during Clear Recents / background cleanup, significantly reducing
 *   accidental kills of our process and its bound AccessibilityService.
 *
 * Main-thread only; cleanly released when toggled off or when [CaptureGuardService] stops.
 */
internal class SilentBackgroundAudio {
    private var track: AudioTrack? = null

    val isPlaying: Boolean
        get() = track?.playState == AudioTrack.PLAYSTATE_PLAYING

    fun start(): Boolean {
        if (isPlaying) return true
        stop()
        val sampleRate = 16_000
        var candidate: AudioTrack? = null
        return try {
            val built = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(sampleRate * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            candidate = built
            // Match dsh-Go's SilentBackgroundAudio exactly: keep default gain (1.0f) while writing
            // pure zero PCM samples so HyperOS AudioService / SmartPower does NOT ignore it as a
            // muted 0-volume track during SwipeUpClean, while remaining 100% digitally silent.
            check(built.write(ShortArray(sampleRate), 0, sampleRate) == sampleRate)
            check(built.setLoopPoints(0, sampleRate, -1) == AudioTrack.SUCCESS)
            built.play()
            check(built.playState == AudioTrack.PLAYSTATE_PLAYING)
            track = built
            true
        } catch (_: Throwable) {
            runCatching { candidate?.release() }
            track = null
            false
        }
    }

    fun stop() {
        val current = track ?: return
        track = null
        runCatching {
            if (current.playState == AudioTrack.PLAYSTATE_PLAYING) {
                current.pause()
                current.flush()
            }
        }
        runCatching { current.release() }
    }
}

/**
 * Subscribes to a low-power coarse network/fused location provider (60-second interval, ZERO GPS)
 * paired with `FOREGROUND_SERVICE_TYPE_LOCATION`.
 *
 * Privacy guarantee:
 * - Only uses `ACCESS_COARSE_LOCATION` + `ACCESS_BACKGROUND_LOCATION` (never requests precise GPS).
 * - [onLocationChanged] is an empty no-op (`Unit`): coordinates are NEVER read, logged, stored, or sent.
 * - On Xiaomi HyperOS / MIUI, an active `location` foreground service receives the highest OS process
 *   keep-alive tier, sparing the app and its AccessibilityService during Clear Recents and deep idle.
 *
 * Main-thread only.
 */
internal class ApproximateBackgroundLocation(
    private val appContext: Context,
    private val setLocationForegroundType: (Boolean) -> Boolean,
    private val onStateInvalidated: () -> Unit
) : LocationListener {

    private val locationManager: LocationManager?
        get() = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    private var activeProvider: String? = null

    val isRegistered: Boolean
        get() = activeProvider != null

    val isSystemLocationEnabled: Boolean
        get() {
            val lm = locationManager ?: return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { lm.isLocationEnabled }.getOrDefault(false)
            } else {
                runCatching {
                    lm.getProviders(true).any { it != LocationManager.PASSIVE_PROVIDER }
                }.getOrDefault(false)
            }
        }

    fun hasCoarseLocation(): Boolean = hasCoarseLocation(appContext)

    fun hasBackgroundLocation(): Boolean = hasBackgroundLocation(appContext)

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (isRegistered) return true
        if (!hasBackgroundLocation() || !isSystemLocationEnabled) return false
        val lm = locationManager ?: return false

        val enabledProviders = runCatching { lm.getProviders(true) }.getOrDefault(emptyList())
        val chosen = when {
            LocationManager.NETWORK_PROVIDER in enabledProviders -> LocationManager.NETWORK_PROVIDER
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && LocationManager.FUSED_PROVIDER in enabledProviders ->
                LocationManager.FUSED_PROVIDER
            else -> return false
        }

        if (!setLocationForegroundType(true)) return false
        return try {
            lm.requestLocationUpdates(chosen, 60_000L, 0f, this, Looper.getMainLooper())
            activeProvider = chosen
            true
        } catch (_: Throwable) {
            setLocationForegroundType(false)
            false
        }
    }

    fun stop(resetForegroundType: Boolean = true) {
        if (!isRegistered) return
        activeProvider = null
        runCatching { locationManager?.removeUpdates(this) }
        if (resetForegroundType) {
            setLocationForegroundType(false)
        }
    }

    /** Deliberate no-op: we NEVER read, log, store, or transmit any location coordinates. */
    override fun onLocationChanged(location: Location) = Unit

    override fun onProviderDisabled(provider: String) {
        if (activeProvider != provider) return
        stop(resetForegroundType = true)
        onStateInvalidated()
    }

    override fun onProviderEnabled(provider: String) {
        onStateInvalidated()
    }

    @Deprecated("Required for API 26-28 LocationListener compatibility")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    companion object {
        fun hasCoarseLocation(context: Context): Boolean =
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

        fun hasBackgroundLocation(context: Context): Boolean =
            hasCoarseLocation(context) && (
                Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.ACCESS_BACKGROUND_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED
                )

        fun isSystemLocationEnabled(context: Context): Boolean {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { lm.isLocationEnabled }.getOrDefault(false)
            } else {
                runCatching {
                    lm.getProviders(true).any { it != LocationManager.PASSIVE_PROVIDER }
                }.getOrDefault(false)
            }
        }
    }
}
