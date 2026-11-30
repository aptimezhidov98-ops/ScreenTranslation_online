package com.screentranslation.online

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.DownloadConditions
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions

class ScreenTranslatorService : Service() {
    companion object {
        const val ACTION_START = "com.screentranslation.online.START"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "screen_translation"
        private const val NOTIFICATION_ID = 71
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var overlay: TextView? = null
    private var lastFrameAt = 0L
    private var processing = false
    private var frameCount = 0
    private var ocrCount = 0
    private var activeTranslator: Translator? = null
    private var activeSourceLanguage: String? = null
    private var lastSubmittedText = ""
    private var lastTranslation = ""
    private var translationInProgress = false
    private val languageIdentifier by lazy { LanguageIdentification.getClient() }
    private val handler = Handler(Looper.getMainLooper())
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            createNotificationChannel()
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            showStatus("Служба запущена. Подключаем захват экрана…")
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            if (data != null) {
                try {
                    startCapture(resultCode, data)
                } catch (e: Exception) {
                    showStatus("Ошибка запуска захвата: ${e.javaClass.simpleName}: ${e.message}")
                }
            } else {
                showStatus("Ошибка: Android не передал разрешение на захват экрана.")
            }
        }
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = manager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("MediaProjection не создана")

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        imageReader?.setOnImageAvailableListener({ reader ->
            val image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
            if (image == null) return@setOnImageAvailableListener
            frameCount++
            val now = System.currentTimeMillis()
            if (now - lastFrameAt < 1000 || processing) {
                image.close()
                return@setOnImageAvailableListener
            }
            lastFrameAt = now
            processing = true
            updateStatus("Захват работает. Кадров получено: $frameCount. Проверяем текст…")
            var bitmap: Bitmap? = null
            try {
                val plane = image.planes[0]
                val pixelStride = plane.pixelStride
                val rowPadding = plane.rowStride - pixelStride * width
                val paddedWidth = width + rowPadding / pixelStride
                val paddedBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                paddedBitmap.copyPixelsFromBuffer(plane.buffer)
                bitmap = if (paddedWidth == width) paddedBitmap else {
                    val cropped = Bitmap.createBitmap(paddedBitmap, 0, 0, width, height)
                    paddedBitmap.recycle()
                    cropped
                }
                recognizer.process(InputImage.fromBitmap(bitmap, 0))
                    .addOnSuccessListener { result ->
                        ocrCount++
                        val text = result.textBlocks.joinToString("\n") { it.text }.trim()
                        if (text.isNotEmpty()) {
                            translateRecognizedText(text)
                        } else {
                            showStatus("Захват работает. Ожидаю текст…")
                        }
                    }
                    .addOnFailureListener { error ->
                        showStatus("Ошибка OCR: ${error.localizedMessage ?: error.javaClass.simpleName}")
                    }
                    .addOnCompleteListener {
                        processing = false
                        bitmap?.recycle()
                        image.close()
                    }
            } catch (e: Exception) {
                processing = false
                bitmap?.recycle()
                image.close()
                showStatus("Ошибка обработки кадра: ${e.localizedMessage ?: e.javaClass.simpleName}")
            }
        }, handler)

        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                showStatus("Захват экрана остановлен Android.")
                stopSelf()
            }
        }, handler)

        virtualDisplay = projection?.createVirtualDisplay(
            "ScreenTranslationCapture", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, handler
        ) ?: throw IllegalStateException("Не удалось создать виртуальный экран")
        showStatus("Захват запущен. Ожидаем первый кадр…")
    }

    private fun translateRecognizedText(text: String) {
        if (translationInProgress || text == lastSubmittedText && lastTranslation.isNotEmpty()) return
        lastSubmittedText = text
        translationInProgress = true
        showStatus("Распознан текст. Определяю язык…")

        languageIdentifier.identifyLanguage(text)
            .addOnSuccessListener { languageTag ->
                if (languageTag == "und") {
                    translationInProgress = false
                    showStatus("Не удалось определить язык текста. Попробуйте экран с более крупной надписью.")
                    return@addOnSuccessListener
                }

                val sourceLanguage = TranslateLanguage.fromLanguageTag(languageTag)
                if (sourceLanguage == null) {
                    translationInProgress = false
                    showStatus("Язык $languageTag распознан, но офлайн-переводчик его не поддерживает.")
                    return@addOnSuccessListener
                }

                if (sourceLanguage == TranslateLanguage.RUSSIAN) {
                    translationInProgress = false
                    lastTranslation = text
                    showStatus("Обнаружен русский текст:\n\n$text")
                    return@addOnSuccessListener
                }

                if (activeTranslator == null || activeSourceLanguage != sourceLanguage) {
                    activeTranslator?.close()
                    activeSourceLanguage = sourceLanguage
                    activeTranslator = Translation.getClient(
                        TranslatorOptions.Builder()
                            .setSourceLanguage(sourceLanguage)
                            .setTargetLanguage(TranslateLanguage.RUSSIAN)
                            .build()
                    )
                }

                val translator = activeTranslator
                if (translator == null) {
                    translationInProgress = false
                    showStatus("Не удалось создать переводчик.")
                    return@addOnSuccessListener
                }

                showStatus("Язык: $languageTag. Загружаю языковую модель…")
                val conditions = DownloadConditions.Builder().build()
                translator.downloadModelIfNeeded(conditions)
                    .addOnSuccessListener {
                        if (text != lastSubmittedText) return@addOnSuccessListener
                        showStatus("Перевожу на русский…")
                        translator.translate(text)
                            .addOnSuccessListener { translated ->
                                lastTranslation = translated
                                if (text == lastSubmittedText) {
                                    showStatus("Перевод на русский:\n\n$translated")
                                }
                            }
                            .addOnFailureListener { error ->
                                showStatus("Ошибка перевода: ${error.localizedMessage ?: error.javaClass.simpleName}")
                            }
                            .addOnCompleteListener { translationInProgress = false }
                    }
                    .addOnFailureListener { error ->
                        showStatus("Не удалось загрузить модель $languageTag. Проверьте интернет: ${error.localizedMessage ?: error.javaClass.simpleName}")
                        translationInProgress = false
                    }
            }
            .addOnFailureListener { error ->
                showStatus("Ошибка определения языка: ${error.localizedMessage ?: error.javaClass.simpleName}")
                translationInProgress = false
            }
    }

    private fun showStatus(message: String) {
        handler.post {
            try {
                val wm = getSystemService(WINDOW_SERVICE) as WindowManager
                if (overlay == null) {
                    overlay = TextView(this).apply {
                        setTextColor(0xFFFFFFFF.toInt())
                        setBackgroundColor(0xE6222938.toInt())
                        textSize = 14f
                        setPadding(16, 12, 16, 12)
                        maxLines = 8
                    }
                    val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    }
                    val params = WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply { gravity = Gravity.TOP }
                    wm.addView(overlay, params)
                }
                overlay?.text = message
            } catch (e: Exception) {
                android.util.Log.e("ScreenTranslation", "Cannot show diagnostic overlay", e)
            }
        }
    }

    private fun updateStatus(message: String) = showStatus(message)

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("Screen Translation Online")
            .setContentText("Захват экрана активен")
            .setOngoing(true)
            .build()

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "Перевод экрана", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        try {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            overlay?.let { wm.removeView(it) }
        } catch (_: Exception) { }
        overlay = null
        virtualDisplay?.release()
        imageReader?.close()
        projection?.stop()
        recognizer.close()
        languageIdentifier.close()
        activeTranslator?.close()
        super.onDestroy()
    }
}
