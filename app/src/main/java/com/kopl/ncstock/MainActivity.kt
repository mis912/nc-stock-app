package com.kopl.ncstock

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Vibrator
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/* ---------------- DATA ---------------- */
class Roll(
    var roll: String,
    var gauge: String,
    var width: String,
    var len: Double,
    var gw: Double,
    var nw: Double,
    var status: String,
    var inAt: Long,
    var outAt: Long
) {
    fun json(): JSONObject = JSONObject()
        .put("roll", roll)
        .put("gauge", gauge)
        .put("width", width)
        .put("len", len)
        .put("gw", gw)
        .put("nw", nw)
        .put("status", status)
        .put("inAt", inAt)
        .put("outAt", outAt)

    fun dup() = Roll(roll, gauge, width, len, gw, nw, status, inAt, outAt)

    companion object {
        fun from(o: JSONObject) = Roll(
            o.getString("roll"),
            o.getString("gauge"),
            o.getString("width"),
            o.optDouble("len", 0.0),
            o.optDouble("gw", 0.0),
            o.optDouble("nw", 0.0),
            o.optString("status", "IN"),
            o.optLong("inAt", 0L),
            o.optLong("outAt", 0L)
        )
    }
}

class Entry(
    val t: Long,
    val type: String,
    var roll: String,
    val gauge: String,
    val width: String,
    val nw: Double,
    val prev: Roll?
) {
    fun json(): JSONObject {
        val o = JSONObject()
            .put("t", t)
            .put("type", type)
            .put("roll", roll)
            .put("gauge", gauge)
            .put("width", width)
            .put("nw", nw)
        if (prev != null) o.put("prev", prev.json())
        return o
    }

    companion object {
        fun from(o: JSONObject): Entry {
            val p = o.optJSONObject("prev")
            return Entry(
                o.optLong("t", 0L),
                o.optString("type", "IN"),
                o.optString("roll", ""),
                o.optString("gauge", ""),
                o.optString("width", ""),
                o.optDouble("nw", 0.0),
                if (p != null) Roll.from(p) else null
            )
        }
    }
}

object Store {
    private lateinit var sp: SharedPreferences
    var rolls = LinkedHashMap<String, Roll>()
    var logs = ArrayList<Entry>()

    fun load(c: Context) {
        sp = c.getSharedPreferences("nc", Context.MODE_PRIVATE)
        try {
            parse(sp.getString("db", "{}") ?: "{}")
        } catch (_: Exception) {
        }
    }

    fun parse(s: String) {
        val o = JSONObject(s)
        val r = LinkedHashMap<String, Roll>()
        val ro = o.optJSONObject("rolls")
        if (ro != null) {
            val it = ro.keys()
            while (it.hasNext()) {
                val k = it.next()
                r[k] = Roll.from(ro.getJSONObject(k))
            }
        }
        val l = ArrayList<Entry>()
        val la = o.optJSONArray("logs")
        if (la != null) {
            for (i in 0 until la.length()) {
                l.add(Entry.from(la.getJSONObject(i)))
            }
        }
        rolls = r
        logs = l
    }

    fun dump(): String {
        val r = JSONObject()
        for ((k, v) in rolls) r.put(k, v.json())
        val l = JSONArray()
        for (e in logs) l.put(e.json())
        return JSONObject().put("rolls", r).put("logs", l).toString()
    }

    fun save() {
        sp.edit().putString("db", dump()).apply()
    }

    fun commit(type: String, key: String, d: Roll?): String {
        val ex = rolls[key]
        val now = System.currentTimeMillis()
        if (type == "IN") {
            if (ex != null && ex.status == "IN") return "dup"
            val src = d ?: return "none"
            val r = Roll(key, src.gauge, src.width, src.len, src.gw, src.nw, "IN", now, 0L)
            rolls[key] = r
            logs.add(0, Entry(now, "IN", key, r.gauge, r.width, r.nw, ex?.dup()))
        } else {
            if (ex == null) return "none"
            if (ex.status == "OUT") return "dup"
            val prev = ex.dup()
            ex.status = "OUT"
            ex.outAt = now
            logs.add(0, Entry(now, "OUT", key, ex.gauge, ex.width, ex.nw, prev))
        }
        save()
        return "ok"
    }

    fun updateRoll(key: String, updated: Roll) {
        val old = rolls[key] ?: return
        updated.roll = key
        updated.inAt = old.inAt
        updated.outAt = old.outAt
        updated.status = old.status
        rolls[key] = updated
        save()
    }

    fun deleteRoll(key: String) {
        rolls.remove(key)
        save()
    }

    fun undo() {
        if (logs.isEmpty()) return
        val l = logs[0]
        val p = l.prev
        if (p != null) rolls[l.roll] = p else rolls.remove(l.roll)
        logs.removeAt(0)
        save()
    }
}

/* ---------------- PARSING ---------------- */
class L(val text: String, val box: Rect)

val F = listOf("roll", "gauge", "width", "len", "gw", "nw")
val LBL = mapOf(
    "roll" to "Roll",
    "gauge" to "Gauge",
    "width" to "Width",
    "len" to "Mtr",
    "gw" to "Gross",
    "nw" to "Net"
)
val IC = RegexOption.IGNORE_CASE
val LB = mapOf(
    "roll" to Regex("ROLL\\s*/?\\s*(REEL)?\\s*(NO\\.?|NUMBER|#)?|REEL\\s*(NO\\.)?", IC),
    "gauge" to Regex("THICK(NESS)?\\s*/?\\s*(GAUGE)?|GAUGE", IC),
    "width" to Regex("WIDTH", IC),
    "len" to Regex("LENGTH(\\s*/?\\s*MTRS?\\.?)?|\\bLEN\\b", IC),
    "gw" to Regex("GROSS\\s*(WT\\.?|WEIGHT)?(\\s*\\(?KGS?\\)?)?", IC),
    "nw" to Regex("\\bNET\\s*(WT\\.?|WEIGHT)?(\\s*\\(?KGS?\\)?)?", IC)
)
val NUMV = Regex("\\d+([.,]\\d+)?")
val VL = mapOf(
    "roll" to Regex("(?=[A-Z0-9\\-/]*\\d)[A-Z0-9][A-Z0-9\\-/]{2,}", IC),
    "gauge" to Regex("\\d+\\s*/?\\s*[A-Z]{3,6}|\\d+", IC),
    "width" to Regex("\\d+(\\s*/\\s*[\\d.]+\\s*[\"”'″]*)?"),
    "len" to NUMV,
    "gw" to NUMV,
    "nw" to NUMV
)

fun parse(ls: List<L>): Map<String, String> {
    val f = HashMap<String, String>()
    for (k in F) {
        for (l in ls) {
            val m = LB[k]!!.find(l.text) ?: continue
            val b = l.box
            val after = l.text.substring(m.range.last + 1).trimStart(' ', ':', '.', '-', '=', '|', '_')
            var v: String? = VL[k]!!.find(after)?.value
            if (v == null) {
                val right = ls.filter {
                    it !== l &&
                        it.box.centerY() >= b.top &&
                        it.box.centerY() <= b.bottom &&
                        it.box.left >= b.right - b.width() / 4
                }.minByOrNull { it.box.left }
                if (right != null) v = VL[k]!!.find(right.text)?.value
            }
            if (v == null) {
                val below = ls.filter {
                    it !== l &&
                        it.box.top >= b.bottom - b.height() / 2 &&
                        it.box.top < b.bottom + b.height() * 2 &&
                        kotlin.math.abs(it.box.left - b.left) < b.width()
                }.minByOrNull { it.box.top }
                if (below != null) v = VL[k]!!.find(below.text)?.value
            }
            if (v != null) {
                f[k] = v
                break
            }
        }
    }
    return norm(f)
}

fun norm(f: Map<String, String>): Map<String, String> {
    val o = HashMap<String, String>()
    o["roll"] = (f["roll"] ?: "").uppercase().replace(Regex("[^A-Z0-9\\-/]"), "")
    o["gauge"] = (f["gauge"] ?: "").replace(Regex("\\s+"), "").uppercase()
        .replace(Regex("^(\\d+)/?([A-Z]+)$"), "$1/$2")
    o["width"] = (f["width"] ?: "").replace(Regex("\\s+"), "")
    for (k in listOf("len", "gw", "nw")) {
        val n = (f[k] ?: "").replace(',', '.').toDoubleOrNull() ?: 0.0
        o[k] = if (n > 0) n.toString().removeSuffix(".0") else ""
    }
    return o
}

fun valid(d: Map<String, String>): Boolean {
    val nw = d["nw"]?.toDoubleOrNull() ?: 0.0
    val gw = d["gw"]?.toDoubleOrNull() ?: 0.0
    val r = d["roll"] ?: ""
    return r.length >= 3 &&
        r.any { it.isDigit() } &&
        !d["gauge"].isNullOrEmpty() &&
        !d["width"].isNullOrEmpty() &&
        nw > 0 &&
        nw < 5000 &&
        (gw == 0.0 || gw >= nw)
}

fun toRoll(d: Map<String, String>) = Roll(
    d["roll"]!!,
    d["gauge"]!!,
    d["width"]!!,
    d["len"]?.toDoubleOrNull() ?: 0.0,
    d["gw"]?.toDoubleOrNull() ?: 0.0,
    d["nw"]?.toDoubleOrNull() ?: 0.0,
    "IN",
    0L,
    0L
)

fun lev(a: String, b: String): Int {
    if (kotlin.math.abs(a.length - b.length) > 1) return 2
    val p = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        var prev = p[0]
        p[0] = i
        for (j in 1..b.length) {
            val t = p[j]
            p[j] = minOf(p[j] + 1, p[j - 1] + 1, prev + (if (a[i - 1] == b[j - 1]) 0 else 1))
            prev = t
        }
    }
    return p[b.length]
}

/* ---------------- OVERLAY ---------------- */
class Overlay(c: Context) : View(c) {
    var boxes: List<Pair<RectF, Boolean>> = emptyList()
    var outer: RectF? = null
    private val p = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        isAntiAlias = true
    }

    override fun onDraw(cv: Canvas) {
        for ((r, ok) in boxes) {
            p.pathEffect = null
            p.color = if (ok) 0xFF22C55E.toInt() else 0xFFF59E0B.toInt()
            cv.drawRoundRect(r, 8f, 8f, p)
        }
        val o = outer
        if (o != null) {
            p.color = 0xFF38BDF8.toInt()
            p.pathEffect = DashPathEffect(floatArrayOf(24f, 14f), 0f)
            cv.drawRoundRect(o, 16f, 16f, p)
        }
    }
}

/* ---------------- ACTIVITY ---------------- */
class MainActivity : AppCompatActivity() {
    private val BLUE = 0xFF0B3A6B.toInt()
    private val GREEN = 0xFF15803D.toInt()
    private val ORANGE = 0xFFC2410C.toInt()
    private val RED = 0xFFB91C1C.toInt()
    private val GREY = 0xFF475569.toInt()
    private val SLATE = 0xFF334155.toInt()
    private val AMBER = 0xFFB45309.toInt()

    private lateinit var pv: PreviewView
    private lateinit var ov: Overlay
    private lateinit var statusTv: TextView
    private lateinit var chipsTv: TextView
    private lateinit var hdr: TextView
    private lateinit var scanV: FrameLayout
    private lateinit var stockV: ScrollView
    private lateinit var histV: ScrollView
    private lateinit var stockList: LinearLayout
    private lateinit var histList: LinearLayout
    private lateinit var mInB: TextView
    private lateinit var mOutB: TextView
    private lateinit var navs: List<TextView>

    private var cam: Camera? = null
    private var torchOn = false
    private var mode = "IN"

    @Volatile
    private var tab = 0

    @Volatile
    private var busy = false

    private var holdUntil = 0L
    private var empty = 0
    private var stockFilter = "IN"
    private var query = ""
    private var pending = ""

    private val hist = ArrayList>()
    private val ovHist = ArrayList<String>()
    private val cool = HashMap<String, Long>()
    private val exec = Executors.newSingleThreadExecutor()
    private val recog = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val barc = BarcodeScanning.getClient()
    private var tg: ToneGenerator? = null
    private val df = SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault())

    private val perm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else status("Camera permission do (Settings > Apps > NC Stock)", RED)
    }

    private val saver = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { u ->
        if (u != null) {
            try {
                contentResolver.openOutputStream(u)?.use { it.write(pending.toByteArray()) }
                toast("File save ho gayi")
            } catch (_: Exception) {
                toast("File save nahi ho payi")
            }
        }
    }

    private val opener = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) {
            try {
                val s = contentResolver.openInputStream(u)!!.bufferedReader().readText()
                confirm("Abhi ka sab data replace ho jayega. Pakka?") {
                    try {
                        Store.parse(s)
                        Store.save()
                        refresh()
                        toast("Restore ho gaya")
                    } catch (_: Exception) {
                        toast("Backup file galat hai")
                    }
                }
            } catch (_: Exception) {
                toast("File padh nahi paya")
            }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
    private fun rounded(c: Int, r: Int = 12) = GradientDrawable().apply {
        setColor(c)
        cornerRadius = dp(r).toFloat()
    }

    private fun fd(t: Long) = if (t == 0L) "-" else df.format(Date(t))
    private fun numStr(d: Double) = if (d == 0.0) "" else d.toString().removeSuffix(".0")
    private fun tv(t: String, size: Float = 14f, bold: Boolean = false, color: Int = 0xFF0F172A.toInt()) =
        TextView(this).apply {
            text = t
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
        }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = rounded(Color.WHITE, 14)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
    }

    private fun btn(t: String, c: Int, click: () -> Unit) = TextView(this).apply {
        text = t
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = 14f
        setTypeface(null, Typeface.BOLD)
        setPadding(dp(8), dp(12), dp(8), dp(12))
        background = rounded(c, 10)
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
    }

    private fun confirm(msg: String, ok: () -> Unit) {
        AlertDialog.Builder(this)
            .setMessage(msg)
            .setPositiveButton("Haan") { _, _ -> ok() }
            .setNegativeButton("Nahi", null)
            .show()
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Store.load(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = BLUE
        try {
            tg = ToneGenerator(AudioManager.STREAM_MUSIC, 90)
        } catch (_: Exception) {
        }
        buildUi()
        setMode("IN")
        stats()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            perm.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            tg?.release()
        } catch (_: Exception) {
        }
        exec.shutdown()
    }

    /* ---------- UI ---------- */
    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFF1F5F9.toInt())
        }
        hdr = tv("", 16f, true, Color.WHITE).apply {
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundColor(BLUE)
        }
        root.addView(hdr, LinearLayout.LayoutParams(-1, -2))
        val content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))

        // scan
        scanV = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        pv = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        ov = Overlay(this)
        scanV.addView(pv, FrameLayout.LayoutParams(-1, -1))
        scanV.addView(ov, FrameLayout.LayoutParams(-1, -1))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), 0)
        }
        mInB = btn("⬇ IN", GREY) { setMode("IN") }
        mOutB = btn("⬆ OUT", GREY) { setMode("OUT") }
        top.addView(mInB)
        top.addView(mOutB)
        scanV.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val bot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC000000.toInt())
            setPadding(dp(10), dp(10), dp(10), dp(8))
        }
        statusTv = tv("Camera start ho raha hai...", 15f, true, Color.WHITE).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = rounded(SLATE)
        }
        chipsTv = tv("", 12f, false, Color.WHITE).apply { setPadding(dp(4), dp(8), dp(4), dp(8)) }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(btn("↩ Undo", 0x44FFFFFF) { undo() })
        row.addView(btn("🔦 Torch", 0x44FFFFFF) { torch() })
        row.addView(btn("✏ Manual", 0x44FFFFFF) { manual() })
        bot.addView(statusTv, LinearLayout.LayoutParams(-1, -2))
        bot.addView(chipsTv, LinearLayout.LayoutParams(-1, -2))
        bot.addView(row, LinearLayout.LayoutParams(-1, -2))
        scanV.addView(bot, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        content.addView(scanV, FrameLayout.LayoutParams(-1, -1))

        // stock
        val sRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val search = EditText(this).apply {
            hint = "Search roll / gauge / width"
            background = rounded(Color.WHITE, 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isSingleLine = true
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    query = s.toString().trim().uppercase()
                    renderStock()
                }

                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        val frow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        frow.addView(btn("Stock (IN)", GREEN) { stockFilter = "IN"; renderStock() })
        frow.addView(btn("Nikle (OUT)", ORANGE) { stockFilter = "OUT"; renderStock() })
        frow.addView(btn("Sab", GREY) { stockFilter = ""; renderStock() })
        stockList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sRoot.addView(search, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        sRoot.addView(frow)
        sRoot.addView(stockList)
        stockV = ScrollView(this).apply { addView(sRoot) }
        content.addView(stockV, FrameLayout.LayoutParams(-1, -1))

        // history
        val hRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val h1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        h1.addView(btn("Stock CSV", GREY) { exportStock() })
        h1.addView(btn("History CSV", GREY) { exportHist() })
        val h2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        h2.addView(btn("💾 Backup", BLUE) {
            pending = Store.dump()
            saver.launch("nc_backup_" + SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()) + ".json")
        })
        h2.addView(btn("♻ Restore", BLUE) { opener.launch(arrayOf("*/*")) })
        val h3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        h3.addView(btn("Sab Data Delete", RED) {
            confirm("SAB data (stock + history) delete ho jayega. Pakka?") {
                Store.rolls.clear()
                Store.logs.clear()
                Store.save()
                refresh()
                toast("Sab delete ho gaya")
            }
        })
        histList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hRoot.addView(h1)
        hRoot.addView(h2)
        hRoot.addView(h3)
        hRoot.addView(histList)
        histV = ScrollView(this).apply { addView(hRoot) }
        content.addView(histV, FrameLayout.LayoutParams(-1, -1))

        // nav
        val nav = LinearLayout(this).apply { setBackgroundColor(Color.WHITE) }
        navs = listOf("📷 Scan", "📦 Stock", "🕘 History").mapIndexed { i, t ->
            TextView(this).apply {
                text = t
                gravity = Gravity.CENTER
                textSize = 14f
                setPadding(0, dp(14), 0, dp(14))
                setOnClickListener { showTab(i) }
            }
        }
        navs.forEach { nav.addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
        root.addView(nav, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
        showTab(0)
    }

    private fun showTab(i: Int) {
        tab = i
        scanV.visibility = if (i == 0) View.VISIBLE else View.GONE
        stockV.visibility = if (i == 1) View.VISIBLE else View.GONE
        histV.visibility = if (i == 2) View.VISIBLE else View.GONE
        navs.forEachIndexed { n, t ->
            t.setTextColor(if (n == i) BLUE else GREY)
            t.setTypeface(null, if (n == i) Typeface.BOLD else Typeface.NORMAL)
        }
        refresh()
    }

    private fun refresh() {
        stats()
        if (tab == 1) renderStock()
        if (tab == 2) renderHist()
    }

    private fun stats() {
        val a = Store.rolls.values.filter { it.status == "IN" }
        val kg = a.sumOf { it.nw }
        hdr.text = "NOVACOAT Stock   •   ${a.size} rolls · ${kg.toInt()} kg"
    }

    private fun setMode(m: String) {
        mode = m
        hist.clear()
        ovHist.clear()
        cool.clear()
        mInB.background = rounded(if (m == "IN") GREEN else 0x99000000.toInt(), 10)
        mOutB.background = rounded(if (m == "OUT") ORANGE else 0x99000000.toInt(), 10)
        status(if (m == "IN") "IN mode: sticker saamne rakho" else "OUT mode: roll ka sticker saamne rakho")
    }

    private fun status(m: String, c: Int = SLATE, hold: Long = 0) {
        val now = System.currentTimeMillis()
        if (hold == 0L && now < holdUntil) return
        if (hold > 0) holdUntil = now + hold
        statusTv.text = m
        statusTv.background = rounded(c)
    }

    private fun feedback(ok: Boolean) {
        try {
            tg?.startTone(if (ok) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_NACK, if (ok) 150 else 300)
        } catch (_: Exception) {
        }
        try {
            @Suppress("DEPRECATION")
            (getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)?.vibrate(if (ok) 50L else 200L)
        } catch (_: Exception) {
        }
    }

    /* ---------- CAMERA ---------- */
    private fun startCamera() {
        val fut = ProcessCameraProvider.getInstance(this)
        fut.addListener({
            try {
                val prov = fut.get()
                @Suppress("DEPRECATION")
                val pre = Preview.Builder()
                    .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                    .build()
                    .also { it.setSurfaceProvider(pv.surfaceProvider) }
                @Suppress("DEPRECATION")
                val an = ImageAnalysis.Builder()
                    .setTargetResolution(Size(960, 1280))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                an.setAnalyzer(exec) { px -> analyze(px) }
                prov.unbindAll()
                cam = prov.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pre, an)
                status("Tayyar hai ✔ sticker dikhao")
            } catch (_: Exception) {
                status("Camera start nahi ho paya", RED)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun torch() {
        val c = cam
        if (c == null || !c.cameraInfo.hasFlashUnit()) {
            toast("Torch available nahi hai")
            return
        }
        torchOn = !torchOn
        c.cameraControl.enableTorch(torchOn)
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(px: ImageProxy) {
        val media = px.image
        if (media == null || busy || tab != 0) {
            px.close()
            return
        }
        busy = true
        val rot = px.imageInfo.rotationDegrees
        val iw = if (rot % 180 == 0) px.width else px.height
        val ih = if (rot % 180 == 0) px.height else px.width
        val img = InputImage.fromMediaImage(media, rot)
        barc.process(img).addOnCompleteListener { bt ->
            val bc: String = if (bt.isSuccessful) (bt.result?.firstOrNull()?.rawValue ?: "") else ""
            recog.process(img).addOnCompleteListener { rt ->
                try {
                    if (rt.isSuccessful) onFrame(rt.result, bc, iw, ih)
                } catch (_: Exception) {
                }
                busy = false
                px.close()
            }
        }
    }

    private fun onFrame(t: Text, bcRaw: String, iw: Int, ih: Int) {
        val ls = ArrayList<L>()
        for (b in t.textBlocks) {
            for (l in b.lines) {
                val bb = l.boundingBox ?: continue
                ls.add(L(l.text, bb))
            }
        }
        val f = parse(ls).toMutableMap()
        val bc = bcRaw.uppercase().replace(Regex("[^A-Z0-9\\-/]"), "")
        if (bc.isNotEmpty() && f["roll"].isNullOrEmpty()) f["roll"] = bc
        draw(ls, f, iw, ih)
        chipsTv.text = F.chunked(3).joinToString("\n") { r ->
            r.joinToString("    ") { k -> "${LBL[k]}: ${if (f[k].isNullOrEmpty()) "—" else f[k]}" }
        }
        if (F.none { !f[it].isNullOrEmpty() }) {
            empty++
            if (empty > 3) {
                hist.clear()
                ovHist.clear()
                status("Sticker camera ke saamne rakho")
            }
            return
        }
        empty = 0
        if (mode == "IN") handleIn(f) else handleOut(f, t.text, bc)
    }

    private fun draw(ls: List<L>, f: Map<String, String>, iw: Int, ih: Int) {
        val vw = pv.width.toFloat()
        val vh = pv.height.toFloat()
        if (vw == 0f || iw == 0 || ih == 0) return
        val sc = maxOf(vw / iw, vh / ih)
        val ox = (vw - iw * sc) / 2
        val oy = (vh - ih * sc) / 2
        val boxes = ArrayList<Pair<RectF, Boolean>>()
        var u: RectF? = null
        for (l in ls) {
            val k = F.firstOrNull { LB[it]!!.containsMatchIn(l.text) } ?: continue
            val r = RectF(
                l.box.left * sc + ox,
                l.box.top * sc + oy,
                l.box.right * sc + ox,
                l.box.bottom * sc + oy
            )
            boxes.add(Pair(r, !f[k].isNullOrEmpty()))
            if (u == null) u = RectF(r) else u.union(r)
        }
        u?.inset(-dp(10).toFloat(), -dp(10).toFloat())
        ov.boxes = boxes
        ov.outer = u
        ov.invalidate()
    }

    private fun consensus(): Map<String, String> {
        val o = HashMap<String, String>()
        for (k in F) {
            val c = hist.map { it[k] ?: "" }
                .filter { it.isNotEmpty() }
                .groupingBy { it }
                .eachCount()
                .maxByOrNull { it.value }
            o[k] = if (c != null && c.value >= 2) c.key else ""
        }
        return o
    }

    private fun handleIn(f: Map<String, String>) {
        val pr = hist.lastOrNull()?.get("roll") ?: ""
        val r = f["roll"] ?: ""
        if (r.isNotEmpty() && pr.isNotEmpty() && lev(r, pr) > 1) hist.clear()
        hist.add(f)
        if (hist.size > 6) hist.removeAt(0)
        val c = consensus()
        if (!valid(c)) {
            status("Padh raha hoon... (${F.count { !c[it].isNullOrEmpty() }}/6 pakke)")
            return
        }
        doScan("IN", c["roll"]!!, toRoll(c))
    }

    private fun handleOut(f: Map<String, String>, text: String, bc: String) {
        val ins = Store.rolls.values.filter { it.status == "IN" }
        val flat = text.uppercase().replace(Regex("[^A-Z0-9]"), "")
        val r = f["roll"] ?: ""
        var m: String? = null
        if (bc.isNotEmpty() && Store.rolls.containsKey(bc)) m = bc
        if (m == null) {
            val hit = ins.filter {
                val q = it.roll.replace(Regex("[^A-Z0-9]"), "")
                q.length >= 4 && flat.contains(q)
            }
            if (hit.size == 1) m = hit[0].roll
        }
        if (m == null && r.isNotEmpty()) {
            if (Store.rolls.containsKey(r)) m = r
            else {
                val cd = ins.filter { it.roll.length >= 5 && lev(it.roll, r) <= 1 }
                if (cd.size == 1) m = cd[0].roll
            }
        }
        if (m == null) {
            status(if (r.isNotEmpty()) "$r stock mein nahi mila" else "Roll no dhoondh raha hoon...")
            return
        }
        if (bc.isNotEmpty() && m == bc) {
            doScan("OUT", m, null)
            return
        }
        ovHist.add(m)
        if (ovHist.size > 3) ovHist.removeAt(0)
        if (ovHist.count { it == m } >= 2) doScan("OUT", m, null)
        else status("Roll mila: $m ... confirm ho raha hai")
    }

    private fun doScan(type: String, key: String, d: Roll?) {
        val ck = type + key
        val now = System.currentTimeMillis()
        val last = cool[ck]
        if (last != null && now - last < 6000) return
        cool[ck] = now
        val res = Store.commit(type, key, d)
        when (res) {
            "ok" -> {
                feedback(true)
                status("✔ $key – $type SAVED", GREEN, 2500)
                hist.clear()
                ovHist.clear()
                stats()
            }

            "dup" -> {
                feedback(false)
                status(if (type == "IN") "$key pehle se stock mein hai" else "$key pehle hi OUT ho chuka hai", AMBER, 2500)
            }

            else -> {
                feedback(false)
                status("$key kabhi IN nahi hua", RED, 2500)
            }
        }
    }

    private fun undo() {
        if (Store.logs.isEmpty()) {
            toast("Undo ke liye kuch nahi")
            return
        }
        val l = Store.logs[0]
        confirm("Undo: ${l.type} – ${l.roll} ?") {
            Store.undo()
            cool.clear()
            refresh()
            toast("Undo ho gaya")
        }
    }

    /* ---------- FORMS ---------- */
    private fun form(title: String, init: Roll?, full: Boolean, ok: (Map<String, String>) -> Boolean) {
        val ly = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val e = LinkedHashMap<String, EditText>()
        fun add(k: String, h: String, num: Boolean, v: String) {
            val x = EditText(this@MainActivity)
            x.hint = h
            x.setText(v)
            x.inputType = if (num) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            e[k] = x
            ly.addView(x)
        }
        add("roll", "ROLL NO", false, init?.roll ?: "")
        if (full) {
            add("gauge", "GAUGE (20/MATT)", false, init?.gauge ?: "")
            add("width", "WIDTH (330/13\")", false, init?.width ?: "")
            add("len", "LENGTH (MTR)", true, numStr(init?.len ?: 0.0))
            add("gw", "GROSS KG", true, numStr(init?.gw ?: 0.0))
            add("nw", "NET KG", true, numStr(init?.nw ?: 0.0))
        }
        val d = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(ly) })
            .setPositiveButton("SAVE", null)
            .setNegativeButton("Cancel", null)
            .create()
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (ok(e.mapValues { it.value.text.toString().trim() })) d.dismiss()
        }
    }

    private fun manual() {
        val out = mode == "OUT"
        form("Manual $mode", null, !out) { m ->
            val d = norm(m)
            val r = d["roll"]!!
            if (out) {
                if (r.isEmpty()) {
                    toast("Roll no daalo")
                    return@form false
                }
                report(Store.commit("OUT", r, null), r, "OUT")
            } else {
                if (!valid(d)) {
                    toast("Roll, Gauge, Width, Net sahi bharo (Gross >= Net)")
                    return@form false
                }
                report(Store.commit("IN", r, toRoll(d)), r, "IN")
            }
        }
    }

    private fun report(res: String, roll: String, type: String): Boolean {
        when (res) {
            "ok" -> {
                toast("$roll – $type ho gaya ✔")
                refresh()
            }

            "dup" -> toast(if (type == "IN") "Ye roll pehle se stock mein hai" else "Ye roll pehle hi OUT hai")
            else -> toast("Ye roll kabhi IN nahi hua")
        }
        return res == "ok"
    }

    /* ---------- STOCK / HISTORY ---------- */
    private fun rollDialog(key: String) {
        val r = Store.rolls[key] ?: return
        val info = buildString {
            append("Status: ${r.status}\n")
            append("Gauge: ${r.gauge} | Width: ${r.width}\n")
            append("Length: ${numStr(r.len)} m | Gross: ${numStr(r.gw)} kg | Net: ${numStr(r.nw)} kg\n")
            append("IN: ${fd(r.inAt)}\n")
            append("OUT: ${fd(r.outAt)}")
        }
        val b = AlertDialog.Builder(this)
            .setTitle("Roll: ${r.roll}")
            .setMessage(info)
            .setPositiveButton("Edit") { _, _ ->
                form("Edit Roll", r.dup(), true) { m ->
                    val d = norm(m)
                    if (!valid(d)) {
                        toast("Roll, Gauge, Width, Net sahi bharo")
                        return@form false
                    }
                    Store.updateRoll(key, toRoll(d))
                    refresh()
                    toast("Update ho gaya ✔")
                    true
                }
            }
            .setNeutralButton("Delete") { _, _ ->
                confirm("${r.roll} ko delete karna hai?") {
                    Store.deleteRoll(key)
                    refresh()
                    toast("Delete ho gaya")
                }
            }
            .setNegativeButton("Band", null)

        if (r.status == "IN") {
            b.setNegativeButton("Mark OUT") { _, _ ->
                report(Store.commit("OUT", key, null), key, "OUT")
            }
        }
        b.show()
    }

    private fun rowView(r: Roll): View {
        val ly = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(9), 0, dp(9))
            setOnClickListener { rollDialog(r.roll) }
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(tv("${r.roll}  ·  ${r.status}", 15f, true, if (r.status == "IN") GREEN else ORANGE))
        left.addView(tv("${r.gauge} | ${r.width}", 12f, false, GREY))
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        right.addView(tv("${numStr(r.len)} m · ${numStr(r.nw)} kg", 13f, true))
        right.addView(tv(fd(if (r.status == "OUT") r.outAt else r.inAt), 11f, false, GREY))
        ly.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
        ly.addView(right)
        return ly
    }

    private fun renderStock() {
        stockList.removeAllViews()
        val a = Store.rolls.values.filter {
            (stockFilter == "" || it.status == stockFilter) &&
                (query.isEmpty() || (it.roll + " " + it.gauge + " " + it.width).uppercase().contains(query))
        }
        val kg = a.sumOf { it.nw }
        val mtr = a.sumOf { it.len }
        stockList.addView(card().apply {
            addView(tv("${a.size} rolls · ${"%.1f".format(kg)} kg · ${mtr.toInt()} mtr", 15f, true))
        })
        if (a.isEmpty()) {
            stockList.addView(card().apply { addView(tv("Kuch nahi mila.")) })
            return
        }
        if (stockFilter == "IN") {
            val g = a.groupBy { it.gauge + " | " + it.width }.toSortedMap()
            for ((k, v) in g) {
                val c = card()
                c.addView(tv("$k   —   ${v.size} rolls · ${"%.1f".format(v.sumOf { it.nw })} kg", 14f, true, BLUE))
                v.sortedBy { it.inAt }.forEach { c.addView(rowView(it)) }
                stockList.addView(c)
            }
        } else {
            val c = card()
            a.sortedByDescending { if (it.status == "OUT") it.outAt else it.inAt }
                .take(150)
                .forEach { c.addView(rowView(it)) }
            stockList.addView(c)
        }
    }

    private fun renderHist() {
        histList.removeAllViews()
        if (Store.logs.isEmpty()) {
            histList.addView(card().apply { addView(tv("Abhi koi history nahi hai.")) })
            return
        }
        val c = card()
        Store.logs.take(150).forEach { e ->
            val ly = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, dp(8))
            }
            val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            left.addView(tv("${e.type} · ${e.roll}", 14f, true, if (e.type == "IN") GREEN else ORANGE))
            left.addView(tv("${e.gauge} | ${e.width}", 12f, false, GREY))
            val right = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
            }
            right.addView(tv("${numStr(e.nw)} kg", 13f, true))
            right.addView(tv(fd(e.t), 11f, false, GREY))
            ly.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
            ly.addView(right)
            c.addView(ly)
        }
        histList.addView(c)
    }

    private fun csvEsc(s: String) = "\"" + s.replace("\"", "\"\"") + "\""

    private fun exportStock() {
        val sb = StringBuilder("Roll,Status,Gauge,Width,Length_M,Gross_KG,Net_KG,IN_Time,OUT_Time\n")
        for (r in Store.rolls.values) {
            sb.append(
                listOf(
                    csvEsc(r.roll),
                    csvEsc(r.status),
                    csvEsc(r.gauge),
                    csvEsc(r.width),
                    r.len,
                    r.gw,
                    r.nw,
                    csvEsc(fd(r.inAt)),
                    csvEsc(fd(r.outAt))
                ).joinToString(",")
            ).append('\n')
        }
        pending = sb.toString()
        saver.launch("nc_stock_" + SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()) + ".csv")
    }

    private fun exportHist() {
        val sb = StringBuilder("Time,Type,Roll,Gauge,Width,Net_KG\n")
        for (e in Store.logs) {
            sb.append(
                listOf(
                    csvEsc(fd(e.t)),
                    csvEsc(e.type),
                    csvEsc(e.roll),
                    csvEsc(e.gauge),
                    csvEsc(e.width),
                    e.nw
                ).joinToString(",")
            ).append('\n')
        }
        pending = sb.toString()
        saver.launch("nc_history_" + SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()) + ".csv")
    }
}
