package com.xetmusic.render

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import org.json.JSONObject
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private val handler = Handler(Looper.getMainLooper())

    // registri kontrol untuk simpan/pulihkan proyek
    private val uiSpinners = LinkedHashMap<String, Spinner>()
    private val uiSliders = LinkedHashMap<String, Slider>()
    private val uiEdits = LinkedHashMap<String, EditText>()
    private var restoring = true
    private var projId = ""
    private var projName = "Proyek 1"
    private var lrcName = ""
    private lateinit var defaultUi: JSONObject
    private lateinit var btnProject: Button
    private val saveRun = Runnable { saveNow() }

    private var coverUri: Uri? = null
    private var audioUri: Uri? = null
    private var vinylUri: Uri? = null
    private var lrcText = ""
    private var fontLyric: Uri? = null
    private var fontTitle: Uri? = null
    private var fontArtist: Uri? = null
    private var fontAlt: Uri? = null
    private lateinit var lockSwitch: Switch
    private lateinit var cPvQ: Spinner
    private lateinit var preview: PreviewController
    private lateinit var fontInfo: TextView
    private var audioDur = 0.0

    private lateinit var coverInfo: TextView
    private lateinit var audioInfo: TextView
    private lateinit var lrcInfo: TextView
    private lateinit var vinylInfo: TextView
    private lateinit var etTitle: EditText
    private lateinit var etArtist: EditText
    private lateinit var etStart: EditText
    private lateinit var etDur: EditText
    private lateinit var etOff: EditText
    private lateinit var etGap: EditText

    private lateinit var cFull: Spinner
    private lateinit var cMode: Spinner
    private lateinit var cSrc: Spinner
    private lateinit var cStyle: Spinner
    private lateinit var cRatio: Spinner
    private lateinit var cRes: Spinner
    private lateinit var cFps: Spinner
    private lateinit var cPl: Spinner
    private lateinit var cBgv: Spinner
    private lateinit var cRoman: Spinner
    private lateinit var cDots: Spinner
    private lateinit var cEn: Spinner
    private lateinit var cHs: Spinner
    private lateinit var cAl: Spinner
    private lateinit var cGl: Spinner
    private lateinit var cFx: Spinner
    private lateinit var cBgScale: Spinner
    private lateinit var cCodec: Spinner
    private lateinit var cInc: Spinner
    private lateinit var cForce: Spinner
    private lateinit var cInput: Spinner
    private lateinit var cEnc: Spinner
    private lateinit var cPreset: Spinner
    private lateinit var sCrf: Slider
    private lateinit var sBitrate: Slider

    private lateinit var sSpeed: Slider
    private lateinit var sSat: Slider
    private lateinit var sBri: Slider
    private lateinit var sExp: Slider
    private lateinit var sCon: Slider
    private lateinit var sVib: Slider
    private lateinit var sSens: Slider
    private lateinit var sTail: Slider
    private lateinit var sRpm: Slider
    private lateinit var sVsz: Slider
    private lateinit var sVout: Slider
    private lateinit var sLsz: Slider
    private lateinit var sTsz: Slider
    private lateinit var cMq: Spinner
    private lateinit var sMqSpd: Slider
    private lateinit var sMqPause: Slider
    private lateinit var sFin: Slider
    private lateinit var sHold: Slider

    private lateinit var progress: ProgressBar
    private lateinit var statusTv: TextView
    private lateinit var btnRender: Button
    private lateinit var btnCancel: Button
    private lateinit var btnOpen: Button
    private lateinit var btnResume: Button
    private lateinit var btnDiscard: Button
    private var jobShown = false
    private var keepOn = false
    private var shownResult: String? = null

    private inner class Slider(label: String, val min: Double, max: Double, val step: Double, init: Double, val fmt: String) {
        val tv = TextView(this@MainActivity)
        val sb = SeekBar(this@MainActivity)
        val title = label
        val value: Double get() = min + sb.progress * step

        fun setValue(v: Double) {
            sb.progress = ((v - min) / step).roundToInt().coerceIn(0, sb.max)
        }

        init {
            sb.max = ((max - min) / step).roundToInt()
            sb.progress = ((init - min) / step).roundToInt()
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) = upd()
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
            upd()
            root.addView(tv)
            root.addView(sb)
            uiSliders[uniq(label, uiSliders.keys)] = this
        }

        private fun upd() {
            tv.text = title + ": " + String.format(fmt, value)
            settingChanged()
        }
    }

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private fun previewQuality(): Int =
        if (::cPvQ.isInitialized) intArrayOf(540, 720, 1080)[cPvQ.selectedItemPosition] else 540

    private fun settingChanged() {
        if (::preview.isInitialized) preview.scheduleRefresh()
        if (!restoring) {
            handler.removeCallbacks(saveRun)
            handler.postDelayed(saveRun, 1000)
        }
    }

    private fun label(t: String, bold: Boolean = false): TextView {
        val tv = TextView(this)
        tv.text = t
        tv.setPadding(0, dp(10), 0, dp(2))
        if (bold) tv.textSize = 18f
        root.addView(tv)
        return tv
    }

    private fun button(t: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = t
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        root.addView(b)
        return b
    }

    private fun choice(title: String, opts: List<String>, def: Int = 0): Spinner {
        label(title)
        val s = Spinner(this)
        s.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, opts)
        s.setSelection(def)
        s.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = settingChanged()
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        root.addView(s)
        uiSpinners[uniq(title, uiSpinners.keys)] = s
        return s
    }

    private fun edit(hint: String, text: String = "", number: Boolean = false, key: String = hint): EditText {
        val e = EditText(this)
        e.hint = hint
        e.setText(text)
        if (number) e.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
        e.setSingleLine(true)
        e.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = settingChanged()
        })
        root.addView(e)
        uiEdits[uniq(key, uiEdits.keys)] = e
        return e
    }

    private fun pick(type: String, code: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = type
        startActivityForResult(i, code)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sv = ScrollView(this)
        root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(24), dp(16), dp(40))
        sv.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val outer = LinearLayout(this)
        outer.orientation = LinearLayout.VERTICAL
        lockSwitch = Switch(this)
        lockSwitch.text = "Kunci pengaturan (aman saat scroll)"
        lockSwitch.isChecked = true
        lockSwitch.setPadding(dp(16), dp(12), dp(16), dp(12))
        preview = PreviewController(this, { buildConfig() }, { previewQuality() })
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.addView(lockSwitch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val btnPreview = Button(this)
        btnPreview.text = "▶ Preview"
        btnPreview.isAllCaps = false
        btnPreview.setOnClickListener { preview.toggle() }
        bar.addView(btnPreview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        outer.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        btnProject = Button(this)
        btnProject.isAllCaps = false
        btnProject.setOnClickListener { showProjectMenu() }
        outer.addView(btnProject, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        outer.addView(preview.panel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        outer.addView(sv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(outer)

        label("Xet Music Render", true)
        label("Render native: GPU → encoder hardware (tanpa salinan memori), jalan di latar belakang.")
        button("Cek dukungan encoder perangkat") {
            AlertDialog.Builder(this).setTitle("Encoder hardware").setMessage(CodecCheck.report())
                .setPositiveButton("OK", null).show()
        }

        button("Uji encoder: apa yang benar-benar diterima chip") {
            statusTv.text = "Menguji encoder…"
            Thread {
                val r = CodecCheck.probe()
                runOnUiThread {
                    val tv = TextView(this)
                    tv.text = r
                    tv.setTextIsSelectable(true)
                    tv.setPadding(dp(16), dp(8), dp(16), dp(8))
                    val sv2 = ScrollView(this)
                    sv2.addView(tv)
                    AlertDialog.Builder(this).setTitle("Hasil uji encoder").setView(sv2)
                        .setPositiveButton("OK", null).show()
                }
            }.start()
        }

        btnResume = button("Lanjutkan render terputus") { resumeJob() }
        btnDiscard = button("Buang render terputus") { discardJob() }
        btnResume.visibility = View.GONE
        btnDiscard.visibility = View.GONE
        button("Izinkan render tanpa batasan baterai") { askBatteryExemption() }
        label("Bahan", true)
        button("Pilih cover (gambar)") { pick("image/*", 1) }
        coverInfo = label("Belum dipilih")
        button("Pilih lagu (MP3/WAV/M4A/OGG)") { pick("audio/*", 2) }
        audioInfo = label("Belum ada lagu")
        button("Pilih lirik (.lrc atau .ttml)") { pick("*/*", 3) }
        lrcInfo = label("Belum ada lirik. Mendukung LRC (biasa/per kata) dan TTML (kata, penyanyi, backvokal).")
        button("Gambar vinyl kustom (opsional)") { pick("image/*", 4) }
        vinylInfo = label("Bawaan")
        label("Font kustom (opsional, .ttf / .otf)", true)
        button("Font lirik") { pick("*/*", 5) }
        button("Font judul") { pick("*/*", 6) }
        button("Font artis") { pick("*/*", 7) }
        button("Font aksara non-Latin (Jepang, Tionghoa, Korea, dll.)") { pick("*/*", 8) }
        button("Reset semua font ke bawaan") {
            fontLyric = null; fontTitle = null; fontArtist = null; fontAlt = null
            updateFontInfo()
            settingChanged()
        }
        fontInfo = label("Semua font: bawaan sistem")
        etTitle = edit("Judul lagu")
        etArtist = edit("Artis")

        label("Hasil", true)
        cFull = choice("Hasil video", listOf("Latar saja", "Video lengkap (cover, vinyl, judul, lirik)"), 1)
        cRatio = choice("Rasio", listOf("16:9", "9:16", "1:1"))
        cPvQ = choice("Kualitas preview (layar penuh ikut)", listOf("540p (ringan)", "720p (setajam layar HP 720)", "1080p (paling tajam)"), 1)
        cRes = choice("Resolusi", listOf("1080p", "2K", "4K"), 2)
        cFps = choice("FPS", listOf("24", "30", "60"), 2)
        cCodec = choice("Codec", listOf("Otomatis (H.264, lalu HEVC)", "H.264", "HEVC (H.265)"))
        cBgScale = choice("Kualitas latar", listOf("1/4 resolusi (tercepat, nyaris identik)", "1/2 resolusi", "Penuh"))
        cForce = choice("Mode encoder", listOf("Paksa (coba walau di atas batas fps resmi)", "Aman (hanya yang didukung resmi)"))
        cEnc = choice("Encoder", listOf("Otomatis (hardware, lalu x264 CPU)", "Hardware saja", "Software x264 (CPU): bisa 4K, lambat tapi kualitas tinggi"))
        cPreset = choice("Preset x264 (lambat = lebih tajam)", listOf("ultrafast", "superfast", "veryfast", "faster", "fast", "medium"), 2)
        sCrf = Slider("Kualitas x264 (CRF, kecil = lebih bagus)", 10.0, 28.0, 1.0, 16.0, "%.0f")
        cInput = choice("Input encoder", listOf("Otomatis (surface, lalu buffer)", "Surface saja", "Buffer saja (lebih lambat, lebih kompatibel)"))
        sBitrate = Slider("Bitrate maksimum", 10.0, 100.0, 5.0, 100.0, "%.0f Mbps")
        cInc = choice("Audio", listOf("Sertakan audio di video", "Tanpa audio"))
        label("Mulai dari detik")
        etStart = edit("0", "0", true, "mulai")
        label("Durasi detik (kosong = sesuai lagu)")
        etDur = edit("otomatis", "", true, "durasi")

        label("Latar", true)
        cMode = choice("Animasi", listOf("Default", "Ikuti musik"), 1)
        cSrc = choice("Sumber warna", listOf("Mesh ala Apple", "Palet"))
        cStyle = choice("Gaya", listOf("Kabut", "Gelombang", "Sorot"))
        sSens = Slider("Sensitivitas musik", 0.3, 2.5, 0.1, 1.0, "%.1fx")
        sSpeed = Slider("Kecepatan", 0.1, 20.0, 0.1, 1.0, "%.1fx")
        sSat = Slider("Saturasi", 0.0, 2.5, 0.05, 1.0, "%.2fx")
        sBri = Slider("Kecerahan", -50.0, 50.0, 1.0, 0.0, "%.0f")
        sExp = Slider("Exposure", -2.0, 2.0, 0.05, 0.0, "%.2f")
        sCon = Slider("Kontras", -50.0, 100.0, 1.0, 0.0, "%.0f")
        sVib = Slider("Vibrance", -100.0, 100.0, 1.0, 0.0, "%.0f")

        label("Lirik & adegan (Video lengkap)", true)
        label("Geser lirik detik (minus = lebih awal)")
        etOff = edit("0", "0", true, "offset lirik")
        label("Jeda minimal untuk animasi ke tengah (detik)")
        etGap = edit("6", "6", true, "jeda minimal")
        cPl = choice("Highlight LRC biasa", listOf("Per baris", "Per kata (perkiraan)"))
        cBgv = choice("Backvokal ( )", listOf("Terpisah (kecil, muncul saat dinyanyikan)", "Baris biasa", "Terpisah (kecil, selalu tampil)"))
        cRoman = choice("Transliterasi (TTML yang menyediakannya)", listOf("Tidak dipakai (aksara asli)", "Latin saja (ganti aksara asli)", "Aksara asli + latin kecil di bawahnya", "Latin + aksara asli kecil di bawahnya"))
        cDots = choice("Titik tiga saat jeda", listOf("Tampil", "Sembunyi"))
        cEn = choice("Ending video", listOf("Bersamaan", "Berurutan (kebalikan intro)"))
        sTail = Slider("Ekor tambahan (Ending berurutan, sampai akhir lagu)", 0.0, 15.0, 1.0, 5.0, "%.0f s")
        cHs = choice("Gaya highlight lirik", listOf("Sapuan kata", "Fokus atas", "Baris tengah", "Tengah + sapuan kata"))
        cAl = choice("Rata lirik", listOf("Tengah", "Kiri"))
        cGl = choice("Glow kata aktif", listOf("Mati", "Nyala"))
        cFx = choice("Efek kata aktif", listOf("Mati", "Per kata (naik + kilau)", "Per huruf (naik berurutan)"), 1)
        sRpm = Slider("Putaran vinyl", 3.0, 45.0, 1.0, 18.0, "%.0f rpm")
        sVsz = Slider("Ukuran vinyl (1.00 = sama dengan cover)", 0.6, 1.2, 0.02, 0.9, "%.2f")
        sVout = Slider("Lama vinyl keluar", 1.0, 10.0, 0.1, 4.0, "%.1f s")
        sLsz = Slider("Ukuran lirik", 0.6, 1.4, 0.02, 1.0, "%.2f")
        sTsz = Slider("Ukuran judul & artis", 0.4, 1.2, 0.02, 0.72, "%.2f")
        cMq = choice("Judul/artis lebih panjang dari cover", listOf("Marquee (berjalan, memudar di tepi)", "Biarkan (seperti dulu)"))
        sMqSpd = Slider("Kecepatan marquee (x tinggi huruf per detik)", 0.5, 4.0, 0.1, 1.5, "%.1f")
        sMqPause = Slider("Jeda marquee di awal dan akhir", 0.0, 5.0, 0.5, 2.0, "%.1f s")
        sFin = Slider("Fade in awal", 0.5, 8.0, 0.1, 3.0, "%.1f s")
        sHold = Slider("Tahan album di tengah", 0.0, 10.0, 0.5, 0.0, "%.1f s")

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progress.max = 100
        root.addView(progress)
        statusTv = label("Siap.")
        statusTv.setTextIsSelectable(true)
        btnRender = button("Render (MP4)") { startRender() }
        btnCancel = button("Batalkan") { RenderBus.cancel = true }
        btnOpen = button("Buka video hasil") {
            val r = RenderBus.result
            if (r != null) {
                val i = Intent(Intent.ACTION_VIEW)
                i.setDataAndType(Uri.parse(r), "video/mp4")
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try { startActivity(i) } catch (ignored: Exception) {
                    Toast.makeText(this, "Tidak ada pemutar video", Toast.LENGTH_SHORT).show()
                }
            }
        }
        btnOpen.visibility = View.GONE
        btnCancel.visibility = View.GONE
        lockSwitch.setOnCheckedChangeListener { _, checked -> applyLock(checked) }
        applyLock(true)

        // pulihkan proyek terakhir (atau buat proyek pertama)
        defaultUi = captureUi()
        val cur = Projects.currentId(this)
        val loaded = if (cur != null) Projects.load(this, cur) else null
        if (loaded != null) {
            projId = cur!!
            projName = loaded.optString("name", "Proyek 1")
            applyProject(loaded)
        } else {
            projId = Projects.newId()
            projName = "Proyek 1"
            Projects.setCurrent(this, projId)
        }
        restoring = false
        saveNow()
        updateProjectButton()
        poll.run()
    }

    // ---------- proyek tersimpan ----------

    private fun uniq(base: String, taken: Set<String>): String {
        var k = base
        var i = 2
        while (k in taken) {
            k = "$base#$i"
            i++
        }
        return k
    }

    private fun captureUi(): JSONObject {
        val ui = JSONObject()
        for ((k, s) in uiSpinners) ui.put(k, s.selectedItemPosition)
        for ((k, sl) in uiSliders) ui.put(k, sl.value)
        for ((k, e) in uiEdits) ui.put(k, e.text.toString())
        return ui
    }

    private fun applyUi(ui: JSONObject) {
        for ((k, s) in uiSpinners) {
            if (ui.has(k)) s.setSelection(ui.optInt(k, 0).coerceIn(0, max(0, s.adapter.count - 1)))
        }
        for ((k, sl) in uiSliders) {
            if (ui.has(k)) sl.setValue(ui.optDouble(k, sl.value))
        }
        for ((k, e) in uiEdits) {
            if (ui.has(k)) e.setText(ui.optString(k, ""))
        }
    }

    private fun captureProject(): JSONObject {
        val o = JSONObject()
        o.put("name", projName)
        o.put("updated", System.currentTimeMillis())
        o.put("ui", captureUi())
        val u = JSONObject()
        fun put(k: String, v: Uri?) {
            if (v != null) u.put(k, v.toString())
        }
        put("cover", coverUri)
        put("audio", audioUri)
        put("vinyl", vinylUri)
        put("fontLyric", fontLyric)
        put("fontTitle", fontTitle)
        put("fontArtist", fontArtist)
        put("fontAlt", fontAlt)
        o.put("uris", u)
        o.put("lrc", lrcText)
        o.put("lrcName", lrcName)
        return o
    }

    private fun saveNow() {
        if (restoring || projId.isEmpty()) return
        try {
            Projects.save(this, projId, captureProject())
        } catch (ex: Exception) {
            // gagal menyimpan tidak boleh mengganggu pemakaian
        }
    }

    private fun accessible(u: Uri): Boolean = try {
        contentResolver.openInputStream(u)?.close()
        true
    } catch (ex: Exception) {
        false
    }

    private fun applyProject(o: JSONObject) {
        restoring = true
        try {
            applyUi(defaultUi)
            val ui = o.optJSONObject("ui")
            if (ui != null) applyUi(ui)
            val u = o.optJSONObject("uris")
            val missing = ArrayList<String>()
            fun uri(key: String, label: String): Uri? {
                val s = u?.optString(key, "") ?: ""
                if (s.isEmpty()) return null
                val x = Uri.parse(s)
                if (accessible(x)) return x
                missing.add(label)
                return null
            }
            coverUri = uri("cover", "cover")
            audioUri = uri("audio", "lagu")
            vinylUri = uri("vinyl", "vinyl")
            fontLyric = uri("fontLyric", "font lirik")
            fontTitle = uri("fontTitle", "font judul")
            fontArtist = uri("fontArtist", "font artis")
            fontAlt = uri("fontAlt", "font aksara")
            lrcText = o.optString("lrc", "")
            lrcName = o.optString("lrcName", "")
            val au = audioUri
            audioDur = if (au != null) AudioPipeline.durationSec(this, au) else 0.0
            refreshInfoLabels()
            if (missing.isNotEmpty()) {
                Toast.makeText(this, "Berkas tidak ditemukan, pilih ulang: " + missing.joinToString(", "), Toast.LENGTH_LONG).show()
            }
        } finally {
            restoring = false
        }
    }

    private fun updateLrcInfo() {
        if (lrcText.isEmpty()) {
            lrcInfo.text = "Belum ada lirik. Mendukung LRC (biasa/per kata) dan TTML (kata, penyanyi, backvokal)."
            return
        }
        val parsed = Lrc.parse(lrcText)
        val nRoman = parsed.count { it.roman != null }
        lrcInfo.text = "Lirik: " + (if (lrcName.isEmpty()) "tersimpan" else lrcName) + " (" + parsed.size + " baris" +
            (if (nRoman > 0) ", $nRoman punya transliterasi" else ", tanpa transliterasi") + ")"
    }

    private fun refreshInfoLabels() {
        fun n(x: Uri?) = x?.lastPathSegment ?: "dipilih"
        coverInfo.text = if (coverUri != null) "Cover: " + n(coverUri) else "Belum dipilih"
        audioInfo.text = if (audioUri != null) "Lagu: " + n(audioUri) + " (" + String.format("%.1f", audioDur) + " dtk)" else "Belum ada lagu"
        vinylInfo.text = if (vinylUri != null) "Vinyl: " + n(vinylUri) else "Bawaan"
        updateLrcInfo()
        updateFontInfo()
    }

    private fun updateProjectButton() {
        btnProject.text = "Proyek: $projName  ▾"
    }

    private fun defaultProject(name: String): JSONObject {
        val o = JSONObject()
        o.put("name", name)
        o.put("ui", defaultUi)
        return o
    }

    private fun openProject(id: String) {
        val o = Projects.load(this, id) ?: return
        saveNow()
        projId = id
        projName = o.optString("name", "Proyek")
        Projects.setCurrent(this, id)
        applyProject(o)
        updateProjectButton()
        if (preview.active) preview.refreshNow()
    }

    private fun newProject(name: String) {
        saveNow()
        projId = Projects.newId()
        projName = name
        Projects.setCurrent(this, projId)
        applyProject(defaultProject(name))
        saveNow()
        updateProjectButton()
        if (preview.active) preview.refreshNow()
    }

    private fun duplicateProject() {
        saveNow()
        val o = captureProject()
        projId = Projects.newId()
        projName = "$projName (salinan)"
        o.put("name", projName)
        Projects.save(this, projId, o)
        Projects.setCurrent(this, projId)
        updateProjectButton()
    }

    private fun confirmDelete() {
        AlertDialog.Builder(this)
            .setTitle("Hapus proyek?")
            .setMessage("Proyek \"$projName\" akan dihapus. File lagu, cover, dan lirik aslinya tidak ikut terhapus.")
            .setNegativeButton("Batal", null)
            .setPositiveButton("Hapus") { _, _ ->
                Projects.delete(this, projId)
                projId = ""
                val rest = Projects.list(this)
                if (rest.isNotEmpty()) openProject(rest[0].id) else newProject("Proyek 1")
            }
            .show()
    }

    private fun promptText(title: String, initial: String, onOk: (String) -> Unit) {
        val et = EditText(this)
        et.setText(initial)
        et.setSingleLine(true)
        et.setSelectAllOnFocus(true)
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(et)
            .setNegativeButton("Batal", null)
            .setPositiveButton("OK") { _, _ ->
                val t = et.text.toString().trim()
                if (t.isNotEmpty()) onOk(t)
            }
            .show()
    }

    private fun showProjectMenu() {
        val list = Projects.list(this)
        val items = ArrayList<String>()
        items.add("+ Proyek baru")
        items.add("Duplikat proyek ini")
        items.add("Ganti nama proyek")
        items.add("Hapus proyek ini")
        for (p in list) items.add((if (p.id == projId) "[aktif] " else "") + p.name)
        AlertDialog.Builder(this)
            .setTitle("Proyek")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> promptText("Nama proyek baru", "Proyek " + (list.size + 1)) { newProject(it) }
                    1 -> duplicateProject()
                    2 -> promptText("Ganti nama proyek", projName) {
                        projName = it
                        saveNow()
                        updateProjectButton()
                    }
                    3 -> confirmDelete()
                    else -> {
                        val p = list[which - 4]
                        if (p.id != projId) openProject(p.id)
                    }
                }
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun updateFontInfo() {
        fun n(u: Uri?) = u?.lastPathSegment ?: "bawaan"
        fontInfo.text = "Lirik: ${n(fontLyric)}\nJudul: ${n(fontTitle)}\nArtis: ${n(fontArtist)}\nAksara non-Latin: ${n(fontAlt)}"
    }

    /** Saat terkunci semua kontrol input mati, jadi jari yang menggeser layar tidak bisa mengubah apa pun. */
    private fun applyLock(locked: Boolean) {
        val always = setOf<View>(btnRender, btnCancel, btnOpen, btnResume, btnDiscard)
        fun walk(v: View) {
            // Spinner adalah turunan ViewGroup, jadi harus dicek lebih dulu sebelum menelusuri anak-anaknya
            if (v is Spinner || v is SeekBar || v is EditText || v is Button) {
                if (v !in always) v.isEnabled = !locked
            } else if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
    }

    private val poll = object : Runnable {
        override fun run() {
            val running = RenderBus.running
            progress.progress = RenderBus.percent
            val err = RenderBus.error
            statusTv.text = if (!running && err != null) "Gagal/berhenti: $err" else RenderBus.text.ifEmpty { "Siap." }
            btnRender.isEnabled = !running
            preview.onRenderRunning(running)
            if (running != keepOn) {
                keepOn = running
                if (running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            val job = !running && RenderJob.exists(this@MainActivity)
            if (job != jobShown) {
                jobShown = job
                btnResume.visibility = if (job) View.VISIBLE else View.GONE
                btnDiscard.visibility = if (job) View.VISIBLE else View.GONE
                if (job) updateJobInfo()
            }
            btnCancel.visibility = if (running) View.VISIBLE else View.GONE
            val res = RenderBus.result
            btnOpen.visibility = if (!running && res != null) View.VISIBLE else View.GONE
            if (!running && res != null && res != shownResult) {
                shownResult = res
                Toast.makeText(this@MainActivity, "Render selesai", Toast.LENGTH_LONG).show()
            }
            handler.postDelayed(this, 500)
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (::preview.isInitialized && preview.isFullscreen) preview.exitFullscreen() else super.onBackPressed()
    }

    override fun onPause() {
        saveNow()
        preview.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        preview.onResume()
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        preview.release()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (ignored: Exception) {
        }
        val name = uri.lastPathSegment ?: "dipilih"
        when (requestCode) {
            1 -> { coverUri = uri; coverInfo.text = "Cover: $name" }
            2 -> {
                audioUri = uri
                audioDur = AudioPipeline.durationSec(this, uri)
                audioInfo.text = "Lagu: $name (" + String.format("%.1f", audioDur) + " dtk)"
                cMode.setSelection(1)
            }
            3 -> {
                try {
                    lrcText = contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
                    lrcName = name
                    val parsed = Lrc.parse(lrcText)
                    val nRoman = parsed.count { it.roman != null }
                    lrcInfo.text = "Lirik: $name (" + parsed.size + " baris" +
                        (if (nRoman > 0) ", $nRoman punya transliterasi" else ", tanpa transliterasi") + ")"
                } catch (e: Exception) {
                    lrcInfo.text = "Lirik gagal dibaca"
                }
            }
            4 -> { vinylUri = uri; vinylInfo.text = "Vinyl: $name" }
            5 -> { fontLyric = uri; updateFontInfo() }
            6 -> { fontTitle = uri; updateFontInfo() }
            7 -> { fontArtist = uri; updateFontInfo() }
            8 -> { fontAlt = uri; updateFontInfo() }
        }
        settingChanged()
    }

    private fun num(e: EditText, def: Double): Double = e.text.toString().trim().toDoubleOrNull() ?: def

    private fun buildConfig(): RenderConfig? {
        val cv = coverUri
        if (cv == null) {
            Toast.makeText(this, "Pilih cover dulu", Toast.LENGTH_SHORT).show()
            return null
        }
        val c = RenderConfig()
        c.cover = cv
        c.audio = audioUri
        c.vinyl = vinylUri
        c.lrc = lrcText
        c.title = etTitle.text.toString()
        c.artist = etArtist.text.toString()
        c.ratio = cRatio.selectedItemPosition
        c.res = intArrayOf(1080, 1440, 2160)[cRes.selectedItemPosition]
        c.fps = intArrayOf(24, 30, 60)[cFps.selectedItemPosition]
        c.codecPref = cCodec.selectedItemPosition
        c.bgScale = intArrayOf(4, 2, 1)[cBgScale.selectedItemPosition]
        c.includeAudio = cInc.selectedItemPosition == 0
        c.force = cForce.selectedItemPosition == 0
        c.inputMode = cInput.selectedItemPosition
        c.encoderPref = cEnc.selectedItemPosition
        c.swPreset = cPreset.selectedItemPosition
        c.crf = sCrf.value.toInt()
        c.bitrateMbps = sBitrate.value.toInt()
        c.start = max(0.0, num(etStart, 0.0))
        var dur = num(etDur, 0.0)
        if (dur <= 0.0) dur = if (audioUri != null && audioDur > 0) max(1.0, Math.floor(audioDur - c.start)) else 10.0
        c.full = cFull.selectedItemPosition == 1
        c.ending = cEn.selectedItemPosition == 1
        if (c.full && c.ending && audioUri != null && c.start + dur >= audioDur - 1.5) dur += sTail.value
        c.dur = dur
        c.musicMode = cMode.selectedItemPosition == 1 && audioUri != null
        c.mesh = cSrc.selectedItemPosition == 0
        c.style = cStyle.selectedItemPosition
        c.sens = sSens.value
        c.speed = sSpeed.value
        c.sat = sSat.value
        c.bri = sBri.value / 100.0
        c.exp = sExp.value
        c.con = sCon.value / 100.0
        c.vib = sVib.value / 100.0
        c.off = num(etOff, 0.0)
        c.gap = num(etGap, 6.0)
        c.flatLines = cPl.selectedItemPosition == 0
        c.bgv = cBgv.selectedItemPosition != 1
        c.bgAlways = cBgv.selectedItemPosition == 2
        c.hs = cHs.selectedItemPosition
        c.roman = cRoman.selectedItemPosition
        c.dots = cDots.selectedItemPosition == 0
        c.left = cAl.selectedItemPosition == 1
        c.glow = cGl.selectedItemPosition == 1
        c.fx = cFx.selectedItemPosition
        c.vrpm = sRpm.value
        c.vinylScale = sVsz.value
        c.vout = sVout.value
        c.lsz = sLsz.value
        c.tsz = sTsz.value
        c.marquee = cMq.selectedItemPosition == 0
        c.mqSpeed = sMqSpd.value
        c.mqPause = sMqPause.value
        c.fin = sFin.value
        c.hold = sHold.value
        c.fontLyric = fontLyric
        c.fontTitle = fontTitle
        c.fontArtist = fontArtist
        c.fontAlt = fontAlt
        return c
    }

    private fun updateJobInfo() {
        Thread {
            var txt = "Lanjutkan render terputus"
            try {
                val c = RenderJob.loadCfg(this)
                if (c != null) {
                    val n = ceil(c.dur * c.fps).toInt()
                    val s = RenderJob.savedFrames(this, c.fps)
                    if (n > 0) txt += " (±" + (s * 100L / n).toInt() + "%)"
                }
            } catch (ignored: Exception) {
            }
            runOnUiThread { btnResume.text = txt }
        }.start()
    }

    private fun resumeJob() {
        val c = RenderJob.loadCfg(this)
        if (c == null) {
            Toast.makeText(this, "Data render tersimpan rusak, tidak bisa dilanjutkan", Toast.LENGTH_LONG).show()
            return
        }
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }
        RenderBus.config = c
        RenderBus.resume = true
        RenderBus.error = null
        RenderBus.result = null
        shownResult = null
        statusTv.text = "Melanjutkan…"
        startForegroundService(Intent(this, RenderService::class.java))
    }

    private fun discardJob() {
        AlertDialog.Builder(this)
            .setTitle("Buang render tersimpan?")
            .setMessage("Progres yang tersimpan dihapus dan tidak bisa dilanjutkan lagi.")
            .setNegativeButton("Batal", null)
            .setPositiveButton("Buang") { _, _ ->
                Thread {
                    try { RenderJob.discardOut(this); RenderJob.clear(this) } catch (ignored: Exception) {}
                }.start()
            }
            .show()
    }

    private fun askBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null && pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Sudah diizinkan tanpa batasan baterai", Toast.LENGTH_LONG).show()
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).setData(Uri.parse("package:$packageName")))
        } catch (ex: Exception) {
            try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (ignored: Exception) {}
        }
    }

    private fun startRender() {
        val c = buildConfig() ?: return
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }
        val long = Math.round(c.res * 16.0 / 9.0 / 2.0) * 2
        val dims = when (c.ratio) { 0 -> "${long}x${c.res}"; 1 -> "${c.res}x$long"; else -> "${c.res}x${c.res}" }
        AlertDialog.Builder(this)
            .setTitle("Mulai render?")
            .setMessage("$dims @ ${c.fps} fps, durasi ${"%.0f".format(c.dur)} dtk, bitrate maks ${c.bitrateMbps} Mbps" +
                (if (jobShown) "\n\nPerhatian: render terputus yang tersimpan akan dibuang." else ""))
            .setNegativeButton("Batal", null)
            .setPositiveButton("Mulai") { _, _ ->
                RenderBus.config = c
                RenderBus.error = null
                RenderBus.result = null
                shownResult = null
                statusTv.text = "Memulai…"
                startForegroundService(Intent(this, RenderService::class.java))
            }
            .show()
    }
}
