package de.gespraechsnotizai.beamermapping

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlin.math.PI
import kotlin.math.sqrt

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private val mainHandler = Handler(Looper.getMainLooper())
    private var projectionManager: MediaProjectionManager? = null
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var audioRecord: AudioRecord? = null
    @Volatile private var captureRunning = false
    private var captureThread: Thread? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private val REQUEST_CAPTURE = 4101
    private val REQUEST_FILE = 4102
    private val REQUEST_AUDIO_PERMISSION = 4103
    private var pendingAudioMode = "system"
    private val sampleRate = 44100
    private val fftSize = 512

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersiveMode()
        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        webView = WebView(this)
        webView.setBackgroundColor(android.graphics.Color.BLACK)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = true
        webView.settings.allowContentAccess = true
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.addJavascriptInterface(BeamBridge(), "Android")
        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView?, callback: ValueCallback<Array<Uri>>?, params: FileChooserParams?): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    // Der WebView meldet Audio als eigenen Dateityp. Alle benötigten
                    // MIME-Gruppen müssen auch dem nativen Android-Picker bekannt sein.
                    type = "*/*"
                    putExtra(
                        Intent.EXTRA_MIME_TYPES,
                        arrayOf(
                            "audio/*",
                            "audio/mpeg",
                            "audio/mp4",
                            "audio/aac",
                            "audio/wav",
                            "audio/x-wav",
                            "audio/ogg",
                            "audio/flac",
                            "text/plain",
                            "text/x-glsl",
                            "application/octet-stream",
                            "image/*",
                            "video/*",
                            "application/pdf"
                        )
                    )
                }
                startActivityForResult(intent, REQUEST_FILE)
                return true
            }
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val allowed = request.resources.filter { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE }.toTypedArray()
                    if (allowed.isNotEmpty() && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(allowed)
                    } else request.deny()
                }
            }
            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) { callback.onCustomViewHidden(); return }
                customView = view
                customViewCallback = callback
                (webView.parent as? android.view.ViewGroup)?.addView(view)
                enterImmersiveMode()
            }
            override fun onHideCustomView() {
                (customView?.parent as? android.view.ViewGroup)?.removeView(customView)
                customView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                enterImmersiveMode()
            }
        }
        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun enterImmersiveMode() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )
    }

    private inner class BeamBridge {
        @JavascriptInterface
        fun startSystemAudio() {
            mainHandler.post {
                pendingAudioMode = "system"
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    sendNativeState(false, "System-Audio benötigt Android 10 oder neuer.")
                } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO_PERMISSION)
                } else requestProjectionPermission()
            }
        }
        @JavascriptInterface
        fun startMicrophoneAudio() {
            mainHandler.post {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    pendingAudioMode = "microphone"
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO_PERMISSION)
                } else startMicrophoneCapture()
            }
        }
        @JavascriptInterface
        fun stopAudio() { mainHandler.post { stopSystemAudio() } }
    }

    private fun requestProjectionPermission() {
        val intent = projectionManager?.createScreenCaptureIntent()
        if (intent != null) startActivityForResult(intent, REQUEST_CAPTURE)
        else sendNativeState(false, "System-Audio ist auf diesem Gerät nicht verfügbar.")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_AUDIO_PERMISSION) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (pendingAudioMode == "microphone") startMicrophoneCapture() else requestProjectionPermission()
            } else sendNativeState(false, "Audio-Berechtigung wurde nicht erteilt.")
        }
    }

    @Deprecated("Legacy result API is used for broad Android compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_FILE) {
            val result = if (resultCode == RESULT_OK && data?.data != null) arrayOf(data.data!!) else null
            fileCallback?.onReceiveValue(result)
            fileCallback = null
            return
        }
        if (requestCode == REQUEST_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                try {
                    val projection = projectionManager?.getMediaProjection(resultCode, data)
                    if (projection == null) {
                        sendNativeState(false, "Android hat keine Systemton-Freigabe erteilt. Bitte erneut versuchen.")
                        return
                    }
                    mediaProjection = projection
                    val callback = object : MediaProjection.Callback() {
                        override fun onStop() {
                            captureRunning = false
                            try { audioRecord?.stop() } catch (_: Exception) {}
                            try { audioRecord?.release() } catch (_: Exception) {}
                            audioRecord = null
                            mediaProjection = null
                            projectionCallback = null
                            sendNativeState(false, "Die Android-Systemton-Freigabe wurde beendet. Tippe erneut auf Systemton.")
                        }
                    }
                    projectionCallback = callback
                    projection.registerCallback(callback, mainHandler)
                    startPlaybackCapture()
                } catch (e: Exception) {
                    stopSystemAudio()
                    sendNativeState(false, "Systemton-Start fehlgeschlagen: " + (e.message ?: "Android-Audiozugriff nicht verfügbar."))
                }
            } else sendNativeState(false, "Systemton-Freigabe wurde abgebrochen. Ohne diese Android-Freigabe ist direkter Audiozugriff nicht möglich.")
        }
    }

    // Systemton ist der Standard. Bei einem Fehler wird NICHT automatisch das Mikrofon aktiviert.
    private fun startPlaybackCapture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            sendNativeState(false, "System-Audio benötigt Android 10 oder neuer. Mikrofon kann separat gewählt werden.")
            return
        }
        val projection = mediaProjection
        if (projection == null) {
            sendNativeState(false, "System-Audio-Freigabe fehlt. Bitte erneut starten.")
            return
        }
        try {
            // Android erlaubt Playback-Capture nur für freigegebene Medien-/Spiel-Audioquellen.
            // Mikrofon und Bild-/Videoinhalte werden dabei nicht aufgezeichnet.
            val config = android.media.AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()
            val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
            val minBuffer = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(fftSize * 2)
            val recorder = AudioRecord.Builder().setAudioFormat(format).setBufferSizeInBytes(minBuffer * 2)
                .setAudioPlaybackCaptureConfig(config).build()
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                sendNativeState(false, "Systemton konnte nicht gestartet werden. Die Musik-App erlaubt möglicherweise keine Audioaufnahme.")
                return
            }
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                recorder.release()
                sendNativeState(false, "Systemton konnte nicht gestartet werden. Prüfe, ob die Musik-App Audioaufnahme erlaubt.")
                return
            }
            audioRecord = recorder
            startCaptureReader(recorder, true)
            sendNativeState(true, "Systemton-Verbindung steht. Warte auf Musik ...")
        } catch (e: Exception) {
            stopSystemAudio()
            val detail = e.message?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
            sendNativeState(false, "Systemton konnte nicht gestartet werden$detail. Manche Musik-Apps erlauben keine Audioaufnahme.")
        }
    }

    // Nur nach bewusstem Antippen der separaten Mikrofon-Schaltfläche.
    private fun startMicrophoneCapture() {
        stopSystemAudio()
        try {
            val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
            val minBuffer = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(fftSize * 2)
            val recorder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuffer * 2)
                .build()
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                sendNativeState(false, "Das Mikrofon konnte nicht gestartet werden.")
                return
            }
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                recorder.release()
                sendNativeState(false, "Das Mikrofon konnte nicht gestartet werden.")
                return
            }
            audioRecord = recorder
            startCaptureReader(recorder, false)
            sendNativeState(true, "Mikrofon aktiv (manuell ausgewählt).")
        } catch (_: Exception) {
            sendNativeState(false, "Mikrofon konnte nicht gestartet werden. Bitte Berechtigung prüfen.")
        }
    }

    private fun startCaptureReader(recorder: AudioRecord, isSystemAudio: Boolean) {
        captureRunning = true
        captureThread = Thread {
            val samples = ShortArray(fftSize)
            val startedAt = android.os.SystemClock.elapsedRealtime()
            var receivedSound = false
            var lastStatusAt = startedAt
            var readFailure = 0
            while (captureRunning) {
                var offset = 0
                while (offset < samples.size && captureRunning) {
                    val count = recorder.read(samples, offset, samples.size - offset, AudioRecord.READ_BLOCKING)
                    if (count > 0) {
                        offset += count
                    } else {
                        if (count < 0) readFailure = count
                        break
                    }
                }
                if (offset == samples.size && captureRunning) {
                    var peak = 0
                    for (sample in samples) peak = maxOf(peak, kotlin.math.abs(sample.toInt()))
                    if (isSystemAudio && !receivedSound && peak > 80) {
                        receivedSound = true
                        mainHandler.post {
                            if (captureRunning) sendNativeState(true, "Systemton wird direkt erfasst. Musikreaktion ist aktiv.")
                        }
                    }
                    if (isSystemAudio && !receivedSound &&
                        android.os.SystemClock.elapsedRealtime() - startedAt > 5000 &&
                        android.os.SystemClock.elapsedRealtime() - lastStatusAt > 5000) {
                        lastStatusAt = android.os.SystemClock.elapsedRealtime()
                        mainHandler.post {
                            if (captureRunning) sendNativeState(true, "Systemton-Verbindung steht, aber es kommt noch kein Ton an. Starte Musik oder prüfe, ob die Musik-App Audioaufnahme erlaubt.")
                        }
                    }
                    val v = calculateBands(samples)
                    mainHandler.post {
                        if (captureRunning) webView.evaluateJavascript(
                            "window.nativeAudio && window.nativeAudio(${v[0]},${v[1]},${v[2]});", null
                        )
                    }
                } else if (captureRunning) {
                    if (readFailure < 0) {
                        captureRunning = false
                        mainHandler.post {
                            stopSystemAudio()
                            sendNativeState(false, "Android hat den Audio-Datenstrom beendet (Fehler $readFailure). Bitte Systemton erneut starten.")
                        }
                    }
                    break
                }
            }
        }.apply { name = if (isSystemAudio) "BeamerSystemAudioCapture" else "BeamerMicrophoneCapture"; start() }
    }

    private fun calculateBands(samples: ShortArray): DoubleArray {
        val real = DoubleArray(fftSize)
        val imag = DoubleArray(fftSize)
        for (i in samples.indices) {
            val window = 0.5 - 0.5 * kotlin.math.cos(2.0 * PI * i / (fftSize - 1))
            real[i] = samples[i].toDouble() / 32768.0 * window
        }
        var j = 0
        for (i in 1 until fftSize) {
            var bit = fftSize shr 1
            while ((j and bit) != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= fftSize) {
            val angle = -2.0 * PI / len
            val wr0 = kotlin.math.cos(angle)
            val wi0 = kotlin.math.sin(angle)
            var start = 0
            while (start < fftSize) {
                var wr = 1.0; var wi = 0.0
                for (k in 0 until len / 2) {
                    val even = start + k; val odd = even + len / 2
                    val tr = wr * real[odd] - wi * imag[odd]
                    val ti = wr * imag[odd] + wi * real[odd]
                    real[odd] = real[even] - tr; imag[odd] = imag[even] - ti
                    real[even] += tr; imag[even] += ti
                    val nextWr = wr * wr0 - wi * wi0
                    wi = wr * wi0 + wi * wr0; wr = nextWr
                }
                start += len
            }
            len = len shl 1
        }
        val sums = DoubleArray(3); val counts = IntArray(3)
        for (bin in 1 until fftSize / 2) {
            val hz = bin.toDouble() * sampleRate / fftSize
            val band = when { hz < 250.0 -> 0; hz < 2000.0 -> 1; else -> 2 }
            sums[band] += sqrt(real[bin] * real[bin] + imag[bin] * imag[bin]) / fftSize
            counts[band]++
        }
        // Die gemittelte Magnitude pro FFT-Bin war für normale Musiksignale
        // viel zu klein. Dadurch bekam die Web-Oberfläche kaum verwertbare Pegel.
        // Die aufsummierte Energie pro Band wird auf die FFT-Größe normiert.
        return DoubleArray(3) { i ->
            (sums[i] / fftSize * 8.0).coerceIn(0.0, 1.0)
        }
    }

    private fun sendNativeState(on: Boolean, message: String) {
        val safe = message.replace("\\", "\\\\").replace("'", "\\'")
        mainHandler.post {
            if (::webView.isInitialized) webView.evaluateJavascript("window.nativeState && window.nativeState($on,'$safe');", null)
        }
    }

    private fun stopSystemAudio() {
        captureRunning = false
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        captureThread = null
        val projection = mediaProjection
        val callback = projectionCallback
        projectionCallback = null
        mediaProjection = null
        if (projection != null) {
            try { if (callback != null) projection.unregisterCallback(callback) } catch (_: Exception) {}
            try { projection.stop() } catch (_: Exception) {}
        }
        sendNativeState(false, "")
    }

    private fun hideCustomView() {
        (customView?.parent as? android.view.ViewGroup)?.removeView(customView)
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        enterImmersiveMode()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (customView != null) hideCustomView() else super.onBackPressed()
    }

    override fun onDestroy() {
        stopSystemAudio()
        fileCallback?.onReceiveValue(null)
        webView.removeJavascriptInterface("Android")
        webView.destroy()
        super.onDestroy()
    }
}
