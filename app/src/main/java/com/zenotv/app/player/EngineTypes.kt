package com.zenotv.app.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** Engine identity — exactly three engines, never more than one active (plan §1, §4). */
enum class EngineId { EXO, VLC, MPV }

/** Unified error classification (plan §7). The UI and Router only ever
 *  see these classes, never library-specific codes. */
enum class PlaybackError {
    NETWORK,            // network cut / slow server — retry same engine
    SOURCE_NOT_FOUND,   // file/URL does not exist — no switch helps
    UNSUPPORTED_CODEC,  // codec unreadable — switch to the other engine
    CORRUPT_FILE,       // damaged file — switch to VLC
    DRM,                // unbreakable protection — stop and explain
    ENGINE_CRASH,       // engine died/froze — switch immediately + log
    /** T-26: the decoder pool is exhausted (no free decoder) —
     *  terminal with an explicit message, never a blind retry. */
    DECODER_EXHAUSTED,
    UNKNOWN             // switch once, then honest message
}

/** What is being played. */
data class PlaySource(
    val id: String,
    val title: String,
    val uri: String,                 // file path, http(s) URL, rtsp://…
    val mimeType: String? = null,
    val isLive: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    /** T-119: manifest-only headers — applied to manifest
     *  requests only, never to media segments. */
    val manifestHeaders: Map<String, String> = emptyMap(),
    /** T-035: declared manifest type ("hls" / "mpd") — null
     *  when the playlist declares none. */
    val manifestType: String? = null,
    val drmLicenseUrl: String? = null,
    val subtitleUri: String? = null, // external subtitle file/URL
    val chapters: List<Chapter> = emptyList(),
    val introEndMs: Long? = null,    // source-provided intro marker
    val outroStartMs: Long? = null,  // source-provided outro marker
    val seriesId: String? = null,
    val season: Int? = null,
    val episodeIndex: Int = -1,
    val isVertical: Boolean = false,  // 9:16 — never force landscape
    val channelNumber: Int? = null   // zapping by digits 0-9 (plan §36)
)

data class Chapter(
    val title: String,
    val startMs: Long
)

data class TrackInfo(
    val id: String,          // engine-internal id (opaque to the UI)
    val language: String?,   // ISO code, e.g. "fr"
    val label: String,       // display name
    val format: String? = null
)

/** Unified quality policy (plan §15): one policy, translated per engine.
 *  "Highest quality" always means: no reduction, best stable variant. */
data class QualityPolicy(
    val preferHardwareDecoding: Boolean = true,
    val maxWidth: Int = Int.MAX_VALUE,
    val maxHeight: Int = Int.MAX_VALUE,
    val maxBitrate: Long = Long.MAX_VALUE,
    // v1.0.2 (coach's order 2026-11-30): the player ALWAYS gives the
    // highest picture quality available — no ABR downshift, no manual
    // quality choice (the «Qualité» button is gone). This is the fixed
    // behaviour, not a setting: no caller ever sets it to true, and no
    // stability path steps quality down (only retry / switch / give-up).
    val allowAbrDownshift: Boolean = false
)

/** Unified engine states (plan §5). */
sealed class EngineState {
    object Idle : EngineState()
    object Preparing : EngineState()
    object Ready : EngineState()
    object Playing : EngineState()
    object Paused : EngineState()
    object Buffering : EngineState()
    object Ended : EngineState()
    data class Error(val error: PlaybackError, val message: String) : EngineState()
    object Released : EngineState()
}

/** Unified engine events (plan §5). */
sealed class EngineEvent {
    data class Position(val positionMs: Long, val durationMs: Long) : EngineEvent()
    data class Buffered(val bufferedMs: Long) : EngineEvent()
    /** T-07: [hasVideo] = the track list carries a video track
     *  (an audio-only stream never triggers the no-video path). */
    data class TracksChanged(
        val audio: List<TrackInfo>,
        val subtitles: List<TrackInfo>,
        val hasVideo: Boolean = false
    ) : EngineEvent()
    data class VideoSize(val width: Int, val height: Int) : EngineEvent()
    data class Stalled(val stalledMs: Long) : EngineEvent()
    data class Error(
        val error: PlaybackError,
        val message: String,
        /** T-02/T-03: HTTP status when the engine exposed it. */
        val httpStatus: Int? = null,
        /** T-02: Retry-After in seconds, when the server sent one. */
        val retryAfterSec: Long? = null
    ) : EngineEvent()
    /** T-08: segments refused (401/403) after a loaded manifest. */
    object SegmentsRefused : EngineEvent()
    /** T-09: rebuffer flapping (12 rebuffers in 6 s, < 3 s progress). */
    object FlapDetected : EngineEvent()
    /** T-10: the preroll target is unreachable. */
    object PrerollUnreachable : EngineEvent()
    /** T-29: one ResponseDeadline miss (T-01, headers hop). */
    object DeadlineMiss : EngineEvent()
}

/** The single snapshot the Controller keeps (plan §4 rule 7).
 *  The engine dies, the state lives, the new engine resumes from it. */
data class PlaybackSnapshot(
    val positionMs: Long = 0L,
    val wasPlaying: Boolean = false,
    val speed: Float = 1f,
    val volume: Float = 1f,
    val audioLanguage: String? = null,
    val subtitleLanguage: String? = null,
    val audioTrackId: String? = null,
    val subtitleTrackId: String? = null
)

/**
 * The unified contract (plan §5). Every engine implements exactly this.
 * No engine talks to the UI, to AudioFocus, or to the other engine.
 */
interface IPlayerEngine {
    val id: EngineId
    val state: StateFlow<EngineState>
    val events: SharedFlow<EngineEvent>

    fun prepare(source: PlaySource, startPositionMs: Long)
    fun play()
    fun pause()
    fun stop()
    fun release()
    fun seekTo(positionMs: Long)
    fun setSpeed(speed: Float)
    fun setVolume(volume: Float) // 0..2 fraction from the Controller
    // (0..1 = device volume share, 1..2 = in-app boost). Each engine
    // applies AudioFxManager.boostedGain() (soft knee to 200%) at its
    // own gain stage: ExoPlayer GainAudioProcessor, VLC 0..200,
    // mpv volume property 0..200.
    fun selectAudioTrack(id: String?)
    fun selectSubtitleTrack(id: String?)
    fun attachSurface(surface: Any?)
    fun setQualityPolicy(policy: QualityPolicy)
    /** Buffer profile from the shared stability layer (plan §16, tech. 9-10):
     *  the same profile, translated per engine. Default no-op so engines
     *  that do not need it keep working. */
    fun setBufferProfile(profile: StabilityManager.BufferProfile) {}
    /** T-057: rebuild with decoder fallback on the NEXT build only
     *  (the retry build, never the default build). Default no-op. */
    fun setDecoderFallbackForNextBuild(enabled: Boolean) {}
    /** T-016: the mpv start-failure ladder step to apply before the
     *  next prepare. Default no-op (mpv only). */
    fun setMpvLadderStep(step: MpvStartLadder.Step) {}
    /** T-126: content frame rate in fps, or -1 when unknown. */
    fun videoFrameRate(): Float = -1f
    /** T-034: true when the engine had to fall back to HLS for a
     *  `.ts` URL (the host serves manifests, not raw TS). */
    val hlsFallbackUsed: Boolean get() = false
    /** T-13 (Worker E): bytes pulled since prepare (-1 = this engine
     *  cannot count them — VLC/mpv). The coordinator diagnoses a
     *  slow connection from these two numbers. */
    fun bytesPulledSincePrepare(): Long = -1L
    /** T-13: average bitrate since prepare, bps (-1 = unknown). */
    fun avgBpsSincePrepare(): Long = -1L
    fun currentPositionMs(): Long
    fun durationMs(): Long
    fun bufferedMs(): Long
    fun isPlaying(): Boolean
}
