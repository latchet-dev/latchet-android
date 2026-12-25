package dev.latchet.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

internal sealed interface ScanResult {
    data class Decoded(val text: String) : ScanResult
    data object Unavailable : ScanResult
}

internal data class FrameSize(val width: Int, val height: Int)

internal fun chooseSize(
    sizes: List<FrameSize>,
    maxWidth: Int,
    maxHeight: Int,
    targetRatio: Double? = null,
): FrameSize? {
    if (sizes.isEmpty()) return null
    val bounded = sizes.filter { it.width <= maxWidth && it.height <= maxHeight }
    val candidates = bounded.ifEmpty {
        return sizes.minByOrNull { it.width.toLong() * it.height.toLong() }
    }
    if (targetRatio == null || targetRatio <= 0.0) {
        return candidates.maxByOrNull { it.width.toLong() * it.height.toLong() }
    }
    return candidates.minWithOrNull(
        compareBy<FrameSize> { abs(it.width.toDouble() / it.height.toDouble() - targetRatio) }
            .thenByDescending { it.width.toLong() * it.height.toLong() }
    )
}

internal fun supportsContinuousPictureAf(modes: IntArray?): Boolean =
    modes != null && CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in modes

internal fun extractLuminance(
    buffer: ByteBuffer,
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int,
): ByteArray {
    val src = buffer.duplicate()
    src.rewind()
    val out = ByteArray(width * height)
    if (pixelStride == 1 && rowStride == width) {
        src.get(out)
        return out
    }
    if (pixelStride == 1) {
        for (row in 0 until height) {
            src.position(row * rowStride)
            src.get(out, row * width, width)
        }
        return out
    }
    var dst = 0
    for (row in 0 until height) {
        val rowOffset = row * rowStride
        for (col in 0 until width) {
            out[dst++] = src.get(rowOffset + col * pixelStride)
        }
    }
    return out
}

internal fun decodeQr(reader: QRCodeReader, luminance: ByteArray, width: Int, height: Int): String? {
    val source = PlanarYUVLuminanceSource(luminance, width, height, 0, 0, width, height, false)
    return try {
        reader.decode(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: ReaderException) {
        null
    } finally {
        reader.reset()
    }
}

// A single in-flight decode bounds CPU and memory work even on a slow phone.
internal class Scanner(context: Context, val result: (ScanResult) -> Unit) :
    SurfaceView(context), SurfaceHolder.Callback {
    private val lock = Any()
    private val decoding = AtomicBoolean(false)
    private var generation = 0
    private var delivered = false
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var cameraThread: HandlerThread? = null
    private var decodeExecutor: ExecutorService? = null

    init {
        holder.addCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        closeResources()
        val token = synchronized(lock) {
            delivered = false
            ++generation
        }
        decoding.set(false)

        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            deliver(token, ScanResult.Unavailable)
            return
        }

        try {
            val manager = context.getSystemService(CameraManager::class.java)
            val cameraId = manager?.cameraIdList?.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            if (manager == null || cameraId == null) {
                deliver(token, ScanResult.Unavailable)
                return
            }

            val characteristics = manager.getCameraCharacteristics(cameraId)
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                deliver(token, ScanResult.Unavailable)
                return
            }

            val targetRatio = if (width > 0 && height > 0) {
                maxOf(width, height).toDouble() / minOf(width, height).toDouble()
            } else {
                null
            }
            val previewSizes = map.getOutputSizes(SurfaceHolder::class.java)
                ?.map { FrameSize(it.width, it.height) }
                .orEmpty()
            val previewSize = chooseSize(previewSizes, MAX_PREVIEW_WIDTH, MAX_PREVIEW_HEIGHT, targetRatio)
            if (previewSize != null) {
                holder.setFixedSize(previewSize.width, previewSize.height)
            }

            val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888)
                ?.map { FrameSize(it.width, it.height) }
                .orEmpty()
            val analysisSize = chooseSize(yuvSizes, MAX_ANALYSIS_WIDTH, MAX_ANALYSIS_HEIGHT, targetRatio)
            if (analysisSize == null) {
                deliver(token, ScanResult.Unavailable)
                return
            }

            val continuousAf = supportsContinuousPictureAf(
                characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            )
            val thread = HandlerThread("ScannerCamera").apply { start() }
            val handler = Handler(thread.looper)
            val executor = Executors.newSingleThreadExecutor()
            val reader = ImageReader.newInstance(
                analysisSize.width,
                analysisSize.height,
                ImageFormat.YUV_420_888,
                MAX_IMAGES,
            )
            val qrReader = QRCodeReader()

            reader.setOnImageAvailableListener({ source ->
                val image = try {
                    source.acquireLatestImage()
                } catch (_: IllegalStateException) {
                    null
                } ?: return@setOnImageAvailableListener
                try {
                    val active = synchronized(lock) { token == generation && !delivered }
                    if (!active || !decoding.compareAndSet(false, true)) return@setOnImageAvailableListener
                    val plane = image.planes[0]
                    val frameWidth = image.width
                    val frameHeight = image.height
                    val luminance = extractLuminance(
                        plane.buffer,
                        frameWidth,
                        frameHeight,
                        plane.rowStride,
                        plane.pixelStride,
                    )
                    try {
                        executor.execute {
                            try {
                                val text = decodeQr(qrReader, luminance, frameWidth, frameHeight)
                                if (text != null) {
                                    deliver(token, ScanResult.Decoded(text))
                                }
                            } finally {
                                decoding.set(false)
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        decoding.set(false)
                    }
                } finally {
                    image.close()
                }
            }, handler)

            synchronized(lock) {
                if (token != generation) {
                    reader.close()
                    thread.quitSafely()
                    executor.shutdownNow()
                    return
                }
                cameraThread = thread
                decodeExecutor = executor
                imageReader = reader
            }

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    val shouldStart = synchronized(lock) {
                        if (token != generation) false
                        else {
                            cameraDevice = device
                            true
                        }
                    }
                    if (!shouldStart) {
                        device.close()
                        return
                    }
                    startSession(token, device, holder, reader, handler, continuousAf)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    fail(token)
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    fail(token)
                }
            }, handler)
        } catch (_: Exception) {
            fail(token)
        }
    }

    private fun startSession(
        token: Int,
        device: CameraDevice,
        holder: SurfaceHolder,
        reader: ImageReader,
        handler: Handler,
        continuousAf: Boolean,
    ) {
        try {
            val previewSurface = holder.surface
            if (!previewSurface.isValid) {
                fail(token)
                return
            }
            val readerSurface = reader.surface
            val outputs = listOf(
                OutputConfiguration(previewSurface),
                OutputConfiguration(readerSurface),
            )
            val callbackExecutor = Executor { command -> handler.post(command) }
            val sessionCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    val shouldStart = synchronized(lock) {
                        if (token != generation) false
                        else {
                            captureSession = session
                            true
                        }
                    }
                    if (!shouldStart) {
                        try {
                            session.close()
                        } catch (_: Exception) {
                        }
                        return
                    }
                    try {
                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                            addTarget(readerSurface)
                            if (continuousAf) {
                                set(
                                    CaptureRequest.CONTROL_AF_MODE,
                                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                                )
                            }
                        }.build()
                        session.setRepeatingRequest(request, null, handler)
                    } catch (_: Exception) {
                        fail(token)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    try {
                        session.close()
                    } catch (_: Exception) {
                    }
                    fail(token)
                }
            }
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                callbackExecutor,
                sessionCallback,
            )
            device.createCaptureSession(config)
        } catch (_: Exception) {
            fail(token)
        }
    }

    private fun fail(token: Int) {
        val stillCurrent = synchronized(lock) { token == generation }
        if (!stillCurrent) return
        closeResources()
        deliver(token, ScanResult.Unavailable)
    }

    private fun deliver(token: Int, outcome: ScanResult) {
        val shouldDeliver = synchronized(lock) {
            if (token != generation || delivered) false
            else {
                delivered = true
                true
            }
        }
        if (!shouldDeliver) return
        post {
            val stillValid = synchronized(lock) { token == generation }
            if (stillValid) result(outcome)
        }
    }

    private fun closeResources() {
        val session: CameraCaptureSession?
        val device: CameraDevice?
        val reader: ImageReader?
        val thread: HandlerThread?
        val executor: ExecutorService?
        synchronized(lock) {
            session = captureSession
            captureSession = null
            device = cameraDevice
            cameraDevice = null
            reader = imageReader
            imageReader = null
            thread = cameraThread
            cameraThread = null
            executor = decodeExecutor
            decodeExecutor = null
        }
        try {
            session?.close()
        } catch (_: Exception) {
        }
        try {
            device?.close()
        } catch (_: Exception) {
        }
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        thread?.quitSafely()
        executor?.shutdownNow()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        synchronized(lock) {
            ++generation
        }
        decoding.set(false)
        closeResources()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    companion object {
        private const val MAX_PREVIEW_WIDTH = 1920
        private const val MAX_PREVIEW_HEIGHT = 1080
        private const val MAX_ANALYSIS_WIDTH = 1280
        private const val MAX_ANALYSIS_HEIGHT = 960
        private const val MAX_IMAGES = 2
    }
}
