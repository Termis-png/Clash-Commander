package com.yoyostudios.clashcompanion.strategy

import com.google.gson.JsonParser
import com.yoyostudios.clashcompanion.deck.DeckManager
import com.yoyostudios.clashcompanion.detection.ArenaDetector
import com.yoyostudios.clashcompanion.util.CardAliases

/**
 * Local, offline replacement for the Gemini Smart Path / Autopilot decisions.
 *
 * Design goal: the two questions that used to block this work no longer block it.
 *  - Playbook: if OpusCoach.cachedPlaybook has a defense_table / synergies, they
 *    are used first. If it is missing or the generic fallback (empty table),
 *    a built-in generic counter table below takes over.
 *  - Arena detection: if ArenaDetector (Roboflow) has detections, the most
 *    urgent threat (largest centerY = closest to the player's towers, since
 *    the player side is the bottom of the screen) picks the lane. With no
 *    detections, defense falls back to "center" to pull the threat, exactly
 *    like the old Gemini prompt instructed.
 *
 * Output keeps the exact JSON contract the Gemini path used, so CommandRouter
 * validation, queueing and executeFastPath() are reused unchanged:
 *   {"action":"play","card":"<exact card name>","zone":"<zone_key>","reasoning":"..."}
 *   {"action":"wait","reasoning":"..."}
 */
object LocalRulesEngine {

    data class Decision(
        val action: String,          // "play" or "wait"
        val card: String = "",
        val zone: String = "",
        val reasoning: String = ""
    ) {
        fun toJson(): String =
            if (action == "wait") {
                """{"action":"wait","reasoning":"${escape(reasoning)}"}"""
            } else {
                """{"action":"play","card":"${escape(card)}","zone":"${escape(zone)}","reasoning":"${escape(reasoning)}"}"""
            }

        private fun escape(s: String): String =
            s.replace("\\", "\\\\").replace("\"", "\\\"")
    }

    data class Context(
        val command: String,
        val hand: List<String>,                       // cards playable right now
        val deck: List<DeckManager.CardInfo>,         // full deck (elixir + type)
        val playbookJson: String? = null,             // OpusCoach.cachedPlaybook
        val detections: List<ArenaDetector.Detection> = emptyList(),
        val lastPlayedCard: String? = null,
        val lastPlayedZone: String? = null,
        val autopilot: Boolean = false,
        val elixir: Float? = null   // ElixirTracker estimate, null = unknown
    )

    // ── Card knowledge (generic fallback, deck-independent) ─────────────

    private val WIN_CONDITIONS = listOf(
        "Golem", "Lava Hound", "Giant", "Royal Giant", "Hog Rider", "Balloon",
        "Miner", "Graveyard", "X-Bow", "Mortar", "Goblin Giant", "Electro Giant",
        "Ram Rider", "Battle Ram", "Wall Breakers", "Goblin Drill", "Elixir Golem"
    )

    private val SUPPORT_RANGED = listOf(
        "Musketeer", "Archers", "Wizard", "Electro Wizard", "Magic Archer",
        "Dart Goblin", "Flying Machine", "Firecracker", "Princess", "Ice Wizard",
        "Mother Witch", "Archer Queen", "Little Prince"
    )

    private val AIR_DEFENSE = listOf(
        "Musketeer", "Archers", "Minions", "Minion Horde", "Mega Minion",
        "Electro Wizard", "Wizard", "Ice Wizard", "Dart Goblin", "Flying Machine",
        "Firecracker", "Bats", "Inferno Dragon", "Baby Dragon", "Phoenix",
        "Skeleton Dragons", "Magic Archer", "Archer Queen"
    )

    private val SPLASH = listOf(
        "Wizard", "Baby Dragon", "Valkyrie", "Bowler", "Dark Prince",
        "Executioner", "Ice Wizard", "Firecracker", "Bomber", "Skeleton Dragons",
        "Mega Knight", "Electro Dragon", "Arrows", "The Log", "Zap", "Snowball"
    )

    private val SWARM = listOf(
        "Skeleton Army", "Minion Horde", "Goblin Gang", "Bats", "Skeletons",
        "Goblins", "Spear Goblins", "Barbarians", "Royal Recruits", "Guards"
    )

    private val SMALL_SPELLS = listOf(
        "Arrows", "The Log", "Zap", "Snowball", "Barbarian Barrel", "Royal Delivery"
    )

    /** Threats worth an Inferno Tower. */
    private val BIG_TANKS = listOf(
        "Giant", "Golem", "Balloon", "Royal Giant", "Electro Giant",
        "Goblin Giant", "P.E.K.K.A", "Mega Knight", "Lava Hound",
        "Elixir Golem", "Hog Rider", "Ram Rider", "Battle Ram"
    )

    /** True when this deck attacks with Goblin Barrel. */
    private fun isBarrelDeck(ctx: Context, hand: List<String>): Boolean =
        ctx.deck.any { normalize(it.name) == "goblin barrel" } ||
            hand.any { normalize(it) == "goblin barrel" }

    /** Dependable defensive troops, best first, for unknown threats. */
    private val SOLID_DEFENDERS = listOf(
        "Knight", "Valkyrie", "Musketeer", "Mini P.E.K.K.A", "Archers",
        "Mega Minion", "Dark Prince", "Bowler", "Baby Dragon", "Ice Golem",
        "Minions", "Electro Wizard", "Wizard", "Guards", "Goblin Gang"
    )

    /** Generic counters, used only when the playbook has no entry. */
    private val GENERIC_COUNTERS: Map<String, List<String>> = mapOf(
        "hog rider" to listOf("Cannon", "Tesla", "Tombstone", "Mini P.E.K.K.A", "Knight", "Skeletons", "Ice Golem", "Tornado"),
        "balloon" to listOf("Musketeer", "Archers", "Minions", "Mega Minion", "Inferno Tower", "Tesla", "Bats"),
        "golem" to listOf("Inferno Tower", "Inferno Dragon", "Mini P.E.K.K.A", "P.E.K.K.A", "Skeleton Army"),
        "royal giant" to listOf("Mini P.E.K.K.A", "P.E.K.K.A", "Knight", "Cannon", "Inferno Tower", "Skeleton Army"),
        "giant" to listOf("Mini P.E.K.K.A", "Knight", "Skeleton Army", "Inferno Tower", "Cannon"),
        "mega knight" to listOf("Mini P.E.K.K.A", "P.E.K.K.A", "Knight", "Inferno Tower", "Skeleton Army"),
        "elite barbarians" to listOf("Skeleton Army", "Barbarians", "Knight", "Valkyrie", "Mini P.E.K.K.A"),
        "goblin barrel" to listOf("Arrows", "The Log", "Zap", "Snowball", "Princess"),
        "lava hound" to listOf("Musketeer", "Archers", "Minions", "Inferno Tower", "Mega Minion"),
        "graveyard" to listOf("Valkyrie", "Poison", "Arrows", "Skeleton Army", "Goblin Gang"),
        "minion horde" to listOf("Arrows", "Wizard", "Baby Dragon", "Firecracker", "Minions"),
        "skeleton army" to listOf("Arrows", "The Log", "Zap", "Valkyrie", "Wizard"),
        "wizard" to listOf("Knight", "Mini P.E.K.K.A", "Valkyrie", "Fireball"),
        "witch" to listOf("Valkyrie", "Knight", "Mini P.E.K.K.A", "Poison"),
        "sparky" to listOf("Zap", "Electro Wizard", "Skeletons", "Knight", "Mini P.E.K.K.A"),
        "x-bow" to listOf("Knight", "Mini P.E.K.K.A", "Valkyrie", "Fireball", "Rocket"),
        "mortar" to listOf("Knight", "Mini P.E.K.K.A", "Valkyrie", "Fireball"),
        "three musketeers" to listOf("Fireball", "Lightning", "Valkyrie", "Knight"),
        "p.e.k.k.a" to listOf("Skeleton Army", "Skeletons", "Guards", "Inferno Tower", "Knight"),
        "prince" to listOf("Skeleton Army", "Skeletons", "Knight", "Guards", "Cannon"),
        "minions" to listOf("Archers", "Musketeer", "Arrows", "Zap", "Minions"),
        "mega minion" to listOf("Musketeer", "Archers", "Minions", "Mega Minion"),
        "miner" to listOf("Knight", "Skeletons", "Goblins", "Skeleton Army")
    )

    // ── Entry point ──────────────────────────────────────────────────────

    fun decide(ctx: Context): Decision {
        val hand = ctx.hand.filter { it.isNotBlank() }.distinct()
        if (hand.isEmpty()) return Decision("wait", reasoning = "Hand not detected yet")

        val cmd = normalize(ctx.command)

        if (!ctx.autopilot && (cmd == "wait" || cmd == "espera" || cmd == "aguarda")) {
            return Decision("wait", reasoning = "User asked to wait")
        }

        return when {
            isDefense(cmd) -> defend(ctx, hand)
            isFollowUp(cmd) -> followUp(ctx, hand)
            laneOf(cmd) != null -> push(ctx, hand, laneOf(cmd)!!)
            ctx.autopilot -> autopilot(ctx, hand)
            else -> suggest(ctx, hand)   // "suggest" and any vague command
        }
    }

    // ── Intents (EN + PT, since voice commands may come in either) ───────

    private fun isDefense(cmd: String): Boolean =
        listOf("defend", "defense", "defence", "defende", "defesa", "defender")
            .any { cmd.contains(it) }

    private fun isFollowUp(cmd: String): Boolean =
        listOf("follow up", "followup", "support", "apoia", "apoio", "suporte", "acompanha")
            .any { cmd.contains(it) }

    private fun laneOf(cmd: String): String? = when {
        cmd.contains("left") || cmd.contains("esquerda") -> "left"
        cmd.contains("right") || cmd.contains("direita") -> "right"
        else -> null
    }

    // ── Plays ────────────────────────────────────────────────────────────

    private fun defend(ctx: Context, hand: List<String>): Decision {
        val threat = ctx.detections.maxByOrNull { threatScore(it) }
        val lane = threat?.let { if (it.centerX < 540) "left" else "right" }
        val urgent = threat != null && threat.centerY > 950     // already on our side

        // A cluster of enemy troops can be worth a spell more than
        // any single counter.
        spellValuePlay(ctx, hand)?.let { return it }

        val candidates = listOfNotNull(
            playbookCounter(ctx, hand, threat?.className),
            genericCounter(hand, threat?.className),
            bestDefensiveCard(ctx, hand, threat?.className)
        ).distinct()
        // Prefer a counter we can actually afford. For an explicit voice
        // command, play the best counter anyway — the player sees the
        // real elixir bar and asked for defense. Autopilot waits instead
        // of tapping a card that will not play.
        val counter = candidates.firstOrNull { affordable(ctx, it) }
            ?: if (ctx.autopilot) {
                return Decision("wait", reasoning = "No affordable counter yet")
            } else {
                candidates.first()
            }

        val zone = when {
            isBuilding(ctx, counter) -> "center"                // pull the threat
            lane == null -> "center"                            // no detection: pull
            urgent -> "front_$lane"
            else -> "behind_$lane"                              // room for a counterpush
        }
        val why = if (threat != null) {
            "Counter ${pretty(threat.className)} on the $lane"
        } else {
            "Defend center, no arena detection"
        }
        return Decision("play", counter, zone, why)
    }

    private fun push(ctx: Context, hand: List<String>, lane: String): Decision {
        val payable = hand.filter { affordable(ctx, it) }
        // Barrel decks attack with the barrel straight on the tower.
        if (isBarrelDeck(ctx, hand)) {
            firstInHand(payable, listOf("Goblin Barrel"))?.let {
                return Decision("play", it, "$lane tower", "Barrel on the $lane tower")
            }
        }
        val card = firstInHand(payable, WIN_CONDITIONS)
            ?: firstInHand(payable, SUPPORT_RANGED)
            ?: firstInHand(hand, WIN_CONDITIONS)
            ?: firstInHand(hand, SUPPORT_RANGED)
            ?: cheapestNonSpell(ctx, hand)
            ?: cheapest(ctx, hand)
        return Decision("play", card, "${lane}_bridge", "Push $lane with $card")
    }

    private fun followUp(ctx: Context, hand: List<String>): Decision {
        val lane = when {
            ctx.lastPlayedZone?.contains("left") == true -> "left"
            ctx.lastPlayedZone?.contains("right") == true -> "right"
            else -> "left"
        }
        val payable = hand.filter { affordable(ctx, it) }
        val card = playbookSynergy(ctx, hand)?.takeIf { affordable(ctx, it) }
            ?: firstInHand(payable, SUPPORT_RANGED)
            ?: playbookSynergy(ctx, hand)
            ?: firstInHand(hand, SUPPORT_RANGED)
            ?: cheapestNonSpell(ctx, hand)
            ?: cheapest(ctx, hand)
        // Support goes behind the tank, same lane, never crossing lanes.
        return Decision(
            "play", card, "behind_$lane",
            "Support ${ctx.lastPlayedCard ?: "the push"} on the $lane"
        )
    }

    private fun suggest(ctx: Context, hand: List<String>): Decision {
        // A threat already on our side beats starting a push.
        val threat = ctx.detections.maxByOrNull { it.centerY }
        if (threat != null && threat.centerY > 950) return defend(ctx, hand)
        return push(ctx, hand, nextLane(ctx))
    }

    /** Alternate push lanes instead of hammering the same tower. */
    private fun nextLane(ctx: Context): String =
        if (ctx.lastPlayedZone?.contains("left") == true) "right" else "left"

    private fun autopilot(ctx: Context, hand: List<String>): Decision {
        // Priorities: 1) counter threats, 2) build pushes,
        // 3) cycle only to avoid leaking elixir. Unlike the old Gemini
        // prompt, waiting is a real option when elixir is known.
        val threat = ctx.detections.maxByOrNull { threatScore(it) }
        if (threat != null && threat.centerY > 800) return defend(ctx, hand)

        val elixir = ctx.elixir
        val win = firstInHand(hand, WIN_CONDITIONS)
        val lane = nextLane(ctx)

        // Barrel mode: the barrel is the attack. With plenty of elixir,
        // bait the opponent's small spell first (Princess / Goblin Gang);
        // otherwise barrel the tower while keeping elixir to defend.
        if (isBarrelDeck(ctx, hand)) {
            val barrel = firstInHand(hand, listOf("Goblin Barrel"))
            if (barrel != null && affordable(ctx, barrel)) {
                val bait = firstInHand(hand, listOf("Princess", "Goblin Gang"))
                if (bait != null && elixir != null && elixir >= 9f) {
                    return Decision(
                        "play", bait, "behind_$lane",
                        "Bait spell before barrel with $bait"
                    )
                }
                if (elixir == null || elixir >= 7f) {
                    return Decision(
                        "play", barrel, "$lane tower",
                        "Barrel on the $lane tower"
                    )
                }
                return Decision("wait", reasoning = "Holding barrel, building elixir")
            }
        }

        // Push when the win condition plus support behind it is payable,
        // or when elixir is about to leak at the cap.
        if (win != null && affordable(ctx, win) &&
            (elixir == null || elixir >= costOf(ctx, win) + 2 || elixir >= 9f)
        ) {
            return Decision("play", win, "behind_$lane", "Autopilot push with $win")
        }
        // Patience: low elixir and no threat — build up instead of
        // cycling a card we will want in ten seconds.
        if (elixir != null && elixir < 5f) {
            return Decision("wait", reasoning = "Building elixir (${elixir.toInt()})")
        }
        val support = firstInHand(hand, SUPPORT_RANGED)
        if (support != null && affordable(ctx, support) &&
            (elixir == null || elixir >= 6f)
        ) {
            return Decision("play", support, "behind_$lane", "Autopilot support $support")
        }
        // Cycle only to avoid leaking (or when elixir is unknown,
        // keeping the old always-play behavior).
        if (elixir == null || elixir >= 8f) {
            val cycle = cheapestNonSpell(ctx, hand) ?: cheapest(ctx, hand)
            if (affordable(ctx, cycle)) {
                return Decision("play", cycle, "back_center", "Autopilot cycle $cycle")
            }
        }
        return Decision("wait", reasoning = "Holding for a better play")
    }

    // ── Card selection helpers ───────────────────────────────────────────

    private fun bestDefensiveCard(ctx: Context, hand: List<String>, threat: String?): String {
        val t = normalize(threat ?: "")

        // Swarm / barrel threats: small spell or splash first.
        if (SWARM.any { normalize(it) == t } || t.contains("barrel")) {
            firstInHand(hand, SMALL_SPELLS)?.let { return it }
            firstInHand(hand, SPLASH)?.let { return it }
        }
        // Air threats need something that shoots up.
        if (listOf("balloon", "lava", "minion", "bats", "dragon", "phoenix")
                .any { t.contains(it) }
        ) {
            firstInHand(hand, AIR_DEFENSE)?.let { return it }
        }
        // Generic vision (red bars, no card identity): a crowd of bars
        // on our side means splash or a small spell, not a single troop.
        val crowd = ctx.detections.count { it.centerY > 800 }
        val wideCluster = ctx.detections.any { it.width >= 180 && it.centerY > 800 }
        if (crowd >= 3 || wideCluster) {
            firstInHand(hand, SPLASH)?.let { return it }
            firstInHand(hand, SMALL_SPELLS)?.let { return it }
        }

        // Buildings pull ground win conditions. Inferno Tower is a
        // reserve for big tanks — wasting it on a small push loses it
        // for the Giant/Balloon that actually needs it.
        val building = hand.firstOrNull { isBuilding(ctx, it) }
        if (building != null) {
            val isInferno = normalize(building) == "inferno tower"
            if (!isInferno || BIG_TANKS.any { normalize(it) == t }) return building
        }

        // A solid defender beats the cheapest troop: Skeletons in the
        // middle just die, Knight/Musketeer actually stop a push.
        firstInHand(hand, SOLID_DEFENDERS)?.let { return it }

        // Otherwise: cheapest troop that is not our win condition or a spell.
        val troops = hand.filter {
            !isSpell(ctx, it) && WIN_CONDITIONS.none { w -> normalize(w) == normalize(it) }
        }
        return troops.minByOrNull { elixirOf(ctx, it) }
            ?: cheapestNonSpell(ctx, hand)
            ?: cheapest(ctx, hand)
    }

    private fun genericCounter(hand: List<String>, threat: String?): String? {
        val t = normalize(threat ?: return null)
        val entry = GENERIC_COUNTERS.entries.firstOrNull { (key, _) ->
            t == key || t.contains(key) || key.contains(t)
        } ?: return null
        return firstInHand(hand, entry.value)
    }

    /** defense_table from the saved Opus playbook, when it has a real entry. */
    private fun playbookCounter(ctx: Context, hand: List<String>, threat: String?): String? {
        val playbook = ctx.playbookJson ?: return null
        val t = normalize(threat ?: return null)
        return try {
            val root = JsonParser.parseString(playbook).asJsonObject
            val table = root.getAsJsonObject("defense_table") ?: return null
            for ((key, value) in table.entrySet()) {
                if (normalize(key) != t && !t.contains(normalize(key))) continue
                val counter = when {
                    value.isJsonObject ->
                        value.asJsonObject.get("counter_card")?.asString
                    value.isJsonPrimitive -> value.asString
                    else -> null
                } ?: continue
                hand.firstOrNull { normalize(it) == normalize(counter) }?.let { return it }
            }
            null
        } catch (e: Exception) {
            null   // malformed / fallback playbook: generic table takes over
        }
    }

    /** First synergy partner from the playbook that is actually in hand. */
    private fun playbookSynergy(ctx: Context, hand: List<String>): String? {
        val playbook = ctx.playbookJson ?: return null
        val last = normalize(ctx.lastPlayedCard ?: return null)
        return try {
            val root = JsonParser.parseString(playbook).asJsonObject
            val synergies = root.getAsJsonArray("synergies") ?: return null
            for (item in synergies) {
                val text = item.toString()
                if (!normalize(text).contains(last)) continue
                hand.firstOrNull {
                    normalize(it) != last && normalize(text).contains(normalize(it))
                }?.let { return it }
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun firstInHand(hand: List<String>, preferred: List<String>): String? =
        preferred.firstNotNullOfOrNull { want ->
            hand.firstOrNull { normalize(it) == normalize(want) }
        }

    private fun cheapest(ctx: Context, hand: List<String>): String =
        hand.minByOrNull { elixirOf(ctx, it) } ?: hand.first()

    private fun cheapestNonSpell(ctx: Context, hand: List<String>): String? =
        hand.filter { !isSpell(ctx, it) && !isBuilding(ctx, it) }
            .minByOrNull { elixirOf(ctx, it) }

    private fun elixirOf(ctx: Context, card: String): Int =
        ctx.deck.firstOrNull { normalize(it.name) == normalize(card) }?.elixir
            ?: CardAliases.CARD_ELIXIR[card] ?: 3

    private fun costOf(ctx: Context, card: String): Int = elixirOf(ctx, card)

    /** True when the card fits the estimated elixir (or it is unknown). */
    private fun affordable(ctx: Context, card: String): Boolean {
        val elixir = ctx.elixir ?: return true
        return costOf(ctx, card) <= elixir
    }

    /**
     * How dangerous a detection is: proximity to our towers dominates,
     * win conditions outrank support troops at the same depth.
     */
    private fun threatScore(d: ArenaDetector.Detection): Int {
        var score = d.centerY
        val name = normalize(d.className)
        if (WIN_CONDITIONS.any { normalize(it) == name }) score += 300
        if (SWARM.any { normalize(it) == name }) score += 50
        return score
    }

    private fun enemyCost(className: String): Int {
        val name = normalize(className)
        return CardAliases.CARD_ELIXIR.entries
            .firstOrNull { normalize(it.key) == name }?.value ?: 3
    }

    /** Zone key nearest to an arena point, for spell placement. */
    private fun zoneForPoint(x: Int, y: Int): String {
        val lane = if (x < 540) "left" else "right"
        return when {
            y > 950 -> "front_$lane"
            y > 650 -> "center"
            else -> "${lane}_bridge"
        }
    }

    /**
     * Spell value check: if enemy troops cluster tightly enough that a
     * spell trades up in elixir, play it on the cluster.
     */
    private fun spellValuePlay(ctx: Context, hand: List<String>): Decision? {
        if (ctx.detections.size < 2) return null
        var bestCluster: List<ArenaDetector.Detection> = emptyList()
        for (anchor in ctx.detections) {
            val cluster = ctx.detections.filter {
                kotlin.math.abs(it.centerX - anchor.centerX) <= 220 &&
                    kotlin.math.abs(it.centerY - anchor.centerY) <= 220
            }
            if (cluster.size > bestCluster.size) bestCluster = cluster
        }
        if (bestCluster.size < 2) return null
        val value = bestCluster.sumOf { enemyCost(it.className) }
        val cx = bestCluster.map { it.centerX }.average().toInt()
        val cy = bestCluster.map { it.centerY }.average().toInt()

        val bigSpell = firstInHand(
            hand, listOf("Fireball", "Poison", "Lightning", "Rocket")
        )
        if (bigSpell != null && affordable(ctx, bigSpell) &&
            value >= costOf(ctx, bigSpell) + 3
        ) {
            return Decision(
                "play", bigSpell, zoneForPoint(cx, cy),
                "$bigSpell value: $value elixir clustered"
            )
        }
        val smallSpell = firstInHand(hand, SMALL_SPELLS)
        if (smallSpell != null && affordable(ctx, smallSpell) &&
            bestCluster.size >= 3 &&
            value >= costOf(ctx, smallSpell) + 2
        ) {
            return Decision(
                "play", smallSpell, zoneForPoint(cx, cy),
                "$smallSpell value: $value elixir clustered"
            )
        }
        return null
    }

    private val BUILDINGS = listOf(
        "Cannon", "Tesla", "Inferno Tower", "Bomb Tower", "Tombstone",
        "Goblin Cage", "Goblin Hut", "Barbarian Hut", "Furnace", "Elixir Collector"
    )

    private val SPELLS = listOf(
        "Arrows", "Fireball", "Zap", "The Log", "Snowball", "Poison", "Rocket",
        "Lightning", "Freeze", "Tornado", "Earthquake", "Barbarian Barrel",
        "Royal Delivery", "Goblin Barrel", "Graveyard", "Clone", "Mirror", "Rage"
    )

    private fun isBuilding(ctx: Context, card: String): Boolean =
        ctx.deck.firstOrNull { normalize(it.name) == normalize(card) }
            ?.type?.contains("building", ignoreCase = true) == true ||
            BUILDINGS.any { normalize(it) == normalize(card) }

    private fun isSpell(ctx: Context, card: String): Boolean =
        ctx.deck.firstOrNull { normalize(it.name) == normalize(card) }
            ?.type?.contains("spell", ignoreCase = true) == true ||
            SPELLS.any { normalize(it) == normalize(card) }

    private fun normalize(s: String): String =
        s.lowercase().replace("-", " ").replace("_", " ").trim()

    private fun pretty(className: String): String =
        className.replace("-", " ").replace("_", " ")
}
