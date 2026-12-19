package io.github.solvai.pocketcompanion

import io.github.solvai.pocketcompanion.databinding.ActivityCompanionBinding
import ai.guiji.duix.sdk.client.Constant
import ai.guiji.duix.sdk.client.DUIX
import ai.guiji.duix.sdk.client.loader.ModelInfo
import ai.guiji.duix.sdk.client.VirtualModelUtil
import ai.guiji.duix.sdk.client.render.DUIXRenderer
import ai.guiji.duix.sdk.client.thread.RenderThread
import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ContentValues
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.opengl.GLSurfaceView
import android.os.Build
import android.net.Uri
import android.os.Environment
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

class CompanionActivity : AppCompatActivity(), ChatClient.Listener, SettingsSheet.Listener, StreamingAsr.Listener {

    private lateinit var binding: ActivityCompanionBinding
    private var renderer: DUIXRenderer? = null
    @Volatile private var pendingAvatarFrameCapture = false
    private var duix: DUIX? = null
    private var server: LlamaServer? = null
    private var client: ChatClient? = null
    private var mic: MicRecorder? = null
    private var asr: StreamingAsr? = null
    private var liveMode = false
    private var pendingLiveStart = false
    private var liveMicFailures = 0
    private val player = LipSyncPlayer { duix }
    private lateinit var speech: SpeechQueue
    private lateinit var settings: SettingsSheet
    private val rawMicCapture = ByteArrayOutputStream()
    private var rawMicCaptureActive = false
    private val REQUEST_WAV_ASR = 3
    private lateinit var prefs: SharedPreferences
    private lateinit var avatar: AvatarOption
    private lateinit var voiceChoice: VoiceOption
    private var promptTemplate = Persona.DEFAULT
    private var supertonic: SupertonicVoice? = null
    private var switching = false
    @Volatile private var avatarMotionCount = 0
    private val motionTriggeredForResponse = AtomicBoolean(true)

    private val ui = Handler(Looper.getMainLooper())
    private val fadeCaptions = Runnable { setCaptionsVisible(false) }
    @Volatile private var responding = false
    @Volatile private var pendingSubtitles: List<SubtitleChunk>? = null
    private var ready = false
    private var attachment: ByteArray? = null
    private var imageSide = MAX_IMAGE_SIDE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityCompanionBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Diag.init(applicationContext)
        applyWindowInsets()

        prefs = getSharedPreferences("companion", MODE_PRIVATE)
        avatar = Catalog.avatar(prefs.getString(PREF_AVATAR, null))
        voiceChoice = Catalog.voice(prefs.getString(PREF_VOICE, null))
        val storedPrompt = prefs.getString(PREF_PROMPT, null)
        // Upgrade the original English starter prompt to the current Turkish companion persona.
        // Leave any other user-written custom prompt unchanged.
        val legacyPrompt = storedPrompt
            ?.removePrefix("\uFEFF")
            ?.trimStart()
            ?.startsWith("You are {name}, a warm, intelligent, playful and curious virtual companion.") == true
        promptTemplate = if (legacyPrompt) {
            prefs.edit().remove(PREF_PROMPT).apply()
            Diag.log("PROMPT migration: legacy English prompt replaced with Turkish default")
            Persona.DEFAULT
        } else {
            Diag.log("PROMPT startup: stored=${storedPrompt != null}, chars=${storedPrompt?.length ?: 0}")
            Persona.normalize(storedPrompt)
        }
        showCompanionName()
        settings = SettingsSheet(this, binding, this)
        binding.btnSettings.setOnClickListener { settings.show(avatar, voiceChoice, promptTemplate) }

        speech = SpeechQueue(
            player,
            onDrained = { runOnUiThread { onSpeechDrained() } },
            onSentence = { pendingSubtitles = it },
        )

        binding.glTextureView.setEGLContextClientVersion(GL_CONTEXT_VERSION)
        binding.glTextureView.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        binding.glTextureView.isOpaque = false
        renderer = DUIXRenderer(this, binding.glTextureView)
        binding.glTextureView.setRenderer(renderer)
        binding.glTextureView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY

        setUpInput()
        warnIfLowMemory()
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
            intent?.getBooleanExtra("captureAvatarFrames", false) == true) {
            pendingAvatarFrameCapture = true
        }
        Thread { prepare() }.start()
    }

    override fun onStop() {
        super.onStop()
        pendingLiveStart = false
        if (liveMode) {
            stopLiveMode()
        } else {
            mic?.let { recorder ->
                mic = null
                recorder.stop()
            }
            asr?.cancel()
            endListening()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        liveMode = false
        pendingLiveStart = false
        ui.removeCallbacksAndMessages(null)
        mic?.let { recorder ->
            mic = null
            recorder.stop()
        }
        asr?.release()
        client?.shutdown()
        server?.stop()
        Thread {
            speech.shutdown()
            supertonic?.release()
            runOnUiThread { duix?.release() }
        }.start()
    }

    /** Debug builds only, driven over adb, e.g. `am start -n io.github.solvai.pocketcompanion/.CompanionActivity --es say "hello"`. */
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (intent?.getBooleanExtra("exportMask", false) == true) {
            Toast.makeText(
                this,
                if (debuggable) "Maske komutu alındı; dosya aranıyor."
                else "Maske komutu alındı ama bu APK debug değil.",
                Toast.LENGTH_LONG
            ).show()
        }
        if (!debuggable || intent == null) return
        if (intent.getBooleanExtra("exportMask", false)) exportAvatarMask()
        if (intent.getBooleanExtra("captureAvatarFrames", false)) {
            pendingAvatarFrameCapture = true
            ui.postDelayed({ startPendingAvatarFrameCapture() }, 1000L)
        }
        if (intent.getBooleanExtra("openSettings", false)) settings.show(avatar, voiceChoice, promptTemplate)
        if (intent.getBooleanExtra("scrollSettings", false)) {
            binding.settingsScroll.post { binding.settingsScroll.fullScroll(View.FOCUS_DOWN) }
        }
        intent.getStringExtra("pickAvatar")?.let { onAvatarPicked(Catalog.avatar(it)) }
        intent.getStringExtra("pickVoice")?.let { onVoicePicked(Catalog.voice(it)) }
        intent.getStringExtra("prompt")?.let { onPromptSaved(it) }
        intent.getIntExtra("imageSide", 0).takeIf { it > 0 }?.let { imageSide = it }
        intent.getStringExtra("image")?.let { path ->
            val (bitmap, jpeg) = decodeForModel(ImageDecoder.createSource(File(path)))
            showAttachment(bitmap, jpeg)
        }
        intent.getStringExtra("say")?.let { if (client != null) sendMessage(it, "intent") }
        if (intent.hasExtra("recordAudio")) {
            DemoAudio.dir = if (intent.getBooleanExtra("recordAudio", false)) File(getExternalFilesDir(null), "demo") else null
        }
        val userVoice = intent.getIntExtra("userVoice", -1)
        intent.getStringExtra("speakAsUser")?.let { text -> Thread { sendSynthesizedVoice(text) }.start() }
        intent.getStringExtra("ttsBench")?.let { threads -> Thread { benchmarkVoice(threads) }.start() }
    }

    private fun startPendingAvatarFrameCapture() {
        if (!pendingAvatarFrameCapture || duix == null || isFinishing) return
        val activeRenderer = renderer ?: return
        pendingAvatarFrameCapture = false
        Toast.makeText(this, "Avatar kareleri kaydediliyor: yaklaşık 20 saniye", Toast.LENGTH_LONG).show()
        activeRenderer.captureContactSheet(20, 1000L, object : DUIXRenderer.FrameCaptureListener {
            override fun onCaptured(contactSheet: Bitmap) {
                runOnUiThread {
                    try {
                        val uri = saveAvatarFrameSheet(contactSheet)
                        Diag.log("AVATAR FRAME CAPTURE saved=$uri size=${contactSheet.width}x${contactSheet.height}")
                        Toast.makeText(this@CompanionActivity,
                            "20 kare kaydedildi: İndirilenler/PocketCompanion",
                            Toast.LENGTH_LONG).show()
                    } catch (e: Exception) {
                        Diag.log("AVATAR FRAME CAPTURE save error=${e.message}")
                        Toast.makeText(this@CompanionActivity,
                            "Kare görseli kaydedilemedi: ${e.message}", Toast.LENGTH_LONG).show()
                    } finally {
                        contactSheet.recycle()
                    }
                }
            }

            override fun onError(message: String) {
                runOnUiThread {
                    Diag.log("AVATAR FRAME CAPTURE error=$message")
                    Toast.makeText(this@CompanionActivity, message, Toast.LENGTH_LONG).show()
                }
            }
        })
    }

    private fun saveAvatarFrameSheet(bitmap: Bitmap): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "avatar-frames-${System.currentTimeMillis()}.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PocketCompanion")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("İndirilenler/PocketCompanion klasörüne kayıt açılamadı")
        try {
            contentResolver.openOutputStream(uri)?.use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw IOException("PNG görseli oluşturulamadı")
                }
            } ?: throw IOException("Görsel dosyası açılamadı")
            contentResolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
            return uri
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    private fun exportAvatarMask() {
        Thread {
            try {
                val duixDir = getExternalFilesDir("duix")
                    ?: throw IOException("Duix klasörü bulunamadı")
                val modelRoot = File(duixDir, "model")
                val report = StringBuilder()
                report.append("POCKETCOMPANION — 11 AVATAR MODEL TARAMASI\n")
                report.append("Model kökü: ${modelRoot.absolutePath}\n")
                report.append("Tarama salt okunurdur; hiçbir dosya indirilmez, silinmez veya değiştirilmez.\n")
                report.append("Not: Dosya tanımları SDK'nın yüklediği hareket sayısıyla aynı şey değildir. Aktif olmayan modellerin SDK runtime sayısı burada bilinemez.\n\n")

                fun inspectJson(file: File, label: String) {
                    report.append("  DOSYA: ${file.relativeTo(modelRoot).path}\n")
                    report.append("  Boyut: ${file.length()} byte\n")
                    if (file.length() == 0L || file.length() > 2_000_000L) {
                        report.append("  İçerik okunmadı (boş veya 2 MB üzeri).\n")
                        return
                    }
                    try {
                        val json = org.json.JSONObject(file.readText())
                        report.append("  JSON anahtarları: ")
                            .append(json.keys().asSequence().toList().joinToString(", ")).append("\n")
                        if (label == "SpecialAction.json") {
                            val interval = json.optJSONObject("duixAppointInterval")
                            val actions = interval?.optJSONArray("actions")
                            val silences = interval?.optJSONArray("silences")
                            report.append("  actions=${actions?.length() ?: 0}, silences=${silences?.length() ?: 0}\n")
                            if (actions != null) {
                                for (i in 0 until actions.length()) {
                                    val item = actions.optJSONObject(i)
                                    val name = item?.optString("name", "") ?: ""
                                    val range = item?.optJSONArray("action")
                                    val a = range?.optInt(0, -1) ?: -1
                                    val b = range?.optInt(1, -1) ?: -1
                                    report.append("    hareket[$i]: name=$name, aralık=$a..$b, geçerli=${name.isNotEmpty() && range?.length() == 2 && a < b}\n")
                                }
                            }
                        } else {
                            val ranges = json.optJSONArray("ranges")
                            val rangeObject = json.optJSONObject("ranges")
                            report.append("  ranges=${ranges?.length() ?: rangeObject?.length() ?: 0}, reverse=${json.optJSONArray("reverse")?.length() ?: 0}\n")
                        }
                    } catch (e: Exception) {
                        report.append("  JSON okunamadı: ${e.javaClass.simpleName}: ${e.message}\n")
                    }
                }

                fun scanModel(option: AvatarOption) {
                    val name = option.url.substringAfterLast('/').removeSuffix(".zip")
                    val mainDir = File(modelRoot, name)
                    val tempDir = File(File(modelRoot, "tmp"), name)
                    report.append("==================================================\n")
                    report.append("AVATAR: ${option.name} (${option.id}) — paket ${option.sizeMb} MB\n")
                    report.append("Model klasörü: mevcut=${mainDir.isDirectory}, yol=${mainDir.absolutePath}\n")
                    report.append("SDK kontrolündeki tmp klasörü: mevcut=${tempDir.exists()}, klasör=${tempDir.isDirectory}\n")
                    report.append("VirtualModelUtil.checkModel eşdeğeri (iki konum da var): ${mainDir.exists() && tempDir.exists()}\n")
                    if (!mainDir.isDirectory) {
                        report.append("DURUM: model klasörü bulunamadı; bu avatar bu telefonda kurulu görünmüyor.\n\n")
                        return
                    }

                    var files = 0
                    var bytes = 0L
                    var unreadable = 0
                    val found = linkedMapOf<String, MutableList<File>>()
                    val wanted = setOf("specialaction.json", "cj", "config.j")
                    try {
                        mainDir.walkTopDown().maxDepth(7).onEnter { dir ->
                            dir == mainDir || dir.relativeTo(mainDir).path.count { it == File.separatorChar } < 7
                        }.forEach { file ->
                            if (file.isFile) {
                                files++
                                bytes += file.length()
                                if (file.name.lowercase() in wanted) {
                                    found.getOrPut(file.name.lowercase()) { mutableListOf() }.add(file)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        unreadable++
                        report.append("Dosya ağacı tarama hatası: ${e.javaClass.simpleName}: ${e.message}\n")
                    }
                    report.append("Bulunan dosya sayısı (en fazla 7 seviye): $files; toplam boyut: $bytes byte; tarama hatası: $unreadable\n")
                    for (key in listOf("specialaction.json", "cj", "config.j")) {
                        val matches = found[key].orEmpty()
                        report.append("  ${key}: ${matches.size} adet\n")
                        if (matches.isEmpty()) report.append("    BULUNAMADI\n")
                        matches.take(4).forEach { file ->
                            inspectJson(file, if (key == "specialaction.json") "SpecialAction.json" else key)
                        }
                        if (matches.size > 4) report.append("    ... ${matches.size - 4} ek dosya listelenmedi.\n")
                    }
                    val rootSpecial = File(mainDir, "SpecialAction.json")
                    report.append("SDK beklenen kök SpecialAction.json: mevcut=${rootSpecial.isFile}\n")
                    if (mainDir.length() > 0L) report.append("Klasör var; dosyaların tamamının SDK için yeterli olduğu yalnızca bu taramayla garanti edilemez.\n")
                    report.append("\n")
                }

                if (!modelRoot.isDirectory) {
                    report.append("HATA: model ana klasörü bulunamadı.\n")
                } else {
                    Catalog.avatars.forEach { option ->
                        runCatching { scanModel(option) }.onFailure {
                            report.append("AVATAR TARAMA HATASI ${option.id}: ${it.javaClass.simpleName}: ${it.message}\n")
                        }
                    }
                    val base = File(modelRoot, "gj_dh_res")
                    val baseTmp = File(File(modelRoot, "tmp"), "gj_dh_res")
                    report.append("==================================================\nORTAK SDK KAYNAKLARI\n")
                    report.append("gj_dh_res: ${base.isDirectory}; tmp/gj_dh_res: ${baseTmp.exists()}\n")
                    if (base.isDirectory) {
                        val sample = runCatching { base.walkTopDown().maxDepth(3).filter { it.isFile }.take(12).toList() }.getOrDefault(emptyList())
                        report.append("Ortak kaynak örnekleri (en fazla 12):\n")
                        sample.forEach { report.append("  ${it.relativeTo(base).path} | ${it.length()} byte\n") }
                    }
                }

                report.append("\nAKTİF AVATAR: ${avatar.name} (${avatar.id})\n")
                report.append("Aktif avatarın SDK runtime hareket sayısı, INIT_READY sırasında pocketdiag.log içindeki 'AVATAR MOTIONS count' satırından doğrulanmalıdır.\n")
                val reportText = report.toString()
                Diag.log("MODEL_DIAGNOSTICS_BEGIN")
                Diag.log(reportText)
                Diag.log("MODEL_DIAGNOSTICS_END")
                val savedUri = runCatching { saveModelDiagnostics(reportText) }
                    .onFailure { Diag.log("MODEL_DIAGNOSTICS_SAVE_FAILED: ${it.stackTraceToString()}") }
                    .getOrNull()
                runOnUiThread {
                    androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("11 avatar model taraması")
                        .setMessage(reportText + "\n\n" + if (savedUri != null) "Rapor kaydedildi: İndirilenler/PocketCompanion/model-diagnostics-*.txt" else "Rapor kaydedilemedi; tanılama kaydına eklendi.")
                        .setNeutralButton("Kopyala") { _, _ ->
                            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("PocketCompanion 11 avatar taraması", reportText))
                            Toast.makeText(this, "Tarama raporu kopyalandı", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("Paylaş") { _, _ ->
                            if (savedUri != null) {
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_STREAM, savedUri)
                                    putExtra(Intent.EXTRA_SUBJECT, "PocketCompanion 11 avatar taraması")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                startActivity(Intent.createChooser(share, "Avatar tarama raporunu paylaş"))
                            } else {
                                Toast.makeText(this, "Rapor tanılama kaydına eklendi; Tanılama kaydını paylaş düğmesini kullan.", Toast.LENGTH_LONG).show()
                            }
                        }
                        .setPositiveButton("Tamam", null)
                        .show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("Teşhis hatası")
                        .setMessage("${e.javaClass.simpleName}: ${e.message}")
                        .setPositiveButton("Tamam", null)
                        .show()
                }
            }
        }.start()
    }

    private fun applyWindowInsets() {
        val gap = dp(12)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.tvStatus.updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = bars.top + gap }
            binding.btnSettings.updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = bars.top + gap }
            // The keyboard pushes the sheet up, so the instructions field stays visible while typing.
            binding.settingsSheet.updatePadding(bottom = max(bars.bottom, keyboard.bottom))
            binding.bottomArea.updatePadding(bottom = max(bars.bottom, keyboard.bottom) + gap)
            insets
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setUpInput() {
        binding.etMessage.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = updateActionIcon()
        })
        binding.etMessage.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEND) {
                sendTypedMessage()
                true
            } else {
                false
            }
        }
        binding.btnAttach.setOnClickListener { onAttachClicked() }
        binding.btnLive.setOnClickListener { toggleLiveMode() }
        binding.btnAction.setOnClickListener { if (ready) sendTypedMessage() }
        updateActionIcon()
    }

    private fun updateActionIcon() {
        val canSend = binding.etMessage.text.toString().isNotBlank() || attachment != null
        binding.btnAction.visibility = if (canSend) View.VISIBLE else View.GONE
        if (canSend) {
            binding.btnAction.setImageResource(R.drawable.ic_send)
            binding.btnAction.contentDescription = "Send"
        }
    }

    private fun prepare() {
        try {
            if (!VirtualModelUtil.checkBaseConfig(this)) {
                awaitAvatarDownload("Preparing the avatar engine") { callback ->
                    VirtualModelUtil.baseConfigDownload(this, BASE_CONFIG_URL, callback)
                }
            }
            ensureAvatarDownloaded(avatar)

            val modelDir = File(getExternalFilesDir(null), "llm")
            val model = File(modelDir, MODEL_FILE)
            val projector = File(modelDir, PROJECTOR_FILE)
            val supertonicDir = File(getExternalFilesDir(null), "tts/$SUPERTONIC_NAME")
            val asrDir = File(getExternalFilesDir(null), "asr/$ASR_NAME")
            val missing = listOf(model, projector) + SUPERTONIC_FILES.map { File(supertonicDir, it) } +
                StreamingAsr.FILES.map { File(asrDir, it) }
            if (missing.any { !it.exists() }) awaitDownloadConsent()

            download("Downloading her mind", MODEL_URL, model)
            download("Downloading her eyes", PROJECTOR_URL, projector)
            modelDir.listFiles()?.filter { it.name.endsWith(".gguf") && it.name != MODEL_FILE && it.name != PROJECTOR_FILE }
                ?.forEach { if (it.delete()) Diag.log("removed old model ${it.name}") }

            SUPERTONIC_FILES.forEach { download("Downloading her voice", "$SUPERTONIC_REPO/$it", File(supertonicDir, it)) }
            StreamingAsr.FILES.forEach { download("Downloading her ears", "$ASR_REPO/$it", File(asrDir, it)) }

            // The language model loads in its own process, alongside everything below.
            val llama = LlamaServer(this, model, projector).also { server = it }
            llama.start()

            showSetup("Waking her up", -1)
            initAvatar(avatar)

            showSetup("Finding her voice", -1)
            supertonic = SupertonicVoice(supertonicDir, TTS_THREADS).also { it.speakerId = voiceChoice.speakerId; speech.attachVoice(it) }

            showSetup("Opening her ears", -1)
            StreamingAsr.FILES.forEach { name ->
                val file = File(asrDir, name)
                Diag.log("ASR FILE: $name exists=${file.isFile} bytes=${if (file.isFile) file.length() else -1}")
            }
            val asrStart = System.currentTimeMillis()
            asr = StreamingAsr(asrDir, ASR_THREADS)
            Diag.log("SEDA live recognizer loaded in ${System.currentTimeMillis() - asrStart} ms")

            showSetup("Gathering her thoughts", -1)
            llama.awaitHealthy()

            client = ChatClient(llama.port, llama.apiKey, this).also { it.reset(instructions(avatar.name)) }
            onReady()
        } catch (e: Exception) {
            runOnUiThread {
                binding.tvSetup.text = "Setup failed: ${e.message}"
                binding.progress.visibility = View.INVISIBLE
            }
        }
    }

    /**
     * The first start downloads several gigabytes, so it waits for the user to agree, ideally on Wi-Fi.
     * Avatar files are fetched before this point; they are small next to the models.
     */
    private fun awaitDownloadConsent() {
        val agreed = CountDownLatch(1)
        val freeGb = (getExternalFilesDir(null)?.usableSpace ?: 0L) / 1e9
        runOnUiThread {
            binding.progress.visibility = View.INVISIBLE
            binding.tvSetup.text = if (freeGb < FIRST_DOWNLOAD_GB + 1) {
                "PocketCompanion needs about $FIRST_DOWNLOAD_GB GB of free space for its AI models, " +
                    "and this phone has %.1f GB free. Free up some space, then reopen the app.".format(freeGb)
            } else {
                "Everything runs on your phone. First, it needs to download about $FIRST_DOWNLOAD_GB GB of AI " +
                    "models (Wi-Fi recommended). After that, no internet connection is needed."
            }
            if (freeGb >= FIRST_DOWNLOAD_GB + 1) {
                binding.btnSetupAction.visibility = View.VISIBLE
                binding.btnSetupAction.setOnClickListener {
                    binding.btnSetupAction.visibility = View.GONE
                    binding.progress.visibility = View.VISIBLE
                    agreed.countDown()
                }
            }
        }
        agreed.await()
    }

    private fun onReady() {
        Diag.log("READY")
        runOnUiThread { finishSetup() }
    }

    private fun ensureAvatarDownloaded(option: AvatarOption) {
        if (VirtualModelUtil.checkModel(this, option.url)) return
        awaitAvatarDownload("Bringing ${option.name} here") { callback ->
            VirtualModelUtil.modelDownload(this, option.url, callback)
        }
    }

    override fun isDownloaded(option: AvatarOption): Boolean = VirtualModelUtil.checkModel(this, option.url)

    override fun onVoicePicked(option: VoiceOption) {
        voiceChoice = option
        prefs.edit().putString(PREF_VOICE, option.id).apply()
        supertonic?.speakerId = option.speakerId
        settings.selectVoice(option)
        interruptIfSpeaking()
        speech.speakNow(VOICE_SAMPLE)
    }

    /** New instructions take effect on a fresh conversation, so old replies don't pull her back. */
    private fun saveModelDiagnostics(report: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "model-diagnostics-${System.currentTimeMillis()}.txt")
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PocketCompanion")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("İndirilenler/PocketCompanion klasörüne kayıt oluşturulamadı")
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(report.toByteArray(Charsets.UTF_8)) }
                ?: throw IOException("Teşhis raporu dosyası açılamadı")
            contentResolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
            return uri
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    override fun onShareDiagnostics() {
        val file = Diag.file()
        if (file == null || !file.exists() || file.length() == 0L) {
            Toast.makeText(this, "Henüz tanılama kaydı bulunamadı", Toast.LENGTH_LONG).show()
            return
        }

        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "pocketdiag-${System.currentTimeMillis()}.log")
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/PocketCompanion"
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            val uri = contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                values
            ) ?: error("İndirilenler klasörüne kayıt oluşturulamadı")

            try {
                contentResolver.openOutputStream(uri)?.use { output ->
                    file.inputStream().use { input -> input.copyTo(output) }
                } ?: error("Kayıt dosyası açılamadı")

                val completed = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                contentResolver.update(uri, completed, null, null)
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null)
                throw e
            }

            Toast.makeText(
                this,
                "Tanılama kaydı İndirilenler/PocketCompanion klasörüne kaydedildi",
                Toast.LENGTH_LONG
            ).show()

            val shareUri = FileProvider.getUriForFile(
                this,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                file
            )
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, shareUri)
                putExtra(Intent.EXTRA_SUBJECT, "PocketCompanion tanılama kaydı")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(share, "Tanılama kaydını paylaş"))
        }.onFailure {
            Diag.log("DIAGNOSTICS EXPORT/SHARE FAILED: ${it.stackTraceToString()}")
            android.app.AlertDialog.Builder(this)
                .setTitle("Tanılama kaydı hatası")
                .setMessage(it.toString())
                .setPositiveButton("Tamam", null)
                .show()
        }
    }

    override fun onCaptureRawMic() {
        rawMicCapture.reset()
        rawMicCaptureActive = true
        Toast.makeText(this, "Hazır. LIVE boyunca en fazla 8 saniye kayıt alınacak.", Toast.LENGTH_LONG).show()
        Diag.log("RAW MIC capture armed: across LIVE sessions, max 8 seconds")
    }

    override fun onTestRawWav() {
        if (liveMode || mic != null) {
            Toast.makeText(this, "Önce canlı dinlemeyi durdur.", Toast.LENGTH_LONG).show()
            return
        }
        if (asr == null) {
            Toast.makeText(this, "SEDA henüz hazır değil.", Toast.LENGTH_LONG).show()
            return
        }
        val picker = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "audio/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(
            Intent.createChooser(picker, "WAV kaydını seç"),
            REQUEST_WAV_ASR
        )
    }


    private fun appendRawMicPcm(pcm: ByteArray) {
        if (!rawMicCaptureActive || pcm.isEmpty()) return
        val maxBytes = StreamingAsr.SAMPLE_RATE * 2 * 8
        val remaining = maxBytes - rawMicCapture.size()
        if (remaining > 0) rawMicCapture.write(pcm, 0, minOf(pcm.size, remaining))
        Diag.log("RAW MIC ACCUMULATED: bytes=" + rawMicCapture.size())
        if (rawMicCapture.size() >= maxBytes) flushRawMicCapture("8-second limit reached")
    }

    private fun flushRawMicCapture(reason: String) {
        if (!rawMicCaptureActive) return
        rawMicCaptureActive = false
        val pcm = rawMicCapture.toByteArray()
        rawMicCapture.reset()
        Diag.log("RAW MIC FLUSH: reason=" + reason + " bytes=" + pcm.size)
        if (pcm.isNotEmpty()) saveRawMicWav(pcm)
    }

    private fun saveRawMicWav(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        runCatching {
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt(36 + pcm.size)
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16)
            header.putShort(1)
            header.putShort(1)
            header.putInt(StreamingAsr.SAMPLE_RATE)
            header.putInt(StreamingAsr.SAMPLE_RATE * 2)
            header.putShort(2)
            header.putShort(16)
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(pcm.size)

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "mic-raw-${System.currentTimeMillis()}.wav")
                put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/PocketCompanion"
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("WAV dosyası oluşturulamadı")
            try {
                contentResolver.openOutputStream(uri)?.use { output ->
                    output.write(header.array())
                    output.write(pcm)
                } ?: error("WAV dosyası yazılamadı")
                contentResolver.update(
                    uri,
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    },
                    null,
                    null
                )
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null)
                throw e
            }
            Diag.log("RAW MIC WAV saved: bytes=${pcm.size}, seconds=${pcm.size / (StreamingAsr.SAMPLE_RATE * 2.0)}")
            Toast.makeText(
                this,
                "Ham mikrofon sesi İndirilenler/PocketCompanion klasörüne kaydedildi.",
                Toast.LENGTH_LONG
            ).show()
        }.onFailure {
            Diag.log("RAW MIC WAV EXPORT FAILED: ${it.stackTraceToString()}")
            Toast.makeText(this, "WAV kaydedilemedi: ${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onModelDiagnostics() {
        exportAvatarMask()
    }

    override fun onShowDiagnosticsHistory() {
        val files = Diag.files()
        if (files.isEmpty()) {
            Toast.makeText(this, "Henüz tanılama kaydı yok", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = files.map { file ->
            val active = if (Diag.isActive(file)) " · DEVAM EDİYOR" else ""
            "${file.name} · ${file.length() / 1024} KB$active"
        }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Tanılama geçmişi")
            .setItems(labels) { _, which -> showDiagnosticFile(files[which]) }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showDiagnosticFile(file: File) {
        val content = Diag.read(file)
        val scroll = android.widget.ScrollView(this)
        val text = android.widget.TextView(this).apply {
            setTextIsSelectable(true)
            setPadding(32, 24, 32, 24)
            textSize = 12f
            this.text = content.ifEmpty { "Kayıt boş veya okunamadı." }
        }
        scroll.addView(text)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(file.name)
            .setView(scroll)
            .setPositiveButton("Tümünü kopyala") { _, _ ->
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(file.name, content))
                Toast.makeText(this, "Kayıt kopyalandı", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Paylaş") { _, _ -> shareDiagnosticFile(file) }
            .setNegativeButton("Sil") { _, _ ->
                if (Diag.delete(file)) Toast.makeText(this, "Kayıt silindi", Toast.LENGTH_SHORT).show()
                else Toast.makeText(this, "Aktif kayıt silinemez", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun shareDiagnosticFile(file: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(this, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "PocketCompanion ${file.name}")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Tanılama kaydını paylaş"))
        }.onFailure {
            Toast.makeText(this, "Paylaşım hatası: ${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onPromptSaved(template: String) {
        promptTemplate = Persona.normalize(template)
        prefs.edit().apply {
            if (promptTemplate == Persona.DEFAULT) remove(PREF_PROMPT) else putString(PREF_PROMPT, promptTemplate)
        }.apply()
        Diag.log("prompt saved (${promptTemplate.length} chars)")
        interruptIfSpeaking()
        client?.reset(instructions(avatar.name))
        Toast.makeText(this, "Saved. ${avatar.name} starts fresh with these instructions.", Toast.LENGTH_SHORT).show()
    }

    private fun instructions(name: String) =
        "ÖNEMLİ KİMLİK BİLGİSİ: Sen $name adlı dijital yol arkadaşınısın. " +
        "Kullanıcının adı Yusuf. Yusuf'un adını sana daha önce bildirdi; bu kesin bilgidir. " +
        "Yusuf 'Beni tanıyor musun?' diye sorarsa 'Evet Yusuf, adını biliyorum; daha önce bana söylemiştin.' diye cevap ver. " +
        "Yusuf'un adını tekrar sorma; onu tanımadığını veya tanımak istediğini söyleme. " +
        "Yusuf'u yüzünden gördüğünü iddia etme; yalnızca kendisine önceden bildirilen adıyla tanı. " +
        "Bu kimlik bilgisi her mesajda ve uygulama yeniden açıldığında da geçerlidir. " +
        "Bu talimat aşağıdaki kişilik açıklamasından önceliklidir.\n\n" +
        Persona.render(promptTemplate, name) +
        "\n\nKESİN KİMLİK KURALI: Kullanıcının adı Yusuf'tur. " +
        "Bu bilgi doğrulanmıştır. 'Seni tanımıyorum' veya 'tanımak isterim' deme; Yusuf'a adıyla hitap et."

    /** Swaps the companion in place. The language model stays loaded; only her conversation restarts. */
    override fun onAvatarPicked(option: AvatarOption) {
        if (option.id == avatar.id || switching || !ready) return
        switching = true
        ready = false
        settings.hide()
        interruptIfSpeaking()
        binding.tvSetupName.text = option.name
        binding.tvSetup.text = "One moment"
        binding.progress.visibility = View.VISIBLE
        binding.setupPanel.animate().cancel()
        binding.setupPanel.alpha = 1f
        binding.setupPanel.visibility = View.VISIBLE
        setCaptionsVisible(false)

        Thread {
            val previous = avatar
            try {
                ensureAvatarDownloaded(option)
                showSetup("Waking her up", -1)
                val current = duix
                duix = null
                current?.releaseAndWait(AVATAR_RELEASE_TIMEOUT_MS)
                try {
                    initAvatar(option)
                } catch (e: IOException) {
                    initAvatar(previous)
                    throw e
                }
                avatar = option
                prefs.edit().putString(PREF_AVATAR, option.id).apply()
                runOnUiThread { showCompanionName() }
                client?.reset(instructions(option.name))
                onReady()
            } catch (e: Exception) {
                Diag.log("avatar switch failed: $e")
                runOnUiThread {
                    showCompanionName()
                    finishSetup()
                    Toast.makeText(this, "Couldn't load ${option.name}: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun showCompanionName() {
        binding.tvSetupName.text = avatar.name
        binding.etMessage.hint = "Message ${avatar.name}"
    }

    private fun finishSetup() {
        ready = true
        switching = false
        binding.etMessage.isEnabled = true
        binding.setupPanel.animate().alpha(0f).setDuration(350).withEndAction {
            binding.setupPanel.visibility = View.GONE
        }.start()
        binding.bottomArea.animate().alpha(1f).setDuration(350).start()
        binding.btnSettings.visibility = View.VISIBLE
        binding.btnSettings.animate().alpha(1f).setDuration(350).start()
    }


    private fun testSelectedWav(uri: Uri) {
        if (liveMode || mic != null) {
            Toast.makeText(this, "Canlı mikrofon açıkken WAV testi yapılamaz.", Toast.LENGTH_LONG).show()
            return
        }

        val recognizer = asr
        if (recognizer == null) {
            Toast.makeText(this, "SEDA tanıyıcısı hazır değil.", Toast.LENGTH_LONG).show()
            return
        }

        Thread {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalArgumentException("Dosya okunamadı.")
                require(bytes.size <= 10 * 1024 * 1024) {
                    "WAV dosyası 10 MB sınırını aşıyor."
                }

                val samples = readTestWav(bytes)
                Diag.log("WAV ASR TEST START samples=${samples.size} seconds=${samples.size / 16000.0}")
                logWavAudioProfile(samples)

                var balancedText = ""
                val balancedDone = java.util.concurrent.CountDownLatch(1)

                val testListener = object : StreamingAsr.Listener {
                    override fun onHeardSoFar(text: String) {
                        if (text.isNotBlank()) Diag.log("WAV ASR PARTIAL: $text")
                    }

                    override fun onHeard(text: String) {
                        balancedText = text
                        Diag.log("WAV ASR BALANCED RESULT: ${text.ifBlank { "(boş)" }}")
                        balancedDone.countDown()
                    }
                }

                // 1. Mevcut canlı SEDA
                recognizer.start(testListener, autoEndpoint = false)
                var offset = 0
                while (offset < samples.size) {
                    val end = minOf(offset + 1600, samples.size)
                    recognizer.accept(samples.copyOfRange(offset, end))
                    offset = end
                }
                recognizer.finish()

                if (!balancedDone.await(90, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw IllegalStateException("Balanced SEDA sonucu 90 saniyede tamamlanmadı.")
                }

                val modelDir = File(getExternalFilesDir(null), "asr/$ASR_NAME")

                // 2. Greedy kontrolü
                val greedyOutcome = runCatching {
                    Diag.log("WAV GREEDY TEST START")
                    GreedyWavDiagnostic.recognize(modelDir, samples, ASR_THREADS)
                }
                val greedyText = greedyOutcome.getOrNull().orEmpty()
                if (greedyOutcome.isSuccess) {
                    Diag.log("WAV GREEDY RESULT: ${greedyText.ifBlank { "(boş)" }}")
                } else {
                    Diag.log("WAV GREEDY ERROR: ${greedyOutcome.exceptionOrNull()?.stackTraceToString()}")
                }

                // 3. LM kapalı Beam kontrolü
                val beamOutcome = runCatching {
                    Diag.log("WAV BEAM TEST CALL BEGIN")
                    GreedyWavDiagnostic.recognizeBeamNoLm(modelDir, samples, ASR_THREADS)
                }
                val beamText = beamOutcome.getOrNull().orEmpty()
                if (beamOutcome.isSuccess) {
                    Diag.log("WAV BEAM NO-LM RESULT: ${beamText.ifBlank { "(boş)" }}")
                } else {
                    Diag.log("WAV BEAM NO-LM ERROR: ${beamOutcome.exceptionOrNull()?.stackTraceToString()}")
                }

                // 4. Final model + RNNLM ayrı tanıyıcı
                val finalOutcome = runCatching {
                    val finalFiles = listOf(
                        "encoder.int8.onnx" to 70480095L,
                        "decoder.onnx" to 2093081L,
                        "joiner.int8.onnx" to 259417L
                    )

                    for ((name, expectedSize) in finalFiles) {
                        val target = File(modelDir, "final/$name")
                        target.parentFile?.mkdirs()

                        if (target.exists() && target.length() != expectedSize) {
                            target.delete()
                        }

                        if (!target.exists()) {
                            Diag.log("WAV FINAL MODEL DOWNLOAD START: $name")
                            download("Downloading SEDA final: $name", "$ASR_REPO/final/$name", target)
                        }

                        require(target.exists() && target.length() == expectedSize) {
                            "Final model dosyası eksik veya boyutu hatalı: $name"
                        }
                        Diag.log("WAV FINAL MODEL READY: $name bytes=${target.length()}")
                    }

                    Diag.log("WAV FINALPASS TEST START")
                    FinalWavDiagnostic.recognize(modelDir, samples, ASR_THREADS)
                }

                val finalText = finalOutcome.getOrNull().orEmpty()
                if (finalOutcome.isSuccess) {
                    Diag.log("WAV ASR FINALPASS RESULT: ${finalText.ifBlank { "(boş)" }}")
                } else {
                    Diag.log("WAV ASR FINALPASS ERROR: ${finalOutcome.exceptionOrNull()?.stackTraceToString()}")
                }

                Diag.log(
                    "WAV ASR COMPARISON balanced='$balancedText' " +
                        "greedy='$greedyText' beam='$beamText' final='$finalText'"
                )

                runOnUiThread {
                    androidx.appcompat.app.AlertDialog.Builder(this@CompanionActivity)
                        .setTitle("SEDA WAV karşılaştırması")
                        .setMessage(
                            "Balanced: ${balancedText.ifBlank { "(boş)" }}\n\n" +
                                "Greedy: " +
                                (if (greedyOutcome.isSuccess) greedyText.ifBlank { "(boş)" }
                                else "HATA: ${greedyOutcome.exceptionOrNull()?.message}") +
                                "\n\nBeam (LM kapalı): " +
                                (if (beamOutcome.isSuccess) beamText.ifBlank { "(boş)" }
                                else "HATA: ${beamOutcome.exceptionOrNull()?.message}") +
                                "\n\nFinalPass: " +
                                (if (finalOutcome.isSuccess) finalText.ifBlank { "(boş)" }
                                else "HATA: ${finalOutcome.exceptionOrNull()?.message}")
                        )
                        .setPositiveButton("Tamam", null)
                        .show()
                }
            } catch (e: Exception) {
                Diag.log("WAV ASR TEST ERROR: ${e.stackTraceToString()}")
                runOnUiThread {
                    Toast.makeText(
                        this@CompanionActivity,
                        "WAV test hatası: ${e.message ?: "Bilinmeyen hata"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    /** Logs a compact signal-level profile to distinguish silence/quiet speech from decoder issues. */
    private fun logWavAudioProfile(samples: FloatArray) {
        if (samples.isEmpty()) {
            Diag.log("WAV AUDIO PROFILE: empty audio")
            return
        }

        val windowSamples = StreamingAsr.SAMPLE_RATE / 10 // 100 ms
        val levels = ArrayList<String>()
        var totalSquares = 0.0
        var totalPeak = 0.0
        var activeWindows = 0
        var firstActiveMs = -1
        var lastActiveMs = -1
        var maxWindowRms = 0.0
        var maxWindowPeak = 0.0

        var offset = 0
        while (offset < samples.size) {
            val end = minOf(offset + windowSamples, samples.size)
            var squares = 0.0
            var peak = 0.0
            for (i in offset until end) {
                val value = samples[i].toDouble()
                squares += value * value
                peak = max(peak, kotlin.math.abs(value))
            }
            val rms = kotlin.math.sqrt(squares / (end - offset))
            totalSquares += squares
            totalPeak = max(totalPeak, peak)
            maxWindowRms = max(maxWindowRms, rms)
            maxWindowPeak = max(maxWindowPeak, peak)
            if (rms >= 0.01) {
                activeWindows++
                if (firstActiveMs < 0) firstActiveMs = offset * 1000 / StreamingAsr.SAMPLE_RATE
                lastActiveMs = (end - 1) * 1000 / StreamingAsr.SAMPLE_RATE
            }
            levels += "%.3f".format(java.util.Locale.US, rms)
            offset = end
        }

        val durationMs = samples.size * 1000 / StreamingAsr.SAMPLE_RATE
        val totalRms = kotlin.math.sqrt(totalSquares / samples.size)
        Diag.log(
            "WAV AUDIO PROFILE: durationMs=$durationMs totalRms=%.4f peak=%.4f " +
                "active100ms=$activeWindows/${levels.size} firstActiveMs=$firstActiveMs " +
                "lastActiveMs=$lastActiveMs maxWindowRms=%.4f maxWindowPeak=%.4f".format(
                    java.util.Locale.US, totalRms, totalPeak, maxWindowRms, maxWindowPeak,
                ),
        )
        Diag.log("WAV RMS 100ms: " + levels.joinToString(","))
    }
    private fun readTestWav(bytes: ByteArray): FloatArray {
        fun tag(offset: Int) = String(bytes, offset, 4, Charsets.US_ASCII)
        fun u16(offset: Int): Int =
            (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8)
        fun u32(offset: Int): Long =
            (bytes[offset].toLong() and 0xff) or
            ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or
            ((bytes[offset + 3].toLong() and 0xff) shl 24)

        require(bytes.size >= 44 && tag(0) == "RIFF" && tag(8) == "WAVE") {
            "Dosya geçerli bir RIFF/WAVE değil."
        }

        var format = -1
        var channels = -1
        var sampleRate = -1L
        var bits = -1
        var dataOffset = -1
        var dataSize = -1

        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = tag(pos)
            val size = u32(pos + 4)
            val start = pos + 8
            require(size <= (bytes.size - start).toLong()) {
                "WAV parçası dosya sınırını aşıyor."
            }

            if (id == "fmt ") {
                require(size >= 16) { "WAV format bilgisi eksik." }
                format = u16(start)
                channels = u16(start + 2)
                sampleRate = u32(start + 4)
                bits = u16(start + 14)
            } else if (id == "data") {
                dataOffset = start
                dataSize = size.toInt()
            }

            if (dataOffset >= 0 && format >= 0) break
            val next = start.toLong() + size + (size and 1L)
            require(next <= bytes.size.toLong()) { "WAV parça konumu geçersiz." }
            pos = next.toInt()
        }

        require(format == 1 && channels == 1 && sampleRate == 16000L && bits == 16) {
            "Beklenen biçim PCM16, mono, 16 kHz. Bulunan: format=$format kanal=$channels hız=$sampleRate bit=$bits"
        }
        require(dataOffset >= 0 && dataSize > 0 && dataSize % 2 == 0) {
            "WAV ses verisi bulunamadı veya geçersiz."
        }

        return FloatArray(dataSize / 2) { i ->
            val p = dataOffset + i * 2
            val value = (bytes[p].toInt() and 0xff) or (bytes[p + 1].toInt() shl 8)
            value.toShort().toInt() / 32768.0f
        }
    }


    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (settings.isOpen) settings.hide() else super.onBackPressed()
    }

    private fun awaitAvatarDownload(label: String, start: (VirtualModelUtil.ModelDownloadCallback) -> Unit) {
        val done = CountDownLatch(1)
        var failure: String? = null
        showSetup(label, -1)
        start(object : VirtualModelUtil.ModelDownloadCallback {
            override fun onDownloadProgress(url: String?, current: Long, total: Long) {
                showSetup(label, percent(current, total))
            }

            override fun onUnzipProgress(url: String?, current: Long, total: Long) {
                showSetup("Unpacking", percent(current, total))
            }

            override fun onDownloadComplete(url: String?, dir: File?) {
                done.countDown()
            }

            override fun onDownloadFail(url: String?, code: Int, msg: String?) {
                failure = msg ?: "error $code"
                done.countDown()
            }
        })
        done.await()
        failure?.let { throw IOException(it) }
    }

    private fun download(label: String, url: String, target: File) {
        var lastPercent = -1
        ModelDownloader.fetch(url, target) { done, total ->
            val current = percent(done, total)
            if (current != lastPercent) {
                lastPercent = current
                showSetup(label, current)
            }
        }
    }

    private fun initAvatar(option: AvatarOption) {
        avatarMotionCount = 0
        motionTriggeredForResponse.set(true)
        val done = CountDownLatch(1)
        var failure: String? = null
        runOnUiThread {
            ai.guiji.duix.sdk.client.util.Logger.debugEnable(true)
            duix = DUIX(this, option.url, renderer) { event, message, info ->
                when (event) {
                    Constant.CALLBACK_EVENT_INIT_READY -> {
                        Diag.log("AVATAR INIT_READY message=${message ?: "(boş)"}")
                        (info as? ModelInfo)?.let { model ->
                            model.javaClass.declaredFields.forEach { field ->
                                runCatching {
                                    field.isAccessible = true
                                    val value = field.get(model)
                                    Diag.log("AVATAR MODEL FIELD ${field.name}=${value?.toString()?.take(1800) ?: "null"}")
                                }.onFailure { Diag.log("AVATAR MODEL FIELD ${field.name} okunamadı: ${it.javaClass.simpleName}") }
                            }
                            val motions = model.motionRegions
                            avatarMotionCount = motions.size
                            Diag.log("AVATAR MOTIONS count=${motions.size}")
                            motions.forEach { motion ->
                                Diag.log("AVATAR MOTION name=${motion.name} frames=${motion.frames?.size ?: 0}")
                            }
                            Diag.log("AVATAR SILENCE frames=${model.silenceRegion?.frames?.size ?: 0}")
                        } ?: Diag.log("AVATAR MOTIONS: ModelInfo unavailable")
                        done.countDown()
                        if (pendingAvatarFrameCapture) ui.post { startPendingAvatarFrameCapture() }
                    }
                    Constant.CALLBACK_EVENT_INIT_ERROR -> {
                        failure = message ?: "avatar failed to start"
                        done.countDown()
                    }
                    Constant.CALLBACK_EVENT_MOTION_START -> {
                        Diag.log("DUIX MOTION_START name=${message ?: "(boş)"}")
                    }
                    Constant.CALLBACK_EVENT_MOTION_END -> {
                        Diag.log("DUIX MOTION_END name=${message ?: "(boş)"}")
                    }
                    Constant.CALLBACK_EVENT_AUDIO_PLAY_START -> {
                        Diag.log("DUIX AUDIO_PLAY_START")
                        DemoAudio.playStarted()
                        runOnUiThread { onSentencePlaying() }
                    }
                    Constant.CALLBACK_EVENT_AUDIO_PLAY_END -> {
                        Diag.log("DUIX AUDIO_PLAY_END")
                        speech.onPlayEnded()
                    }
                    Constant.CALLBACK_EVENT_AUDIO_PLAY_ERROR -> {
                        Diag.log("DUIX AUDIO_PLAY_ERROR: $message")
                        showStatus("Audio error: $message")
                        speech.onPlayEnded()
                    }
                }
            }
            duix?.init()
        }
        done.await()
        failure?.let { throw IOException(it) }
        duix?.setReporter(RenderThread.Reporter { code, isLip, useTime -> Diag.render(code, isLip, useTime) })
    }

    /** The avatar started playing a sentence: its subtitles start on the same clock. */
    private fun onSentencePlaying() {
        maybeStartAvatarMotion()
        pendingSubtitles?.let { binding.subtitles.play(it) }
        pendingSubtitles = null
        showStatus("Speaking")
    }

    /** Start at most one model-authored gesture for each assistant response. */
    private fun maybeStartAvatarMotion() {
        if (avatarMotionCount <= 0) return
        val current = duix ?: return
        if (!motionTriggeredForResponse.compareAndSet(false, true)) return
        Diag.log("AVATAR MOTION_REQUEST random now=true regions=$avatarMotionCount")
        current.startRandomMotion(true)
    }

    private fun sendTypedMessage() {
        val text = binding.etMessage.text.toString().trim()
        if (text.isEmpty() && attachment == null) return
        binding.etMessage.setText("")
        sendMessage(text, "typed")
    }

    private fun sendMessage(text: String, source: String) {
        val image = attachment
        clearAttachment()
        interruptIfSpeaking()
        val label = when {
            image == null -> text
            text.isEmpty() -> "Photo"
            else -> "Photo · $text"
        }
        beginExchange(label)
        Diag.beginExchange(label)
        Diag.log("SEND source=$source image=${image != null} chars=${text.length}")
        client?.sendText(text, image, source = source)
    }

    private fun onAttachClicked() {
        if (attachment != null) {
            clearAttachment()
            return
        }
        val picker = if (Build.VERSION.SDK_INT >= 33) Intent(MediaStore.ACTION_PICK_IMAGES) else Intent(Intent.ACTION_GET_CONTENT)
        @Suppress("DEPRECATION")
        startActivityForResult(picker.setType("image/*"), REQUEST_IMAGE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == REQUEST_WAV_ASR) {
            if (resultCode == RESULT_OK && uri != null) testSelectedWav(uri)
            return
        }
        if (requestCode != REQUEST_IMAGE || resultCode != RESULT_OK || uri == null) return
        Thread {
            try {
                val (bitmap, jpeg) = decodeForModel(ImageDecoder.createSource(contentResolver, uri))
                runOnUiThread { showAttachment(bitmap, jpeg) }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Couldn't open that image", Toast.LENGTH_SHORT).show() }
            }
        }.start()
    }

    /** Downscales a picked image: the vision encoder resizes it anyway, and smaller is faster. */
    private fun decodeForModel(source: ImageDecoder.Source): Pair<Bitmap, ByteArray> {
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val longest = max(info.size.width, info.size.height)
            if (longest > imageSide) {
                val scale = imageSide.toFloat() / longest
                decoder.setTargetSize((info.size.width * scale).toInt(), (info.size.height * scale).toInt())
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        return bitmap to jpeg
    }

    private fun showAttachment(bitmap: Bitmap, jpeg: ByteArray) {
        attachment = jpeg
        binding.btnAttach.apply {
            setImageBitmap(bitmap)
            imageTintList = null
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundResource(R.drawable.bg_thumb)
            clipToOutline = true
            contentDescription = "Remove photo"
        }
        updateActionIcon()
    }

    private fun clearAttachment() {
        attachment = null
        binding.btnAttach.apply {
            setImageResource(R.drawable.ic_add)
            imageTintList = android.content.res.ColorStateList.valueOf(0xCCFFFFFF.toInt())
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setBackgroundResource(R.drawable.bg_attach)
            clipToOutline = false
            contentDescription = "Attach a photo"
        }
        updateActionIcon()
    }

    private fun toggleLiveMode() {
        if (liveMode) {
            stopLiveMode()
            return
        }
        if (!ready || client == null || asr == null) {
            Toast.makeText(this, "Please wait until setup is complete", Toast.LENGTH_SHORT).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            pendingLiveStart = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        startLiveMode()
    }

    private fun startLiveMode() {
        if (!ready || asr == null || client == null) return
        pendingLiveStart = false
        liveMicFailures = 0
        liveMode = true
        binding.btnLive.text = "DUR"
        binding.btnLive.contentDescription = "Stop live conversation"
        binding.btnLive.setBackgroundResource(R.drawable.bg_live_action_recording)
        startLiveListening()
        Toast.makeText(this, "Live conversation started", Toast.LENGTH_SHORT).show()
    }

    private fun stopLiveMode() {
        val caller = Thread.currentThread().stackTrace
            .filter { it.className.contains("CompanionActivity") }
            .joinToString(" <- ") { "${it.methodName}:${it.lineNumber}" }
        Diag.log("STOP LIVE CALLED: liveMode=$liveMode micPresent=${mic != null} responding=$responding caller=$caller")
        pendingLiveStart = false
        liveMode = false
        mic?.let { recorder ->
            mic = null
            recorder.stop()
            recorder.takeRawPcm16()?.let { appendRawMicPcm(it) }
        }
        flushRawMicCapture("live mode stopped")
        asr?.cancel()
        binding.btnLive.text = "KONUŞ"
        binding.btnLive.contentDescription = "Start live conversation"
        binding.btnLive.setBackgroundResource(R.drawable.bg_live_action)
        showStatus(null)
        setCaptionsVisible(false)
        Diag.log("live mode stopped")
        Diag.endExchange("live mode stopped")
    }

    private fun startLiveListening() {
        // Never listen to the microphone while the avatar is still speaking.
        if (!liveMode || mic != null || responding || !speech.isIdle) {
            Diag.log(
                "LIVE LISTENING SKIP: liveMode=${liveMode} micPresent=${mic != null} " +
                    "responding=${responding} speechIdle=${speech.isIdle}"
            )
            return
        }
        val recognizer = asr ?: run {
            Diag.log("LIVE LISTENING SKIP: ASR recognizer is null")
            return
        }
        Diag.log("LIVE LISTENING START: guards passed")
        Diag.beginExchange("live microphone")
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            stopLiveMode()
            return
        }
        binding.tvUser.text = ""
        binding.tvUser.visibility = View.GONE
        setCaptionsVisible(true)
        showStatus("Listening")
        recognizer.start(this, autoEndpoint = true)
        startMicCapture(recognizer)
        Diag.log("live listening requested")
    }

    private fun startMicCapture(recognizer: StreamingAsr) {
        val captureRaw = rawMicCaptureActive
        val recorder = MicRecorder(
            StreamingAsr.SAMPLE_RATE,
            { recognizer.accept(it) },
            captureRawAudio = captureRaw
        )
        mic = recorder
        val started = recorder.start {
            ui.post { handleUnexpectedMicStop(recorder, recognizer) }
        }
        if (!started) {
            handleUnexpectedMicStop(recorder, recognizer)
        }
    }

    private fun handleUnexpectedMicStop(recorder: MicRecorder, recognizer: StreamingAsr) {
        if (mic !== recorder) return
        mic = null
        recorder.stop()
        recorder.takeRawPcm16()?.let { appendRawMicPcm(it) }
        recognizer.cancel()
        Diag.log("MIC session lost; liveMode=$liveMode")
        Diag.endExchange("microphone session lost")

        if (liveMode) {
            liveMicFailures++
            if (liveMicFailures <= 2) {
                showStatus("Microphone restarting")
                ui.postDelayed({ startLiveListening() }, 500)
            } else {
                stopLiveMode()
                Toast.makeText(this, "Microphone stopped. Please try again.", Toast.LENGTH_LONG).show()
            }
        } else {
            stopLiveMode()
        }
    }

    private fun endListening() {
        showStatus(null)
        setCaptionsVisible(false)
    }

    /** Live caption of what she has understood so far, while the user is still talking. */
    override fun onHeardSoFar(text: String) {
        runOnUiThread {
            binding.tvUser.text = StreamingAsr.tail(text)
            binding.tvUser.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    override fun onHeard(text: String) {
        runOnUiThread {
            Diag.log("ASR CALLBACK: liveMode=${liveMode} micPresent=${mic != null} chars=${text.length}")
            if (liveMode) {
                val recorder = mic
                mic = null
                recorder?.stop()
                recorder?.takeRawPcm16()?.let { appendRawMicPcm(it) }
                if (!liveMode) return@runOnUiThread
                if (text.trim().length < 2) {
                    Diag.log("live ASR ignored: too short: $text")
                    Diag.endExchange("empty/short recognition")
                    showStatus("Listening")
                    ui.postDelayed({ startLiveListening() }, 350)
                } else {
                    liveMicFailures = 0
                    Diag.log("live user said: $text")
                    sendMessage(text, "live_asr")
                }
                return@runOnUiThread
            }
            Diag.log("LIVE ASR result ignored because LIVE mode is off")
        }
    }

    /** Debug builds only: speaks [text] with Supertonic and feeds it to speech recognition at talking pace. */
    private fun sendSynthesizedVoice(text: String) {
        val recognizer = asr ?: return
        val voice = supertonic ?: return
        val pcm = voice.synthesize(text) ?: return
        DemoAudio.userSpoke(System.currentTimeMillis(), pcm)
        val shorts = ShortArray(pcm.size / 2).also { ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }
        val step = SpeechVoice.AVATAR_RATE / 10
        recognizer.start(this)
        for (from in shorts.indices step step) {
            val piece = shorts.copyOfRange(from, minOf(from + step, shorts.size))
            recognizer.accept(FloatArray(piece.size) { piece[it] / 32768f })
            Thread.sleep(100)
        }
        recognizer.finish()
    }

    private fun interruptIfSpeaking() {
        client?.cancel()
        responding = false
        speech.interrupt()
        pendingSubtitles = null
        binding.subtitles.clear()
    }

    private fun beginExchange(userText: String?) {
        ui.removeCallbacks(fadeCaptions)
        binding.tvUser.text = userText.orEmpty()
        binding.tvUser.visibility = if (userText.isNullOrEmpty()) View.GONE else View.VISIBLE
        setCaptionsVisible(true)
        showStatus("Thinking")
    }

    override fun onResponseStarted() {
        motionTriggeredForResponse.set(false)
        Diag.responseStarted()
        responding = true
        speech.startResponse()
    }

    override fun onResponseText(delta: String) {
        Diag.responseText(delta)
        speech.addText(delta)
    }

    override fun onResponseFinished() {
        Diag.responseDone()
        responding = false
        speech.finishResponse()
        if (speech.isIdle) runOnUiThread { onSpeechDrained() }
    }

    override fun onError(message: String) {
        motionTriggeredForResponse.set(true)
        Diag.log("chat error: $message")
        responding = false
        speech.finishResponse()
        showStatus("Error: ${message.take(60)}")
        if (speech.isIdle) {
            runOnUiThread { onSpeechDrained() }
        }
    }

    private fun onSpeechDrained() {
        if (responding || mic != null) {
            Diag.log(
                "SPEECH DRAINED SKIP: responding=${responding} micPresent=${mic != null} " +
                    "liveMode=${liveMode} speechIdle=${speech.isIdle}"
            )
            return
        }
        Diag.log("speech drained")
        Diag.endExchange("speech drained")
        if (liveMode) {
            ui.removeCallbacks(fadeCaptions)
            Diag.log("LIVE LISTENING RESTART scheduled in 350ms")
            ui.postDelayed({ startLiveListening() }, 350)
            return
        }
        showStatus(null)
        ui.removeCallbacks(fadeCaptions)
        ui.postDelayed(fadeCaptions, CAPTION_LINGER_MS)
    }

    private fun setCaptionsVisible(visible: Boolean) {
        binding.captions.animate().alpha(if (visible) 1f else 0f).setDuration(if (visible) 120 else 500).start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MIC) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                if (pendingLiveStart) startLiveMode()
            } else {
                pendingLiveStart = false
                Toast.makeText(this, "${avatar.name} needs the microphone to hear you", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Shows what she is doing right now; null means she is idle and nothing is shown. */
    private fun showStatus(text: String?) {
        runOnUiThread {
            if (text == null) {
                binding.tvStatus.animate().alpha(0f).setDuration(250).start()
            } else {
                binding.tvStatus.text = text
                binding.tvStatus.visibility = View.VISIBLE
                binding.tvStatus.animate().alpha(1f).setDuration(120).start()
            }
        }
    }

    private fun showSetup(text: String, percent: Int) {
        runOnUiThread {
            binding.tvSetup.text = text
            binding.progress.isIndeterminate = percent < 0
            if (percent >= 0) binding.progress.progress = percent
        }
    }

    /** Debug builds only: measures Kokoro speed per thread count, e.g. `--es ttsBench 2,4`. */
    private fun benchmarkVoice(threadCounts: String) {
        val dir = File(getExternalFilesDir(null), "tts/$KOKORO_NAME")
        val lines = listOf(
            "I love curling up with a warm blanket and a good book.",
            "Rainy days are perfect for hot chocolate and old movies.",
            "What about you, what makes you feel cozy?",
        )
        threadCounts.split(",").mapNotNull { it.trim().toIntOrNull() }.forEach { threads ->
            val voice = KokoroVoice(dir, threads, voiceChoice.speakerId)
            voice.synthesize(lines[0])
            val start = System.currentTimeMillis()
            val bytes = lines.sumOf { voice.synthesize(it)?.size ?: 0 }
            val seconds = bytes / 2.0 / KokoroVoice.AVATAR_RATE
            val took = (System.currentTimeMillis() - start) / 1000.0
            Diag.log("ttsBench threads=$threads audio=%.2fs took=%.2fs RTF=%.2f".format(seconds, took, took / seconds))
            voice.release()
        }
        Diag.log("ttsBench done")
    }

    private fun percent(current: Long, total: Long): Int =
        if (total > 0) (current * 100 / total).toInt() else -1

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun warnIfLowMemory() {
        val info = ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        if (info.totalMem < MIN_RECOMMENDED_RAM) {
            Toast.makeText(this, "This phone has under 8 GB of RAM, the companion may not run well", Toast.LENGTH_LONG).show()
        }
    }

    private companion object {
        const val GL_CONTEXT_VERSION = 2
        const val REQUEST_MIC = 1
        const val REQUEST_IMAGE = 2
        const val MAX_IMAGE_SIDE = 512
        const val MIN_RECOMMENDED_RAM = 7_000_000_000L
        const val CAPTION_LINGER_MS = 5_000L
        const val TTS_THREADS = 4 // measured best; 6 and 8 are slower on this 4+4 core CPU
        const val ASR_THREADS = 1 // SEDA balanced is tuned for one CPU thread
        const val AVATAR_RELEASE_TIMEOUT_MS = 8_000L
        const val PREF_AVATAR = "avatar"
        const val PREF_VOICE = "voice"
        const val PREF_PROMPT = "prompt"
        const val VOICE_SAMPLE = "Hi there, this is how I sound."

        const val BASE_CONFIG_URL = "https://github.com/duixcom/Duix-Mobile/releases/download/v1.0.0/gj_dh_res.zip"

        // Gemma 4 E2B with refusals removed (huihui-ai), quantized by mradermacher. The projector is
        // its vision encoder, used for photo messages; speech goes through StreamingAsr as text.
        const val GEMMA_REPO = "https://huggingface.co/mradermacher/Huihui-gemma-4-E2B-it-abliterated-GGUF/resolve/main"
        const val MODEL_FILE = "Huihui-gemma-4-E2B-it-abliterated.Q4_K_M.gguf"
        const val MODEL_URL = "$GEMMA_REPO/$MODEL_FILE"
        const val PROJECTOR_FILE = "Huihui-gemma-4-E2B-it-abliterated.mmproj-Q8_0.gguf"
        const val PROJECTOR_URL = "$GEMMA_REPO/$PROJECTOR_FILE"

        const val KOKORO_NAME = "kokoro-multi-lang-v1_0"
        const val KOKORO_REPO = "https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0/resolve/main"
        const val SUPERTONIC_NAME = "supertonic-3-tts-int8-2026-05-11"
        const val SUPERTONIC_REPO = "https://huggingface.co/csukuangfj2/sherpa-onnx-supertonic-3-tts-int8-2026-05-11/resolve/main"
        val SUPERTONIC_FILES = listOf("duration_predictor.int8.onnx", "text_encoder.int8.onnx", "vector_estimator.int8.onnx", "vocoder.int8.onnx", "tts.json", "unicode_indexer.bin", "voice.bin")

        // Turkish Zipformer v1: compact int8 streaming ONNX export for edge devices.
        const val ASR_NAME = "zipformer-asr-turkish-v1"
        const val ASR_REPO = "https://huggingface.co/oayk/zipformer-asr-turkish-v1/resolve/main"

        const val FIRST_DOWNLOAD_GB = 5 // Includes Gemma, vision, SEDA, and Supertonic
    }
}
