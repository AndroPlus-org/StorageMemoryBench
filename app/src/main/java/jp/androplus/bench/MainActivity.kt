package jp.androplus.bench

import android.app.Activity
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import android.text.SpannableString
import android.text.style.AbsoluteSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var card: LinearLayout
    private lateinit var buttons: List<Button>
    private lateinit var tiers: Array<String>
    private val dp get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        current = this
        tiers = resources.getStringArray(R.array.tiers)
        status = findViewById(R.id.status)
        card = findViewById(R.id.result_card)
        val storage = findViewById<Button>(R.id.btn_storage)
        val memory = findViewById<Button>(R.id.btn_memory)
        val all = findViewById<Button>(R.id.btn_all)
        val share = findViewById<Button>(R.id.btn_share)
        val save = findViewById<Button>(R.id.btn_save)
        storage.setOnClickListener { start(storage = true, memory = false) }
        memory.setOnClickListener { start(storage = false, memory = true) }
        all.setOnClickListener { start(storage = true, memory = true) }
        share.setOnClickListener { last?.let(::shareText) }
        save.setOnClickListener { saveImage() }
        buttons = listOf(storage, memory, all, share, save)
        last?.let(::render)
        setRunning(running)
    }

    override fun onStop() {
        // In the background Android moves the app to the little-core cpuset, so the numbers stop being comparable.
        if (running) leftDuringRun = true
        super.onStop()
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    private fun start(storage: Boolean, memory: Boolean) {
        if (running) return
        running = true
        leftDuringRun = false
        setRunning(true)
        val results = Results(deviceTitle(), deviceDetail())
        last = results
        render(results)
        thread(name = "bench") {
            val before = conditions()
            if (storage) runTest(results, ::storageTest)
            if (memory) runTest(results, ::memoryTest)
            if (leftDuringRun) results.errors += getString(R.string.left_app_warning)
            results.conditions = getString(R.string.conditions_fmt, before, conditions())
            running = false
            ui {
                render(results)
                status.setText(R.string.done)
                setRunning(false)
            }
        }
    }

    /** A failing test reports its error and lets the next one run. */
    private fun runTest(results: Results, test: () -> Section) {
        try {
            results.sections += test()
        } catch (e: Exception) {
            results.errors += getString(R.string.error_fmt, e.message)
        }
        ui { render(results) }
    }

    private fun setRunning(on: Boolean) {
        buttons.forEach { it.isEnabled = !on }
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---- Tests (worker thread) ----

    private fun storageTest(): Section {
        // Files left by a run that was killed would otherwise hold up to 4 GiB and shrink the free space below.
        filesDir.listFiles { f -> f.name.endsWith(".tmp") }?.forEach { it.delete() }
        val free = StatFs(filesDir.path).availableBytes // filesDir lives on /data, i.e. the internal UFS
        val size = minOf(STORAGE_FILE, (free - STORAGE_RESERVE) / SEQ_BLOCK * SEQ_BLOCK)
        if (size < STORAGE_MIN) throw IOException(getString(R.string.err_space, (STORAGE_MIN + STORAGE_RESERVE) shr 20))

        val seqRead = Metric(getString(R.string.seq_read), "MB/s", 1e6, SEQ_READ_TIERS)
        val seqWrite = Metric(getString(R.string.seq_write), "MB/s", 1e6, SEQ_WRITE_TIERS)
        // Samples are IOPS; shown as MB/s like the sequential rows, with IOPS as the extra line.
        val randRead = RAND_THREADS.associateWith {
            Metric(getString(R.string.rand_read_fmt, it), "MB/s", 1e6 / RAND_BLOCK, RAND_READ_TIERS.getValue(it), ::iopsText)
        }
        val randWrite = RAND_THREADS.associateWith {
            Metric(getString(R.string.rand_write_fmt, it), "MB/s", 1e6 / RAND_BLOCK, RAND_WRITE_TIERS.getValue(it), ::iopsText)
        }
        val seqFile = File(filesDir, "seq.tmp")
        val randFiles = (0 until RAND_THREADS.max()).map { File(filesDir, "rand$it.tmp") }
        try {
            repeat(RUNS) { run ->
                progress(seqWrite.label, run)
                seqWrite.samples += NativeBench.seqWrite(seqFile.path, size, SEQ_BLOCK)
                progress(seqRead.label, run)
                seqRead.samples += NativeBench.seqRead(seqFile.path, size, SEQ_BLOCK)
                seqFile.delete()
                // One file per thread, same total size as the sequential file.
                for (threads in RAND_THREADS) {
                    val files = randFiles.take(threads)
                    val each = size / threads / SEQ_BLOCK * SEQ_BLOCK
                    val paths = files.map { it.path }.toTypedArray()
                    progress(getString(R.string.preparing), run)
                    files.forEach { NativeBench.seqWrite(it.path, each, SEQ_BLOCK) }
                    val read = randRead.getValue(threads)
                    progress(read.label, run)
                    read.samples += NativeBench.randomIo(paths, each, RAND_BLOCK, false, RAND_MILLIS)
                    val write = randWrite.getValue(threads)
                    progress(write.label, run)
                    write.samples += NativeBench.randomIo(paths, each, RAND_BLOCK, true, RAND_MILLIS)
                    files.forEach { it.delete() }
                }
            }
        } finally {
            seqFile.delete()
            randFiles.forEach { it.delete() }
        }
        return Section(
            getString(R.string.btn_storage),
            getString(R.string.storage_note_fmt, size shr 20, RUNS),
            listOf(getString(R.string.col_read), getString(R.string.col_write)),
            RAND_THREADS.sortedDescending().map { t ->
                Row("RND4K\nQ1T$t", listOf(randRead.getValue(t), randWrite.getValue(t)))
            }.let { listOf(Row("SEQ1M\nQ1T1", listOf(seqRead, seqWrite))) + it },
        )
    }

    private fun memoryTest(): Section {
        val threads = Runtime.getRuntime().availableProcessors()
        val cpu = NativeBench.fastestCpu()
        val bandwidth = listOf(
            NativeBench.MEM_READ to Metric(getString(R.string.mem_read), "GB/s", 1e9, MEM_READ_TIERS),
            NativeBench.MEM_WRITE to Metric(getString(R.string.mem_write), "GB/s", 1e9, MEM_WRITE_TIERS),
            NativeBench.MEM_COPY to Metric(getString(R.string.mem_copy), "GB/s", 1e9, MEM_COPY_TIERS),
        )
        val lowerIsBetter = getString(R.string.lower_is_better)
        val latency = Metric(getString(R.string.mem_latency), "ns", 1.0, LATENCY_TIERS) { lowerIsBetter }
        // Latency first: after all-core load the vendor caps the prime core (5.0 → 1.5 GHz on REDMAGIC for
        // ~20 s, invisible to the thermal API), which doubles the result. The cap is recorded either way.
        var capKhz = Long.MAX_VALUE
        repeat(RUNS) { run ->
            progress(latency.label, run)
            latency.samples += NativeBench.memLatency(MEM_BYTES, LATENCY_LOADS, cpu)
            cpuFreqKhz(cpu, "scaling_max_freq")?.let { capKhz = minOf(capKhz, it) }
        }
        repeat(RUNS) { run ->
            for ((mode, metric) in bandwidth) {
                progress(metric.label, run)
                metric.samples += NativeBench.memBandwidth(mode, MEM_BYTES, threads)
            }
        }
        val maxKhz = cpuFreqKhz(cpu, "cpuinfo_max_freq")
        val capped = capKhz != Long.MAX_VALUE && maxKhz != null
        val cpuText = if (capped) {
            getString(R.string.cpu_cap_fmt, cpu, capKhz / 1e6, maxKhz / 1e6)
        } else {
            getString(R.string.cpu_fmt, cpu)
        }
        return Section(
            getString(R.string.btn_memory),
            getString(R.string.memory_note_fmt, MEM_BYTES shr 20, threads, cpuText, RUNS),
            null,
            bandwidth.map { it.second }.plus(latency).chunked(2).map { Row(null, it) },
            if (capped && capKhz < maxKhz!! * THROTTLED_RATIO) getString(R.string.throttled_warning) else null,
        )
    }

    private fun iopsText(iops: Double) = "${Metric.fmt(iops)} IOPS"

    private fun cpuFreqKhz(cpu: Int, name: String) =
        runCatching { File("/sys/devices/system/cpu/cpu$cpu/cpufreq/$name").readText().trim().toLong() }.getOrNull()

    private fun progress(label: String, run: Int) = ui {
        status.text = getString(R.string.progress_fmt, label, run + 1, RUNS)
    }

    // ---- Device info ----

    private fun deviceTitle() = "${Build.MANUFACTURER} ${Build.MODEL}"

    private fun deviceDetail(): String {
        val mem = ActivityManager.MemoryInfo().also { getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val fs = StatFs(filesDir.path)
        val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else null
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        val hardware = listOfNotNull(
            "Android ${Build.VERSION.RELEASE}",
            soc,
            getString(R.string.ram_fmt, mem.totalMem / GB),
            getString(R.string.storage_fmt, fs.totalBytes / GB, fs.availableBytes / GB),
        )
        val software = listOf(
            Build.DISPLAY,
            getString(R.string.app_fmt, version),
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date()),
        )
        return hardware.joinToString(" · ") + "\n" + software.joinToString(" · ")
    }

    private fun conditions(): String {
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temp = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val thermalIndex = getSystemService(PowerManager::class.java).currentThermalStatus
        val thermal = resources.getStringArray(R.array.thermal_status).getOrElse(thermalIndex) { "?" }
        return getString(R.string.condition_fmt, temp, thermal, getString(if (plugged) R.string.yes else R.string.no), level)
    }

    // ---- Result card ----

    private fun render(r: Results) {
        card.removeAllViews()
        card.visibility = View.VISIBLE
        card.addView(label(getString(R.string.app_name), 12f, SECONDARY))
        card.addView(label(r.device, 22f, PRIMARY, bold = true))
        card.addView(label(r.detail, 12f, SECONDARY), margins(top = 2))
        card.addView(legend(), margins(top = 12))
        r.errors.forEach { card.addView(label(it, 13f, ERROR, bold = true), margins(top = 12)) }
        for (s in r.sections) {
            card.addView(label(s.title, 17f, PRIMARY, bold = true), margins(top = 16))
            card.addView(label(s.note, 11f, SECONDARY))
            s.warning?.let { card.addView(label(it, 12f, ERROR, bold = true), margins(top = 4)) }
            s.columns?.let { cols ->
                card.addView(gridRow("", cols.map { label(it, 13f, PRIMARY, bold = true).apply { gravity = Gravity.CENTER } }), margins(top = 6))
            }
            s.rows.forEach { row ->
                card.addView(gridRow(row.label, row.cells.map { tile(it, showTitle = s.columns == null) }), margins(top = 6))
            }
        }
        if (r.conditions.isNotEmpty()) card.addView(label(r.conditions, 11f, SECONDARY), margins(top = 16))
    }

    /** Optional fixed-width row label, then equal-width cells stretched to the tallest one. */
    private fun gridRow(rowLabel: String?, cells: List<View>) = LinearLayout(this).apply {
        if (rowLabel != null) {
            val head = label(rowLabel, 12f, PRIMARY, bold = true).apply { gravity = Gravity.CENTER_VERTICAL }
            addView(head, LinearLayout.LayoutParams(px(ROW_LABEL_DP), MATCH_PARENT))
        }
        cells.forEachIndexed { i, cell ->
            addView(cell, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { if (i > 0) marginStart = px(6) })
        }
    }

    private fun tile(m: Metric, showTitle: Boolean) = LinearLayout(this).apply {
        val tier = m.tier()
        orientation = LinearLayout.VERTICAL
        setPadding(px(10), px(8), px(10), px(8))
        background = GradientDrawable().apply {
            cornerRadius = 8 * dp
            setColor(TILE)
        }
        if (showTitle) addView(label(m.label, 12f, PRIMARY, bold = true))
        val number = m.valueNumber()
        val value = SpannableString("$number ${m.unit}").apply {
            setSpan(AbsoluteSizeSpan(21, true), 0, number.length, 0)
            setSpan(StyleSpan(Typeface.BOLD), 0, number.length, 0)
            setSpan(AbsoluteSizeSpan(11, true), number.length, length, 0)
        }
        addView(TextView(context).apply {
            text = value
            setTextColor(PRIMARY)
            gravity = Gravity.END
        }, margins(top = 0))
        addView(ScoreBar(context, m.score(), TIER_COLORS[tier]), LinearLayout.LayoutParams(MATCH_PARENT, px(6)).apply {
            topMargin = px(4)
        })
        addView(label(tiers[tier], 11f, TIER_COLORS[tier], bold = true), margins(top = 4))
        m.extraText()?.let { addView(label(it, 10f, SECONDARY)) }
        addView(label(getString(R.string.range_fmt, m.rangeText()), 10f, SECONDARY))
    }

    private fun legend() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val items = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        tiers.forEachIndexed { i, name ->
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(TIER_COLORS[i])
                }
            }
            items.addView(dot, LinearLayout.LayoutParams(px(10), px(10)).apply { marginEnd = px(4) })
            items.addView(label(name, 11f, PRIMARY), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = px(8) })
        }
        addView(items)
        addView(label(getString(R.string.legend_note), 11f, SECONDARY), margins(top = 2))
    }

    private fun label(text: String, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = sp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun margins(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(top) }

    private fun px(dpValue: Int) = (dpValue * dp).toInt()

    // ---- Export ----

    private fun saveImage() {
        if (card.visibility != View.VISIBLE || card.height == 0) return
        val bitmap = Bitmap.createBitmap(card.width, card.height, Bitmap.Config.ARGB_8888)
        card.draw(Canvas(bitmap))
        val model = Build.MODEL.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val name = "bench_${model}_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.png"
        val folder = "${Environment.DIRECTORY_PICTURES}/$ALBUM"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, folder)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        val ok = uri != null && runCatching {
            contentResolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.getOrDefault(false)
        if (!ok && uri != null) contentResolver.delete(uri, null, null) // no empty half-written entry in the gallery
        bitmap.recycle()
        val message = if (ok) getString(R.string.saved_fmt, "$folder/$name") else getString(R.string.save_failed)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun shareText(r: Results) {
        val text = buildString {
            appendLine(r.device)
            appendLine(r.detail)
            r.errors.forEach { appendLine().appendLine(it) }
            for (s in r.sections) {
                appendLine().appendLine("[${s.title}] ${s.note}")
                s.warning?.let { appendLine(it) }
                for (m in s.metrics) {
                    appendLine(m.label)
                    append("  ${m.valueText()} (${m.rangeText()})")
                    m.extraText()?.let { append(" = $it") }
                    appendLine(" [${tiers[m.tier()]}]")
                }
            }
            if (r.conditions.isNotEmpty()) appendLine().append(r.conditions)
        }
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(send, getString(R.string.btn_share)))
    }

    /** A row of cells; [label] is the row heading (null for titled tiles). */
    private class Row(val label: String?, val cells: List<Metric>)

    /** [columns] are column headings for a labeled grid; null means each tile shows its own title. */
    private class Section(
        val title: String,
        val note: String,
        val columns: List<String>?,
        val rows: List<Row>,
        val warning: String? = null,
    ) {
        val metrics get() = rows.flatMap { it.cells }
    }

    private class Results(val device: String, val detail: String) {
        val sections = CopyOnWriteArrayList<Section>()

        @Volatile var conditions = ""

        val errors = CopyOnWriteArrayList<String>()
    }

    companion object {
        // Survive activity recreation while a run is in progress.
        private var current: MainActivity? = null
        private var last: Results? = null

        @Volatile private var running = false

        @Volatile private var leftDuringRun = false
        private val main = Handler(Looper.getMainLooper())

        private fun ui(block: MainActivity.() -> Unit) {
            main.post { current?.block() }
        }

        private const val ALBUM = "StorageMemoryBench"
        private const val RUNS = 3
        private const val GB = 1e9
        private const val SEQ_BLOCK = 1 shl 20
        private const val RAND_BLOCK = 4096
        private val RAND_THREADS = listOf(1, 8)
        private const val RAND_MILLIS = 5000
        private const val STORAGE_FILE = 4L shl 30
        private const val STORAGE_RESERVE = 1L shl 30
        private const val STORAGE_MIN = 256L shl 20
        private const val MEM_BYTES = 256L shl 20
        private const val LATENCY_LOADS = 10_000_000L

        // Tier boundaries (display units): entry | mid | high-end | flagship.
        // Rough guide values for this app's method; recalibrate with devices you have measured.
        private val SEQ_READ_TIERS = doubleArrayOf(0.0, 900.0, 1800.0, 3000.0, 4500.0)
        private val SEQ_WRITE_TIERS = doubleArrayOf(0.0, 500.0, 1000.0, 2000.0, 3500.0)
        // Random tiers are written in IOPS and converted to the MB/s the tiles show.
        private fun iops(vararg v: Double) = DoubleArray(v.size) { v[it] * RAND_BLOCK / 1e6 }
        private val RAND_READ_TIERS = mapOf(
            1 to iops(0.0, 5000.0, 9000.0, 14000.0, 22000.0),
            8 to iops(0.0, 30000.0, 70000.0, 120000.0, 200000.0),
        )
        private val RAND_WRITE_TIERS = mapOf(
            1 to iops(0.0, 8000.0, 18000.0, 30000.0, 50000.0),
            8 to iops(0.0, 30000.0, 70000.0, 120000.0, 200000.0),
        )
        private val MEM_READ_TIERS = doubleArrayOf(0.0, 20.0, 35.0, 55.0, 85.0)
        private val MEM_WRITE_TIERS = doubleArrayOf(0.0, 20.0, 35.0, 55.0, 85.0)
        private val MEM_COPY_TIERS = doubleArrayOf(0.0, 10.0, 18.0, 28.0, 45.0)
        private val LATENCY_TIERS = doubleArrayOf(300.0, 200.0, 150.0, 125.0, 90.0) // lower is better

        private val PRIMARY = Color.rgb(0x1B, 0x1F, 0x24)
        private val SECONDARY = Color.rgb(0x5F, 0x66, 0x70)
        private val ERROR = Color.rgb(0xC6, 0x28, 0x28)
        private val TILE = Color.rgb(0xF3, 0xF5, 0xF8)
        private const val ROW_LABEL_DP = 64

        // Below this share of its rated clock the prime core counts as throttled (REDMAGIC idles at ~71 %).
        private const val THROTTLED_RATIO = 0.6
        private val TIER_COLORS = intArrayOf(
            Color.rgb(0xD6, 0x45, 0x45), // entry
            Color.rgb(0xE8, 0x9B, 0x2E), // mid
            Color.rgb(0x3B, 0xA5, 0x5C), // high-end
            Color.rgb(0x2F, 0x6F, 0xDE), // flagship
        )
    }
}
