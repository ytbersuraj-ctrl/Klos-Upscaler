package com.example.upscaler

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.*
import android.net.Uri
import android.opengl.*
import android.opengl.GLES20.*
import android.os.*
import android.provider.MediaStore
import android.view.Surface
import android.view.WindowManager
import android.widget.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {
    private var uri: Uri? = null
    private var busy = false
    private lateinit var status: TextView

    private lateinit var bar: ProgressBar
    private var mode = 0
    private var res = 2
    private var quality = 1
    private var codec = 0
    private var lut: ByteArray? = null
    private var lutSize = 0
    private var lutMix = 100
    private var bright = 50
    private var contrast = 50
    private var saturation = 50
    private var sharp = 50
    private var mute = false
    private val sizes = intArrayOf(0, 720, 1080, 1440, 2160, 4320)

    private fun shape(vararg c: Int) = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, c).apply { cornerRadius = 36f }

    private fun label(t: String, color: String, size: Float) = TextView(this).apply {
        text = t; textSize = size; setTextColor(Color.parseColor(color)); setPadding(8, 32, 8, 12)
    }

    private fun chips(box: LinearLayout, title: String, names: List<String>, start: Int, color: String, pick: (Int) -> Unit) {
        box.addView(label(title, color, 16f))
        val row = LinearLayout(this)
        val all = ArrayList<Button>()
        fun paint(n: Int) = all.forEachIndexed { i, v ->
            v.background = shape(Color.parseColor(if (i == n) color else "#2A2F45"), Color.parseColor(if (i == n) color else "#2A2F45"))
            v.setTextColor(if (i == n) Color.BLACK else Color.WHITE)
        }
        names.forEachIndexed { i, name ->
            val v = Button(this)
            v.text = name
            v.isAllCaps = false
            v.setOnClickListener { pick(i); paint(i) }
            all.add(v)
            row.addView(v, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = 16 })
        }
        paint(start)
        box.addView(HorizontalScrollView(this).apply { addView(row) })
    }

    private fun slider(box: LinearLayout, name: String, start: Int, set: (Int) -> Unit) {
        val text = label("$name: $start", "#FFFFFF", 14f)
        val v = SeekBar(this)
        v.progress = start
        v.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(x: SeekBar, n: Int, user: Boolean) { set(n); text.text = "$name: $n" }
            override fun onStartTrackingTouch(x: SeekBar) {}
            override fun onStopTrackingTouch(x: SeekBar) {}
        })
        box.addView(text)
        box.addView(v)
    }

    private fun loadLut(u: Uri) {
        try {
            var n = 0
            val values = ArrayList<Float>()
            contentResolver.openInputStream(u)!!.bufferedReader().forEachLine { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts[0] == "LUT_3D_SIZE") n = parts[1].toInt()
                else if (parts.size == 3 && parts[0].toFloatOrNull() != null) parts.forEach { values.add(it.toFloat()) }
            }
            if (n < 2 || n > 129 || values.size != n * n * n * 3) throw RuntimeException("Not a 3D .cube LUT")
            val m = minOf(n, 33)
            val data = ByteArray(m * m * m * 3)
            fun pick(i: Int) = Math.round(i * (n - 1f) / (m - 1))
            for (blue in 0 until m) for (green in 0 until m) for (red in 0 until m) {
                val from = (pick(red) + pick(green) * n + pick(blue) * n * n) * 3
                val to = (green * m * m + blue * m + red) * 3
                for (k in 0..2) data[to + k] = (values[from + k].coerceIn(0f, 1f) * 255f).toInt().toByte()
            }
            lut = data
            lutSize = m
            status.text = "LUT loaded"
        } catch (e: Exception) {
            status.text = "Could not load LUT: ${e.message}"
        }
    }

    private fun big(box: LinearLayout, t: String, a: String, b: String, f: () -> Unit) {
        val v = Button(this)
        v.text = t
        v.textSize = 18f
        v.setTextColor(Color.WHITE)
        v.background = shape(Color.parseColor(a), Color.parseColor(b))
        v.setOnClickListener { f() }
        box.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 32 })
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(40, 40, 40, 80)
        box.addView(label("✨ Klos Upscaler", "#FF6EC7", 30f))
        big(box, "Import video", "#7B2FF7", "#2196F3") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("video/*"), 1)
        }
        chips(box, "Mode", listOf("Auto", "Movie", "Anime"), mode, "#FFB300") { mode = it }
        chips(box, "Resolution", listOf("Original", "720p", "1080p", "2K", "4K", "8K"), res, "#00E5FF") { res = it }
        chips(box, "Export quality", listOf("Small file", "Balanced", "Best"), quality, "#69F0AE") { quality = it }
        chips(box, "Export codec", listOf("H.264", "H.265"), codec, "#FF8A80") { codec = it }
        big(box, "Add LUT (.cube)", "#11998E", "#38EF7D") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 2)
        }
        big(box, "Remove LUT", "#434343", "#666666") { lut = null; lutSize = 0; status.text = "LUT removed" }
        slider(box, "LUT strength", lutMix) { lutMix = it }
        slider(box, "Brightness", bright) { bright = it }
        slider(box, "Contrast", contrast) { contrast = it }
        slider(box, "Saturation", saturation) { saturation = it }
        slider(box, "Sharpness", sharp) { sharp = it }
        val silent = CheckBox(this)
        silent.text = "Remove audio"
        silent.setTextColor(Color.WHITE)
        silent.setOnCheckedChangeListener { _, on -> mute = on }
        box.addView(silent)
        big(box, "Upscale and export", "#FF512F", "#DD2476") { start(mode, sizes[res]) }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        box.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 32 })
        status = label("Choose a video", "#FFFFFF", 16f)
        box.addView(status)
        val page = ScrollView(this)
        page.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor("#1A1035"), Color.parseColor("#0B1D33")))
        page.addView(box)
        setContentView(page)
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        val picked = data?.data ?: return
        if (res != RESULT_OK) return
        if (req == 2) loadLut(picked) else { uri = picked; status.text = "Video ready" }
    }

    private fun say(s: String) = runOnUiThread { status.text = s }

    private fun start(choice: Int, target: Int) {
        val u = uri
        if (u == null) { say("Import a video first"); return }
        if (busy) return
        busy = true
        say("Starting...")
        Thread {
            val temp = File(cacheDir, "out.mp4")
            try {
                say("Analysing video...")
                look = analyse(u)
                val anime = if (choice == 0) look.anime else choice == 2
                say(if (anime) "Anime pipeline" else "Movie pipeline")
                val audio = render(u, temp, anime, target)
                say("Saved: " + save(temp) + if (audio) "" else " (no audio)")
            } catch (e: Exception) {
                say("Failed: $e")
            } finally {
                temp.delete()
                runOnUiThread { busy = false }
            }
        }.start()
    }

    private fun save(temp: File): String {
        val name = "Upscaled_${System.currentTimeMillis()}.mp4"
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues()
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/Upscaler")
            val dest = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v)!!
            contentResolver.openOutputStream(dest)!!.use { out -> temp.inputStream().use { it.copyTo(out) } }
            return "Movies/Upscaler/$name"
        }
        val file = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), name)
        temp.copyTo(file, true)
        return file.absolutePath
    }

    class Look(val anime: Boolean, val noise: Float, val black: Float, val white: Float, val vibrance: Float)
    private var look = Look(false, 0.04f, 0f, 1f, 0f)

    private fun analyse(u: Uri): Look {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(this, u)
            val ms = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
            val histogram = IntArray(256)
            var count = 0
            var flat = 0
            var strong = 0
            var small = 0
            var noise = 0.0
            var colour = 0.0
            for (f in 1..5) {
                val frame = reader.getFrameAtTime(ms * 1000 * f / 6, MediaMetadataRetriever.OPTION_CLOSEST) ?: continue
                val w = minOf(frame.width, 384)
                val h = minOf(frame.height, 384)
                val px = IntArray(w * h)
                frame.getPixels(px, 0, w, (frame.width - w) / 2, (frame.height - h) / 2, w, h)
                fun luma(c: Int) = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                for (y in 0 until h) for (x in 0 until w - 1) {
                    val c = px[y * w + x]
                    val l = luma(c)
                    val d = Math.abs(l - luma(px[y * w + x + 1]))
                    histogram[l]++
                    count++
                    if (d < 3) flat++
                    if (d > 40) strong++
                    if (d < 12) { small++; noise += d }
                    val hi = maxOf(Color.red(c), Color.green(c), Color.blue(c))
                    val lo = minOf(Color.red(c), Color.green(c), Color.blue(c))
                    if (hi > 0) colour += (hi - lo).toDouble() / hi
                }
                frame.recycle()
            }
            if (count == 0) return look
            fun percentile(share: Float): Float {
                var sum = 0
                for (i in 0..255) { sum += histogram[i]; if (sum >= count * share) return i / 255f }
                return 1f
            }
            val sat = (colour / count).toFloat()
            val anime = flat > count * 0.6 && strong > count * 0.015 && sat > 0.25f
            val grain = (0.02 + noise / maxOf(small, 1) / 255 * 3).toFloat().coerceIn(0.025f, 0.1f)
            return Look(anime, grain, percentile(0.01f).coerceAtMost(0.07f), percentile(0.99f).coerceAtLeast(0.92f),
                (0.45f - sat).coerceIn(0f, 0.25f))
        } finally {
            reader.release()
        }
    }

    private fun track(x: MediaExtractor, type: String): Int {
        for (i in 0 until x.trackCount) {
            if (x.getTrackFormat(i).getString(MediaFormat.KEY_MIME)!!.startsWith(type)) return i
        }
        return -1
    }

    private fun render(u: Uri, out: File, anime: Boolean, target: Int): Boolean {
        val video = MediaExtractor()
        video.setDataSource(this, u, null)
        val vt = track(video, "video/")
        video.selectTrack(vt)
        val input = video.getTrackFormat(vt)
        val rawW = input.getInteger(MediaFormat.KEY_WIDTH)
        val rawH = input.getInteger(MediaFormat.KEY_HEIGHT)
        val duration = if (input.containsKey(MediaFormat.KEY_DURATION)) input.getLong(MediaFormat.KEY_DURATION) else 0L
        val rot = if (input.containsKey("rotation-degrees")) input.getInteger("rotation-degrees") else 0
        var w = if (rot % 180 == 0) rawW else rawH
        var h = if (rot % 180 == 0) rawH else rawW
        val scale = if (target == 0) 1f else maxOf(1f, target.toFloat() / minOf(w, h))
        w = Math.round(w * scale / 8) * 8
        h = Math.round(h * scale / 8) * 8

        val sound = MediaExtractor()
        sound.setDataSource(this, u, null)
        var at = track(sound, "audio/")
        if (mute) at = -1
        if (at >= 0 && sound.getTrackFormat(at).getString(MediaFormat.KEY_MIME) != "audio/mp4a-latm") at = -1

        val mime = if (codec == 1) "video/hevc" else "video/avc"
        val format = MediaFormat.createVideoFormat(mime, w, h)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        val enc = MediaCodec.createEncoderByType(mime)
        val caps = enc.codecInfo.getCapabilitiesForType(mime).videoCapabilities
        if (!caps.isSizeSupported(w, h)) {
            enc.release()
            throw RuntimeException("This phone cannot export ${w}x$h. Choose a lower resolution.")
        }
        val bits = (w.toLong() * h * 30 * floatArrayOf(0.08f, 0.15f, 0.25f)[quality]).toLong()
        format.setInteger(MediaFormat.KEY_BIT_RATE, caps.bitrateRange.clamp(minOf(bits, 100000000L).toInt()))
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val encSurface = enc.createInputSurface()

        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1)
        val configs = arrayOfNulls<EGLConfig>(1)
        EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, EGL14.EGL_NONE), 0, configs, 0, 1, IntArray(1), 0)
        val context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val window = EGL14.eglCreateWindowSurface(display, configs[0], encSurface, intArrayOf(EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(display, window, window, context)

        val program = glCreateProgram()
        for ((type, src) in listOf(GL_VERTEX_SHADER to VERTEX, GL_FRAGMENT_SHADER to fragment(anime))) {
            val s = glCreateShader(type)
            glShaderSource(s, src)
            glCompileShader(s)
            val ok = IntArray(1)
            glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw RuntimeException(glGetShaderInfoLog(s))
            glAttachShader(program, s)
        }
        glLinkProgram(program)
        glUseProgram(program)
        glUniform2f(glGetUniformLocation(program, "px"), 1f / rawW, 1f / rawH)
        val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        quad.put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0)
        val pos = glGetAttribLocation(program, "a")
        glEnableVertexAttribArray(pos)
        glVertexAttribPointer(pos, 2, GL_FLOAT, false, 0, quad)

        fun set(n: String, value: Float) = glUniform1f(glGetUniformLocation(program, n), value)
        set("bright", (bright - 50) / 200f)
        set("contrast", 0.5f + contrast / 100f)
        set("sat", saturation / 50f)
        set("sharp", sharp / 50f)
        set("lutMix", lutMix / 100f)
        set("n", if (lut == null) 0f else lutSize.toFloat())
        set("noise", look.noise)
        set("black", look.black)
        set("white", look.white)
        set("vibrance", look.vibrance)
        glUniform1i(glGetUniformLocation(program, "lut"), 1)
        lut?.let { data ->
            val table = IntArray(1)
            glGenTextures(1, table, 0)
            glActiveTexture(GL_TEXTURE1)
            glBindTexture(GL_TEXTURE_2D, table[0])
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGB, lutSize * lutSize, lutSize, 0, GL_RGB,
                GL_UNSIGNED_BYTE, ByteBuffer.wrap(data))
            glActiveTexture(GL_TEXTURE0)
        }
        val ids = IntArray(1)
        glGenTextures(1, ids, 0)
        val oes = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        glBindTexture(oes, ids[0])
        glTexParameteri(oes, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(oes, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(oes, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        val frame = Semaphore(0)
        val texture = SurfaceTexture(ids[0])
        texture.setOnFrameAvailableListener { frame.release() }
        val decSurface = Surface(texture)
        val dec = MediaCodec.createDecoderByType(input.getString(MediaFormat.KEY_MIME)!!)
        dec.configure(input, decSurface, null, 0)

        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var outVideo = -1
        var outAudio = -1
        val info = MediaCodec.BufferInfo()
        val packet = MediaCodec.BufferInfo()
        val matrix = FloatArray(16)

        fun drain(end: Boolean) {
            while (true) {
                val o = enc.dequeueOutputBuffer(packet, 10000)
                if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!end) return
                } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outVideo = muxer.addTrack(enc.outputFormat)
                    if (at >= 0) outAudio = muxer.addTrack(sound.getTrackFormat(at))
                    muxer.start()
                } else if (o >= 0) {
                    if (packet.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) packet.size = 0
                    if (packet.size > 0) muxer.writeSampleData(outVideo, enc.getOutputBuffer(o)!!, packet)
                    enc.releaseOutputBuffer(o, false)
                    if (packet.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }

        try {
            enc.start()
            dec.start()
            var inputDone = false
            var done = false
            var count = 0
            while (!done) {
                if (!inputDone) {
                    val i = dec.dequeueInputBuffer(10000)
                    if (i >= 0) {
                        val n = video.readSampleData(dec.getInputBuffer(i)!!, 0)
                        if (n < 0) {
                            dec.queueInputBuffer(i, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(i, 0, n, video.sampleTime, 0)
                            video.advance()
                        }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, 10000)
                if (o >= 0) {
                    val draw = info.size > 0
                    done = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val time = info.presentationTimeUs
                    dec.releaseOutputBuffer(o, draw)
                    if (draw) {
           
