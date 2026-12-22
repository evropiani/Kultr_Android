package app.kultr.core.connect

/**
 * Who may ask to be let in, and how often. The door stands open to everyone
 * who knows the Navidrome account: they can ask as much as they like, but
 * must not get to choose the number that is shown.
 */
class Doorkeeper {
    private val asked = HashMap<String, Long>()

    /** Whether the question [q] gets an answer. Asking the same again is free. */
    fun hears(q: String, now: Long): Boolean {
        asked.values.removeAll { now - it >= STEP_MS || it > now }
        if (q in asked) return true
        if (asked.size >= QUESTIONS) return false
        asked[q] = now
        return true
    }

    companion object {
        /** How long the group's answer to a question counts: the two clocks may be one step apart. */
        private const val STEP_MS = 10 * 60_000L

        /** Different questions answered in that time. Every one is a try at a six-digit number. */
        const val QUESTIONS = 30

        /** Requests on the screen at once. */
        const val WAITING = 5

        fun stepAt(now: Long): Long = Math.floorDiv(now, STEP_MS)

        fun timely(step: Long, now: Long): Boolean = step in stepAt(now) - 1..stepAt(now) + 1
    }
}
