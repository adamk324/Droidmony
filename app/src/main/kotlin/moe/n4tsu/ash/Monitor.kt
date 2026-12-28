package moe.n4tsu.ash

import android.content.Context
import android.os.BatteryManager
import android.os.SystemClock
import droidmony.*
import droidmony.State
import java.io.File
import java.io.IOException

/**
 * Runs beside HarmonyOS in its process: follows the start, measures, tells the pages through run/state and the overlay.
 * Measuring 130 processes costs something itself, so it is done only while the overlay is on or a page has asked in the last seconds (run/watch).
 */
class Monitor(private val c: Context, private val id: String, private val frames: () -> Long, private val recovery: () -> Boolean, private val show: (droidmony.State) -> Unit) : Thread("monitor") {
    private val run = File(Store.folder(c, id), "run"); private val root = Store.root(c, id)
    @Volatile var overlay = false
    /** Set by the runtime's side: files are being prepared, HarmonyOS runs, it is switching off. */
    @Volatile var phase = Stage.PREPARE
        set(v) { if (v == Stage.PREPARE || v == Stage.RECOVERY) { since = SystemClock.elapsedRealtime(); took.clear(); done = false; asked = 0 }; field = v }
    private var since = SystemClock.elapsedRealtime(); private val took = java.util.concurrent.ConcurrentHashMap<Stage, Long>()
    @Volatile private var done = false; private var asked = 0L; @Volatile private var over = false

    private val known = HashMap<String, String>()
    private var ticks = emptyMap<Int, Long>(); private var ticksAt = 0L; private var memory = 0L; private var memoryAt = 0L; private var last = Meter.Sample(); private var drawn = 0L; private var drawnAt = 0L; private var rx = 0L; private var tx = 0L; private var netAt = 0L; private var said = ""; private var slept = false

    private val power = Meter.Power(); private var chip = 0f; private var chipAt = 0L
    /** The processor's heat sensors, ten at most: each look at one asks the hardware. */
    private val sensors by lazy { (File("/sys/class/thermal").listFiles() ?: emptyArray()).map { Meter.sensor(Store.read(File(it, "type")).trim()) to File(it, "temp") }.filter { it.first > 0 && Store.read(it.second).isNotEmpty() }.groupBy { it.first }.flatMap { (_, l) -> l.sortedBy { it.second.path }.let { x -> x.filterIndexed { i, _ -> i % ((x.size + 4) / 5) == 0 } } } }

    init { isDaemon = true; priority = MIN_PRIORITY }
    fun end() { over = true; interrupt(); try { join(300) } catch (e: InterruptedException) { }; File(run, "state").delete() }

    override fun run() {
        while (!over) try { round(); sleep(1000) } catch (e: InterruptedException) { } catch (e: Exception) { android.util.Log.w("msh", "monitor", e); try { sleep(2000) } catch (x: InterruptedException) { } }
    }

    private fun round() {
        val now = SystemClock.elapsedRealtime(); val seen = overlay || now0() - File(run, "watch").lastModified() < 5000
        val pids = ArrayList<Int>(); var stage = phase; val starting = stage == Stage.INIT && !done; val names = ArrayList<String>()
        if (seen || starting) { val there = (File("/proc").list() ?: emptyArray()).filter { it[0].isDigit() }; if (starting) known.clear() else known.keys.retainAll(there.toHashSet()) // while it starts, programs still change into others; afterwards each is looked at once
            for (p in there) { val w = known.getOrPut(p) { Store.read(File("/proc/$p/cmdline")).let { if (it.startsWith("msh\u0000")) it.split('\u0000').getOrNull(2)?.substringAfterLast('/') ?: "" else NONE } }; if (w == NONE) continue; pids += p.toInt(); if (starting && w.isNotEmpty()) names += w } }
        if (stage == Stage.INIT) { // phase INIT stands for "HarmonyOS has been started": how far it is, its programs tell
            stage = if (recovery()) Stage.RECOVERY else Stage.of(names, frames() > 0, done)
            if (!done && frames() > 0 && now - asked > 2500) { asked = now; Thread { if (Store.shell(c, id, "param get bootevent.boot.completed", 5).text.trim() == "true") done = true }.start() }
        }
        took.putIfAbsent(stage, now - since); if (!over) Running.tell(c, stage)
        if (seen) measure(now, pids)
        val sleeps = Main.asleep() != 0; if (sleeps && !slept) Main.now?.keep(true); slept = sleeps
        val s = droidmony.State(stage, since, took.toMap(), last, sleeps); val t = s.toString()
        if (!over && t != said) { said = t; try { Store.write(File(run, "state"), t) } catch (e: IOException) { } }
        if (overlay) show(s)
    }
    private fun now0() = System.currentTimeMillis()
    private companion object { const val NONE = "-" }

    private fun measure(now: Long, pids: List<Int>) {
        val f = frames(); val fps = if (drawnAt == 0L || f < drawn || now - drawnAt > 5000) 0f else (f - drawn) * 1000f / (now - drawnAt).coerceAtLeast(1); drawn = f; drawnAt = now
        val was = ticks; val wasAt = ticksAt; ticks = pids.associateWith { Meter.ticks(Store.read(File("/proc/$it/stat"))) } + (android.os.Process.myPid() to Meter.ticks(Store.read(File("/proc/self/stat")))); ticksAt = now
        val cpu = if (wasAt == 0L || now - wasAt > 5000) 0f else Meter.load(was, ticks, now - wasAt, Runtime.getRuntime().availableProcessors())
        if (now - memoryAt > 5000) { memoryAt = now; memory = pids.sumOf { Meter.own(Store.read(File("/proc/$it/status"))) } }
        val m = android.app.ActivityManager.MemoryInfo(); c.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(m)
        val b = c.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)); val ua = c.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW); val mv = b?.getIntExtra("voltage", 0) ?: 0
        val watts = power.watts(ua, mv, (b?.getIntExtra("plugged", 0) ?: 0) != 0); if (now - chipAt > 1900) { chipAt = now; chip = Meter.chip(sensors.map { (k, f) -> k to (Store.read(f).trim().toLongOrNull() ?: 0) }) }
        val me = android.os.Process.myUid(); val r = android.net.TrafficStats.getUidRxBytes(me); val t = android.net.TrafficStats.getUidTxBytes(me); val dt = (now - netAt).coerceAtLeast(1); val first = netAt == 0L || dt > 5000
        last = Meter.Sample(fps, cpu, memory, m.availMem, pids.size, (b?.getIntExtra("temperature", 0) ?: 0) / 10f, watts, if (first) 0 else (r - rx) * 1000 / dt, if (first) 0 else (t - tx) * 1000 / dt, chip); rx = r; tx = t; netAt = now
    }
}
