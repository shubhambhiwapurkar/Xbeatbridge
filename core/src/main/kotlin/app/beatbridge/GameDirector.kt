package app.beatbridge

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** What a game sounds like right now; [GameDirector] picks one, with a few seconds of hysteresis. */
enum class GameScene(val label: String) {
    CALM("Calm"),        // exploring, menus, talking
    MUSIC("Music"),      // radio, soundtrack, a club: hand over to Auto Show
    DRIVING("Driving"),  // an engine is running: speed bar on the rev counter
    ACTION("Action"),    // gunfire and explosions
}

enum class GameEventType { GUNSHOT, EXPLOSION, GEAR_SHIFT }

/** One thing that just happened in the game; [strength] 0.1..1. */
class GameEvent(val type: GameEventType, val strength: Float) {
    override fun toString() = "$type(${"%.2f".format(strength)})"
}

/**
 * Listens to a game through [AudioFrame]s and works out, from sound alone, what is going on:
 * the base [scene] (calm, music, driving, action), one-off [events] (gunshots, explosions,
 * gear shifts), how hard an engine revs ([rpm]) and whether a siren is wailing ([siren]).
 * Nothing is game-specific: it works the same through a phone microphone or with direct capture.
 *
 * How each sound is told apart:
 * - a gunshot is a sharp, noisy (high [AudioFrame.flatness]) jump of 12 dB or more over the
 *   level of the previous half second that falls 9 dB within 0.25 s;
 * - an explosion is a big jump with a noisy onset and mostly low frequencies that is still
 *   loud, but decaying, 0.35 s later;
 * - an engine is a steady tonal low peak (40–700 Hz) with a smooth pitch and a steady level;
 * - a siren is a tonal peak in 450–2000 Hz that keeps sweeping up and down, slow (wail) or fast (yelp);
 * - music is a confident, steady tempo from [BeatTracker].
 *
 * Pure Kotlin, deterministic for a given [seed]; call [update] once per frame from one thread.
 */
class GameDirector(seed: Long = 1L) {
    private val rnd = java.util.Random(seed)

    var scene = GameScene.CALM; private set
    /** True on the frame [scene] changed. */
    var sceneChanged = false; private set
    /** Events detected on this frame (usually empty). */
    val events = ArrayList<GameEvent>(2)
    /** 0..1 engine pitch against its range over the last ~20 s, smoothed. */
    var rpm = 0f; private set
    /** True on the frame a gear shift (a fast pitch drop while driving) was heard. */
    var gearShift = false; private set
    /** 0..1 how sure we are a siren is sounding. */
    var siren = 0f; private set
    /** 0..1 police-light phase: advances one red → blue cycle at a speed that follows the siren. */
    var sirenPhase = 0f; private set
    /** Picked anew each time the scene turns calm, so the calm look varies: 0..2. */
    var calmVariant = 0; private set

    /** e.g. "Driving · 62 %", "Action", "Music + Sirens". */
    val label: String get() {
        val base = if (scene == GameScene.DRIVING) "Driving · ${(rpm * 100).toInt()} %" else scene.label
        return if (siren > 0.5f) "$base + Sirens" else base
    }

    private var t = 0f

    // ---- level history (for jumps and decays) ----------------------------------------------
    private val levels = FloatArray(256)         // ≥1.4 s of levelDb
    private val highs = FloatArray(256)          // and of highDb (2–10 kHz)
    private var levelPos = 0
    private var frames = 0
    private val sortTmp = FloatArray(128)
    /** Frames per 21 ms (the 1024-sample hop the frame counts below were tuned at): 2 at a 512 hop. */
    private var fs = 1
    private var dtAvg = 0.0213f

    /** 20th percentile of [ring] 0.55 s … 0.1 s ago: the floor a hit jumps from. */
    private fun floorOf(ring: FloatArray): Float {
        var k = 0
        for (back in 5 * fs..26 * fs) {
            if (back > frames) break
            sortTmp[k++] = ring[(levelPos - back + ring.size * 4) % ring.size]
        }
        if (k == 0) return -90f
        java.util.Arrays.sort(sortTmp, 0, k)
        return max(sortTmp[(k * 0.2f).toInt()], -90f)
    }

    // ---- hits waiting for their decay to tell what they were ----------------------------------
    private class Pending(val start: Float, val floor: Float, val highFloor: Float, val strength: Float, val onGrid: Boolean) {
        var peak = -200f
        var highPeak = -200f
        var flat = 0f
        var low = 0f
        var lowN = 0
        var minAfter = 0f
        var frames = 0
    }
    private val pending = ArrayList<Pending>()
    private val hits = ArrayDeque<Float>()        // times of hard hits (count towards ACTION)
    private val onsets = ArrayDeque<Float>()      // times of every hard onset, for the rhythm check
    private var rhythmicUntil = -100f
    private var lastExplosion = -100f

    // ---- engine -------------------------------------------------------------------------------
    private val engineFlags = BooleanArray(70)    // ~1.5 s
    private val smoothFlags = BooleanArray(70)
    private val engineLevels = FloatArray(70)
    private var engPos = 0
    private var prevLowHz = 0f
    private var pitchRef = 0f                     // octave-corrected engine pitch, Hz
    private val pitchHist = FloatArray(940)       // ~20 s of ln(pitch) while the engine runs
    private var pitchPos = 0
    private var pitchCount = 0
    private val recentPitch = FloatArray(10)      // ~0.2 s, for gear shifts
    private val recentT = FloatArray(10)
    private var recentPos = 0
    private var lastShift = -100f
    private var engineFrac = 0f
    private var lastEngine = -100f

    // ---- siren --------------------------------------------------------------------------------
    private val sirenFlags = BooleanArray(70)
    private var sirenPos = 0
    private var extreme = 0f                      // ln Hz of the last turning point candidate
    private var dir = 0                           // +1 rising, -1 falling
    private val reversals = ArrayDeque<Float>()
    private var sirenRate = 1.5f

    // ---- music --------------------------------------------------------------------------------
    private var musicTime = 0f
    private var bpmRef = 0f
    private var bpmRefT = 0f
    private var noTempo = 0f
    private val drums = ArrayDeque<Float>()
    private val drumsOnGrid = ArrayDeque<Boolean>()

    // ---- scene hysteresis ---------------------------------------------------------------------
    private var candidate = GameScene.CALM
    private var candidateTime = 0f

    fun reset() {
        scene = GameScene.CALM; candidate = GameScene.CALM; candidateTime = 0f
        pending.clear(); hits.clear(); reversals.clear(); events.clear(); drums.clear(); drumsOnGrid.clear(); onsets.clear()
        rpm = 0f; siren = 0f; musicTime = 0f; pitchCount = 0; frames = 0
        engineFlags.fill(false); smoothFlags.fill(false); sirenFlags.fill(false)
    }

    fun update(f: AudioFrame, dt: Float) {
        t += dt
        dtAvg += (dt.coerceIn(0.002f, 0.1f) - dtAvg) * 0.05f
        fs = (0.0213f / dtAvg + 0.5f).toInt().coerceIn(1, 4)
        events.clear()
        gearShift = false
        sceneChanged = false
        val musicLike = f.tempoConfidence >= BeatTracker.CONFIDENT

        detectHits(f, musicLike)
        updateEngine(f, dt)
        updateSiren(f, dt)
        updateMusic(f, dt)
        chooseScene(dt)

        levels[levelPos] = f.levelDb
        highs[levelPos] = f.highDb
        levelPos = (levelPos + 1) % levels.size
        frames++
    }

    // ---- gunshots and explosions --------------------------------------------------------------

    private fun detectHits(f: AudioFrame, musicLike: Boolean) {
        if (f.impact > 0f && f.levelDb > -70f) {
            // Over steady music, a hit on the beat grid is a drum.
            val onGrid = musicLike && gridDistance(f.beatPhase) <= 0.12f
            pending += Pending(t, floorOf(levels), floorOf(highs), f.impact, onGrid)
            if (pending.size > 6) pending.removeAt(0)
        }
        val it = pending.iterator()
        while (it.hasNext()) {
            val p = it.next()
            val age = t - p.start
            p.frames++
            if (p.frames == 3 * fs && (p.peak - p.floor >= 12f || p.highPeak - p.highFloor >= 15f)) hardOnset(p.start)
            val rhythmic = t < rhythmicUntil
            if (p.frames <= 3 * fs) {
                p.peak = max(p.peak, f.levelDb)
                p.highPeak = max(p.highPeak, f.highDb)
                p.flat = max(p.flat, f.flatness)
                p.low += f.lowShare; p.lowN++
                p.minAfter = p.peak
            } else p.minAfter = min(p.minAfter, f.levelDb)
            val low = p.low / p.lowN
            val jump = p.peak - p.floor
            val highJump = p.highPeak - p.highFloor
            // Over music, mixes often drop to near silence between hits: ask for more.
            val need = if (musicLike) 18f else 12f

            // Gunshot: sharp, noisy, not bass-heavy, gone within 0.25 s. The crack also stands
            // out on its own in the 2–10 kHz band, so a shot during an explosion's rumble counts.
            if (p.frames >= 2 * fs && age <= 0.25f && !p.onGrid && !rhythmic) {
                val whole = jump >= need && low <= 0.5f && p.flat >= (if (musicLike) 0.7f else 0.6f) && f.levelDb <= p.peak - 9f
                val crack = highJump >= need && p.flat >= 0.45f && f.highDb <= p.highPeak - 10f
                if (whole || crack) {
                    val s = (0.4f * p.strength + 0.6f * ((max(jump, highJump - 3f) - 10f) / 25f)).coerceIn(0.1f, 1f)
                    events += GameEvent(GameEventType.GUNSHOT, s)
                    if (!musicLike) hits.addLast(t)
                    it.remove(); continue
                }
            }
            if (age > 0.25f && (jump < 15f || p.onGrid || rhythmic)) { it.remove(); continue }
            // Explosion: noisy onset, bass-heavy, still loud but decaying 0.35 s later.
            if (age >= 0.35f) {
                val drop = p.peak - f.levelDb
                if (jump >= max(need, 15f) && p.flat >= 0.3f && low >= 0.35f &&
                    p.minAfter >= p.peak - 12f && drop >= 2f
                ) {
                    events += GameEvent(GameEventType.EXPLOSION, ((jump - 10f) / 25f).coerceIn(0.3f, 1f))
                    lastExplosion = t
                    hits.addLast(t)
                }
                it.remove(); continue
            }
        }
        while (hits.isNotEmpty() && t - hits.first() > 6f) hits.removeFirst()
    }

    /**
     * Drums before the tempo is locked: if the last four or more hard onsets sit on a regular
     * grid (every gap within 35 ms of a whole multiple of the shortest gap, 0.18–1 s), they are
     * a beat, not a gunfight. Automatic fire is faster than 0.18 s and still counts as shots.
     */
    private fun hardOnset(at: Float) {
        if (onsets.isNotEmpty() && at - onsets.last() < 0.05f) return
        onsets.addLast(at)
        while (onsets.isNotEmpty() && at - onsets.first() > 3f) onsets.removeFirst()
        if (onsets.size < 4) return
        val list = onsets.toList()
        val gaps = (1 until list.size).map { list[it] - list[it - 1] }
        val base = gaps.filter { it >= 0.18f }.minOrNull() ?: return
        if (base > 1f) return
        val fits = gaps.all { g -> val k = kotlin.math.round(g / base); k in 1f..4f && abs(g - k * base) <= 0.035f }
        if (fits) rhythmicUntil = at + 2f
    }

    /** 0..0.25: how far [phase] (0..1 through a beat) is from the nearest 8th note. */
    private fun gridDistance(phase: Float): Float { val x = phase * 2f; return abs(x - kotlin.math.round(x)) / 2f }

    private fun hitsWithin(s: Float): Int = hits.count { t - it <= s }

    // ---- engine pitch, rpm and gear shifts --------------------------------------------------

    private fun updateEngine(f: AudioFrame, dt: Float) {
        var hz = f.lowPeakHz
        val tonal = hz in 40f..700f && (f.lowPeakTonality >= 0.2f || f.flatness <= 0.2f) && f.levelDb > -60f
        // Engines are rich in harmonics; if the strongest one hops an octave, fold it back.
        if (tonal && pitchRef > 0f) {
            val r = hz / pitchRef
            if (r in 1.85f..2.15f) hz /= 2f else if (r in 0.46f..0.54f) hz *= 2f
        }
        val smooth = tonal && prevLowHz > 0f && abs(ln(hz / prevLowHz)) < 0.08f
        prevLowHz = if (tonal) hz else 0f
        engineFlags[engPos] = tonal
        smoothFlags[engPos] = smooth
        engineLevels[engPos] = f.levelDb
        engPos = (engPos + 1) % engineFlags.size

        var on = 0; var sm = 0
        var mean = 0f
        for (i in engineFlags.indices) { if (engineFlags[i]) on++; if (smoothFlags[i]) sm++; mean += engineLevels[i] }
        mean /= engineLevels.size
        var sd = 0f
        for (v in engineLevels) sd += (v - mean) * (v - mean)
        sd = kotlin.math.sqrt(sd / engineLevels.size)
        val n = engineFlags.size.toFloat()
        val raw = if (sd < 6f) min(on / n, sm / n / 0.85f) else 0f
        engineFrac += (raw - engineFrac) * min(1f, dt / 0.3f)
        val running = engineFrac >= 0.6f
        if (running) lastEngine = t

        if (tonal) {
            pitchRef = if (pitchRef <= 0f) hz else pitchRef * 0.7f + hz * 0.3f
            if (running) {
                pitchHist[pitchPos] = ln(hz); pitchPos = (pitchPos + 1) % pitchHist.size
                if (pitchCount < pitchHist.size) pitchCount++
            }
            recentPitch[recentPos] = hz; recentT[recentPos] = t; recentPos = (recentPos + 1) % recentPitch.size
        } else if (t - lastEngine > 3f) { pitchRef = 0f; pitchCount = 0 }

        if (running && tonal && pitchCount > 10) {
            var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
            for (i in 0 until pitchCount) { val v = pitchHist[i]; if (v < lo) lo = v; if (v > hi) hi = v }
            val span = max(hi - lo, ln(1.3f))
            val mid = (lo + hi) / 2
            val lo2 = min(lo, mid - span / 2)
            val target = ((ln(hz) - lo2) / span).coerceIn(0f, 1f)
            rpm += (target - rpm) * min(1f, dt / 0.15f)

            // Gear shift: pitch fell by more than 25 % (but not an octave hop) within 0.2 s.
            var maxRecent = 0f
            for (i in recentPitch.indices) if (t - recentT[i] <= 0.2f && recentPitch[i] > maxRecent) maxRecent = recentPitch[i]
            val ratio = hz / maxRecent
            if (maxRecent > 0f && ratio in 0.55f..0.75f && t - lastShift > 0.6f) {
                lastShift = t
                gearShift = true
                events += GameEvent(GameEventType.GEAR_SHIFT, (1f - ratio).coerceIn(0.1f, 1f))
            }
        } else if (!running) rpm += (0f - rpm) * min(1f, dt / 1.5f)
    }

    // ---- siren ---------------------------------------------------------------------------------

    private fun updateSiren(f: AudioFrame, dt: Float) {
        val hz = f.midPeakHz
        val inBand = hz in 450f..2000f && f.midPeakTonality >= 0.4f && f.levelDb > -60f
        sirenFlags[sirenPos] = inBand
        sirenPos = (sirenPos + 1) % sirenFlags.size
        if (inBand) {
            val v = ln(hz)
            if (dir == 0) { extreme = v; dir = 1 }
            if (dir > 0) {
                if (v > extreme) extreme = v
                else if (extreme - v > 0.08f) { reversals.addLast(t); dir = -1; extreme = v }
            } else {
                if (v < extreme) extreme = v
                else if (v - extreme > 0.08f) { reversals.addLast(t); dir = 1; extreme = v }
            }
        }
        while (reversals.isNotEmpty() && t - reversals.first() > 6f) reversals.removeFirst()
        val frac = sirenFlags.count { it } / sirenFlags.size.toFloat()

        // Wail: a turn every 0.75–2.5 s; yelp: every 0.075–0.3 s.
        var sweeping = false
        if (reversals.size >= 1 && frac >= 0.6f) {
            if (reversals.size >= 2) {
                var gaps = 0f
                val list = reversals.toList()
                for (i in 1 until list.size) gaps += list[i] - list[i - 1]
                val half = gaps / (list.size - 1)
                sweeping = half in 0.6f..2.6f || half in 0.06f..0.32f
                if (sweeping) {
                    val period = 2 * half
                    sirenRate += ((4f / period).coerceIn(1.2f, 3f) - sirenRate) * min(1f, dt / 0.5f)
                }
            } else sweeping = t - reversals.last() < 2.6f
        }
        siren += ((if (sweeping) 1f else 0f) - siren) * min(1f, dt / (if (sweeping) 0.4f else 1.5f))
        if (siren > 0.05f) sirenPhase = (sirenPhase + dt * sirenRate) % 1f
    }

    // ---- music ----------------------------------------------------------------------------------

    private fun updateMusic(f: AudioFrame, dt: Float) {
        // Drums: music has kicks, snares and hats, and most of them land on the beat grid.
        if (f.kick > 0f || f.snare > 0f || f.hat > 0f) {
            drums.addLast(t); drumsOnGrid.addLast(gridDistance(f.beatPhase) <= 0.1f)
        }
        while (drums.isNotEmpty() && t - drums.first() > 2.5f) { drums.removeFirst(); drumsOnGrid.removeFirst() }
        val grooving = drums.size >= 5 && drumsOnGrid.count { it } >= 0.6f * drums.size
        val conf = f.tempoConfidence >= BeatTracker.CONFIDENT * 0.6f && f.bpm > 0f && grooving
        if (conf) {
            if (bpmRef <= 0f || t - bpmRefT > 1f) {
                val steady = bpmRef > 0f && abs(f.bpm / bpmRef - 1f) < 0.06f
                if (!steady && bpmRef > 0f) musicTime = min(musicTime, 1f)
                bpmRef = f.bpm; bpmRefT = t
            }
            musicTime += dt
            noTempo = 0f
        } else {
            noTempo += dt
            if (noTempo > 1.5f) { musicTime = 0f; bpmRef = 0f }
        }
    }

    // ---- scene ----------------------------------------------------------------------------------

    private fun chooseScene(dt: Float) {
        val inAction = scene == GameScene.ACTION
        val music = musicTime >= 2.5f
        // A steady groove outvotes loose hits (drums can sound like shots); explosions still win.
        val action = t - lastExplosion < (if (inAction) 6f else 3f) ||
            (!music && (hitsWithin(4f) >= 3 || (inAction && hitsWithin(6f) >= 2)))
        val driving = engineFrac >= 0.6f && hitsWithin(4f) < 3
        val want = when {
            action -> GameScene.ACTION
            music -> GameScene.MUSIC
            driving -> GameScene.DRIVING
            else -> GameScene.CALM
        }
        if (want != candidate) { candidate = want; candidateTime = 0f } else candidateTime += dt
        if (want == scene) return
        // An explosion or steady music switch at once (they carry their own evidence); the rest wait 2 s.
        val hold = when {
            want == GameScene.ACTION && t - lastExplosion < 0.5f -> 0f
            want == GameScene.MUSIC -> 0f
            else -> 2f
        }
        if (candidateTime >= hold) {
            scene = want
            sceneChanged = true
            if (want == GameScene.CALM) calmVariant = rnd.nextInt(3)
        }
    }
}
