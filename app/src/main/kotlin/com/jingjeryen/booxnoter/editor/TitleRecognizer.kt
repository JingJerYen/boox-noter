package com.jingjeryen.booxnoter.editor

import android.util.Log
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizer
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.recognition.Ink
import com.google.mlkit.vision.digitalink.recognition.RecognitionContext
import com.google.mlkit.vision.digitalink.recognition.WritingArea
import com.jingjeryen.booxnoter.core.PageLayout
import com.jingjeryen.booxnoter.core.Stroke

/**
 * Turns the handwritten chapter title into text, on the device (SPEC §3.5), with ML Kit Digital
 * Ink Recognition. It reads the strokes themselves (with their timing), not a picture of them.
 *
 * The Traditional Chinese (Taiwan) model is downloaded once (about 20 MB) and then works offline.
 * It also reads Latin letters and digits, which titles in science notes often mix in.
 * Every callback runs on the main thread. ML Kit needs Google Play services; without them each
 * call reports a failure instead of crashing.
 */
object TitleRecognizer {
    private const val TAG = "TitleRecognizer"

    private val model: DigitalInkRecognitionModel by lazy {
        DigitalInkRecognitionModel.builder(DigitalInkRecognitionModelIdentifier.ZH_HANI_TW).build()
    }
    private var recognizer: DigitalInkRecognizer? = null

    fun isModelReady(callback: (Boolean) -> Unit) {
        try {
            RemoteModelManager.getInstance().isModelDownloaded(model)
                .addOnSuccessListener { callback(it == true) }
                .addOnFailureListener { Log.w(TAG, "isModelDownloaded", it); callback(false) }
        } catch (t: Throwable) {
            Log.w(TAG, "isModelDownloaded", t); callback(false)
        }
    }

    fun downloadModel(callback: (Throwable?) -> Unit) {
        try {
            RemoteModelManager.getInstance().download(model, DownloadConditions.Builder().build())
                .addOnSuccessListener { callback(null) }
                .addOnFailureListener { callback(it) }
        } catch (t: Throwable) {
            callback(t)
        }
    }

    /** Up to [max] distinct candidate texts, best first. Strokes in page coordinates, in writing order. */
    fun recognize(strokes: List<Stroke>, max: Int = 6, callback: (Result<List<String>>) -> Unit) {
        try {
            val r = recognizer ?: DigitalInkRecognition.getClient(
                DigitalInkRecognizerOptions.builder(model).setMaxResultCount(max).build(),
            ).also { recognizer = it }
            val ink = toInk(strokes)
            val context = RecognitionContext.builder()
                .setPreContext("")
                .setWritingArea(WritingArea(PageLayout.PORTRAIT_W, PageLayout.TITLE_BAND))
                .build()
            r.recognize(ink, context)
                .addOnSuccessListener { result ->
                    val texts = result.candidates.map { it.text.trim() }.filter { it.isNotEmpty() }.distinct().take(max)
                    callback(Result.success(texts))
                }
                .addOnFailureListener { callback(Result.failure(it)) }
        } catch (t: Throwable) {
            callback(Result.failure(t))
        }
    }

    private fun toInk(strokes: List<Stroke>): Ink {
        val ink = Ink.builder()
        for (s in strokes.sortedBy { it.createdAt }) {
            val b = Ink.Stroke.builder()
            for (i in 0 until s.size) b.addPoint(Ink.Point.create(s.xs[i], s.ys[i], s.createdAt + s.ts[i]))
            ink.addStroke(b.build())
        }
        return ink.build()
    }
}
