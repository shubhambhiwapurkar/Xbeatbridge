package app.beatbridge

/**
 * What the show is thinking, for the Brain panel: a live snapshot of what it hears and what
 * the lights are doing, plus a log of every decision with its reason.
 */
class BrainSnapshot(
    val bpm: Float = 0f,
    val tempoConfidence: Float = 0f,
    /** e.g. "Build-up", "Drop", "Breakdown". */
    val section: String = "",
    /** 0..1 */
    val energy: Float = 0f,
    val kick: Float = 0f,
    val snare: Float = 0f,
    val hat: Float = 0f,
    /** Rough key or dominant note, e.g. "A minor"; empty when unknown. */
    val key: String = "",
    /** Normalised mel bands 0..1 (may be empty). */
    val mel: FloatArray = FloatArray(0),
    /** 12 pitch classes C..B, 0..1 (may be empty). */
    val chroma: FloatArray = FloatArray(0),
    /** Plain-English description of what the lights are doing now. */
    val look: String = "",
    /** One line per visual layer. */
    val layers: List<String> = emptyList(),
    /** Live modulation routes, e.g. "kick → comet speed" to its current value 0..1. */
    val modulations: List<Pair<String, Float>> = emptyList(),
)

class BrainEvent(val timeMs: Long, val text: String, val reason: String, val kind: Kind) {
    enum class Kind { SECTION, LOOK, MOVE, DJ, DEVICE, GAME }
}

class Brain(private val capacity: Int = 200) {
    @Volatile var snapshot = BrainSnapshot()
    private val events = ArrayDeque<BrainEvent>()

    fun log(text: String, reason: String = "", kind: BrainEvent.Kind = BrainEvent.Kind.MOVE) = synchronized(events) {
        events.addLast(BrainEvent(System.currentTimeMillis(), text, reason, kind))
        while (events.size > capacity) events.removeFirst()
    }

    /** Newest last. */
    fun events(limit: Int = 50): List<BrainEvent> = synchronized(events) { events.toList().takeLast(limit) }
}
