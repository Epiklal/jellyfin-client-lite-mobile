package io.github.epiklal.jfclite.playback

import android.content.Context
import android.media.AudioManager
import io.github.epiklal.jfclite.remote.indexToVolume
import io.github.epiklal.jfclite.remote.volumeToIndex

/**
 * Medienlautstärke des Handys als 0..100: das, was die Lautstärketasten verstellen.
 * Ein anderes Gerät, das "Lautstärke 40" schickt, meint genau die.
 */
class SystemVolume(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)

    private val max: Int get() = audio?.getStreamMaxVolume(STREAM) ?: 0

    /** Stumm meldet Android 0; dann die Lautstärke davor, wie andere Player auch */
    @Volatile private var lastAudible = -1

    fun percent(): Int {
        val a = audio ?: return 100
        val p = indexToVolume(a.getStreamVolume(STREAM), max)
        if (!a.isStreamMute(STREAM)) {
            lastAudible = p
            return p
        }
        return if (lastAudible >= 0) lastAudible else p
    }

    fun muted(): Boolean = audio?.isStreamMute(STREAM) ?: false

    fun set(percent: Int) = change { it.setStreamVolume(STREAM, volumeToIndex(percent, max), 0) }

    /** Eine Stufe lauter oder leiser, wie ein Druck auf die Taste */
    fun step(up: Boolean) =
        change { it.adjustStreamVolume(STREAM, if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0) }

    fun setMuted(muted: Boolean) =
        change { it.adjustStreamVolume(STREAM, if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0) }

    fun toggleMute() = change { it.adjustStreamVolume(STREAM, AudioManager.ADJUST_TOGGLE_MUTE, 0) }

    private fun change(block: (AudioManager) -> Unit) {
        val a = audio ?: return
        try {
            block(a)
        } catch (_: SecurityException) {
            // "Nicht stören" kann Änderungen verbieten; dann bleibt es eben, wie es ist
        }
    }

    private companion object {
        const val STREAM = AudioManager.STREAM_MUSIC
    }
}
