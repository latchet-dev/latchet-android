@file:Suppress("DEPRECATION")
package dev.latchet.app

import android.content.Context
import android.hardware.Camera
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal sealed interface ScanResult {
    data class Decoded(val text: String) : ScanResult
    data object Unavailable : ScanResult
}

// A single preview buffer bounds work even on a slow phone.
internal class Scanner(context: Context, val result: (ScanResult) -> Unit) :
    SurfaceView(context), SurfaceHolder.Callback {
    private var camera: Camera? = null
    private var worker: ExecutorService? = null

    init { holder.addCallback(this) }

    override fun surfaceCreated(holder: SurfaceHolder) {
        try {
            val device = Camera.open()
            camera = device
            device.setPreviewDisplay(holder)
            device.setDisplayOrientation(90)
            val params = device.parameters
            if ("continuous-picture" in params.supportedFocusModes) {
                params.focusMode = "continuous-picture"
                device.parameters = params
            }
            val size = params.previewSize
            device.startPreview()
            val executor = Executors.newSingleThreadExecutor()
            worker = executor
            val reader = QRCodeReader()
            val callback = object : Camera.PreviewCallback {
                override fun onPreviewFrame(bytes: ByteArray, source: Camera) {
                    if (camera !== source) return
                    executor.execute {
                        val image = PlanarYUVLuminanceSource(bytes, size.width, size.height,
                            0, 0, size.width, size.height, false)
                        val text = try {
                            reader.decode(BinaryBitmap(HybridBinarizer(image))).text
                        } catch (_: ReaderException) { null }
                        post {
                            if (camera === source) {
                                if (text == null) source.setOneShotPreviewCallback(this)
                                else result(ScanResult.Decoded(text))
                            }
                        }
                    }
                }
            }
            device.setOneShotPreviewCallback(callback)
        } catch (_: Exception) {
            camera?.release()
            camera = null
            result(ScanResult.Unavailable)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        camera?.release()
        camera = null
        worker?.shutdown()
        worker = null
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
}
