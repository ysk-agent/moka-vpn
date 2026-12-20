import dev.moriya.vpn.extensions.PowerObserverLogic

/**
 * Plain-JVM tests for PowerObserverLogic (record shaping,
 * aggregation, rotation, retrieval cursor). Run via
 * tests/run-power-observer-tests.sh. The Android shell
 * (BatteryManager reads, file I/O) is device-verified only.
 */

private var failures = 0
private var checks = 0

private fun checkEq(name: String, expected: String, actual: String) {
    checks++
    if (expected != actual) {
        failures++
        println("FAIL: $name — expected <$expected>, got <$actual>")
    }
}

private fun checkEq(name: String, expected: Long, actual: Long) {
    checks++
    if (expected != actual) {
        failures++
        println("FAIL: $name — expected <$expected>, got <$actual>")
    }
}

private fun checkTrue(name: String, actual: Boolean) {
    checks++
    if (!actual) {
        failures++
        println("FAIL: $name — expected true")
    }
}

private fun sample(
    mono: Long,
    screen: Boolean = false,
    audio: Boolean = false,
    plugged: String = "none",
    charge: Long? = 3_000_000,
    fg: String? = null,
) = PowerObserverLogic.Sample(
    tsMs = 1_700_000_000_000 + mono,
    monoMs = mono,
    levelPct = 58,
    chargeUah = charge,
    currentUa = -120_000,
    status = "discharging",
    plugged = plugged,
    screenOn = screen,
    brightness = 40,
    brightnessMode = 0,
    audioActive = audio,
    network = "wifi",
    fgPackage = fg,
)

fun main() {
    // -- aggregation: screen/audio attribution and gaps --
    val acc = PowerObserverLogic.Accumulator()
    acc.add(sample(0, screen = true, audio = true))
    acc.add(sample(60_000, screen = true, audio = false))
    acc.add(sample(120_000, screen = false, audio = false))
    // 10-minute doze gap: not attributed, counted as gap.
    acc.add(sample(720_000, screen = false, audio = true))
    acc.add(sample(780_000, screen = false, audio = true))
    val agg = acc.snapshot(780_000)
    checkEq("ticks", 5, agg.ticks.toLong())
    checkEq("screen_on_s", 120, agg.screenOnSeconds)
    checkEq("audio_s", 120, agg.audioSeconds)
    checkEq("gap_s", 600, agg.gapSeconds)
    checkEq("interval_s", 780, agg.intervalSeconds)
    acc.reset(sample(780_000, screen = false, audio = true))
    acc.add(sample(840_000, screen = false, audio = true))
    val agg2 = acc.snapshot(840_000)
    checkEq("after reset ticks", 1, agg2.ticks.toLong())
    checkEq("after reset audio_s", 60, agg2.audioSeconds)
    checkEq("after reset interval_s", 60, agg2.intervalSeconds)

    // -- transitions --
    checkEq("first sample is start", "start",
        PowerObserverLogic.transitionEvent(null, sample(0)) ?: "null")
    checkEq("screen off event", "screen_off",
        PowerObserverLogic.transitionEvent(
            sample(0, screen = true), sample(60_000, screen = false),
        ) ?: "null")
    checkEq("screen on event", "screen_on",
        PowerObserverLogic.transitionEvent(
            sample(0, screen = false), sample(60_000, screen = true),
        ) ?: "null")
    checkEq("plug event", "plug",
        PowerObserverLogic.transitionEvent(
            sample(0, plugged = "none"), sample(60_000, plugged = "ac"),
        ) ?: "null")
    checkEq("unplug event", "unplug",
        PowerObserverLogic.transitionEvent(
            sample(0, plugged = "usb"), sample(60_000, plugged = "none"),
        ) ?: "null")
    checkTrue("no event when steady",
        PowerObserverLogic.transitionEvent(sample(0), sample(60_000)) == null)
    checkTrue("unknown plug is not a plug event",
        PowerObserverLogic.transitionEvent(
            sample(0, plugged = "unknown"), sample(60_000, plugged = "none"),
        ) == null)

    // -- write cadence --
    checkTrue("first write due", PowerObserverLogic.writeDue(null, 0))
    checkTrue("not due at 4 min",
        !PowerObserverLogic.writeDue(0, 240_000))
    checkTrue("due at 5 min", PowerObserverLogic.writeDue(0, 300_000))
    checkTrue("due after doze gap",
        PowerObserverLogic.writeDue(0, 3_600_000))

    // -- charge counter sanity --
    checkTrue("cc ok", PowerObserverLogic.chargeCounterOk(3_000_000))
    checkTrue("cc null not ok", !PowerObserverLogic.chargeCounterOk(null))
    checkTrue("cc zero not ok", !PowerObserverLogic.chargeCounterOk(0))
    checkTrue("saneProperty MIN_VALUE",
        PowerObserverLogic.saneProperty(Int.MIN_VALUE) == null)
    checkTrue("saneProperty zero",
        PowerObserverLogic.saneProperty(0) == null)
    checkEq("saneProperty negative current kept", -120_000,
        PowerObserverLogic.saneProperty(-120_000) ?: 0)

    // -- record encoding --
    val line = PowerObserverLogic.encodeRecord(
        sample(60_000, screen = true, audio = true, fg = "dev.example.app"),
        PowerObserverLogic.Aggregates(5, 240, 180, 0, 300),
        bootId = "boot-7", seq = 42, event = null,
    )
    checkTrue("record has boot/seq",
        line.contains("\"boot_id\":\"boot-7\"") && line.contains("\"seq\":42"))
    checkTrue("record has charge", line.contains("\"charge_uah\":3000000"))
    checkTrue("record cc_ok true", line.contains("\"cc_ok\":true"))
    checkTrue("record fg present", line.contains("\"fg\":\"dev.example.app\""))
    checkTrue("record no ev when periodic", !line.contains("\"ev\""))
    checkTrue("record aggregates",
        line.contains("\"screen_on_s\":240") &&
            line.contains("\"audio_s\":180") &&
            line.contains("\"ticks\":5"))
    val noCc = PowerObserverLogic.encodeRecord(
        sample(60_000, charge = null),
        PowerObserverLogic.Aggregates(1, 0, 0, 0, 60),
        bootId = "boot-7", seq = 43, event = "screen_off",
    )
    checkTrue("cc unsupported flagged", noCc.contains("\"cc_ok\":false"))
    checkTrue("charge omitted when unsupported",
        !noCc.contains("charge_uah"))
    checkTrue("fg omitted when ungranted", !noCc.contains("\"fg\""))
    checkTrue("event recorded", noCc.contains("\"ev\":\"screen_off\""))
    checkEq("json escaping", "\"a\\\"b\\\\c\"",
        PowerObserverLogic.jsonString("a\"b\\c"))

    // -- rotation --
    fun lf(name: String, size: Long) = PowerObserverLogic.LogFile(name, size)
    checkEq("daily name", "2026-12-20.jsonl",
        PowerObserverLogic.dailyFileName(2026, 12, 20))
    val manyDays = (1..16).map {
        lf("2026-12-%02d.jsonl".format(it), 10_000)
    }
    checkEq("keep 14 days, delete oldest 2",
        "2026-12-01.jsonl,2026-12-02.jsonl",
        PowerObserverLogic.filesToDelete(manyDays, "2026-12-16.jsonl")
            .joinToString(","))
    val big = listOf(
        lf("2026-12-18.jsonl", 900_000),
        lf("2026-12-19.jsonl", 900_000),
        lf("2026-12-20.jsonl", 900_000),
    )
    checkEq("byte cap deletes oldest",
        "2026-12-18.jsonl",
        PowerObserverLogic.filesToDelete(big, "2026-12-20.jsonl")
            .joinToString(","))
    checkTrue("today never deleted",
        PowerObserverLogic.filesToDelete(
            listOf(lf("2026-12-20.jsonl", 5_000_000)), "2026-12-20.jsonl",
        ).isEmpty())
    checkTrue("foreign files ignored",
        PowerObserverLogic.filesToDelete(
            listOf(lf("notes.txt", 5_000_000)), "2026-12-20.jsonl",
        ).isEmpty())

    // -- cursor / selection --
    fun rec(boot: String, seq: Long) = PowerObserverLogic.encodeRecord(
        sample(seq * 60_000),
        PowerObserverLogic.Aggregates(5, 0, 0, 0, 300),
        bootId = boot, seq = seq, event = null,
    )
    val lines = listOf(
        rec("boot-7", 1), rec("boot-7", 2), rec("boot-7", 3),
        "torn line without keys",
        rec("boot-8", 1), rec("boot-8", 2),
    )
    val all = PowerObserverLogic.selectSince(lines, null)
    checkEq("select all count", 5, all.lines.size.toLong())
    checkEq("oldest cursor", "boot-7:1", all.oldestCursor ?: "null")
    checkEq("last cursor", "boot-8:2", all.cursor ?: "null")
    checkTrue("not more", !all.more)
    val after = PowerObserverLogic.selectSince(lines, "boot-7:2")
    checkEq("after cursor count", 3, after.lines.size.toLong())
    checkEq("after cursor last", "boot-8:2", after.cursor ?: "null")
    val none = PowerObserverLogic.selectSince(lines, "boot-8:2")
    checkEq("nothing new", 0, none.lines.size.toLong())
    checkEq("cursor echoes when nothing new", "boot-8:2",
        none.cursor ?: "null")
    val unknownBoot = PowerObserverLogic.selectSince(lines, "boot-3:99")
    checkEq("unknown cursor replays all (dedupe absorbs)", 5,
        unknownBoot.lines.size.toLong())
    checkEq("parseCursor ok", "boot-7",
        PowerObserverLogic.parseCursor("boot-7:42")?.first ?: "null")
    checkTrue("parseCursor malformed",
        PowerObserverLogic.parseCursor("nonsense") == null)
    checkTrue("recordKey torn line",
        PowerObserverLogic.recordKey("{\"ts\":1}") == null)
    val body = PowerObserverLogic.encodeSelection(after)
    checkTrue("meta line first",
        body.startsWith("{\"meta\":true,\"count\":3,\"more\":false"))
    checkTrue("meta cursor", body.contains("\"cursor\":\"boot-8:2\""))
    checkTrue("meta oldest", body.contains("\"oldest_cursor\":\"boot-7:1\""))

    println("checks: $checks, failures: $failures")
    if (failures > 0) kotlin.system.exitProcess(1)
    println("ALL PASS")
}
