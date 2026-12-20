package dev.moriya.vpn.extensions

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Power observer extension — pure observation (v1.5.3, DESIGN.md
 * §9.10). Records battery charge vs device state (screen,
 * charging, audio activity, network transport, foreground package
 * when usage access has been granted) as JSONL under the app's
 * private files dir, so standby drain can be separated from
 * background playback after the fact, night by night.
 *
 * Cost discipline is the design: this extension must not become a
 * drain source. It owns a 60 s `scheduleWithFixedDelay` executor
 * like Health / ADB keepalive (there is no shared tick to ride),
 * holds NO wakelock and sets NO alarm — screen-off ticks happen
 * only when something else wakes the CPU, and the resulting gaps
 * are recorded via wall clock + elapsed realtime in every record.
 * Samples are kept in memory; one record is appended every
 * 5 minutes and immediately on screen/plug transitions detected
 * at tick granularity. I/O failures are counted in the status
 * line, never thrown into the host.
 *
 * The log is a usage diary (timestamps, screen state, possibly
 * foreground packages): it stays in app-private storage and
 * leaves the device only through the token+allowlist-guarded
 * control endpoint (GET /power-observations, served by the ADB
 * keepalive extension's listener via [PowerObservationChannel]).
 *
 * Foreground package needs PACKAGE_USAGE_STATS special access,
 * granted by hand in Settings; without it the field is simply
 * absent and everything else works. This extension never prompts.
 */
class PowerObserverExtension(
    override val info: ExtensionInfo,
    private val underlyingNetwork: () -> Network?,
    private val channel: PowerObservationChannel,
) : VpnExtension {

    @Volatile private var appContext: Context? = null
    @Volatile private var scheduler: ScheduledExecutorService? = null

    // Written by the single poll thread, read from UI/endpoint threads.
    @Volatile private var lastRecordAtMs = 0L
    @Volatile private var lastSample: PowerObserverLogic.Sample? = null
    @Volatile private var chargeCounterOk: Boolean? = null
    @Volatile private var usageAccessHeld = false
    @Volatile private var lastError: String? = null
    private val recordsWritten = AtomicInteger(0)
    private val ioErrors = AtomicInteger(0)

    // Poll-thread-only state.
    private val accumulator = PowerObserverLogic.Accumulator()
    private var prevSample: PowerObserverLogic.Sample? = null
    private var lastWriteMonoMs: Long? = null
    private var bootId: String = "unknown"
    private var nextSeq: Long = 1

    override fun start(context: Context) {
        appContext = context.applicationContext
        if (scheduler != null) return
        initIdentity(context.applicationContext)
        channel.reader = { since -> serveObservations(since) }
        val executor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "mokavpn-power-observer").apply { isDaemon = true }
        }
        scheduler = executor
        executor.scheduleWithFixedDelay(
            { tick() },
            0,
            PowerObserverLogic.SAMPLE_INTERVAL_SECONDS,
            TimeUnit.SECONDS,
        )
    }

    override fun stop() {
        scheduler?.shutdownNow()
        scheduler = null
        channel.reader = null
        appContext = null
    }

    override fun statusText(): String {
        val sb = StringBuilder()
        val last = lastSample
        if (last == null) {
            sb.append("no samples yet")
        } else {
            sb.append("screen ").append(if (last.screenOn) "on" else "off")
                .append(" · ").append(last.status)
                .append(" · level ").append(last.levelPct?.toString() ?: "?")
                .append("%")
        }
        sb.append(" · records: ").append(recordsWritten.get())
        if (lastRecordAtMs > 0) {
            sb.append(" · last ").append(formatTime(lastRecordAtMs))
        }
        sb.append(" · charge counter: ").append(
            when (chargeCounterOk) {
                true -> "ok"
                false -> "unsupported (level fallback)"
                null -> "unknown"
            },
        )
        sb.append(" · usage access: ")
            .append(if (usageAccessHeld) "held" else "not held")
        if (!usageAccessHeld) {
            sb.append(" (Settings > Special access > Usage access, " +
                "for foreground-package records)")
        }
        if (ioErrors.get() > 0) {
            sb.append(" · I/O errors: ").append(ioErrors.get())
        }
        lastError?.let { sb.append(" · last error: ").append(it) }
        return sb.toString()
    }

    // -- tick / sampling --

    private fun tick() {
        val context = appContext ?: return
        try {
            val sample = readSample(context)
            lastSample = sample
            chargeCounterOk =
                PowerObserverLogic.chargeCounterOk(sample.chargeUah)
            accumulator.add(sample)
            val event = PowerObserverLogic.transitionEvent(prevSample, sample)
            prevSample = sample
            if (event != null ||
                PowerObserverLogic.writeDue(lastWriteMonoMs, sample.monoMs)
            ) {
                // Foreground package is queried only at write time
                // (5-minute cadence), not on every tick.
                val toWrite = if (usageAccessHeld) {
                    sample.copy(fgPackage = foregroundPackage(context))
                } else {
                    sample
                }
                writeRecord(context, toWrite, event)
            }
        } catch (e: Exception) {
            // Never throw into the host; surface in the status line.
            ioErrors.incrementAndGet()
            lastError = "${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private fun readSample(context: Context): PowerObserverLogic.Sample {
        val battery = context.getSystemService(Context.BATTERY_SERVICE)
            as? BatteryManager
        val sticky = runCatching {
            context.registerReceiver(
                null, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            )
        }.getOrNull()
        val level = sticky?.let {
            val raw = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (raw >= 0 && scale > 0) raw * 100 / scale else null
        }
        val status = when (
            sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        ) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            BatteryManager.BATTERY_STATUS_FULL -> "full"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
            else -> "unknown"
        }
        val plugged = when (
            sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        ) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            0 -> "none"
            else -> "unknown"
        }
        val power = context.getSystemService(Context.POWER_SERVICE)
            as? PowerManager
        val audio = context.getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager
        usageAccessHeld = isUsageAccessHeld(context)
        return PowerObserverLogic.Sample(
            tsMs = System.currentTimeMillis(),
            monoMs = SystemClock.elapsedRealtime(),
            levelPct = level,
            chargeUah = battery?.let {
                PowerObserverLogic.saneProperty(
                    it.getIntProperty(
                        BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER,
                    ),
                )
            },
            currentUa = battery?.let {
                PowerObserverLogic.saneProperty(
                    it.getIntProperty(
                        BatteryManager.BATTERY_PROPERTY_CURRENT_NOW,
                    ),
                )
            },
            status = status,
            plugged = plugged,
            screenOn = power?.isInteractive ?: false,
            brightness = readSystemSetting(
                context, Settings.System.SCREEN_BRIGHTNESS,
            ),
            brightnessMode = readSystemSetting(
                context, Settings.System.SCREEN_BRIGHTNESS_MODE,
            ),
            audioActive = runCatching { audio?.isMusicActive ?: false }
                .getOrDefault(false),
            network = networkTransport(context),
            // Filled in at write time only (see tick()).
            fgPackage = null,
        )
    }

    private fun readSystemSetting(context: Context, key: String): Int? =
        try {
            Settings.System.getInt(context.contentResolver, key)
        } catch (_: Exception) {
            null
        }

    /** Transport of the underlying (non-VPN) network, if any. */
    private fun networkTransport(context: Context): String {
        val network = underlyingNetwork() ?: return "none"
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return "unknown"
        val caps = try {
            cm.getNetworkCapabilities(network)
        } catch (_: Exception) {
            null
        } ?: return "unknown"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ->
                "ethernet"
            else -> "unknown"
        }
    }

    // -- foreground package (optional, user-granted) --

    private fun isUsageAccessHeld(context: Context): Boolean = try {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE)
            as? AppOpsManager
        appOps?.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
        ) == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }

    /** Last ACTIVITY_RESUMED package in the recent window, if any. */
    private fun foregroundPackage(context: Context): String? = try {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE)
            as? UsageStatsManager
        val now = System.currentTimeMillis()
        val events = usm?.queryEvents(now - FG_WINDOW_MS, now)
        var fg: String? = null
        if (events != null) {
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                    fg = event.packageName
                }
            }
        }
        fg
    } catch (_: Exception) {
        null
    }

    // -- identity: boot_id + seq (dedupe/cursor keys) --

    /**
     * boot_id from Settings.Global.BOOT_COUNT when readable, else a
     * persisted random id regenerated when elapsed realtime goes
     * backwards (a reboot). seq resumes within the same boot so a
     * process restart never reuses a (boot_id, seq) pair.
     */
    private fun initIdentity(context: Context) {
        val prefs = context.getSharedPreferences(
            ExtensionSettings.PREFS_FILE, Context.MODE_PRIVATE,
        )
        val bootCount = try {
            Settings.Global.getInt(
                context.contentResolver, Settings.Global.BOOT_COUNT,
            )
        } catch (_: Exception) {
            -1
        }
        val mono = SystemClock.elapsedRealtime()
        val storedBoot = prefs.getString(PREF_BOOT_ID, null)
        val storedMono = prefs.getLong(PREF_LAST_MONO, -1L)
        bootId = when {
            bootCount >= 0 -> "boot-$bootCount"
            storedBoot != null && mono >= storedMono -> storedBoot
            else -> "boot-" + UUID.randomUUID().toString().take(8)
        }
        nextSeq = if (bootId == storedBoot) {
            prefs.getLong(PREF_NEXT_SEQ, 1L).coerceAtLeast(1L)
        } else {
            1L
        }
        prefs.edit()
            .putString(PREF_BOOT_ID, bootId)
            .putLong(PREF_LAST_MONO, mono)
            .putLong(PREF_NEXT_SEQ, nextSeq)
            .apply()
    }

    private fun persistSeq(context: Context, monoMs: Long) {
        context.getSharedPreferences(
            ExtensionSettings.PREFS_FILE, Context.MODE_PRIVATE,
        ).edit()
            .putLong(PREF_NEXT_SEQ, nextSeq)
            .putLong(PREF_LAST_MONO, monoMs)
            .apply()
    }

    // -- storage --

    private fun logDir(context: Context): File =
        File(context.filesDir, LOG_DIR_NAME)

    private fun writeRecord(
        context: Context,
        sample: PowerObserverLogic.Sample,
        event: String?,
    ) {
        val aggregates = accumulator.snapshot(sample.monoMs)
        val line = PowerObserverLogic.encodeRecord(
            sample, aggregates, bootId, nextSeq, event,
        )
        try {
            val dir = logDir(context)
            if (!dir.exists()) dir.mkdirs()
            val today = todayFileName()
            // Open-append-close per record; no fsync (a lost tail on
            // crash is visible as a timestamp gap, by design).
            File(dir, today).appendText(line + "\n", Charsets.UTF_8)
            nextSeq++
            persistSeq(context, sample.monoMs)
            recordsWritten.incrementAndGet()
            lastRecordAtMs = sample.tsMs
            lastWriteMonoMs = sample.monoMs
            accumulator.reset(sample)
            rotate(dir, today)
        } catch (e: Exception) {
            ioErrors.incrementAndGet()
            lastError = "${e.javaClass.simpleName}: ${e.message}"
            // Still reset the interval so aggregates do not grow
            // unboundedly across repeated failures; seq is NOT
            // advanced, so the next successful record reuses it
            // (the failed one never reached disk).
            lastWriteMonoMs = sample.monoMs
            accumulator.reset(sample)
        }
    }

    private fun rotate(dir: File, todayName: String) {
        try {
            val files = dir.listFiles()?.map {
                PowerObserverLogic.LogFile(it.name, it.length())
            } ?: return
            for (name in PowerObserverLogic.filesToDelete(files, todayName)) {
                runCatching { File(dir, name).delete() }
            }
        } catch (_: Exception) {
            // Rotation is best-effort; the cap is re-checked on the
            // next write.
        }
    }

    private fun todayFileName(): String {
        val cal = Calendar.getInstance()
        return PowerObserverLogic.dailyFileName(
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
        )
    }

    // -- retrieval (served via the 8091 control endpoint) --

    /**
     * GET /power-observations?since=<cursor>: meta line + record
     * lines after the cursor, capped by the pure logic. Read-only;
     * whole lines only (a torn last line fails recordKey and is
     * skipped by selection).
     */
    private fun serveObservations(since: String?): Pair<Int, String> {
        val context = appContext
            ?: return 500 to "error: power observer not running\n"
        return try {
            val dir = logDir(context)
            val daily = dir.listFiles()
                ?.filter { it.name.endsWith(".jsonl") }
                ?.sortedBy { it.name }
                ?: emptyList()
            val lines = mutableListOf<String>()
            for (file in daily) {
                runCatching {
                    file.bufferedReader(Charsets.UTF_8).useLines { seq ->
                        seq.filter { it.isNotBlank() }
                            .forEach { lines.add(it) }
                    }
                }
            }
            val selection = PowerObserverLogic.selectSince(lines, since)
            200 to PowerObserverLogic.encodeSelection(selection)
        } catch (e: Exception) {
            500 to "error: ${e.javaClass.simpleName}: ${e.message}\n"
        }
    }

    private fun formatTime(ms: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))

    companion object {
        private const val LOG_DIR_NAME = "power-observer"
        private const val FG_WINDOW_MS = 10 * 60 * 1000L
        private const val PREF_BOOT_ID = "power-observer-boot-id"
        private const val PREF_NEXT_SEQ = "power-observer-next-seq"
        private const val PREF_LAST_MONO = "power-observer-last-mono"
    }
}
