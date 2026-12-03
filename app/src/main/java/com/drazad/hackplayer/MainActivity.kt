package com.drazad.hackplayer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaPlayer
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.Visualizer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class Song(val id: Long, val title: String, val artist: String)

class MainActivity : Activity() {

    companion object {
        const val BARS = 22
    }

    private val songs = ArrayList<Song>()
    private var idx = -1
    private var mp: MediaPlayer? = null
    private var eq: Equalizer? = null
    private var bass: BassBoost? = null
    private var viz: Visualizer? = null

    private var shuffle = false
    private var repeat = false
    private var speed = 1f
    private var bassPct = 0
    private var themeI = 0

    private val themes = intArrayOf(
        0xFF00FF66.toInt(), // matrix green
        0xFFFFB000.toInt(), // amber
        0xFF00E5FF.toInt(), // cyber cyan
        0xFFFF3B3B.toInt(), // red alert
        0xFFFF00FF.toInt()  // synth magenta
    )
    private val fg: Int get() = themes[themeI]

    private val h = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences

    private lateinit var vizView: VizView
    private lateinit var now: TextView
    private lateinit var timeTv: TextView
    private lateinit var seek: SeekBar
    private lateinit var eqBox: LinearLayout
    private lateinit var list: ListView
    private lateinit var playBtn: TextView
    private lateinit var shfBtn: TextView
    private lateinit var rptBtn: TextView
    private var adapter: BaseAdapter? = null

    private val sleepR = Runnable {
        mp?.let { if (it.isPlaying) it.pause() }
        refresh()
    }

    private val tick = object : Runnable {
        override fun run() {
            val m = mp
            if (m != null) {
                try {
                    val d = m.duration
                    val p = m.currentPosition
                    seek.max = d
                    seek.progress = p
                    timeTv.text = bar(p, d)
                } catch (e: Exception) {
                }
            }
            h.postDelayed(this, 400)
        }
    }

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        prefs = getSharedPreferences("hp", MODE_PRIVATE)
        themeI = prefs.getInt("theme", 0).coerceIn(0, themes.size - 1)
        bassPct = prefs.getInt("bass", 0)
        speed = prefs.getFloat("speed", 1f)

        buildUi()
        h.post(tick)

        val need = listOf(storagePerm(), Manifest.permission.RECORD_AUDIO).filter { !hasPerm(it) }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
        if (hasPerm(storagePerm())) loadSongs()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (hasPerm(storagePerm()) && songs.isEmpty()) loadSongs()
        mp?.let { attachViz(it.audioSessionId) }
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        releasePlayer()
        super.onDestroy()
    }

    private fun storagePerm() =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun hasPerm(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------ helpers

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private fun alpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)

    private fun mono(t: String, size: Float = 13f, c: Int = fg) = TextView(this).apply {
        text = t
        textSize = size
        typeface = Typeface.MONOSPACE
        setTextColor(c)
    }

    private fun btn(t: String, a: () -> Unit) = mono(t, 12f).apply {
        gravity = Gravity.CENTER
        setPadding(dp(2), dp(12), dp(2), dp(12))
        setOnClickListener { a() }
    }

    private fun fmt(ms: Int) = String.format("%02d:%02d", ms / 60000, (ms / 1000) % 60)

    private fun bar(p: Int, d: Int): String {
        val w = 24
        val f = if (d > 0) (p.toLong() * w / d).toInt().coerceIn(0, w) else 0
        return "[" + "█".repeat(f) + "░".repeat(w - f) + "] " + fmt(p) + "/" + fmt(d)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------ UI

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }

        root.addView(mono("root@drazad:~# ./musik --fft --eq --mod", 12f))
        root.addView(View(this).apply { setBackgroundColor(alpha(fg, 0x66)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(6)
            })

        vizView = VizView(this)
        root.addView(vizView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(110)).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            })

        now = mono("", 12f)
        now.minLines = 3
        root.addView(now)

        timeTv = mono("[" + "░".repeat(24) + "] 00:00/00:00", 12f)
        root.addView(timeTv)

        seek = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(fg)
            thumbTintList = ColorStateList.valueOf(fg)
            progressBackgroundTintList = ColorStateList.valueOf(alpha(fg, 0x44))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) mp?.seekTo(p)
                }

                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        root.addView(seek)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lp = { LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        playBtn = btn("[ > ]") { toggle() }
        shfBtn = btn(if (shuffle) "[SHF]" else "[shf]") {
            shuffle = !shuffle
            shfBtn.text = if (shuffle) "[SHF]" else "[shf]"
            refresh()
        }
        rptBtn = btn(if (repeat) "[RPT]" else "[rpt]") {
            repeat = !repeat
            rptBtn.text = if (repeat) "[RPT]" else "[rpt]"
            refresh()
        }
        row.addView(btn("[<<]") { prev() }, lp())
        row.addView(playBtn, lp())
        row.addView(btn("[>>]") { next(false) }, lp())
        row.addView(shfBtn, lp())
        row.addView(rptBtn, lp())
        row.addView(btn("[eq]") { toggleEq() }, lp())
        row.addView(btn("[mod]") { modMenu() }, lp())
        root.addView(row)

        eqBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(eqBox)

        root.addView(View(this).apply { setBackgroundColor(alpha(fg, 0x66)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(4)
            })

        list = ListView(this)
        list.divider = null
        adapter = object : BaseAdapter() {
            override fun getCount() = songs.size
            override fun getItem(p: Int) = songs[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, v: View?, g: ViewGroup?): View {
                val t = (v as? TextView) ?: mono("", 13f).apply {
                    setPadding(0, dp(9), 0, dp(9))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val s = songs[p]
                val cur = p == idx
                t.setTextColor(if (cur) fg else alpha(fg, 0x99))
                t.text = (if (cur) "> " else "  ") + String.format("%02d ", p + 1) +
                        s.title + " - " + s.artist
                return t
            }
        }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, p, _ -> play(p) }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        refresh()
    }

    private fun refresh() {
        val m = mp
        val s = songs.getOrNull(idx)
        val playing = try { m?.isPlaying == true } catch (e: Exception) { false }
        playBtn.text = if (playing) "[ || ]" else "[ > ]"
        vizView.playing = playing
        vizView.fake = (m != null && viz == null)
        if (s != null && m != null) {
            now.text = "> ${s.title}\n  ${s.artist}\n" +
                    "  [shf:${onOff(shuffle)}] [rpt:${onOff(repeat)}] [spd:${speed}x] [bass:${bassPct}%]"
        }
        adapter?.notifyDataSetChanged()
    }

    private fun onOff(b: Boolean) = if (b) "on" else "off"

    private fun boot() {
        if (idx >= 0) return
        val lines = listOf(
            "[ ok ] mount /sdcard/music",
            "[ ok ] audio core online",
            "[ ok ] fft analyzer ready",
            "[ ok ] ${songs.size} track ditemukan",
            "root: pilih lagu untuk mulai_"
        )
        now.text = ""
        lines.forEachIndexed { i, s ->
            h.postDelayed({ if (idx < 0) now.append(s + "\n") }, 300L * i)
        }
    }

    // ------------------------------------------------------------ songs

    private fun loadSongs() {
        songs.clear()
        try {
            contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST
                ),
                MediaStore.Audio.Media.IS_MUSIC + "!=0",
                null,
                MediaStore.Audio.Media.TITLE + " COLLATE NOCASE"
            )?.use { c ->
                while (c.moveToNext()) {
                    val art = c.getString(2)
                    songs.add(
                        Song(
                            c.getLong(0),
                            c.getString(1) ?: "untitled",
                            if (art == null || art == "<unknown>") "unknown" else art
                        )
                    )
                }
            }
        } catch (e: Exception) {
        }
        adapter?.notifyDataSetChanged()
        if (songs.isEmpty()) now.text = "[!] tidak ada lagu ditemukan di HP" else boot()
    }

    // ------------------------------------------------------------ player

    private fun play(i: Int) {
        if (i !in songs.indices) return
        releasePlayer()
        idx = i
        val s = songs[i]
        try {
            val m = MediaPlayer()
            m.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
            m.setDataSource(
                applicationContext,
                ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, s.id)
            )
            m.prepare()
            m.setOnCompletionListener { next(true) }
            mp = m
            m.start()
            applySpeed(m)
            attachFx(m.audioSessionId)
        } catch (e: Exception) {
            mp = null
            now.text = "[err] gagal memutar: ${e.message}"
        }
        refresh()
    }

    private fun applySpeed(m: MediaPlayer) {
        if (speed == 1f) return
        try {
            m.playbackParams = m.playbackParams.setSpeed(speed)
        } catch (e: Exception) {
        }
    }

    private fun toggle() {
        val m = mp
        if (m == null) {
            play(if (idx >= 0) idx else 0)
            return
        }
        if (m.isPlaying) m.pause() else {
            m.start()
            applySpeed(m)
        }
        refresh()
    }

    private fun next(auto: Boolean) {
        if (songs.isEmpty()) return
        if (auto && repeat) {
            play(idx)
            return
        }
        play(if (shuffle) songs.indices.random() else (idx + 1) % songs.size)
    }

    private fun prev() {
        val m = mp
        if (m != null && m.currentPosition > 3000) {
            m.seekTo(0)
            return
        }
        if (songs.isEmpty()) return
        play(if (idx <= 0) songs.size - 1 else idx - 1)
    }

    private fun releasePlayer() {
        try { viz?.enabled = false; viz?.release() } catch (e: Exception) {}
        try { eq?.release() } catch (e: Exception) {}
        try { bass?.release() } catch (e: Exception) {}
        try { mp?.release() } catch (e: Exception) {}
        viz = null; eq = null; bass = null; mp = null
    }

    // ------------------------------------------------------------ audio fx

    private fun attachFx(sid: Int) {
        try {
            eq = Equalizer(0, sid).apply { enabled = true }
            restoreEq()
        } catch (e: Exception) {
            eq = null
        }
        try {
            bass = BassBoost(0, sid).apply {
                enabled = true
                if (strengthSupported) setStrength((bassPct * 10).toShort())
            }
        } catch (e: Exception) {
            bass = null
        }
        attachViz(sid)
        if (eqBox.visibility == View.VISIBLE) buildEq()
    }

    private fun attachViz(sid: Int) {
        try { viz?.enabled = false; viz?.release() } catch (e: Exception) {}
        viz = null
        if (!hasPerm(Manifest.permission.RECORD_AUDIO)) return
        try {
            val v = Visualizer(sid)
            v.captureSize = Visualizer.getCaptureSizeRange()[1]
            v.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(vz: Visualizer?, w: ByteArray?, r: Int) {}
                override fun onFftDataCapture(vz: Visualizer?, fft: ByteArray?, r: Int) {
                    if (fft != null) vizView.feed(fft)
                }
            }, Visualizer.getMaxCaptureRate() / 2, false, true)
            v.enabled = true
            viz = v
        } catch (e: Exception) {
            viz = null
        }
        refresh()
    }

    private fun restoreEq() {
        val e = eq ?: return
        val saved = (prefs.getString("eq", "") ?: "").split(",").mapNotNull { it.toShortOrNull() }
        if (saved.size == e.numberOfBands.toInt()) {
            saved.forEachIndexed { b, v -> e.setBandLevel(b.toShort(), v) }
        }
    }

    private fun saveEq() {
        val e = eq ?: return
        prefs.edit().putString(
            "eq",
            (0 until e.numberOfBands.toInt()).joinToString(",") { e.getBandLevel(it.toShort()).toString() }
        ).apply()
    }

    private fun toggleEq() {
        if (eqBox.visibility == View.VISIBLE) {
            eqBox.visibility = View.GONE
        } else {
            buildEq()
            eqBox.visibility = View.VISIBLE
        }
    }

    private fun buildEq() {
        eqBox.removeAllViews()
        val e = eq
        if (e == null) {
            eqBox.addView(mono("[!] putar lagu dulu, baru EQ aktif", 12f))
            return
        }
        val lo = e.bandLevelRange[0].toInt()
        val hi = e.bandLevelRange[1].toInt()
        eqBox.addView(mono("# equalizer", 12f))
        for (b in 0 until e.numberOfBands.toInt()) {
            val lab = mono("", 11f).apply { setWidth(dp(104)) }
            val hz = e.getCenterFreq(b.toShort()) / 1000
            fun upd(l: Int) {
                lab.text = String.format("%5dHz %+3ddB", hz, l / 100)
            }
            upd(e.getBandLevel(b.toShort()).toInt())
            val sb = SeekBar(this).apply {
                max = hi - lo
                progress = e.getBandLevel(b.toShort()) - lo
                progressTintList = ColorStateList.valueOf(fg)
                thumbTintList = ColorStateList.valueOf(fg)
                progressBackgroundTintList = ColorStateList.valueOf(alpha(fg, 0x44))
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        try {
                            e.setBandLevel(b.toShort(), (p + lo).toShort())
                        } catch (x: Exception) {
                        }
                        upd(p + lo)
                    }

                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) = saveEq()
                })
            }
            val r = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            r.addView(lab)
            r.addView(sb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            eqBox.addView(r)
        }
        val pr = LinearLayout(this)
        for (name in listOf("flat", "bass", "rock", "vocal", "treble")) {
            pr.addView(btn("[$name]") { preset(name) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        eqBox.addView(pr)
    }

    private fun preset(name: String) {
        val e = eq ?: return
        val hi = e.bandLevelRange[1].toFloat()
        val n = e.numberOfBands.toInt()
        for (b in 0 until n) {
            val pos = if (n > 1) b.toFloat() / (n - 1) else 0f
            val v = when (name) {
                "bass" -> hi * 0.9f * (1f - pos) * (1f - pos)
                "rock" -> hi * 0.6f * abs(pos - 0.5f) * 2f
                "vocal" -> hi * 0.7f * max(0f, 1f - abs(pos - 0.6f) * 2.2f)
                "treble" -> hi * 0.8f * pos * pos
                else -> 0f
            }
            try {
                e.setBandLevel(b.toShort(), v.toInt().toShort())
            } catch (x: Exception) {
            }
        }
        saveEq()
        buildEq()
    }

    // ------------------------------------------------------------ mod menu

    private fun pick(title: String, items: Array<String>, ok: (Int) -> Unit) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setItems(items) { _, w -> ok(w) }
            .show()
    }

    private fun modMenu() {
        pick("// MOD MENU", arrayOf("tema warna", "bass boost", "kecepatan", "sleep timer")) { which ->
            when (which) {
                0 -> pick(
                    "tema",
                    arrayOf("matrix green", "amber", "cyber cyan", "red alert", "synth magenta")
                ) { t ->
                    themeI = t
                    prefs.edit().putInt("theme", t).apply()
                    buildUi()
                }
                1 -> pick("bass boost", arrayOf("0%", "30%", "60%", "100%")) { b ->
                    bassPct = intArrayOf(0, 30, 60, 100)[b]
                    prefs.edit().putInt("bass", bassPct).apply()
                    try {
                        bass?.setStrength((bassPct * 10).toShort())
                    } catch (e: Exception) {
                    }
                    refresh()
                }
                2 -> pick("kecepatan", arrayOf("0.75x", "1.0x", "1.25x", "1.5x")) { s ->
                    speed = floatArrayOf(0.75f, 1f, 1.25f, 1.5f)[s]
                    prefs.edit().putFloat("speed", speed).apply()
                    mp?.let {
                        if (it.isPlaying) try {
                            it.playbackParams = it.playbackParams.setSpeed(speed)
                        } catch (e: Exception) {
                        }
                    }
                    refresh()
                }
                3 -> pick("sleep timer", arrayOf("15 menit", "30 menit", "60 menit", "matikan")) { t ->
                    h.removeCallbacks(sleepR)
                    val mins = intArrayOf(15, 30, 60, 0)[t]
                    if (mins > 0) {
                        h.postDelayed(sleepR, mins * 60000L)
                        toast("musik berhenti dalam $mins menit")
                    } else toast("sleep timer mati")
                }
            }
        }
    }

    // ------------------------------------------------------------ visualizer

    inner class VizView(c: Context) : View(c) {
        private val target = FloatArray(BARS)
        private val lvl = FloatArray(BARS)
        private val p = Paint()
        var fake = false
        var playing = false

        fun feed(fft: ByteArray) {
            val n = fft.size / 2
            for (b in 0 until BARS) {
                val a0 = b.toFloat() / BARS
                val a1 = (b + 1f) / BARS
                val lo = 1 + (a0 * a0 * (n / 2)).toInt()
                val hi = max(lo + 1, 1 + (a1 * a1 * (n / 2)).toInt())
                var m = 0f
                for (k in lo until min(hi, n)) {
                    val re = fft[2 * k].toFloat()
                    val im = fft[2 * k + 1].toFloat()
                    m = max(m, hypot(re, im))
                }
                target[b] = min(1f, m * (1f + b * 0.05f) / 110f)
            }
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val hh = height.toFloat()
            val rows = 14
            val gap = dp(2).toFloat()
            val bw = w / BARS
            val bh = hh / rows
            val t = SystemClock.uptimeMillis() / 220.0
            for (i in 0 until BARS) {
                val goal = when {
                    !playing -> 0f
                    fake -> (0.15 + 0.5 * abs(sin(t + i * 0.55)) * (0.6 + 0.4 * sin(t * 0.7 + i))).toFloat()
                    else -> target[i]
                }
                lvl[i] = lvl[i] * 0.65f + goal * 0.35f
                val lit = (lvl[i] * rows).toInt()
                for (r in 0 until rows) {
                    p.color = if (r < lit) fg else alpha(fg, 0x22)
                    val top = hh - (r + 1) * bh
                    c.drawRect(i * bw + gap, top + gap, (i + 1) * bw - gap, top + bh - gap, p)
                }
            }
            postInvalidateOnAnimation()
        }
    }
}
