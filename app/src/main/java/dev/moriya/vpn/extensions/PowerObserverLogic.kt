package dev.moriya.vpn.extensions

/**
 * Pure logic for the power-observer extension (v1.5.3, DESIGN.md
 * §9.10): record shaping, interval aggregation, transition
 * detection, rotation policy, and the retrieval cursor math.
 * No Android types, covered by plain-JVM tests in
 * `tests/power-observer/`. The Android shell (BatteryManager /
 * PowerManager reads, file I/O, scheduler) lives in
 * [PowerObserverExtension].
 *
 * Why: one-shot batterystats windows cannot separate standby drain
 * from background playback over real nights. This extension keeps a
 * continuous, timestamped charge-vs-state record that can be
 * sliced after the fact. It must never become a drain source
 * itself: no wakelock, no alarm; screen-off samples are
 * opportunistic and the gaps are recorded, not forced.
 */
object PowerObserverLogic {

    /** Sample cadence of the shell's own executor. */
    const val SAMPLE_INTERVAL_SECONDS = 60L

    /** Append a record once this much monotonic time has passed. */
    const val WRITE_INTERVAL_MS = 300_000L

    /** Retention: keep at most this many daily files / bytes. */
    const val MAX_DAYS = 14
    const val MAX_TOTAL_BYTES = 2L * 1024 * 1024

    /** Retrieval response cap (bytes of record lines). */
    const val MAX_RESPONSE_BYTES = 512 * 1024

    /**
     * A tick-to-tick gap longer than this is not attributed to the
     * previous sample's screen/audio state (the device was likely
     * asleep; the state during the gap is unknown). It is counted
     * as gap time instead.
     */
    const val MAX_ATTRIBUTED_GAP_MS = 120_000L

    /** One in-memory sample, read by the shell on each tick. */
    data class Sample(
        val tsMs: Long,
        val monoMs: Long,
        val levelPct: Int?,
        /** Charge counter in µAh; null when the HAL does not provide it. */
        val chargeUah: Long?,
        /** Raw current-now in µA (sign convention is device-dependent). */
        val currentUa: Long?,
        /** charging / discharging / full / not_charging / unknown */
        val status: String,
        /** ac / usb / wireless / none / unknown */
        val plugged: String,
        val screenOn: Boolean,
        val brightness: Int?,
        val brightnessMode: Int?,
        val audioActive: Boolean,
        /** wifi / cellular / ethernet / none / unknown */
        val network: String,
        /** Foreground package; null unless usage access is granted. */
        val fgPackage: String?,
    )

    /** Interval aggregates carried by one written record. */
    data class Aggregates(
        val ticks: Int,
        val screenOnSeconds: Long,
        val audioSeconds: Long,
        val gapSeconds: Long,
        val intervalSeconds: Long,
    )

    /**
     * Accumulates tick samples between written records. Pure and
     * single-threaded by contract (the shell's poll thread owns it).
     */
    class Accumulator {
        private var ticks = 0
        private var screenOnMs = 0L
        private var audioMs = 0L
        private var gapMs = 0L
        private var firstMonoMs: Long? = null
        private var prev: Sample? = null

        /** Feed one tick sample. */
        fun add(sample: Sample) {
            if (firstMonoMs == null) firstMonoMs = sample.monoMs
            val p = prev
            if (p != null) {
                val delta = sample.monoMs - p.monoMs
                when {
                    delta <= 0 -> Unit // clock oddity; attribute nothing
                    delta <= MAX_ATTRIBUTED_GAP_MS -> {
                        if (p.screenOn) screenOnMs += delta
                        if (p.audioActive) audioMs += delta
                    }
                    else -> gapMs += delta
                }
            }
            ticks++
            prev = sample
        }

        /** Aggregates up to [nowMonoMs]; does not reset. */
        fun snapshot(nowMonoMs: Long): Aggregates {
            val start = firstMonoMs ?: nowMonoMs
            return Aggregates(
                ticks = ticks,
                screenOnSeconds = screenOnMs / 1000,
                audioSeconds = audioMs / 1000,
                gapSeconds = gapMs / 1000,
                intervalSeconds = ((nowMonoMs - start).coerceAtLeast(0)) / 1000,
            )
        }

        /** Reset after a record is written; [seed] starts the next interval. */
        fun reset(seed: Sample) {
            ticks = 0
            screenOnMs = 0
            audioMs = 0
            gapMs = 0
            firstMonoMs = seed.monoMs
            prev = seed
        }
    }

    /**
     * Transition event between two consecutive samples, or null.
     * Screen and plug changes bound overnight slicing error to one
     * tick; the shell writes a record immediately on an event.
     */
    fun transitionEvent(prev: Sample?, now: Sample): String? {
        if (prev == null) return "start"
        if (prev.screenOn != now.screenOn) {
            return if (now.screenOn) "screen_on" else "screen_off"
        }
        val wasPlugged = prev.plugged != "none" && prev.plugged != "unknown"
        val isPlugged = now.plugged != "none" && now.plugged != "unknown"
        if (wasPlugged != isPlugged) return if (isPlugged) "plug" else "unplug"
        return null
    }

    /** Whether a periodic (non-event) record is due. */
    fun writeDue(lastWriteMonoMs: Long?, nowMonoMs: Long): Boolean =
        lastWriteMonoMs == null || nowMonoMs - lastWriteMonoMs >= WRITE_INTERVAL_MS

    /**
     * Charge-counter health: supported only when a plausible
     * positive value is present. HALs report Int.MIN_VALUE (or 0)
     * when unsupported; the shell maps those to null and this flag
     * is recorded so analysis can fall back to level-based rates.
     */
    fun chargeCounterOk(chargeUah: Long?): Boolean =
        chargeUah != null && chargeUah > 0

    /** Normalise a raw BatteryManager property read (µAh / µA). */
    fun saneProperty(raw: Int): Long? =
        if (raw == Int.MIN_VALUE || raw == 0) null else raw.toLong()

    /**
     * One JSONL record. Short keys; optional fields are omitted
     * (fg until usage access is granted, ev on plain periodic
     * records, null readings). [bootId] + [seq] is the dedupe /
     * cursor key for retrieval.
     */
    fun encodeRecord(
        sample: Sample,
        aggregates: Aggregates,
        bootId: String,
        seq: Long,
        event: String?,
    ): String = buildString {
        append('{')
        field("ts", sample.tsMs.toString())
        field("mono", sample.monoMs.toString())
        field("boot_id", jsonString(bootId))
        field("seq", seq.toString())
        sample.levelPct?.let { field("level", it.toString()) }
        field("cc_ok", if (chargeCounterOk(sample.chargeUah)) "true" else "false")
        sample.chargeUah?.let { field("charge_uah", it.toString()) }
        sample.currentUa?.let { field("current_ua", it.toString()) }
        field("status", jsonString(sample.status))
        field("plugged", jsonString(sample.plugged))
        field("screen", sample.screenOn.toString())
        sample.brightness?.let { field("brightness", it.toString()) }
        sample.brightnessMode?.let { field("brightness_mode", it.toString()) }
        field("audio", sample.audioActive.toString())
        field("net", jsonString(sample.network))
        sample.fgPackage?.let { field("fg", jsonString(it)) }
        event?.let { field("ev", jsonString(it)) }
        field("ticks", aggregates.ticks.toString())
        field("screen_on_s", aggregates.screenOnSeconds.toString())
        field("audio_s", aggregates.audioSeconds.toString())
        field("gap_s", aggregates.gapSeconds.toString())
        field("interval_s", aggregates.intervalSeconds.toString())
        append('}')
    }

    private fun StringBuilder.field(name: String, rawValue: String) {
        if (length > 1) append(',')
        append('"').append(name).append("\":").append(rawValue)
    }

    /** Minimal JSON string escaping (package names, ids, enums). */
    fun jsonString(value: String): String = buildString {
        append('"')
        for (c in value) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') {
                    append("\\u").append("%04x".format(c.code))
                } else {
                    append(c)
                }
            }
        }
        append('"')
    }

    // -- rotation --

    /** One daily log file, as seen by the rotation policy. */
    data class LogFile(val name: String, val sizeBytes: Long)

    /**
     * Which files to delete: oldest first until both the day count
     * and the byte cap hold. [todayName] is never deleted. Names
     * are `YYYY-MM-DD.jsonl`, so lexicographic order is age order;
     * anything not matching that shape is ignored (never deleted).
     */
    fun filesToDelete(files: List<LogFile>, todayName: String): List<String> {
        val dated = files
            .filter { DAILY_NAME.matches(it.name) }
            .sortedBy { it.name }
        val remaining = dated.toMutableList()
        val delete = mutableListOf<String>()
        fun overCap(): Boolean =
            remaining.size > MAX_DAYS ||
                remaining.sumOf { it.sizeBytes } > MAX_TOTAL_BYTES
        while (overCap()) {
            val victim = remaining.firstOrNull { it.name != todayName } ?: break
            remaining.remove(victim)
            delete.add(victim.name)
        }
        return delete
    }

    private val DAILY_NAME = Regex("""\d{4}-\d{2}-\d{2}\.jsonl""")

    /** Daily file name for a local date (shell supplies the parts). */
    fun dailyFileName(year: Int, month: Int, day: Int): String =
        "%04d-%02d-%02d.jsonl".format(year, month, day)

    // -- retrieval cursor --

    /** Cursor key of one record: `<boot_id>:<seq>`. */
    fun cursorOf(bootId: String, seq: Long): String = "$bootId:$seq"

    /** Parse a cursor; null when malformed (treated as "from start"). */
    fun parseCursor(cursor: String?): Pair<String, Long>? {
        if (cursor.isNullOrBlank()) return null
        val idx = cursor.lastIndexOf(':')
        if (idx <= 0) return null
        val seq = cursor.substring(idx + 1).toLongOrNull() ?: return null
        return cursor.substring(0, idx) to seq
    }

    private val BOOT_ID_FIELD = Regex(""""boot_id":"([^"]*)"""")
    private val SEQ_FIELD = Regex(""""seq":(\d+)""")

    /** (boot_id, seq) of an encoded record line, or null if torn/foreign. */
    fun recordKey(line: String): Pair<String, Long>? {
        val boot = BOOT_ID_FIELD.find(line)?.groupValues?.get(1) ?: return null
        val seq = SEQ_FIELD.find(line)?.groupValues?.get(1)?.toLongOrNull()
            ?: return null
        return boot to seq
    }

    /** Result of selecting records after a cursor. */
    data class Selection(
        val lines: List<String>,
        /** Cursor of the last returned record (echoes input if none). */
        val cursor: String?,
        /** Oldest cursor still on device, for gap detection. */
        val oldestCursor: String?,
        /** True when more records exist beyond the byte cap. */
        val more: Boolean,
    )

    /**
     * Select records strictly after [since] from [lines] (all daily
     * files concatenated oldest-first), capped at
     * [MAX_RESPONSE_BYTES]. Ordering is file order, which is write
     * order; a record is "after" the cursor when it appears after
     * the cursor's record, or — if the cursor's boot is gone
     * (rotated away / reboot) — when its boot differs and it is not
     * older than the cursor position. Simplest correct rule used
     * here: scan for the cursor key; everything after it is new.
     * If the key is not found, everything is returned (dedupe on
     * the collector absorbs replays; [Selection.oldestCursor] lets
     * it detect a retention gap).
     */
    fun selectSince(lines: List<String>, since: String?): Selection {
        val keyed = lines.mapNotNull { line ->
            recordKey(line)?.let { key -> key to line }
        }
        val oldest = keyed.firstOrNull()?.let { cursorOf(it.first.first, it.first.second) }
        val sinceKey = parseCursor(since)
        val startIndex = if (sinceKey == null) {
            0
        } else {
            val idx = keyed.indexOfFirst { it.first == sinceKey }
            if (idx >= 0) idx + 1 else 0
        }
        val selected = mutableListOf<String>()
        var bytes = 0
        var lastCursor: String? = since
        var more = false
        for (i in startIndex until keyed.size) {
            val (key, line) = keyed[i]
            val lineBytes = line.toByteArray(Charsets.UTF_8).size + 1
            if (selected.isNotEmpty() && bytes + lineBytes > MAX_RESPONSE_BYTES) {
                more = true
                break
            }
            selected.add(line)
            bytes += lineBytes
            lastCursor = cursorOf(key.first, key.second)
        }
        return Selection(selected, lastCursor, oldest, more)
    }

    /**
     * Retrieval response body: one meta JSON line, then the record
     * lines verbatim. The meta line carries the continuation
     * cursor, the oldest available cursor (gap detection), and
     * whether more records remain beyond the cap.
     */
    fun encodeSelection(selection: Selection): String = buildString {
        append("{\"meta\":true")
        append(",\"count\":").append(selection.lines.size)
        append(",\"more\":").append(selection.more)
        selection.cursor?.let {
            append(",\"cursor\":").append(jsonString(it))
        }
        selection.oldestCursor?.let {
            append(",\"oldest_cursor\":").append(jsonString(it))
        }
        append("}\n")
        for (line in selection.lines) append(line).append('\n')
    }
}

/**
 * Manager-owned channel between the power observer (which owns the
 * log files) and the ADB control endpoint (which serves retrieval),
 * mirroring [HealthResults]: extensions never reference each other.
 * The observer registers its reader while running; the endpoint
 * answers 500 while no reader is registered (observer disabled).
 * This is the least-coupled factoring available without moving the
 * 8091 listener out of the ADB keepalive extension (DESIGN.md
 * §9.10 documents the coupling).
 */
class PowerObservationChannel {
    /** (sinceCursor) -> (HTTP status, body). Set by the observer. */
    @Volatile var reader: ((String?) -> Pair<Int, String>)? = null
}
