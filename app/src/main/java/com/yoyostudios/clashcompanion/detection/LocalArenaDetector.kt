package com.yoyostudios.clashcompanion.detection

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * On-device arena vision with no API key and no model: enemy troops are
 * found by their red health bars (the player's bars are blue).
 *
 * What this gives the rules engine: which lane the enemy is on, how deep
 * they are (urgency), and how many of them there are (swarm / spell value).
 * What it does not give: which card each troop is, so counter choice stays
 * generic-smart instead of card-specific.
 *
 * Coordinates are normalized to the 1080x2340 reference space used by
 * Coordinates and LocalRulesEngine thresholds, whatever the real frame size.
 */
object LocalArenaDetector {

    private const val REF_W = 1080f
    private const val REF_H = 2340f

    // Scan region in reference coords: below the top UI, above the hand.
    private const val SCAN_TOP = 260
    private const val SCAN_BOTTOM = 1850
    private const val SCAN_LEFT = 20
    private const val SCAN_RIGHT = 1060

    /** Sample every N reference pixels; bars are ~70x10, so 4 is plenty. */
    private const val STEP = 4

    /** Grid cell for clustering red samples into one troop. */
    private const val CELL = 36

    /** Health bar sits above the troop; shift center down to the body. */
    private const val BAR_TO_BODY = 45

    /**
     * Opponent tower health bars are always on screen and red; without
     * excluding them the engine would defend against a tower forever.
     * Rects are (centerX, centerY, halfW, halfH) in reference coords.
     */
    private val TOWER_BAR_ZONES = listOf(
        intArrayOf(270, 600, 120, 100),   // opponent left princess
        intArrayOf(810, 600, 120, 100),   // opponent right princess
        intArrayOf(540, 520, 140, 120)    // opponent king
    )

    fun detect(frame: Bitmap): List<ArenaDetector.Detection> {
        if (frame.width <= 0 || frame.height <= 0) return emptyList()
        val sx = REF_W / frame.width
        val sy = REF_H / frame.height

        // Collect red samples on a grid, in reference coordinates.
        val cells = HashMap<Long, MutableList<IntArray>>()
        var refY = SCAN_TOP
        while (refY <= SCAN_BOTTOM) {
            val py = (refY / sy).toInt().coerceIn(0, frame.height - 1)
            var refX = SCAN_LEFT
            while (refX <= SCAN_RIGHT) {
                val px = (refX / sx).toInt().coerceIn(0, frame.width - 1)
                if (isEnemyRed(frame.getPixel(px, py))) {
                    val key = cellKey(refX / CELL, refY / CELL)
                    cells.getOrPut(key) { mutableListOf() }.add(intArrayOf(refX, refY))
                }
                refX += STEP
            }
            refY += STEP
        }
        if (cells.isEmpty()) return emptyList()

        // Merge neighboring cells into clusters (one cluster ≈ one troop,
        // or a tight group whose bars touch).
        val visited = HashSet<Long>()
        val detections = mutableListOf<ArenaDetector.Detection>()
        for (start in cells.keys) {
            if (start in visited) continue
            val cluster = mutableListOf<IntArray>()
            val queue = ArrayDeque<Long>()
            queue.add(start)
            visited.add(start)
            while (queue.isNotEmpty()) {
                val key = queue.removeFirst()
                cluster.addAll(cells[key].orEmpty())
                val cx = (key shr 32).toInt()
                val cy = key.toInt()
                for (dx in -1..1) for (dy in -1..1) {
                    val nKey = cellKey(cx + dx, cy + dy)
                    if (nKey in cells && nKey !in visited) {
                        visited.add(nKey)
                        queue.add(nKey)
                    }
                }
            }
            toDetection(cluster)?.let { detections.add(it) }
        }
        return detections
    }

    private fun toDetection(points: List<IntArray>): ArenaDetector.Detection? {
        if (points.size < 8) return null   // noise: a real bar samples many reds
        var minX = Int.MAX_VALUE; var maxX = Int.MIN_VALUE
        var minY = Int.MAX_VALUE; var maxY = Int.MIN_VALUE
        var sumX = 0L; var sumY = 0L
        for (p in points) {
            if (p[0] < minX) minX = p[0]
            if (p[0] > maxX) maxX = p[0]
            if (p[1] < minY) minY = p[1]
            if (p[1] > maxY) maxY = p[1]
            sumX += p[0]; sumY += p[1]
        }
        val width = maxX - minX
        val height = maxY - minY
        // A health bar is a wide, thin strip. Reject tall red blobs
        // (spell effects, decorations) unless clearly a merged swarm.
        if (width < 34) return null
        if (height > 90 && points.size < 60) return null

        val centerX = (sumX / points.size).toInt()
        val centerY = (sumY / points.size).toInt() + BAR_TO_BODY

        // Opponent tower bars: permanent red, not a threat.
        for (zone in TOWER_BAR_ZONES) {
            if (abs(centerX - zone[0]) <= zone[2] && abs(centerY - zone[1]) <= zone[3]) {
                return null
            }
        }

        return ArenaDetector.Detection(
            className = "enemy",
            confidence = 0.8f,
            centerX = centerX,
            centerY = centerY,
            width = width,
            height = height
        )
    }

    /**
     * Enemy health-bar red: strong red channel, green/blue well below it.
     * The green cap rejects orange spell fire; blue bars never pass.
     */
    private fun isEnemyRed(pixel: Int): Boolean {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return r > 150 && g < 130 && r > g + 60 && r > b + 60
    }

    private fun cellKey(cx: Int, cy: Int): Long =
        (cx.toLong() shl 32) or (cy.toLong() and 0xFFFFFFFFL)
}
