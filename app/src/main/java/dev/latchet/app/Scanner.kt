@file:Suppress("DEPRECATION")
package dev.latchet.app

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.hardware.Camera
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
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

internal sealed interface ScanResult {
    data class Decoded(val text: String) : ScanResult
    data object Unavailable : ScanResult
}

// A single preview buffer bounds work even on a slow phone.
internal class Scanner(
    context: Context,
    val onTorchAvailabilityChanged: (Boolean) -> Unit = {},
    val result: (ScanResult) -> Unit,
) : FrameLayout(context), SurfaceHolder.Callback {
    private val surfaceView = SurfaceView(context)
    private val surfaceClipRect = Rect()
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private var camera: Camera? = null
    private var worker: ExecutorService? = null
    private var sensorOrientation = 90
    private var frontFacing = false
    private var displayOrientation = 90
    private var previewWidth = 0
    private var previewHeight = 0
    private var lastInvalidAtMs: Long? = null
    private var torchSupported = false
    private var torchEnabled = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            val activeDisplay = display
            if (activeDisplay == null || activeDisplay.displayId == displayId) {
                updateDisplayOrientation()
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
        try {
            val cameraId = findBackCameraId()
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
            camera = device
            device.setPreviewDisplay(holder)

            val orientation = computeDisplayOrientation()
            displayOrientation = orientation
            device.setDisplayOrientation(orientation)

            val params = device.parameters
            val hasTorch = supportsTorch(params.supportedFlashModes)
            if ("continuous-picture" in params.supportedFocusModes.orEmpty()) {
                params.focusMode = "continuous-picture"
            }
            val viewportWidth = width.takeIf { it > 0 } ?: holder.surfaceFrame.width()
            val viewportHeight = height.takeIf { it > 0 } ?: holder.surfaceFrame.height()
            val supported = params.supportedPreviewSizes.orEmpty().map { PreviewSize(it.width, it.height) }
            choosePreviewSize(supported, viewportWidth, viewportHeight, orientation)?.let { best ->
                params.setPreviewSize(best.width, best.height)
            }
            device.parameters = params
            torchSupported = hasTorch
            torchEnabled = false
            post { onTorchAvailabilityChanged(torchSupported) }

            val activeSize = device.parameters.previewSize
            previewWidth = activeSize.width
            previewHeight = activeSize.height
            requestLayout()

            device.startPreview()
            val executor = Executors.newSingleThreadExecutor()
            worker = executor
            val reader = QRCodeReader()
            val callback = object : Camera.PreviewCallback {
                override fun onPreviewFrame(bytes: ByteArray, source: Camera) {
                    if (camera !== source) return
                    executor.execute {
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
                        post {
                            if (camera !== source) return@post
                            if (text == null) {
                                source.setOneShotPreviewCallback(this)
                            } else if (validJoinKey(text.trim())) {
                                result(ScanResult.Decoded(text))
                            } else {
                                val now = SystemClock.elapsedRealtime()
                                if (shouldNotifyInvalidScan(now, lastInvalidAtMs)) {
                                    lastInvalidAtMs = now
                                    result(ScanResult.Decoded(text))
                                }
                                source.setOneShotPreviewCallback(this)
                            }
                        }
                    }
                }
            }
            device.setOneShotPreviewCallback(callback)
        } catch (_: Exception) {
            releaseCamera()
            result(ScanResult.Unavailable)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        updateDisplayOrientation()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        releaseCamera()
    }

    fun setTorchEnabled(enabled: Boolean): Boolean {
        val device = camera ?: return false
        return try {
            val params = device.parameters
            val mode = nextFlashMode(enabled, params.supportedFlashModes) ?: return false
            params.flashMode = mode
            device.parameters = params
            torchEnabled = enabled
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun releaseCamera() {
        val device = camera
        if (device != null && torchEnabled) {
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
        torchEnabled = false
        torchSupported = false
        post { onTorchAvailabilityChanged(false) }
        device?.release()
        camera = null
        worker?.shutdown()
        worker = null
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

    private fun computeDisplayOrientation(): Int = cameraDisplayOrientation(
        sensorOrientation = sensorOrientation,
        displayRotationDegrees = displayRotationDegrees(currentDisplayRotation()),
        frontFacing = frontFacing,
    )

    private fun updateDisplayOrientation() {
        val device = camera ?: return
        val newOrientation = computeDisplayOrientation()
        val orientationChanged = newOrientation != displayOrientation
        val aspectParityChanged = (newOrientation % 180) != (displayOrientation % 180)
        displayOrientation = newOrientation
        try {
            device.setDisplayOrientation(newOrientation)
        } catch (_: Exception) {
            return
        }
        if (orientationChanged && aspectParityChanged) {
            requestLayout()
        }
    }
}
