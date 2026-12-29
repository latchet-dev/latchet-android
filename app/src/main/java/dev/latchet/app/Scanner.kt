@file:Suppress("DEPRECATION")
package dev.latchet.app

import android.content.Context
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.Camera
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

internal sealed interface ScanResult {
    data class Decoded(val text: String) : ScanResult
    data object Unavailable : ScanResult
}

// A single reusable preview buffer bounds work and avoids per-frame allocations even on a slow phone.
internal class Scanner(
    context: Context,
    val onTorchAvailabilityChanged: (Boolean) -> Unit = {},
    val onTorchStateChanged: (Boolean) -> Unit = {},
    val result: (ScanResult) -> Unit,
) : FrameLayout(context), SurfaceHolder.Callback {
    private val surfaceView = SurfaceView(context)
    private val surfaceClipRect = Rect()
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager

    // Owned and mutated on the main thread; read across threads to discard stale callbacks.
    @Volatile
    private var session = 0L
    private var displayOrientation = 90
    private var previewWidth = 0
    private var previewHeight = 0
    private var lastInvalidAtMs: Long? = null

    // Owned and mutated exclusively on the camera HandlerThread.
    private var camera: Camera? = null
    private var worker: ExecutorService? = null
    private var sensorOrientation = 90
    private var frontFacing = false
    private var cameraDisplayOrientation = 90
    private var torchEnabled = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            val activeDisplay = display
            if (activeDisplay == null || activeDisplay.displayId == displayId) {
                requestDisplayOrientationUpdate()
            }
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        clipChildren = true
        clipToPadding = true
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        surfaceView.holder.addCallback(this)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        displayManager?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
    }

    override fun onDetachedFromWindow() {
        displayManager?.unregisterDisplayListener(displayListener)
        if (session > 0L) {
            ++session
            cameraHandler.post { releaseCameraOnThread() }
        }
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val viewportWidth = getDefaultSize(suggestedMinimumWidth, widthMeasureSpec)
        val viewportHeight = getDefaultSize(suggestedMinimumHeight, heightMeasureSpec)
        setMeasuredDimension(viewportWidth, viewportHeight)
        val childSize = previewLayoutSize(
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            previewWidth = previewWidth,
            previewHeight = previewHeight,
            displayOrientation = displayOrientation,
        )
        surfaceView.measure(
            MeasureSpec.makeMeasureSpec(childSize.width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(childSize.height, MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val viewportWidth = right - left
        val viewportHeight = bottom - top
        val childWidth = surfaceView.measuredWidth
        val childHeight = surfaceView.measuredHeight
        val dx = (viewportWidth - childWidth) / 2
        val dy = (viewportHeight - childHeight) / 2
        surfaceView.layout(dx, dy, dx + childWidth, dy + childHeight)
        surfaceView.clipBounds = if (dx < 0 || dy < 0) {
            surfaceClipRect.set(-dx, -dy, -dx + viewportWidth, -dy + viewportHeight)
            surfaceClipRect
        } else {
            null
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val currentSession = ++session
        val viewportWidth = width.takeIf { it > 0 } ?: holder.surfaceFrame.width()
        val viewportHeight = height.takeIf { it > 0 } ?: holder.surfaceFrame.height()
        val displayRotation = currentDisplayRotation()
        cameraHandler.post {
            openCameraOnThread(
                expectedSession = currentSession,
                holder = holder,
                viewportWidth = viewportWidth,
                viewportHeight = viewportHeight,
                displayRotation = displayRotation,
            )
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        requestDisplayOrientationUpdate()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        val hadSession = session > 0L
        if (hadSession) {
            ++session
        }
        post {
            onTorchAvailabilityChanged(false)
            onTorchStateChanged(false)
        }
        if (hadSession) {
            cameraHandler.post { releaseCameraOnThread() }
        }
    }

    fun setTorchEnabled(enabled: Boolean) {
        val expectedSession = session
        if (expectedSession == 0L) {
            post { onTorchStateChanged(false) }
            return
        }
        cameraHandler.post {
            if (session != expectedSession) return@post
            val device = camera
            if (device == null) {
                torchEnabled = false
                post {
                    if (session == expectedSession) {
                        onTorchStateChanged(false)
                    }
                }
                return@post
            }
            val confirmed = try {
                val params = device.parameters
                val mode = nextFlashMode(enabled, params.supportedFlashModes)
                if (mode != null) {
                    params.flashMode = mode
                    device.parameters = params
                    enabled
                } else {
                    torchEnabled
                }
            } catch (_: Exception) {
                torchEnabled
            }
            torchEnabled = confirmed
            post {
                if (session == expectedSession) {
                    onTorchStateChanged(confirmed)
                }
            }
        }
    }

    private fun openCameraOnThread(
        expectedSession: Long,
        holder: SurfaceHolder,
        viewportWidth: Int,
        viewportHeight: Int,
        displayRotation: Int,
    ) {
        if (session != expectedSession) return
        releaseCameraOnThread()

        var openedDevice: Camera? = null
        try {
            val cameraId = findBackCameraId()
            if (session != expectedSession) return

            val info = Camera.CameraInfo()
            val device = if (cameraId >= 0) {
                Camera.getCameraInfo(cameraId, info)
                sensorOrientation = info.orientation
                frontFacing = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT
                Camera.open(cameraId)
            } else {
                sensorOrientation = 90
                frontFacing = false
                Camera.open()
            } ?: throw IllegalStateException("Camera unavailable")
            openedDevice = device

            if (session != expectedSession) {
                safeRelease(device)
                return
            }

            device.setPreviewDisplay(holder)

            val orientation = cameraDisplayOrientation(
                sensorOrientation = sensorOrientation,
                displayRotationDegrees = displayRotationDegrees(displayRotation),
                frontFacing = frontFacing,
            )
            cameraDisplayOrientation = orientation
            device.setDisplayOrientation(orientation)

            val params = device.parameters
            val hasTorch = supportsTorch(params.supportedFlashModes)
            if ("continuous-picture" in params.supportedFocusModes.orEmpty()) {
                params.focusMode = "continuous-picture"
            }
            val supported = params.supportedPreviewSizes.orEmpty().map { PreviewSize(it.width, it.height) }
            choosePreviewSize(supported, viewportWidth, viewportHeight, orientation)?.let { best ->
                params.setPreviewSize(best.width, best.height)
            }
            device.parameters = params

            val activeSize = device.parameters.previewSize
            val bitsPerPixel = ImageFormat.getBitsPerPixel(ImageFormat.NV21)
            val bufferSize = if (activeSize.width > 0 && activeSize.height > 0 && bitsPerPixel > 0) {
                val bytes = (activeSize.width.toLong() * activeSize.height.toLong() * bitsPerPixel.toLong() + 7L) / 8L
                if (bytes in 1L..Int.MAX_VALUE) bytes.toInt() else 0
            } else {
                0
            }
            if (bufferSize <= 0) {
                throw IllegalStateException("Invalid preview buffer size")
            }

            if (session != expectedSession) {
                safeRelease(device)
                return
            }

            val executor = Executors.newSingleThreadExecutor()
            val reader = QRCodeReader()
            val frameBuffer = ByteArray(bufferSize)
            val callback = Camera.PreviewCallback { bytes, source ->
                if (bytes == null || session != expectedSession || camera !== source) return@PreviewCallback
                try {
                    executor.execute {
                        if (session != expectedSession) return@execute
                        val image = PlanarYUVLuminanceSource(
                            bytes, activeSize.width, activeSize.height,
                            0, 0, activeSize.width, activeSize.height, false,
                        )
                        val text = try {
                            reader.decode(BinaryBitmap(HybridBinarizer(image))).text
                        } catch (_: ReaderException) {
                            null
                        } finally {
                            reader.reset()
                        }
                        if (session != expectedSession) return@execute
                        if (text == null) {
                            requeuePreviewBuffer(expectedSession, source, bytes)
                        } else if (validJoinKey(text.trim())) {
                            post {
                                if (session == expectedSession) {
                                    result(ScanResult.Decoded(text))
                                }
                            }
                        } else {
                            post {
                                if (session != expectedSession) return@post
                                val now = SystemClock.elapsedRealtime()
                                if (shouldNotifyInvalidScan(now, lastInvalidAtMs)) {
                                    lastInvalidAtMs = now
                                    result(ScanResult.Decoded(text))
                                }
                                requeuePreviewBuffer(expectedSession, source, bytes)
                            }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    // Decode executor shut down during teardown.
                }
            }

            camera = device
            worker = executor
            torchEnabled = false

            device.setPreviewCallbackWithBuffer(callback)
            device.addCallbackBuffer(frameBuffer)
            device.startPreview()

            post {
                if (session != expectedSession) return@post
                displayOrientation = orientation
                previewWidth = activeSize.width
                previewHeight = activeSize.height
                requestLayout()
                onTorchAvailabilityChanged(hasTorch)
                onTorchStateChanged(false)
            }
        } catch (_: Exception) {
            if (camera == null && openedDevice != null) {
                safeRelease(openedDevice)
            } else {
                releaseCameraOnThread()
            }
            if (session == expectedSession) {
                post {
                    if (session == expectedSession) {
                        onTorchAvailabilityChanged(false)
                        onTorchStateChanged(false)
                        result(ScanResult.Unavailable)
                    }
                }
            }
        }
    }

    private fun requeuePreviewBuffer(expectedSession: Long, source: Camera, bytes: ByteArray) {
        cameraHandler.post {
            if (session != expectedSession || camera !== source) return@post
            try {
                source.addCallbackBuffer(bytes)
            } catch (_: Exception) {
                // Camera released or surface invalid.
            }
        }
    }

    private fun releaseCameraOnThread() {
        val device = camera
        camera = null
        val activeWorker = worker
        worker = null
        activeWorker?.shutdownNow()
        val wasTorchEnabled = torchEnabled
        torchEnabled = false
        if (device != null) {
            try {
                device.setPreviewCallbackWithBuffer(null)
            } catch (_: Exception) {
                // Best-effort callback clear during teardown.
            }
            if (wasTorchEnabled) {
                try {
                    val params = device.parameters
                    nextFlashMode(enabled = false, params.supportedFlashModes)?.let { mode ->
                        params.flashMode = mode
                        device.parameters = params
                    }
                } catch (_: Exception) {
                    // Best-effort flash shutoff before releasing camera hardware.
                }
            }
            try {
                device.stopPreview()
            } catch (_: Exception) {
                // Surface may already be invalid during teardown.
            }
            safeRelease(device)
        }
    }

    private fun safeRelease(device: Camera) {
        try {
            device.release()
        } catch (_: Exception) {
            // Best-effort hardware release.
        }
    }

    private fun findBackCameraId(): Int {
        val count = Camera.getNumberOfCameras()
        val info = Camera.CameraInfo()
        for (id in 0 until count) {
            Camera.getCameraInfo(id, info)
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) return id
        }
        return if (count > 0) 0 else -1
    }

    private fun currentDisplayRotation(): Int {
        display?.let { return it.rotation }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.display?.rotation ?: Surface.ROTATION_0
        } else {
            (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                ?.defaultDisplay?.rotation ?: Surface.ROTATION_0
        }
    }

    private fun requestDisplayOrientationUpdate() {
        val expectedSession = session
        if (expectedSession == 0L) return
        val rotation = currentDisplayRotation()
        cameraHandler.post {
            if (session != expectedSession) return@post
            val device = camera ?: return@post
            val newOrientation = cameraDisplayOrientation(
                sensorOrientation = sensorOrientation,
                displayRotationDegrees = displayRotationDegrees(rotation),
                frontFacing = frontFacing,
            )
            val previousOrientation = cameraDisplayOrientation
            if (newOrientation == previousOrientation) return@post
            val aspectParityChanged = (newOrientation % 180) != (previousOrientation % 180)
            try {
                device.setDisplayOrientation(newOrientation)
            } catch (_: Exception) {
                return@post
            }
            cameraDisplayOrientation = newOrientation
            post {
                if (session != expectedSession) return@post
                displayOrientation = newOrientation
                if (aspectParityChanged) {
                    requestLayout()
                }
            }
        }
    }

    companion object {
        private val cameraHandler: Handler by lazy {
            val thread = HandlerThread("latchet-scanner-camera").apply { start() }
            Handler(thread.looper)
        }
    }
}
