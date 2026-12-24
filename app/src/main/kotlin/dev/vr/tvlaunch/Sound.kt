package dev.vr.tvlaunch

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.provider.Settings
import android.view.KeyEvent

/** With the file peaking at -6 dB this lands near -26 dB, about the level of tvOS focus sounds. */
private const val TICK_VOLUME = 0.1f

private val pool by lazy {
    SoundPool.Builder().setMaxStreams(2).setAudioAttributes(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    ).build()
}
private var tickId = 0

/** Decodes in the background; a tick before it is done is just silent. */
fun Context.loadTick() { if (tickId == 0) tickId = pool.load(applicationContext, R.raw.tick, 1) }

/** The only sound here: one soft, clickless note per press that moves the focus, the same in every direction. A held key runs on silently. */
fun Context.tick(e: KeyEvent) {
    // SoundPool does not look at the system's own setting for interface sounds.
    if (e.repeatCount > 0 || Settings.System.getInt(contentResolver, Settings.System.SOUND_EFFECTS_ENABLED, 1) == 0) return
    pool.play(tickId, TICK_VOLUME, TICK_VOLUME, 1, 0, 1f)
}
