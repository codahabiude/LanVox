package com.example.wifip2pchat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Plaintext pre-encryption media compression engine for LanVox:
 *  - Photos: EXIF-aware downscaling (max long edge 1080/1600/2048 px), GPS EXIF stripping,
 *    WebP lossy (API 30+) or JPEG (~80 quality), PNG preserved only when alpha is actually used.
 *  - Videos: Media3 [Transformer] H.264 + AAC `.mp4` (480p Data saver / 720p Balanced),
 *    preserving orientation & audio, live progress (0–100%), cancellable.
 *  - Large audio (WAV, or MP3/AAC/FLAC > 2 MB): `MediaCodec` + `MediaMuxer` re-encode to
 *    48–64 kbps AAC `.m4a`.
 *
 * Always cleans temporary files on completion, failure, or cancellation, and never returns
 * a compressed file unless it is strictly smaller than the original plaintext size.
 */
object MediaCompressor {

    private const val TAG = "MediaCompressor"

    data class PickedMediaInfo(
        val uri: Uri,
        val displayName: String,
        val mimeType: String,
        val originalBytes: Long,
        val durationMs: Long,
        val kind: AttachmentKind
    )

    data class CompressionOutput(
        val compressedFile: File?,
        val displayName: String,
        val mimeType: String,
        val originalBytes: Long,
        val resultBytes: Long,
        val usedCompressed: Boolean
    )

    fun inspectUri(context: Context, uri: Uri): PickedMediaInfo? {
        val resolver = context.contentResolver
        var displayName = "attachment_${System.currentTimeMillis()}"
        var sizeBytes = -1L

        runCatching {
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }
        }

        if (sizeBytes <= 0L) {
            sizeBytes = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }.getOrDefault(-1L)
        }
        val safeSize = sizeBytes.coerceAtLeast(0L)
        val mime = resolver.getType(uri)?.takeIf { it.isNotBlank() } ?: guessMimeType(displayName)
        val kind = MediaQualityPrefs.classifyAttachment(mime, displayName, safeSize)

        var durationMs = 0L
        if (kind == AttachmentKind.VIDEO || kind == AttachmentKind.AUDIO_LARGE) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?.coerceAtLeast(0L)
                    ?: 0L
            } catch (e: Exception) {
                Log.w(TAG, "Unable to read media duration: ${e.message}")
            } finally {
                runCatching { retriever.release() }
            }
        }

        return PickedMediaInfo(
            uri = uri,
            displayName = displayName,
            mimeType = mime,
            originalBytes = safeSize,
            durationMs = durationMs,
            kind = kind
        )
    }

    suspend fun compressIfBeneficial(
        context: Context,
        info: PickedMediaInfo,
        quality: MediaQuality,
        onProgress: (Int) -> Unit,
        onRegisterCancel: ((() -> Unit) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
    ): CompressionOutput = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        when (info.kind) {
            AttachmentKind.IMAGE -> compressImage(context, info, quality, onProgress, isCancelled)
            AttachmentKind.VIDEO -> compressVideo(context, info, quality, onProgress, onRegisterCancel, isCancelled)
            AttachmentKind.AUDIO_LARGE -> compressAudio(context, info, quality, onProgress, isCancelled)
            AttachmentKind.OTHER -> CompressionOutput(
                compressedFile = null,
                displayName = info.displayName,
                mimeType = info.mimeType,
                originalBytes = info.originalBytes,
                resultBytes = info.originalBytes,
                usedCompressed = false
            )
        }.also { out ->
            val elapsedMs = System.currentTimeMillis() - startMs
            Log.i(
                TAG,
                "compressIfBeneficial kind=${info.kind} quality=${quality.key} " +
                    "orig=${info.originalBytes} out=${out.resultBytes} used=${out.usedCompressed} (${elapsedMs}ms)"
            )
        }
    }

    // ========================== Photos ==========================

    private fun compressImage(
        context: Context,
        info: PickedMediaInfo,
        quality: MediaQuality,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean
    ): CompressionOutput {
        val resolver = context.contentResolver
        onProgress(10)
        if (isCancelled()) throw CancellationException("Image compression cancelled")

        val orientation = runCatching {
            resolver.openInputStream(info.uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL) ?: ExifInterface.ORIENTATION_NORMAL

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(info.uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) {
            return fallbackOriginal(info)
        }

        val maxEdge = quality.photoMaxLongEdgePx
        var inSampleSize = 1
        val longRaw = maxOf(rawW, rawH)
        while ((longRaw / (inSampleSize * 2)) >= maxEdge) {
            inSampleSize *= 2
        }

        if (isCancelled()) throw CancellationException("Image compression cancelled")
        onProgress(35)

        val decodeOpts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = resolver.openInputStream(info.uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return fallbackOriginal(info)

        var orientedBitmap: Bitmap = applyExifOrientation(decoded, orientation)
        if (orientedBitmap !== decoded) {
            decoded.recycle()
        }

        if (isCancelled()) {
            orientedBitmap.recycle()
            throw CancellationException("Image compression cancelled")
        }
        onProgress(60)

        val currentLong = maxOf(orientedBitmap.width, orientedBitmap.height)
        val scaledBitmap = if (currentLong > maxEdge) {
            val scale = maxEdge.toFloat() / currentLong.toFloat()
            val targetW = (orientedBitmap.width * scale).toInt().coerceAtLeast(1)
            val targetH = (orientedBitmap.height * scale).toInt().coerceAtLeast(1)
            val resized = Bitmap.createScaledBitmap(orientedBitmap, targetW, targetH, true)
            if (resized !== orientedBitmap) {
                orientedBitmap.recycle()
            }
            resized
        } else {
            orientedBitmap
        }

        val isSourcePng = info.mimeType.equals("image/png", ignoreCase = true) ||
            info.displayName.endsWith(".png", ignoreCase = true)
        val preservePngAlpha = isSourcePng && hasNonOpaqueAlpha(scaledBitmap)

        val format: Bitmap.CompressFormat
        val outExt: String
        val outMime: String
        val compressQuality: Int

        when {
            preservePngAlpha -> {
                format = Bitmap.CompressFormat.PNG
                outExt = "png"
                outMime = "image/png"
                compressQuality = 100
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                format = Bitmap.CompressFormat.WEBP_LOSSY
                outExt = "webp"
                outMime = "image/webp"
                compressQuality = quality.photoJpegQuality
            }
            else -> {
                format = Bitmap.CompressFormat.JPEG
                outExt = "jpg"
                outMime = "image/jpeg"
                compressQuality = quality.photoJpegQuality
            }
        }

        val outFile = createTempFile(context, outExt)
        var encodedOk = false
        try {
            if (isCancelled()) throw CancellationException("Image compression cancelled")
            FileOutputStream(outFile).use { fos ->
                encodedOk = scaledBitmap.compress(format, compressQuality, fos)
                fos.flush()
            }
        } finally {
            scaledBitmap.recycle()
        }

        onProgress(95)
        if (isCancelled()) {
            outFile.delete()
            throw CancellationException("Image compression cancelled")
        }

        val outLen = outFile.length()
        if (!encodedOk || !MediaQualityPrefs.shouldUseCompressed(info.originalBytes, outLen)) {
            outFile.delete()
            return fallbackOriginal(info)
        }

        val baseName = info.displayName.substringBeforeLast('.', info.displayName).ifBlank { "photo" }
        onProgress(100)
        return CompressionOutput(
            compressedFile = outFile,
            displayName = "$baseName.$outExt",
            mimeType = outMime,
            originalBytes = info.originalBytes,
            resultBytes = outLen,
            usedCompressed = true
        )
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }

    private fun hasNonOpaqueAlpha(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        val stepX = (w / 40).coerceAtLeast(1)
        val stepY = (h / 40).coerceAtLeast(1)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                if (((bitmap.getPixel(x, y) ushr 24) and 0xFF) < 250) {
                    return true
                }
                x += stepX
            }
            y += stepY
        }
        return false
    }

    // ========================== Videos (Media3 Transformer) ==========================

    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun compressVideo(
        context: Context,
        info: PickedMediaInfo,
        quality: MediaQuality,
        onProgress: (Int) -> Unit,
        onRegisterCancel: ((() -> Unit) -> Unit)?,
        isCancelled: () -> Boolean
    ): CompressionOutput {
        if (isCancelled()) throw CancellationException("Video compression cancelled")
        val appContext = context.applicationContext
        val outFile = createTempFile(appContext, "mp4")
        val mainHandler = Handler(Looper.getMainLooper())
        val finished = AtomicBoolean(false)

        return try {
            val completed = suspendCancellableCoroutine<Boolean> { cont ->
                val activeTransformerRef = arrayOfNulls<Transformer>(1)
                var pollRunnable: Runnable? = null

                val stopPoller = {
                    pollRunnable?.let { mainHandler.removeCallbacks(it) }
                    pollRunnable = null
                }

                val cancelAction = {
                    if (finished.compareAndSet(false, true)) {
                        mainHandler.post {
                            stopPoller()
                            runCatching { activeTransformerRef[0]?.cancel() }
                            outFile.delete()
                        }
                        if (cont.isActive) {
                            cont.resumeWithException(CancellationException("Video compression cancelled"))
                        }
                    }
                }
                onRegisterCancel?.invoke(cancelAction)
                cont.invokeOnCancellation { cancelAction() }

                mainHandler.post {
                    if (finished.get() || isCancelled()) {
                        outFile.delete()
                        if (cont.isActive) {
                            cont.resumeWithException(CancellationException("Video compression cancelled"))
                        }
                        return@post
                    }

                    val listener = object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            stopPoller()
                            if (finished.compareAndSet(false, true) && cont.isActive) {
                                cont.resume(true)
                            }
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            stopPoller()
                            Log.w(TAG, "Media3 Transformer error: ${exportException.message}", exportException)
                            if (finished.compareAndSet(false, true)) {
                                outFile.delete()
                                if (cont.isActive) {
                                    cont.resume(false)
                                }
                            }
                        }
                    }

                    val encoderFactory = DefaultEncoderFactory.Builder(appContext)
                        .setRequestedVideoEncoderSettings(
                            VideoEncoderSettings.Builder()
                                .setBitrate(quality.videoBitrateBps)
                                .build()
                        )
                        .build()

                    val transformer = Transformer.Builder(appContext)
                        .setVideoMimeType(MimeTypes.VIDEO_H264)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setEncoderFactory(encoderFactory)
                        .addListener(listener)
                        .build()
                    activeTransformerRef[0] = transformer

                    val targetHeight = resolveVideoTargetHeight(context, info.uri, quality.videoMaxShortEdgePx)
                    val videoEffects = if (targetHeight != null) {
                        listOf(Presentation.createForHeight(targetHeight))
                    } else {
                        emptyList()
                    }
                    val editedMediaItem = EditedMediaItem.Builder(MediaItem.fromUri(info.uri))
                        .setEffects(Effects(emptyList(), videoEffects))
                        .build()

                    runCatching {
                        transformer.start(editedMediaItem, outFile.absolutePath)
                    }.onFailure { err ->
                        stopPoller()
                        Log.w(TAG, "Failed to start Media3 Transformer: ${err.message}", err)
                        if (finished.compareAndSet(false, true)) {
                            outFile.delete()
                            if (cont.isActive) cont.resume(false)
                        }
                        return@post
                    }

                    val progressHolder = ProgressHolder()
                    val poller = object : Runnable {
                        override fun run() {
                            if (finished.get() || !cont.isActive) return
                            if (isCancelled()) {
                                cancelAction()
                                return
                            }
                            val state = runCatching { transformer.getProgress(progressHolder) }.getOrDefault(
                                Transformer.PROGRESS_STATE_NOT_STARTED
                            )
                            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                                onProgress(progressHolder.progress.coerceIn(1, 99))
                            }
                            mainHandler.postDelayed(this, 140L)
                        }
                    }
                    pollRunnable = poller
                    mainHandler.postDelayed(poller, 140L)
                }
            }

            if (!completed) {
                outFile.delete()
                return fallbackOriginal(info)
            }
            val outLen = outFile.length()
            if (!MediaQualityPrefs.shouldUseCompressed(info.originalBytes, outLen)) {
                outFile.delete()
                return fallbackOriginal(info)
            }
            val baseName = info.displayName.substringBeforeLast('.', info.displayName).ifBlank { "video" }
            onProgress(100)
            CompressionOutput(
                compressedFile = outFile,
                displayName = "$baseName.mp4",
                mimeType = "video/mp4",
                originalBytes = info.originalBytes,
                resultBytes = outLen,
                usedCompressed = true
            )
        } catch (ce: CancellationException) {
            outFile.delete()
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Video compression failed cleanly, falling back to original: ${t.message}")
            outFile.delete()
            fallbackOriginal(info)
        }
    }

    // ========================== Large Audio (MediaCodec -> AAC .m4a) ==========================

    private fun compressAudio(
        context: Context,
        info: PickedMediaInfo,
        quality: MediaQuality,
        onProgress: (Int) -> Unit,
        isCancelled: () -> Boolean
    ): CompressionOutput {
        if (isCancelled()) throw CancellationException("Audio compression cancelled")
        val outFile = createTempFile(context, "m4a")
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            extractor.setDataSource(context, info.uri, null)
            var audioTrackIdx = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrackIdx < 0 || inputFormat == null) {
                outFile.delete()
                return fallbackOriginal(info)
            }

            extractor.selectTrack(audioTrackIdx)
            val inMime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return fallbackOriginal(info)
            val sampleRate = if (inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 48_000)
            } else {
                44_100
            }
            val channelCount = if (inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            } else {
                1
            }
            val durationUs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inputFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1L)
            } else {
                (info.durationMs * 1000L).coerceAtLeast(1L)
            }

            val isRawPcm = inMime.equals("audio/raw", ignoreCase = true)
            if (!isRawPcm) {
                decoder = MediaCodec.createDecoderByType(inMime).apply {
                    configure(inputFormat, null, null, 0)
                    start()
                }
            }

            val encFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                sampleRate,
                channelCount
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, quality.audioBitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerTrackIdx = -1

            val timeoutUs = 10_000L
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var extractorEos = false
            var decoderEos = isRawPcm
            var encoderInputEos = false
            var encoderOutputEos = false
            val pcmScratch = ByteBuffer.allocate(64 * 1024)
            var lastReportedPct = -1

            while (!encoderOutputEos) {
                if (isCancelled()) throw CancellationException("Audio compression cancelled")

                if (isRawPcm) {
                    if (!encoderInputEos) {
                        val encInIdx = encoder.dequeueInputBuffer(timeoutUs)
                        if (encInIdx >= 0) {
                            val encBuf = encoder.getInputBuffer(encInIdx)
                            if (encBuf != null) {
                                val sampleSize = extractor.readSampleData(encBuf, 0)
                                if (sampleSize < 0) {
                                    encoder.queueInputBuffer(encInIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    encoderInputEos = true
                                } else {
                                    val pts = extractor.sampleTime.coerceAtLeast(0L)
                                    encoder.queueInputBuffer(encInIdx, 0, sampleSize, pts, 0)
                                    val pct = ((pts * 100L) / durationUs).toInt().coerceIn(0, 99)
                                    if (pct != lastReportedPct) {
                                        lastReportedPct = pct
                                        onProgress(pct)
                                    }
                                    extractor.advance()
                                }
                            }
                        }
                    }
                } else {
                    val activeDecoder = decoder!!
                    if (!extractorEos) {
                        val decInIdx = activeDecoder.dequeueInputBuffer(timeoutUs)
                        if (decInIdx >= 0) {
                            val decBuf = activeDecoder.getInputBuffer(decInIdx)
                            if (decBuf != null) {
                                val sampleSize = extractor.readSampleData(decBuf, 0)
                                if (sampleSize < 0) {
                                    activeDecoder.queueInputBuffer(decInIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    extractorEos = true
                                } else {
                                    val pts = extractor.sampleTime.coerceAtLeast(0L)
                                    activeDecoder.queueInputBuffer(decInIdx, 0, sampleSize, pts, 0)
                                    val pct = ((pts * 100L) / durationUs).toInt().coerceIn(0, 99)
                                    if (pct != lastReportedPct) {
                                        lastReportedPct = pct
                                        onProgress(pct)
                                    }
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    if (!decoderEos && !encoderInputEos) {
                        val decOutIdx = activeDecoder.dequeueOutputBuffer(decInfo, timeoutUs)
                        if (decOutIdx >= 0) {
                            val decOutBuf = activeDecoder.getOutputBuffer(decOutIdx)
                            if (decOutBuf != null && decInfo.size > 0) {
                                decOutBuf.position(decInfo.offset)
                                decOutBuf.limit(decInfo.offset + decInfo.size)
                                pcmScratch.clear()
                                var remaining = decInfo.size
                                var chunkPts = decInfo.presentationTimeUs
                                while (remaining > 0) {
                                    if (isCancelled()) throw CancellationException("Audio compression cancelled")
                                    val encInIdx = encoder.dequeueInputBuffer(timeoutUs)
                                    if (encInIdx >= 0) {
                                        val encBuf = encoder.getInputBuffer(encInIdx)
                                        if (encBuf != null) {
                                            encBuf.clear()
                                            val toCopy = minOf(remaining, encBuf.remaining())
                                            val prevLimit = decOutBuf.limit()
                                            decOutBuf.limit(decOutBuf.position() + toCopy)
                                            encBuf.put(decOutBuf)
                                            decOutBuf.limit(prevLimit)
                                            encoder.queueInputBuffer(encInIdx, 0, toCopy, chunkPts, 0)
                                            remaining -= toCopy
                                            chunkPts += (toCopy.toLong() * 1_000_000L) / (sampleRate * channelCount * 2L).coerceAtLeast(1L)
                                        }
                                    }
                                }
                            }
                            val eos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            activeDecoder.releaseOutputBuffer(decOutIdx, false)
                            if (eos) {
                                decoderEos = true
                                val eosEncIdx = encoder.dequeueInputBuffer(timeoutUs)
                                if (eosEncIdx >= 0) {
                                    encoder.queueInputBuffer(eosEncIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    encoderInputEos = true
                                }
                            }
                        }
                    } else if (decoderEos && !encoderInputEos) {
                        val eosEncIdx = encoder.dequeueInputBuffer(timeoutUs)
                        if (eosEncIdx >= 0) {
                            encoder.queueInputBuffer(eosEncIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            encoderInputEos = true
                        }
                    }
                }

                // Drain AAC encoder into MediaMuxer
                var drainLoop = true
                while (drainLoop) {
                    val encOutIdx = encoder.dequeueOutputBuffer(encInfo, timeoutUs)
                    when {
                        encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                muxerTrackIdx = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        encOutIdx >= 0 -> {
                            val encOutBuf = encoder.getOutputBuffer(encOutIdx)
                            val isConfig = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (!isConfig && encOutBuf != null && encInfo.size > 0 && muxerStarted && muxerTrackIdx >= 0) {
                                encOutBuf.position(encInfo.offset)
                                encOutBuf.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(muxerTrackIdx, encOutBuf, encInfo)
                            }
                            val eos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            encoder.releaseOutputBuffer(encOutIdx, false)
                            if (eos) {
                                encoderOutputEos = true
                                drainLoop = false
                            }
                        }
                        else -> drainLoop = false
                    }
                }
            }

            if (muxerStarted) {
                runCatching { muxer.stop() }
            }

            val outLen = outFile.length()
            if (!MediaQualityPrefs.shouldUseCompressed(info.originalBytes, outLen)) {
                outFile.delete()
                return fallbackOriginal(info)
            }
            val baseName = info.displayName.substringBeforeLast('.', info.displayName).ifBlank { "audio" }
            onProgress(100)
            return CompressionOutput(
                compressedFile = outFile,
                displayName = "$baseName.m4a",
                mimeType = "audio/mp4",
                originalBytes = info.originalBytes,
                resultBytes = outLen,
                usedCompressed = true
            )
        } catch (ce: CancellationException) {
            outFile.delete()
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Audio AAC transcode failed cleanly, using original: ${t.message}")
            outFile.delete()
            return fallbackOriginal(info)
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun resolveVideoTargetHeight(context: Context, uri: Uri, maxShortEdgePx: Int): Int? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rawW <= 0 || rawH <= 0) return maxShortEdgePx
            val (w, h) = if (rot == 90 || rot == 270) rawH to rawW else rawW to rawH
            val shortEdge = minOf(w, h)
            if (shortEdge <= maxShortEdgePx) {
                null // Do not upscale videos already <= target short edge
            } else {
                val scale = maxShortEdgePx.toDouble() / shortEdge.toDouble()
                val evenHeight = ((h * scale).toInt() / 2) * 2
                evenHeight.coerceAtLeast(120)
            }
        } catch (_: Exception) {
            maxShortEdgePx
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun fallbackOriginal(info: PickedMediaInfo): CompressionOutput =
        CompressionOutput(
            compressedFile = null,
            displayName = info.displayName,
            mimeType = info.mimeType,
            originalBytes = info.originalBytes,
            resultBytes = info.originalBytes,
            usedCompressed = false
        )

    private fun createTempFile(context: Context, ext: String): File {
        val dir = File(context.cacheDir, "media_compress").apply { mkdirs() }
        return File(dir, "lvx_comp_${UUID.randomUUID()}.$ext")
    }

    private fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        } else {
            "application/octet-stream"
        }
    }
}
