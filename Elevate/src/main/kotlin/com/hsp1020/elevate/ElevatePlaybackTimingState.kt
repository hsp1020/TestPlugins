package com.hsp1020.elevate

/** Monotonic timing only: no media identities, URLs or player control. */
internal class ElevatePlaybackTimingState(
    private val attachedMs: Long,
    private val prePrepare: Boolean,
    initialPlaying: Boolean,
    private val emit: (String) -> Unit
) {
    private var observedFrame = false
    private var everPlayed = initialPlaying
    private var wasPlaying = initialPlaying
    private var seekPending = false
    private var bufferingSince: Long? = null
    private var bufferPhase = ""
    private var finished = false

    fun firstFrame(now: Long, playWhenReady: Boolean) {
        if (finished || observedFrame) return
        observedFrame = true
        // A late-bound observer cannot know whether a prior frame was already rendered.
        val event = if (prePrepare) "FIRST_FRAME" else "FIRST_OBSERVED_FRAME"
        emit("$event elapsed_ms=${elapsed(now, attachedMs)} start=${if (prePrepare) "player_updated_pre_prepare" else "observer_attached"} play_when_ready=$playWhenReady")
    }

    fun update(now: Long, buffering: Boolean, ready: Boolean, playing: Boolean,
               playWhenReady: Boolean, seeking: Boolean) {
        if (finished) return
        if (seeking) seekPending = true
        if (!buffering) {
            closeBuffer(now, when {
                bufferPhase == "rebuffer" && seeking -> "seek"
                bufferPhase == "rebuffer" && !playWhenReady -> "pause"
                ready -> "ready"
                else -> "state_changed"
            })
            // A seek that completes without buffering also must not taint future stalls.
            if (ready || !playWhenReady) seekPending = false
        } else {
            // Pausing or seeking during a stall terminates that stall, not a successful recovery.
            if (bufferingSince != null) {
                when {
                    seekPending && bufferPhase != "seek" -> closeBuffer(now, "seek")
                    !playWhenReady && bufferPhase == "rebuffer" -> closeBuffer(now, "pause")
                    playWhenReady && bufferPhase == "paused" -> closeBuffer(now, "resume")
                }
            }
            if (bufferingSince == null) {
                bufferPhase = when {
                    seekPending -> "seek"
                    !observedFrame && prePrepare -> "initial"
                    !playWhenReady -> "paused"
                    wasPlaying && (observedFrame || everPlayed) -> "rebuffer"
                    !observedFrame && !everPlayed -> "observed"
                    else -> "resume"
                }
                bufferingSince = now
                emit("BUFFER_START phase=$bufferPhase elapsed_ms=${elapsed(now, attachedMs)}")
            }
        }
        if (playing) everPlayed = true
        wasPlaying = playing
    }

    fun error(now: Long, code: Int) {
        if (finished) return
        closeBuffer(now, "error")
        emit("PLAYER_ERROR code=$code elapsed_ms=${elapsed(now, attachedMs)}")
    }

    fun finish(now: Long, reason: String) {
        if (finished) return
        closeBuffer(now, reason)
        finished = true
        emit("DETACHED reason=$reason elapsed_ms=${elapsed(now, attachedMs)} first_frame_observed=$observedFrame")
    }

    private fun closeBuffer(now: Long, outcome: String) {
        val start = bufferingSince ?: return
        emit("BUFFER_END phase=$bufferPhase outcome=$outcome duration_ms=${elapsed(now, start)}")
        bufferingSince = null
        bufferPhase = ""
    }

    private fun elapsed(now: Long, start: Long) = (now - start).coerceAtLeast(0L)
}
