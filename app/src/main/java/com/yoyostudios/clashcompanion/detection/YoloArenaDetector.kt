package com.yoyostudios.clashcompanion.detection

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min

/**
 * Card-identifying arena vision: a YOLOv8 detector (144 ally/enemy classes)
 * running fully on-device via ONNX Runtime. No API key, no per-frame network.
 *
 * The weights are not bundled in the APK; they download once on first use
 * from the upstream project (TowerLogic, dataset attributed to Roboflow
 * Universe "Clash royale v6" by angelfire) and are verified by SHA-256.
 * Until the download finishes — or if it fails — ArenaDetector falls back
 * to LocalArenaDetector (red health bars).
 *
 * Output coordinates are normalized to the 1080x2340 reference space used
 * by Coordinates and LocalRulesEngine.
 */
object YoloArenaDetector {

    private const val TAG = "ClashCompanion"
    private const val INPUT = 640
    private const val CONF_THRESHOLD = 0.35f
    private const val IOU_THRESHOLD = 0.45f
    private const val REF_W = 1080f
    private const val REF_H = 2340f

    private const val MODEL_FILE = "field_detector.onnx"
    private const val MODEL_URL =
        "https://raw.githubusercontent.com/EthanChenHyland/TowerLogic/" +
            "666c34c1c3becb48a0f75159b4e9895d3571b084/towerlogic/models/field_detector.onnx"
    private const val MODEL_SHA256 =
        "eae172ec8e9469db9ddc266613cdc71febdcf88c39f217ced05e73a4d43e1748"
    private const val MODEL_SIZE = 13661335L

    @Volatile
    private var session: OrtSession? = null
    private var env: OrtEnvironment? = null

    /** Set after a native/session failure: never retry a crashing path. */
    @Volatile
    private var disabled = false

    @Volatile
    private var initInProgress = false

    @Volatile
    private var statusCallback: ((String) -> Unit)? = null

    val isReady: Boolean get() = session != null && !disabled

    /**
     * Load the model if present; otherwise download it in the background.
     * Any failure — including native library errors, which are Errors,
     * not Exceptions — disables YOLO and leaves red-bar vision in charge.
     * This must never take the app down.
     */
    fun init(context: Context, onStatus: ((String) -> Unit)? = null) {
        if (onStatus != null) statusCallback = onStatus
        if (session != null || disabled || initInProgress) return
        initInProgress = true
        val file = File(context.filesDir, MODEL_FILE)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Download stage: transient failures retry, never disable.
                var attempt = 0
                while (!file.exists() || file.length() != MODEL_SIZE ||
                    sha256(file) != MODEL_SHA256
                ) {
                    attempt++
                    if (attempt > 2) {
                        Log.e(TAG, "YOLO: download/checksum failed after retries")
                        statusCallback?.invoke(
                            "Modelo não baixou (rede?), visão simples ativa"
                        )
                        return@launch
                    }
                    Log.i(TAG, "YOLO: downloading arena model, attempt $attempt")
                    statusCallback?.invoke("Baixando modelo de visão (13,7 MB)...")
                    try {
                        download(file)
                    } catch (t: Throwable) {
                        Log.w(TAG, "YOLO: download attempt $attempt failed: ${t.message}")
                        statusCallback?.invoke(
                            "Download do modelo falhou: ${shortError(t)}"
                        )
                    }
                }
                // Native stage: failure here disables YOLO for the session.
                try {
                    val environment = OrtEnvironment.getEnvironment()
                    val options = OrtSession.SessionOptions().apply {
                        setIntraOpNumThreads(2)
                    }
                    session = environment.createSession(file.absolutePath, options)
                    env = environment
                    Log.i(TAG, "YOLO: arena model ready")
                    statusCallback?.invoke("Visão com identificação de cartas ativa")
                } catch (t: Throwable) {
                    disabled = true
                    session = null
                    Log.w(TAG, "YOLO: session failed (${t.message})")
                    statusCallback?.invoke(
                        "Modelo não abriu: ${shortError(t)} — visão simples ativa"
                    )
                }
            } finally {
                initInProgress = false
            }
        }
    }

    private fun shortError(t: Throwable): String {
        val msg = t.message?.take(60) ?: ""
        return "${t.javaClass.simpleName} $msg".trim()
    }

    private fun download(dest: File) {
        val tmp = File(dest.parentFile, "$MODEL_FILE.tmp")
        val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("User-Agent", "ClashCommander")
        if (conn.responseCode != HttpURLConnection.HTTP_OK) {
            throw IllegalStateException("HTTP ${conn.responseCode}")
        }
        conn.inputStream.use { input ->
            tmp.outputStream().use { output -> input.copyTo(output) }
        }
        if (tmp.length() != MODEL_SIZE) {
            val got = tmp.length()
            tmp.delete()
            throw IllegalStateException("tamanho $got de $MODEL_SIZE")
        }
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Detect enemy troops in a full-screen frame.
     * Returns null when the model is not ready yet (caller falls back).
     */
    fun detect(frame: Bitmap): List<ArenaDetector.Detection>? {
        if (disabled) return null
        val ortSession = session ?: return null
        val environment = env ?: return null
        return try {
            val (input, scale, padX, padY) = preprocess(frame)
            OnnxTensor.createTensor(
                environment, input, longArrayOf(1, 3, INPUT.toLong(), INPUT.toLong())
            ).use { tensor ->
                ortSession.run(mapOf("images" to tensor)).use { result ->
                    val output = result[0] as OnnxTensor
                    decode(output, frame.width, frame.height, scale, padX, padY)
                }
            }
        } catch (t: Throwable) {
            // Native inference failure: disable YOLO for this session,
            // red-bar vision takes over, app keeps running.
            disabled = true
            session = null
            Log.w(TAG, "YOLO: inference failed (${t.message}), disabled")
            statusCallback?.invoke(
                "Modelo falhou no uso: ${shortError(t)} — visão simples ativa"
            )
            null
        }
    }

    private data class Preprocessed(
        val buffer: FloatBuffer, val scale: Float, val padX: Float, val padY: Float
    )

    /** Letterbox the frame into 640x640, RGB normalized to [0,1], NCHW. */
    private fun preprocess(frame: Bitmap): Preprocessed {
        val scale = min(INPUT.toFloat() / frame.width, INPUT.toFloat() / frame.height)
        val scaledW = (frame.width * scale).toInt()
        val scaledH = (frame.height * scale).toInt()
        val padX = (INPUT - scaledW) / 2f
        val padY = (INPUT - scaledH) / 2f

        val canvasBitmap = Bitmap.createBitmap(INPUT, INPUT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBitmap)
        canvas.drawColor(Color.rgb(114, 114, 114))
        canvas.drawBitmap(
            frame, null,
            RectF(padX, padY, padX + scaledW, padY + scaledH),
            Paint(Paint.FILTER_BITMAP_FLAG)
        )

        val pixels = IntArray(INPUT * INPUT)
        canvasBitmap.getPixels(pixels, 0, INPUT, 0, 0, INPUT, INPUT)
        canvasBitmap.recycle()

        val buffer = FloatBuffer.allocate(3 * INPUT * INPUT)
        val plane = INPUT * INPUT
        for (i in pixels.indices) {
            val p = pixels[i]
            buffer.put(i, ((p shr 16) and 0xFF) / 255f)
            buffer.put(plane + i, ((p shr 8) and 0xFF) / 255f)
            buffer.put(2 * plane + i, (p and 0xFF) / 255f)
        }
        buffer.rewind()
        return Preprocessed(buffer, scale, padX, padY)
    }

    private data class Box(
        val label: String, val score: Float,
        val x1: Float, val y1: Float, val x2: Float, val y2: Float
    )

    /** Decode YOLOv8 output [1, 4+classes, anchors] into enemy detections. */
    private fun decode(
        output: OnnxTensor,
        frameW: Int, frameH: Int,
        scale: Float, padX: Float, padY: Float
    ): List<ArenaDetector.Detection> {
        val shape = output.info.shape   // [1, 148, 8400]
        if (shape.size != 3) return emptyList()
        val channels = shape[1].toInt()
        val anchors = shape[2].toInt()
        val classCount = channels - 4
        if (classCount != LABELS.size) {
            Log.w(TAG, "YOLO: unexpected class count $classCount")
            return emptyList()
        }
        val data = output.floatBuffer

        val boxes = mutableListOf<Box>()
        for (a in 0 until anchors) {
            var bestClass = -1
            var bestScore = CONF_THRESHOLD
            for (c in 0 until classCount) {
                val score = data.get((4 + c) * anchors + a)
                if (score > bestScore) {
                    bestScore = score
                    bestClass = c
                }
            }
            if (bestClass < 0) continue
            val label = LABELS[bestClass]
            if (!label.startsWith("enemy_")) continue

            val cx = data.get(a)
            val cy = data.get(anchors + a)
            val w = data.get(2 * anchors + a)
            val h = data.get(3 * anchors + a)
            // Un-letterbox back to frame pixels.
            val fx = (cx - padX) / scale
            val fy = (cy - padY) / scale
            val fw = w / scale
            val fh = h / scale
            boxes.add(
                Box(
                    label, bestScore,
                    fx - fw / 2, fy - fh / 2, fx + fw / 2, fy + fh / 2
                )
            )
        }

        return nms(boxes).mapNotNull { box ->
            // Frame pixels -> 1080x2340 reference space.
            val centerX = ((box.x1 + box.x2) / 2 * REF_W / frameW).toInt()
            val centerY = ((box.y1 + box.y2) / 2 * REF_H / frameH).toInt()
            if (centerY < 260 || centerY > 1900) return@mapNotNull null
            ArenaDetector.Detection(
                className = canonicalName(box.label),
                confidence = box.score,
                centerX = centerX,
                centerY = centerY,
                width = ((box.x2 - box.x1) * REF_W / frameW).toInt(),
                height = ((box.y2 - box.y1) * REF_H / frameH).toInt()
            )
        }
    }

    private fun nms(boxes: List<Box>): List<Box> {
        val sorted = boxes.sortedByDescending { it.score }.toMutableList()
        val kept = mutableListOf<Box>()
        while (sorted.isNotEmpty()) {
            val best = sorted.removeAt(0)
            kept.add(best)
            sorted.removeAll { iou(best, it) > IOU_THRESHOLD }
        }
        return kept
    }

    private fun iou(a: Box, b: Box): Float {
        val x1 = max(a.x1, b.x1); val y1 = max(a.y1, b.y1)
        val x2 = min(a.x2, b.x2); val y2 = min(a.y2, b.y2)
        val inter = max(0f, x2 - x1) * max(0f, y2 - y1)
        val areaA = (a.x2 - a.x1) * (a.y2 - a.y1)
        val areaB = (b.x2 - b.x1) * (b.y2 - b.y1)
        return if (areaA + areaB - inter <= 0f) 0f else inter / (areaA + areaB - inter)
    }

    /** "enemy_hog_rider" -> "Hog Rider", with dataset spelling fixes. */
    private fun canonicalName(label: String): String {
        val raw = label.removePrefix("enemy_")
        ALIASES[raw]?.let { return it }
        return raw.split("_").joinToString(" ") {
            it.replaceFirstChar { ch -> ch.uppercase() }
        }
    }

    private val ALIASES = mapOf(
        "pekka" to "P.E.K.K.A",
        "mini_pekka" to "Mini P.E.K.K.A",
        "royale_giant" to "Royal Giant",
        "hog" to "Hog Rider",
        "battleram" to "Battle Ram",
        "goblindrill" to "Goblin Drill",
        "goblinbarrel" to "Goblin Barrel",
        "infernodragon" to "Inferno Dragon",
        "motherwitch" to "Mother Witch",
        "royalghost" to "Royal Ghost",
        "royal_ghost" to "Royal Ghost",
        "skeletonking" to "Skeleton King",
        "mightyminer" to "Mighty Miner",
        "goldenknight" to "Golden Knight",
        "electrogiant" to "Electro Giant",
        "elixirgolem" to "Elixir Golem",
        "ramrider" to "Ram Rider",
        "tesla_hidden" to "Tesla",
        "zappy" to "Zappies",
        "elixirpump" to "Elixir Collector",
        "cursedhog" to "Hog Rider",
        "hungry_dragon" to "Inferno Dragon",
        "golem_mini" to "Golem",
        "knight_evo" to "Knight",
        "barbarian_evo" to "Barbarians",
        "skeleton_evo" to "Skeletons",
        "rascalboy" to "Rascals",
        "rascalgirl" to "Rascals",
        "arrow" to "Arrows",
        "log" to "The Log"
    )

    /** Class labels in model order (dataset "Clash royale v6", 144 classes). */
    private val LABELS = listOf(
        "ally_archer", "ally_arrow", "ally_baby_dragon", "ally_balloon",
        "ally_bandit", "ally_barbarian", "ally_bat", "ally_battleram",
        "ally_bomber", "ally_bombtower", "ally_bowler", "ally_brawler",
        "ally_cursedhog", "ally_dark_prince", "ally_electro_wizard",
        "ally_elite_barbarian", "ally_elixirpump", "ally_executioner",
        "ally_fire_spirit", "ally_fireball", "ally_firecracker",
        "ally_fisherman", "ally_giant", "ally_giant_bomb",
        "ally_giant_skeleton", "ally_goblin", "ally_goblin_barrel",
        "ally_goblin_cage", "ally_goblin_hut", "ally_goblindrill",
        "ally_golem_mini", "ally_graveyard", "ally_guard", "ally_hog_rider",
        "ally_hungry_dragon", "ally_hunter", "ally_ice_golem",
        "ally_ice_spirit", "ally_ice_wizard", "ally_infernodragon",
        "ally_knight", "ally_knight_evo", "ally_log", "ally_lumberjack",
        "ally_magic_archer", "ally_mega_knight", "ally_mega_minion",
        "ally_mightyminer", "ally_mini_pekka", "ally_minion", "ally_mortar",
        "ally_motherwitch", "ally_musketeer", "ally_pekka", "ally_poison",
        "ally_prince", "ally_princess", "ally_rage", "ally_rocket",
        "ally_royale_giant", "ally_royalghost", "ally_skeleton",
        "ally_skeletonking", "ally_spear_goblin", "ally_tesla",
        "ally_tesla_hidden", "ally_tombstone", "ally_tornado",
        "ally_valkyrie", "ally_wallbreaker", "ally_witch", "ally_wizard",
        "ally_xbow", "ally_zappy",
        "enemy_archer", "enemy_arrow", "enemy_baby_dragon", "enemy_bandit",
        "enemy_barbarian", "enemy_barbarian_evo", "enemy_bat",
        "enemy_bomb_tower", "enemy_bomber", "enemy_brawler",
        "enemy_dark_prince", "enemy_dart_goblin", "enemy_electro_wizard",
        "enemy_electrogiant", "enemy_elixirgolem", "enemy_executioner",
        "enemy_fire_spirit", "enemy_fireball", "enemy_firecracker",
        "enemy_furnace", "enemy_giant", "enemy_giant_bomb",
        "enemy_giant_skeleton", "enemy_goblin", "enemy_goblin_barrel",
        "enemy_goblin_cage", "enemy_goblin_hut", "enemy_goblinbarrel",
        "enemy_goldenknight", "enemy_golem", "enemy_golem_mini",
        "enemy_guard", "enemy_hog", "enemy_hog_rider", "enemy_hunter",
        "enemy_ice_golem", "enemy_inferno_tower", "enemy_infernodragon",
        "enemy_knight", "enemy_log", "enemy_lumberjack",
        "enemy_magic_archer", "enemy_mega_knight", "enemy_mega_minion",
        "enemy_miner", "enemy_mini_pekka", "enemy_minion",
        "enemy_musketeer", "enemy_night_witch", "enemy_pekka",
        "enemy_prince", "enemy_princess", "enemy_rage", "enemy_ramrider",
        "enemy_rascalboy", "enemy_rascalgirl", "enemy_rocket",
        "enemy_royal_ghost", "enemy_skeleton", "enemy_skeleton_barrel",
        "enemy_skeleton_evo", "enemy_sparky", "enemy_spear_goblin",
        "enemy_tesla", "enemy_tesla_hidden", "enemy_tombstone",
        "enemy_valkyrie", "enemy_witch", "enemy_wizard", "enemy_xbow"
    )
}
