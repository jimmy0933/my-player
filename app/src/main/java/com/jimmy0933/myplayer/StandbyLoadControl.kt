package com.jimmy0933.myplayer

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/**
 * While [standby], a player for the next or previous video only loads the few seconds it
 * needs to start at once: no memory or network is taken from the video being watched.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class StandbyLoadControl(private val normal: DefaultLoadControl) : LoadControl {
    @Volatile var standby = false

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        !(standby && parameters.bufferedDurationUs >= STANDBY_US) && normal.shouldContinueLoading(parameters)

    override fun onPrepared(playerId: PlayerId) = normal.onPrepared(playerId)
    override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>) =
        normal.onTracksSelected(parameters, trackGroups, trackSelections)
    override fun onStopped(playerId: PlayerId) = normal.onStopped(playerId)
    override fun onReleased(playerId: PlayerId) = normal.onReleased(playerId)
    override fun getAllocator(playerId: PlayerId): Allocator = normal.getAllocator(playerId)
    override fun getBackBufferDurationUs(playerId: PlayerId) = normal.getBackBufferDurationUs(playerId)
    override fun retainBackBufferFromKeyframe(playerId: PlayerId) = normal.retainBackBufferFromKeyframe(playerId)
    override fun shouldStartPlayback(parameters: LoadControl.Parameters) = normal.shouldStartPlayback(parameters)
    override fun shouldContinuePreloading(playerId: PlayerId, timeline: androidx.media3.common.Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long) =
        normal.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

    companion object { private const val STANDBY_US = 4_000_000L }
}

/** A player and the switch that keeps it small until its video is on screen. */
class ViewerPlayer(val engine: androidx.media3.exoplayer.ExoPlayer, val load: StandbyLoadControl) {
    /**
     * With sound, other apps' music stops when the video starts; a call, another app's sound
     * and unplugged headphones pause it. [muted], none of these matter: music plays on.
     */
    fun setMuted(muted: Boolean) {
        engine.volume = if (muted) 0f else 1f
        engine.setAudioAttributes(androidx.media3.common.AudioAttributes.Builder()
            .setUsage(androidx.media3.common.C.USAGE_MEDIA)
            .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE).build(), !muted)
        engine.setHandleAudioBecomingNoisy(!muted)
    }
}
