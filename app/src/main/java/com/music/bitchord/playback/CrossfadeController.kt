package com.music.bitchord.playback

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * A real crossfade: two tracks audible at once, the outgoing one falling as the
 * incoming one rises, the way Spotify and Apple Music do it.
 *
 * ## Why there are two players
 *
 * One ExoPlayer renders one queue item at a time, so at a track boundary there
 * is exactly one source and the gain it can be given is either 1 (no fade) or 0
 * (silence). Overlap needs a second decoder. There is no way around it.
 *
 * ## Which player plays what
 *
 * Two peers, not a player and a helper. Both are full ExoPlayers built the same
 * way and both can own the queue; at any instant one of them *is* the session
 * (it backs the MediaSession, holds audio focus and carries the notification)
 * and the other is idle. They swap roles at every transition.
 *
 *  - **[active]** — whichever player the session currently points at. The rest
 *    of the app only ever sees this one.
 *  - **[standby]** — the idle player. Between transitions it holds nothing. To
 *    arm a transition it is loaded with *the queue, positioned on the incoming
 *    track*, and started silently.
 *
 * Loading the *incoming* track on the standby means the two players never hold
 * the same audio, so there is nothing to align, nothing to hand over, and no
 * seam to hide. The incoming track is simply already playing, from exactly the
 * right position, when its fader starts to move.
 *
 * ## The handoff
 *
 * Because both players own the queue, finishing a transition is a **role swap**
 * rather than a seek: nothing is re-buffered, nothing is re-sought, and no audio
 * is rendered twice. [onHandoff] is what performs it — the service moves the
 * MediaSession, audio focus, its listeners and its bookkeeping onto the incoming
 * player.
 *
 * It fires halfway through the blend — [HANDOFF_AT] — where the equal-power
 * curve makes the two tracks equally loud and the incoming one takes over. The
 * queue index, the metadata, the notification and the UI flip to the incoming
 * song there: not at its first, barely audible note, and not trailing the song
 * on its way out.
 *
 * ## Curve
 *
 * `sin`/`cos` rather than `sqrt`: `sin²+cos²=1` exactly, so two tracks fading
 * past each other hold constant *power* the whole way through and the
 * transition has no dip in the middle. That is the standard crossfade law, and
 * it is what makes a long crossfade sound like a blend instead of a dip.
 */
@UnstableApi
class CrossfadeController(
    private val scope: CoroutineScope,
    /** The player backing the session right now. Moves at every [onHandoff]. */
    private val active: () -> ExoPlayer,
    /** The idle player, which the next transition will load the incoming track onto. */
    private val standby: () -> ExoPlayer,
    /**
     * Moves the session onto the player that has just started the incoming
     * track: the MediaSession's player, audio focus, the service's listeners and
     * everything it books against a track change.
     *
     * Called once per transition, halfway through the blend. After it returns,
     * [active] must answer `incoming` and [standby] must answer `outgoing`.
     */
    private val onHandoff: (outgoing: ExoPlayer, incoming: ExoPlayer) -> Unit,
    /**
     * The track about to be loaded onto the standby player, announced at the
     * moment [begin] arms rather than at the handoff, so anything keyed to the
     * incoming track on that player's audio path (loudness normalization is the
     * case that motivated it) is set before it renders a frame. Also given the
     * media id of whatever follows the incoming track on the standby's queue.
     */
    private val onArmIncoming: (MediaItem, String?) -> Unit = { _, _ -> },
    /**
     * A smooth headroom trim for both players while two tracks overlap, 1
     * otherwise. Equal-power gains sum to more than 1 — up to 1.41 at the
     * midpoint — so two loud masters peaking together pass full scale in the
     * platform mixer and are hard-clipped into a crackle.
     */
    private val onBlendHeadroom: (Float) -> Unit = {},
    /**
     * True while the service is mid-swap between two versions/cuts of the
     * current track. That swap fades across the same active/standby pair this
     * controller does, so the two must never run at once.
     */
    private val versionSwapActive: () -> Boolean = { false },
    /** Invoked after [finish] has completed cleanup and returned to IDLE. */
    private val onSettled: () -> Unit = {},
) {

    private enum class Phase {
        /** Nothing in flight; watching for the next transition. */
        IDLE,

        /**
         * The standby player is loading the incoming track and buffering.
         * Silent, and nothing has been committed: abandoning here costs only
         * the standby's decoder.
         */
        ARMING,

        /** Incoming track rising on one player, outgoing falling on the other. */
        FADING,

        /**
         * The sleep timer is due at this track's end: the outgoing track is
         * being faded to silence on its own. See [beginSleepFadeOut].
         */
        SLEEP_FADE,

        /** Something interrupted the fade; the outgoing track is being ramped away. */
        BAILING,
    }

    private var phase = Phase.IDLE

    /**
     * The player the session was on when this transition began — the one whose
     * track is being left. Held explicitly rather than re-read through
     * [standby], because [onHandoff] moves it out from under that name halfway
     * through the fade.
     */
    private var outgoing: ExoPlayer? = null

    /** The player carrying the track arriving. Becomes the session at [onHandoff]. */
    private var incoming: ExoPlayer? = null

    /**
     * Whether [onHandoff] has run for the transition in flight, which is what
     * decides who owns what if it has to be unwound.
     */
    private var handedOff = false

    /**
     * How many items the queue held when the standby was loaded with a copy of
     * it. AutoPlay appending mid-transition is explicitly allowed, so the
     * difference is reconciled onto the standby before the swap — see
     * [reconcileQueue].
     */
    private var queuedItemCount = 0

    /** The outgoing player, while it is held at the end of its own track — see [holdAtEnd]. */
    private var heldAtEnd: ExoPlayer? = null

    /**
     * Set by an idle tick that found a transition coming for the playing
     * track — see [holdAhead]. A tick that leaves it false lets go of any hold.
     */
    private var holdWanted = false

    /**
     * The outgoing track's queue index when the transition armed. A player
     * that could not be held moves off it at its end, onto the very song
     * fading in — see [ranOn].
     */
    private var outgoingItemIndex = C.INDEX_UNSET

    /** Which player this class's own listener is currently attached to. */
    private var listeningTo: ExoPlayer? = null
    private var tickerJob: Job? = null

    /** Length of the transition in flight, in ms. Fixed when it begins. */
    private var fadeMs = 0L

    /** Where the fade window ends, in the session player's position ms: the track's duration. */
    private var fadeEndMs = 0L

    private var bailStartedAt = 0L
    private var armDeadline = 0L

    /** Length of the fade-out driven by [Phase.SLEEP_FADE], in ms. Fixed when it begins. */
    private var sleepFadeMs = 0L

    /** Where the outgoing track was when [beginSleepFadeOut] started, in its own position ms. */
    private var sleepFadeStartPositionMs = 0L

    /** The outgoing track's own volume when [beginSleepFadeOut] started. */
    private var sleepFadeStartGain = 1f

    /**
     * When the last transition finished, from [SystemClock.elapsedRealtime], or
     * zero while none has this session. Read through [msSinceTransition].
     */
    private var settledAt = 0L

    /** Gain the outgoing track was at when the fade was interrupted. */
    private var bailFromGain = 0f

    /** Where each side of the blend really is between the player's own reports — see [PositionClock]. */
    private val outClock = PositionClock()
    private val inClock = PositionClock()

    /**
     * A player's position between the moments it actually reports one.
     *
     * Media3 schedules its playback loop dynamically: while the output buffer
     * is full it sleeps, and [ExoPlayer.getCurrentPosition] only moves when it
     * wakes — about every 280ms, a step at a time. Everything a blend times off
     * a position was reading those steps, so the faders moved in lurches. Each
     * new report is taken as having landed halfway through the tick it was seen
     * in, and moved on from there at the player's own speed until the next one.
     */
    private class PositionClock {
        private var player: ExoPlayer? = null
        private var reported = 0L
        private var seenAt = 0L

        fun reset() {
            player = null
        }

        /** [p]'s position now, in ms. */
        fun read(p: ExoPlayer): Double {
            val now = System.nanoTime()
            val position = p.currentPosition
            if (p !== player || position != reported) {
                seenAt = if (p === player) now - HALF_TICK_NANOS else now
                player = p
                reported = position
            }
            if (!p.isPlaying) return position.toDouble()
            val since = (now - seenAt).coerceIn(0L, MAX_EXTRAPOLATION_NANOS)
            return position + since / 1e6 * p.playbackParameters.speed
        }
    }

    /**
     * True while a transition is armed or running. For callers about to do
     * something that would otherwise fight this class for the session player
     * mid-blend.
     */
    fun isTransitioning(): Boolean = phase != Phase.IDLE

    /** Applies the listener's speed to both players. */
    fun applyPlaybackSpeed(speed: Float) {
        if (isTransitioning()) return
        for (player in listOf(active(), standby()).distinct()) {
            player.setPlaybackSpeed(speed)
        }
    }

    /**
     * How long since the last transition finished, or null while none has.
     * Says nothing about a transition still in flight — [isTransitioning]
     * stays the first question to ask.
     */
    fun msSinceTransition(): Long? =
        settledAt.takeIf { it != 0L }?.let { SystemClock.elapsedRealtime() - it }

    private val listener = object : Player.Listener {
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            // The listener moving the playhead is something no half-finished
            // crossfade should survive.
            if (reason == Player.DISCONTINUITY_REASON_SEEK) bail()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // Something replaced the queue out from under the fade. This does
            // *not* fire when AutoPlay appends to the end, since the playing
            // item doesn't change.
            if (shouldBailOnTransition(reason)) {
                bail()
                return
            }
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                ranOutBeforeHandoff()
            }
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) = bail()

        // The session reached the end of a track [holdAtEnd] is holding, before
        // the handoff took it off that track.
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady || reason != Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) return
            val held = heldAtEnd ?: return
            if (held !== listeningTo) return
            val into = incoming
            if (phase == Phase.FADING && !handedOff && into != null) {
                // The blend is running and the incoming track is already
                // playing under it: this is just the handoff, a little late.
                handOff(held, into)
                return
            }
            // No blend to hand to. Let the queue move on as it would have.
            releaseHold()
            if (phase == Phase.ARMING) bail()
            held.play()
        }
    }

    /**
     * The session player ran off the end of its track, unheld, before the
     * handoff took it off that track — so it is now playing the song this
     * transition was bringing in, from its first note, on the outgoing side.
     */
    private fun ranOutBeforeHandoff() {
        if (handedOff) return
        when (phase) {
            Phase.ARMING -> bail()
            Phase.FADING -> {
                val out = outgoing ?: return bail()
                val into = incoming ?: return bail()
                Log.d(TAG, "outgoing ran on into the next track before the handoff")
                out.volume = 0f
                handOff(out, into)
            }
            else -> Unit
        }
    }

    /**
     * Keeps [listener] on whichever player is the session. It has to move
     * rather than sit on both: arming loads a whole queue onto the standby,
     * which Media3 reports as the playlist changing.
     */
    internal fun listenTo(target: ExoPlayer) {
        if (listeningTo === target) return
        listeningTo?.removeListener(listener)
        target.addListener(listener)
        listeningTo = target
    }

    fun start() {
        listenTo(active())
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                tick()
                delay(
                    when (phase) {
                        Phase.IDLE -> IDLE_STEP_MS
                        Phase.ARMING -> ARM_STEP_MS
                        Phase.FADING -> FADE_STEP_MS
                        Phase.SLEEP_FADE -> FADE_STEP_MS
                        Phase.BAILING -> BAIL_STEP_MS
                    },
                )
            }
        }
    }

    fun release() {
        tickerJob?.cancel()
        tickerJob = null
        releaseHold()
        listeningTo?.removeListener(listener)
        listeningTo = null
        active().volume = 1f
        onBlendHeadroom(1f)
    }

    /**
     * A skip the listener asked for: drop any blend in flight and get out of
     * the way. Crossfade is a property of tracks *running out*, not of being
     * changed.
     */
    fun onSkipRequested() {
        if (phase != Phase.IDLE) bail()
    }

    private fun tick() {
        // A pause has to take the other player with it, or one half of the blend
        // carries on alone over a stopped one. Which player follows which flips
        // at the handoff: before it the incoming track shadows the session,
        // after it the outgoing tail does.
        if (phase == Phase.FADING || phase == Phase.BAILING) {
            if (handedOff) {
                outgoing?.playWhenReady = incoming?.playWhenReady ?: true
            } else {
                outgoing?.playWhenReady?.let { incoming?.playWhenReady = it }
            }
        }

        when (phase) {
            Phase.IDLE -> considerAutoTransition()
            Phase.ARMING -> driveArming()
            Phase.FADING -> driveFade()
            Phase.SLEEP_FADE -> driveSleepFade()
            Phase.BAILING -> driveBail()
        }
    }

    /**
     * Arms a crossfade as the playing track runs out, and holds the track's
     * end for it ahead of that — see [holdAhead].
     */
    private fun considerAutoTransition() {
        val player = active()
        // Paused or buffering: the transition is no nearer, and a hold already
        // in place is still exactly as right as it was.
        if (!player.isPlaying) return
        holdWanted = false
        planAutoTransition(player)
        if (!holdWanted && phase == Phase.IDLE) releaseHold()
    }

    /**
     * Nothing is blended while listening together: in a party every member
     * would start the next track at a moment of their own. Each side ends as a
     * straight cut; the user's crossfade setting is left as it is.
     */
    private fun mixingHeld(): Boolean = ListenTogether.state.value.inParty

    /**
     * Where the next transition out of a track starts, in media ms, as the
     * last idle tick planned it — or null when that track has no crossfade
     * coming and simply runs to its end. Read by the direct-source gate, which
     * opens the next track's resolve a fixed time before the blend.
     */
    fun plannedTransitionFor(mediaId: String): Long? =
        plannedTransition?.takeIf { it.first == mediaId }?.second

    private var plannedTransition: Pair<String, Long>? = null

    private fun planAutoTransition(player: ExoPlayer) {
        plannedTransition = null
        // Not while a version swap owns the standby player.
        if (versionSwapActive()) return
        if (mixingHeld()) return
        // Bit-perfect output carries one stream to the DAC, unchanged. A blend
        // needs two, with gain on both, so the queue plays gapless instead.
        if (BitPerfectOutput.status.value.active) return
        if (!player.hasNextMediaItem()) return

        val duration = player.duration
        if (duration == C.TIME_UNSET || duration <= 0L) return

        // Repeating one track would crossfade it into itself.
        if (player.repeatMode == Player.REPEAT_MODE_ONE) return

        if (configuredFadeMs() <= 0L) return
        // Repeat-all over a one-item queue resolves "next" to the current item:
        // blending it would be the same recording played against itself.
        if (isSelfTransition(player.currentMediaItemIndex, player.nextMediaItemIndex)) return
        val fade = fadeFor(duration)
        if (fade <= 0L) return

        player.currentMediaItem?.mediaId?.let { plannedTransition = it to duration - fade }
        val remaining = duration - player.currentPosition
        if (SleepTimer.afterTrack.value) {
            // The sleep timer is due when this track ends. There is no next
            // track to arm a crossfade into, so run the fade-out against
            // silence instead — see [beginSleepFadeOut].
            if (remaining > fade) return
            beginSleepFadeOut(fade)
            return
        }
        holdAhead(player, duration)
        // Arm early: the standby has to open the incoming track and buffer,
        // and that work has to be finished by the time the fade is due.
        if (remaining > fade + ARM_LEAD_MS) return

        begin(fade, endMs = duration)
    }

    /**
     * Loads the standby player with the queue, positioned on the incoming
     * track, and leaves it buffering there silently. Nothing is committed
     * here: the standby is a scratch player until [startFade] runs.
     */
    private fun begin(fade: Long, endMs: Long): Boolean {
        val out = active()
        val into = standby()
        if (out === into) return false
        val nextIndex = out.nextMediaItemIndex
        if (nextIndex == C.INDEX_UNSET) return false

        fadeMs = fade
        fadeEndMs = endMs
        armDeadline = SystemClock.elapsedRealtime() + ARM_TIMEOUT_MS
        handedOff = false
        outgoing = out
        incoming = into
        outgoingItemIndex = out.currentMediaItemIndex

        val t0 = SystemClock.elapsedRealtimeNanos()
        val reused = StandbyQueueTransfer.prepare(out, into, nextIndex, 0L)
        val transferDurationUs = (SystemClock.elapsedRealtimeNanos() - t0) / 1000L
        queuedItemCount = out.mediaItemCount
        Log.d(
            TAG,
            if (reused) {
                "begin() standby queue reused: ${out.mediaItemCount} tracks in ${transferDurationUs}µs"
            } else {
                "begin() queue transfer: ${out.mediaItemCount} tracks in ${transferDurationUs}µs"
            },
        )
        Log.d(TAG, "arm fade=${fade}ms end=${endMs}ms at=${out.currentPosition}ms")

        holdAtEnd(out)

        // Carried across so the incoming track inherits the listener's own
        // settings rather than whatever the standby was left on last time.
        into.skipSilenceEnabled = out.skipSilenceEnabled
        into.repeatMode = out.repeatMode
        into.shuffleModeEnabled = false
        into.setPlaybackSpeed(AppSettings.playbackSpeed.value)
        into.volume = 0f
        // Before `prepare`, so the standby's per-player audio state is right
        // for the incoming track from its very first decoded frame.
        val inItem = out.getMediaItemAt(nextIndex)
        val after = into.nextMediaItemIndex
        val afterId = if (after in 0 until out.mediaItemCount) out.getMediaItemAt(after).mediaId else null
        onArmIncoming(inItem, afterId)
        // Buffers without sounding. Started for real in [startFade].
        into.playWhenReady = false
        into.prepare()

        phase = Phase.ARMING
        return true
    }

    /**
     * Stops [out] reading on into the next track, so the handoff can cut its
     * queue without a break in its sound. Only holds where Media3 *cannot* yet
     * be reading on — see [MEDIA3_READ_AHEAD_LIMIT_MS] — and [holdAhead] puts
     * it there from the idle tick, long before arming. Where that is too late
     * the end is left unheld, and [handOff] leaves the queue alone rather than
     * flush. Released in [finish], by an idle tick that no longer expects a
     * transition, and by [listener] if the track runs out while still the
     * session's.
     */
    private fun holdAtEnd(out: ExoPlayer) {
        if (heldAtEnd === out) return
        val duration = out.duration
        if (duration == C.TIME_UNSET || duration <= 0L) return
        val left = duration - out.currentPosition
        if (left <= maxReadAheadMs(out)) {
            Log.d(TAG, "end not held: ${left}ms left, may already be reading on (${maxReadAheadMs(out)}ms)")
            return
        }
        releaseHold()
        out.pauseAtEndOfMediaItems = true
        heldAtEnd = out
        Log.d(TAG, "end held at ${left}ms left")
    }

    /**
     * Holds the playing track's end for the transition an idle tick has found
     * coming, as soon as it is within reach of [holdAtEnd].
     */
    private fun holdAhead(player: ExoPlayer, duration: Long) {
        val left = duration - player.currentPosition
        val limit = maxReadAheadMs(player)
        if (left > limit + HOLD_AHEAD_MS) return
        holdWanted = true
        if (left > limit) holdAtEnd(player)
    }

    /** Undoes [holdAtEnd]. Idempotent; never flushes. */
    private fun releaseHold() {
        heldAtEnd?.pauseAtEndOfMediaItems = false
        heldAtEnd = null
    }

    /**
     * The furthest before its track's end, in media ms, that [player] can
     * have started reading the next one.
     */
    private fun maxReadAheadMs(player: ExoPlayer): Long {
        val speed = player.playbackParameters.speed.coerceAtLeast(1f)
        return (MEDIA3_READ_AHEAD_LIMIT_MS * speed).roundToLong() + HOLD_SAFETY_MS
    }

    /**
     * Whether [out], left unheld, has run on from its own track into the one
     * after it — the song fading in, started a second time on the player that
     * is leaving. Never true for a held player: it stops on its track.
     */
    private fun ranOn(out: ExoPlayer): Boolean =
        handedOff && outgoingItemIndex != C.INDEX_UNSET && out.currentMediaItemIndex != outgoingItemIndex

    /**
     * Waits for the standby to have the incoming track ready, and for the
     * outgoing track to reach the fade.
     */
    private fun driveArming() {
        val out = outgoing ?: return bail()
        val into = incoming ?: return bail()
        if (!stillWorthFading()) return bail()
        // Paused while armed: holding a prepared decoder open against a
        // stopped player is worse than arming again when playback resumes.
        if (!out.playWhenReady) return bail()

        val expired = SystemClock.elapsedRealtime() > armDeadline
        val ready = into.playbackState == Player.STATE_READY

        // A standby that never got the incoming track ready has nothing to fade
        // up. Give up and let the queue move on plainly rather than fading into
        // silence.
        if (expired && !ready) return bail()

        // Wait for the track to actually reach the fade point.
        val atFadePoint = fadeEndMs <= 0L || fadeEndMs - out.currentPosition <= fadeMs
        if (!atFadePoint) return
        if (ready) startFade()
    }

    /**
     * Starts the incoming track under the outgoing one. The session stays
     * where it is through the first half of the blend and moves to the
     * incoming song at the midpoint — see [handOff].
     */
    private fun startFade() {
        val out = outgoing ?: return bail()
        val into = incoming ?: return bail()

        into.volume = 0f
        into.playWhenReady = true
        outClock.reset()
        inClock.reset()

        Log.d(TAG, "blend start at in=${into.currentPosition}ms out=${out.currentPosition}ms")
        phase = Phase.FADING
    }

    /**
     * Moves the session onto the incoming player, halfway through the blend.
     * Everything hanging off the session player flips to the incoming song at
     * the point it becomes the louder of the two.
     */
    private fun handOff(out: ExoPlayer, into: ExoPlayer) {
        if (handedOff) return
        // AutoPlay may have appended to the queue since the standby was loaded
        // with a copy of it, and those tracks would otherwise be lost at the swap.
        reconcileQueue(out, into)

        Log.d(TAG, "handoff at in=${into.currentPosition}ms out=${out.currentPosition}ms")

        // Before the swap, so the listener follows the session rather than
        // firing on a player this class is about to demote.
        listenTo(into)
        handedOff = true
        onHandoff(out, into)

        // The outgoing player holds the whole queue too, and a crossfade runs
        // right up to its track's natural end — at which point ExoPlayer would
        // advance to the next item, starting the incoming song a second time on
        // top of itself. Truncating the queue at the playing item turns that
        // into STATE_ENDED. Only seamless because [holdAtEnd] kept this player
        // from reading into the items being removed; an unheld player keeps its
        // queue and is silenced by [ranOn] at the very end of its fade.
        if (heldAtEnd === out && out.mediaItemCount > out.currentMediaItemIndex + 1) {
            out.removeMediaItems(out.currentMediaItemIndex + 1, out.mediaItemCount)
        }
    }

    /**
     * Copies onto the standby anything appended to the queue while it was
     * arming. Only a pure append is reconciled.
     */
    private fun reconcileQueue(out: ExoPlayer, into: ExoPlayer) {
        val appended = (queuedItemCount until out.mediaItemCount).map { out.getMediaItemAt(it) }
        if (appended.isEmpty()) return
        into.addMediaItems(appended)
        queuedItemCount = out.mediaItemCount
        Log.d(TAG, "reconciled ${appended.size} appended item(s) onto the incoming player")
    }

    private fun effectiveFadeSpan(player: ExoPlayer): Long {
        val remainingIncoming = player.duration
            .takeIf { it != C.TIME_UNSET && it > 0L }
            ?.coerceAtLeast(0L)
        val incomingCap = remainingIncoming?.div(3) ?: Long.MAX_VALUE
        return minOf(fadeMs, incomingCap).coerceAtLeast(1L)
    }

    /**
     * The crossfade proper. Driven off the *incoming* track's position rather
     * than off a clock, so a pause parks the transition where it stands and
     * resuming picks it back up.
     */
    private fun driveFade() {
        val out = outgoing ?: return bail()
        val player = incoming ?: return bail()
        // The incoming track gets the same say over the length as the outgoing
        // one did, so a long crossfade into a short track tightens rather than
        // swallowing it.
        val span = effectiveFadeSpan(player)
        // Through [outClock], not the raw report: near the file end this term
        // leads the blend, and the raw position only moves every ~280ms (see
        // [PositionClock]).
        val outPos = outClock.read(out)
        // Duration/decoder timing can put the real file end ahead of the
        // planned anchor. The outgoing deck must still reach zero before its
        // final sample instead of remaining loud and appearing to stop.
        val outRemaining = out.duration.takeIf { it != C.TIME_UNSET && it > 0L }?.minus(outPos.toLong())
        val endDrivenProgress = outRemaining?.let {
            ((span - it).toFloat() / span).coerceIn(0f, 1f)
        } ?: 0f
        val elapsed = inClock.read(player).coerceAtLeast(0.0).toFloat()
        val progress = maxOf(elapsed / span, endDrivenProgress).coerceIn(0f, 1f)

        // Before the handoff the session is still the outgoing player, so a
        // failure on the incoming one would otherwise go unheard: its position
        // stops, the blend parks, and the outgoing track runs out under it.
        if (!handedOff && player.playbackState == Player.STATE_IDLE) return bail()

        val incomingGain = riseGain(progress)
        val outgoingGain = if (ranOn(out)) 0f else fallGain(progress)
        player.volume = incomingGain
        out.volume = outgoingGain
        onBlendHeadroom(headroomFor(incomingGain, outgoingGain))

        // The midpoint, or sooner if the outgoing track is about to run out
        // from under the blend.
        if (!handedOff && (progress >= HANDOFF_AT || (outRemaining != null && outRemaining <= HANDOFF_GUARD_MS))) {
            handOff(out, player)
        }

        // Finish when the fade runs its course or crossfade is switched off.
        // The outgoing decoder ending is not completion: its final sample may
        // arrive early, and the incoming fader still has to finish rising.
        val done = progress >= 1f || configuredFadeMs() <= 0L
        if (done) {
            // A blend cut short before its midpoint still ends on the incoming
            // track — it is the one playing on, and what [finish] keeps.
            handOff(out, player)
            finish()
        }
    }

    private fun beginSleepFadeOut(fade: Long) {
        val out = active()
        sleepFadeMs = fade.coerceAtLeast(1L)
        sleepFadeStartPositionMs = out.currentPosition
        sleepFadeStartGain = out.volume
        outgoing = out
        incoming = null
        handedOff = false
        Log.d(TAG, "sleep timer due: fading out over ${fade}ms instead of transitioning")
        phase = Phase.SLEEP_FADE
    }

    /** The sleep fade-out proper: [driveFade]'s outgoing curve against silence. */
    private fun driveSleepFade() {
        val out = outgoing ?: return finishSleepFade()
        // The listener turned the timer off mid-fade — hand the track back at
        // full volume and let ordinary transition logic resume next tick.
        if (!SleepTimer.afterTrack.value) {
            out.volume = 1f
            outgoing = null
            phase = Phase.IDLE
            return
        }
        val elapsed = (out.currentPosition - sleepFadeStartPositionMs).coerceAtLeast(0L)
        val progress = (elapsed.toFloat() / sleepFadeMs).coerceIn(0f, 1f)
        out.volume = sleepFadeStartGain * fallGain(progress)
        val done = progress >= 1f ||
            out.playbackState == Player.STATE_ENDED ||
            out.playbackState == Player.STATE_IDLE
        if (done) finishSleepFade()
    }

    /** Pauses the track the fade-out was run on and retires the timer that asked for it. */
    private fun finishSleepFade() {
        outgoing?.pause()
        outgoing?.volume = 1f
        SleepTimer.cancel()
        outgoing = null
        phase = Phase.IDLE
    }

    /** Ramps the leaving track away rather than cutting it, so an interruption has no click in it. */
    private fun driveBail() {
        val leaving = leavingOnBail()
        if (leaving == null) {
            finish()
            return
        }
        val progress = (SystemClock.elapsedRealtime() - bailStartedAt).toFloat() / BAIL_MS
        if (progress < 1f) {
            val fall = if (leaving === outgoing && ranOn(leaving)) 0f else bailFromGain * fallGain(progress)
            leaving.volume = fall
            onBlendHeadroom(headroomFor(1f, fall))
            return
        }
        finish()
    }

    /**
     * Abandons whatever is in flight. Before the handoff the session player is
     * untouched and the standby is a silent scratch player, so [finish] just
     * retires it. After the handoff the session has already moved and cannot be
     * moved back, so the outgoing track is taken away gracefully.
     */
    private fun bail() {
        if (phase == Phase.IDLE || phase == Phase.BAILING) return
        Log.d(TAG, "bail from $phase")
        if (!handedOff && phase != Phase.FADING) {
            // Nothing was ever audible; no ramp to run.
            finish()
            return
        }
        // Whichever track is *not* the session's is the one ramped away: the
        // outgoing tail after the handoff, the incoming track before it.
        if (handedOff) incoming?.volume = 1f else outgoing?.volume = 1f
        bailFromGain = leavingOnBail()?.volume ?: 0f
        bailStartedAt = SystemClock.elapsedRealtime()
        phase = Phase.BAILING
    }

    private fun leavingOnBail(): ExoPlayer? = if (handedOff) outgoing else incoming

    private fun finish() {
        val wasTransitioning = phase != Phase.IDLE
        if (phase != Phase.IDLE) {
            Log.d(TAG, "finish from $phase")
            // Idempotent and called with nothing in flight too: marking every
            // one of those as a transition just ended would keep pushing the
            // mark forward and hold a waiting caller off indefinitely.
            settledAt = SystemClock.elapsedRealtime()
        }
        // Before anything else: a transition that never handed off leaves the
        // outgoing player as the session, and it must not pause at the end of
        // its track for a blend that is not coming.
        releaseHold()
        onBlendHeadroom(1f)

        if (handedOff) {
            // The roles have already traded: the incoming player is the session
            // and owns the queue from here, and the outgoing one is spare.
            incoming?.let {
                it.volume = 1f
                it.setPlaybackSpeed(AppSettings.playbackSpeed.value)
            }
            outgoing?.let(::retire)
        } else {
            // The transition never became audible, so the session player never
            // moved and the standby is the one to throw away.
            outgoing?.volume = 1f
            incoming?.let(::retire)
        }

        outgoing = null
        incoming = null
        handedOff = false
        outgoingItemIndex = C.INDEX_UNSET
        queuedItemCount = 0
        phase = Phase.IDLE
        if (wasTransitioning) onSettled()
    }

    /** Still a next track, still playing, still switched on. */
    private fun stillWorthFading(): Boolean =
        configuredFadeMs() > 0L && (outgoing ?: active()).hasNextMediaItem()

    /**
     * Puts a player back in the drawer: emptied, silent no longer, and on the
     * listener's own playback rate again. The volume reset matters: a player
     * left at the gain it faded out on is the next transition's *incoming*
     * player, and it would arrive already turned down.
     */
    private fun retire(player: ExoPlayer) {
        player.stop()
        // Keep the retired timeline so the next transition can reuse it when it
        // still matches the active queue. StandbyQueueTransfer validates every
        // item before reuse and falls back to a full transfer on any mismatch.
        player.pauseAtEndOfMediaItems = false
        player.volume = 1f
        player.setPlaybackSpeed(AppSettings.playbackSpeed.value)
    }

    private fun configuredFadeMs(): Long = AppSettings.crossfadeSeconds.value * 1000L

    /**
     * The configured length, kept off tracks too short to spend it on. A fade
     * that swallows a third of a song stops being a transition and starts being
     * the arrangement.
     */
    private fun fadeFor(duration: Long): Long {
        val configured = configuredFadeMs()
        if (duration == C.TIME_UNSET || duration <= 0L) return configured
        return minOf(configured, duration / 3).coerceAtLeast(0L)
    }

    /** The equal-power fall: the outgoing side of the blend, the sleep fade-out and a bail. */
    private fun fallGain(progress: Float): Float =
        cos(progress.coerceIn(0f, 1f) * PI.toFloat() / 2f)

    /** The equal-power rise: the incoming side of the blend. */
    private fun riseGain(progress: Float): Float =
        sin(progress.coerceIn(0f, 1f) * PI.toFloat() / 2f)

    /** See [onBlendHeadroom]. */
    private fun headroomFor(incomingGain: Float, outgoingGain: Float): Float =
        crossfadeHeadroom(incomingGain, outgoingGain)

    private companion object {
        const val TAG = "BitChordCrossfade"

        /** Ramp used when a fade is interrupted. */
        const val BAIL_MS = 120L

        /** How far before the fade the standby starts buffering the incoming track. */
        const val ARM_LEAD_MS = 4_000L

        /** How far ahead Media3 may read into the next item, in media ms. */
        const val MEDIA3_READ_AHEAD_LIMIT_MS = 10_000L

        /** Margin on top of [MEDIA3_READ_AHEAD_LIMIT_MS] for a stale position report. */
        const val HOLD_SAFETY_MS = 1_000L

        /** How far ahead of the read-ahead limit the end hold is placed. */
        const val HOLD_AHEAD_MS = 3_000L

        /** How long arming may wait for the standby to become ready. */
        const val ARM_TIMEOUT_MS = 12_000L

        /** Where in the blend the session moves to the incoming track. */
        const val HANDOFF_AT = 0.5f

        /** Hand off at once when the outgoing track has this little left. */
        const val HANDOFF_GUARD_MS = 400L

        const val IDLE_STEP_MS = 250L
        const val ARM_STEP_MS = 40L
        const val FADE_STEP_MS = 30L
        const val BAIL_STEP_MS = 15L
        const val HALF_TICK_NANOS = FADE_STEP_MS * 500_000L
        const val MAX_EXTRAPOLATION_NANOS = 600_000_000L
    }
}

/**
 * The headroom trim for an overlap. Equal-power gains sum to more than 1, and
 * dividing by the gain sum guarantees the pair cannot exceed full scale for
 * any correlation; it costs at most the extra trim at the overlap.
 */
internal fun crossfadeHeadroom(incomingGain: Float, outgoingGain: Float): Float {
    val sum = incomingGain.coerceAtLeast(0f) + outgoingGain.coerceAtLeast(0f)
    return if (sum <= 1f) 1f else 1f / sum
}

/**
 * A queue replacement or seek changes what the incoming item is, so the standby
 * copy is no longer a valid tail and the blend must be dropped. AutoPlay's
 * append does not change the playing item and is reconciled instead.
 */
internal fun shouldBailOnTransition(reason: Int): Boolean =
    reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED ||
        reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK

/** True when the transition would pair the current item with itself. */
internal fun isSelfTransition(currentIndex: Int, nextIndex: Int): Boolean = currentIndex == nextIndex
