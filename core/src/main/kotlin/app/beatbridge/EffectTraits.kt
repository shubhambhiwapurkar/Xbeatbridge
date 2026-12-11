package app.beatbridge

/** What an effect reacts to and how it looks; Auto Show matches these against the song. */
enum class Trait {
    BASS,      // driven by the low end
    KICK,      // reacts to kick drums
    SNARE,     // reacts to snares / claps
    HATS,      // reacts to hi-hats and cymbals
    MELODY,    // follows pitch or the spectrum (good for vocals, synth leads)
    FLOW,      // smooth, continuous motion (good for pads, ambient, breakdowns)
    GRID,      // locked to the beat grid (steps, chases)
    FLASHY,    // white flashes: only when strobes are allowed
    FILL,      // lights most of the strip all the time
    HITS,      // mostly dark with bright hits
    GAME,      // made for game mode (engines, sirens, ambience): never picked for music
}

private val traitTable: Map<Effect, Set<Trait>> = mapOf(
    Effect.SPECTRUM to setOf(Trait.MELODY, Trait.BASS, Trait.FILL),
    Effect.WAVELENGTH to setOf(Trait.MELODY, Trait.FLOW, Trait.FILL),
    Effect.ENERGY to setOf(Trait.BASS, Trait.MELODY, Trait.FILL),
    Effect.POWER to setOf(Trait.BASS, Trait.HATS, Trait.KICK),
    Effect.SCROLL to setOf(Trait.MELODY, Trait.FLOW, Trait.FILL),
    Effect.BANDS to setOf(Trait.MELODY, Trait.BASS),
    Effect.PITCH to setOf(Trait.MELODY, Trait.FLOW, Trait.FILL),
    Effect.SHOCKWAVE to setOf(Trait.KICK, Trait.BASS, Trait.HITS),
    Effect.RIPPLES to setOf(Trait.KICK, Trait.HATS, Trait.HITS),
    Effect.PULSE to setOf(Trait.KICK, Trait.GRID, Trait.FILL),
    Effect.STROBE to setOf(Trait.KICK, Trait.FLASHY, Trait.HITS),
    Effect.FLOW to setOf(Trait.FLOW, Trait.FILL),
    Effect.FIRE to setOf(Trait.BASS, Trait.KICK, Trait.FILL),
    Effect.SPARKLE to setOf(Trait.HATS, Trait.HITS),
    Effect.METEORS to setOf(Trait.KICK, Trait.HITS),
    Effect.RAIN to setOf(Trait.HATS, Trait.FLOW, Trait.HITS),
    Effect.LAVA to setOf(Trait.FLOW, Trait.FILL),
    Effect.VU to setOf(Trait.BASS, Trait.MELODY),
    Effect.SCANNER to setOf(Trait.FLOW, Trait.HITS),
    Effect.MARCHING to setOf(Trait.GRID, Trait.KICK, Trait.FILL),
    Effect.STARFIELD to setOf(Trait.FLOW, Trait.HATS, Trait.HITS),
    Effect.PLASMA to setOf(Trait.FLOW, Trait.FILL),
    Effect.CHASE to setOf(Trait.GRID, Trait.KICK, Trait.HITS),
    Effect.KALEIDO to setOf(Trait.FLOW, Trait.KICK, Trait.FILL),
    Effect.HEARTBEAT to setOf(Trait.KICK, Trait.BASS, Trait.HITS),
    Effect.FIREWORKS to setOf(Trait.SNARE, Trait.HITS),
    Effect.WATERFALL to setOf(Trait.MELODY, Trait.FLOW, Trait.FILL),
    Effect.GLITCH to setOf(Trait.HATS, Trait.SNARE, Trait.FLASHY, Trait.HITS),
    Effect.CENTRE to setOf(Trait.MELODY, Trait.BASS, Trait.FILL),
    Effect.BREATHE to setOf(Trait.FLOW, Trait.GRID, Trait.FILL),
    Effect.STROBE_CHASE to setOf(Trait.GRID, Trait.FLASHY, Trait.HITS),
    Effect.COMETS to setOf(Trait.GRID, Trait.KICK, Trait.HITS),
    Effect.DRUMS to setOf(Trait.KICK, Trait.SNARE, Trait.HATS, Trait.HITS),
    Effect.AURORA to setOf(Trait.FLOW, Trait.MELODY, Trait.FILL),
    Effect.SPEED to setOf(Trait.GAME, Trait.FILL),
    Effect.AMBIENT to setOf(Trait.GAME, Trait.FLOW, Trait.FILL),
    Effect.POLICE to setOf(Trait.GAME, Trait.FLASHY, Trait.FILL),
)

val Effect.traits: Set<Trait> get() = traitTable[this].orEmpty()

/**
 * A second effect that goes well next to this one in a split layout: a busy "hits" effect
 * pairs with a smooth "fill" effect and the other way round, so the zones contrast instead
 * of competing. [allowFlashy] = strobes allowed. Game effects are never offered.
 */
fun Effect.complement(rnd: java.util.Random, allowFlashy: Boolean = true): Effect {
    val wantFill = Trait.HITS in traits
    val pool = Effect.entries.filter {
        it != this && Trait.GAME !in it.traits && (allowFlashy || Trait.FLASHY !in it.traits) &&
            (if (wantFill) Trait.FILL in it.traits else Trait.HITS in it.traits)
    }.ifEmpty { Effect.entries.filter { it != this && Trait.GAME !in it.traits } }
    return pool[rnd.nextInt(pool.size)]
}
