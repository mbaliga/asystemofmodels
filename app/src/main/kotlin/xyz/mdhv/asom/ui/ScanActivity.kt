package xyz.mdhv.asom.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import xyz.mdhv.asom.mesh.android.QrCodes
import xyz.mdhv.asom.ui.theme.AsomTheme
import xyz.mdhv.asom.ui.theme.AsomTokens

/**
 * Scans the pairing QR of the other device. CAMERA is requested HERE and nowhere else (it is the only permission this mesh adds, `required=false` in the manifest):
 * the first time the owner taps Scan. The frames are read on the device by zxing-core (no ML Kit, no Google service) and are never stored or sent; the result is
 * the QR text, returned to the Devices screen, which hands it to `MeshNode.join`. Paste is always available without the camera.
 */
class ScanActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AsomTheme { ScanBody(onResult = { text -> setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_QR, text)); finish() }, onCancel = { finish() }) } }
    }

    companion object {
        const val EXTRA_QR = "qr"
    }
}

@Composable
private fun ScanBody(onResult: (String) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var denied by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> granted = ok; denied = !ok }
    LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(AsomTokens.Space.S4).testTag("scan_screen")) {
        Text("Point the camera at the code on the other device. Nothing is stored or sent.")
        if (granted) {
            CameraPreview(onResult, Modifier.weight(1f).fillMaxWidth())
        } else {
            Text(if (denied) "Camera access was refused. Go back and paste the pairing text instead." else "Waiting for camera permission.", Modifier.padding(AsomTokens.Space.S4))
        }
        Button(onClick = onCancel, modifier = Modifier.testTag("scan_cancel")) { Text("Cancel") }
    }
}

@Composable
private fun CameraPreview(onResult: (String) -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    var done by remember { mutableStateOf(false) }
    AndroidView(
        modifier = modifier,
        factory = { c ->
            val view = PreviewView(c)
            val future = ProcessCameraProvider.getInstance(c)
            future.addListener({
                val provider = future.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                analysis.setAnalyzer(executor) { image ->
                    try {
                        val p = image.planes[0]
                        val buf = p.buffer
                        val y = ByteArray(buf.remaining()).also { buf.get(it) }
                        val text = QrCodes.decode(y, image.width, image.height, p.rowStride)
                        if (text != null && !done) {
                            done = true
                            view.post { onResult(text) }
                        }
                    } finally {
                        image.close()
                    }
                }
                provider.unbindAll()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            }, ContextCompat.getMainExecutor(c))
            view
        },
    )
}
