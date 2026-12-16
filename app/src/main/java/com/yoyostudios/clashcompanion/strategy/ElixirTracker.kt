package com.yoyostudios.clashcompanion.strategy

/**
 * Estimates the player's current elixir without reading the elixir bar.
 *
 * Model: a match starts at 5 elixir, regenerates 1 elixir per 2.8s
 * (1.4s in double elixir, ~0.93s in triple), capped at 10 — anything
 * generated at the cap is leaked and lost. CommandRouter reports every
 * card the app itself plays, so those costs are subtracted exactly.
 *
 * Known drift: cards the player plays manually are invisible here, so
 * after manual plays the estimate reads high. It is a soft signal for
 * decision-making (prefer affordable cards, autopilot patience), never
 * a hard gate for explicit voice commands — the player can see the bar.
 *
 * Phase timing is approximate, anchored at the first observed play (or
 * autopilot start), not the true match clock: double elixir is assumed
 * from 2:00 elapsed, triple from 4:30. A late anchor shifts phases late,
 * which only makes the estimate conservative.
 */
object ElixirTracker {

    private const val START_ELIXIR = 5f
    private const val MAX_ELIXIR = 10f

    /** No activity for this long => assume a new match next time. */
    private const val STALE_MS = 5 * 60 * 1000L

    private var elixir: Float = START_ELIXIR
    private var matchStartMs: Long = 0L
    private var lastUpdateMs: Long = 0L
    private var active: Boolean = false

    /** Start tracking a fresh match (5 elixir, clock at zero). */
    fun reset(nowMs: Long = System.currentTimeMillis()) {
        elixir = START_ELIXIR
        matchStartMs = nowMs
        lastUpdateMs = nowMs
        active = true
    }

    /** Reset only if not tracking yet or the last match went stale. */
    fun ensureActive(nowMs: Long = System.currentTimeMillis()) {
        if (!active || nowMs - lastUpdateMs > STALE_MS) reset(nowMs)
    }

    /** Record a card the app just played, by elixir cost. */
    fun onCardPlayed(cost: Int, nowMs: Long = System.currentTimeMillis()) {
        ensureActive(nowMs)
        sync(nowMs)
        elixir = (elixir - cost).coerceAtLeast(0f)
        lastUpdateMs = nowMs
    }

    /**
     * Current estimated elixir (0..10), or null when not tracking.
     * Callers treat null as "unknown — decide without elixir".
     */
    fun estimate(nowMs: Long = System.currentTimeMillis()): Float? {
        if (!active || nowMs - lastUpdateMs > STALE_MS) return null
        sync(nowMs)
        lastUpdateMs = nowMs
        return elixir
    }

    /** Advance regeneration from lastUpdateMs to nowMs, phase by phase. */
    private fun sync(nowMs: Long) {
        var cursor = lastUpdateMs
        while (cursor < nowMs) {
            val elapsedSec = (cursor - matchStartMs) / 1000f
            val (ratePerSec, phaseEndMs) = when {
                elapsedSec < 120f -> (1f / 2.8f) to (matchStartMs + 120_000L)
                elapsedSec < 270f -> (1f / 1.4f) to (matchStartMs + 270_000L)
                else -> (1f / 0.93f) to Long.MAX_VALUE
            }
            val segmentEnd = minOf(nowMs, phaseEndMs)
            val seconds = (segmentEnd - cursor) / 1000f
            elixir = (elixir + seconds * ratePerSec).coerceAtMost(MAX_ELIXIR)
            cursor = segmentEnd
        }
    }
}
