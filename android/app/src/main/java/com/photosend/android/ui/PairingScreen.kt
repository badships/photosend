package com.photosend.android.ui

import android.Manifest
import android.annotation.SuppressLint
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val PAIRING_JSON_PLACEHOLDER = """{
  "v": 1,
  "name": "My Mac",
  "lan_host": "192.168.1.20",
  "tailscale_host": "100.64.0.10",
  "port": 48321,
  "pairing_token": "<pairing-token>"
}"""

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairingScreen(
    state: PairingUiState,
    onSubmitJson: (String) -> Unit,
    onClearError: () -> Unit,
    onPaired: () -> Unit,
    onConsumePairedTarget: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var jsonInput by rememberSaveable { mutableStateOf("") }
    var hasCameraPermission by remember {
        mutableStateOf(PermissionsHelper.hasCameraPermission(context))
    }
    val scanGate = remember { QrScanGate() }
    val scanEnabled = !state.isSubmitting && state.pairedTargetId == null

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(state.pairedTargetId) {
        if (state.pairedTargetId != null) {
            onConsumePairedTarget()
            onPaired()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("添加接收端") },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.semantics { contentDescription = "返回" },
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            TabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = {
                        selectedTab = 0
                        if (scanEnabled) {
                            scanGate.reset()
                            onClearError()
                        }
                    },
                    text = { Text("扫码配对") },
                    modifier = Modifier.semantics { contentDescription = "切换到扫码配对" },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = {
                        selectedTab = 1
                        if (scanEnabled) {
                            scanGate.reset()
                            onClearError()
                        }
                    },
                    text = { Text("粘贴 JSON") },
                    modifier = Modifier.semantics { contentDescription = "切换到粘贴 JSON 配对" },
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (selectedTab == 0) {
                    QrScannerTab(
                        hasCameraPermission = hasCameraPermission,
                        scanEnabled = scanEnabled,
                        scanGate = scanGate,
                        hasError = state.errorMessage != null,
                        onRequestCameraPermission = {
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        },
                        onSwitchToManual = { selectedTab = 1 },
                        onQrDecoded = { payload ->
                            if (scanEnabled) {
                                onSubmitJson(payload)
                            }
                        },
                        onRetryScan = {
                            scanGate.reset()
                            onClearError()
                        },
                    )
                } else {
                    PasteJsonTab(
                        jsonInput = jsonInput,
                        isSubmitting = state.isSubmitting,
                        onJsonChange = {
                            jsonInput = it
                            if (state.errorMessage != null) {
                                onClearError()
                            }
                        },
                        onSubmit = { onSubmitJson(jsonInput) },
                    )
                }

                if (state.isSubmitting) {
                    RowWithProgress("正在与接收端完成配对…")
                }

                if (state.errorMessage != null) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = state.errorMessage,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RowWithProgress(text: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp))
                Spacer(modifier = Modifier.height(8.dp))
                Text(text = text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun QrScannerTab(
    hasCameraPermission: Boolean,
    scanEnabled: Boolean,
    scanGate: QrScanGate,
    hasError: Boolean,
    onRequestCameraPermission: () -> Unit,
    onSwitchToManual: () -> Unit,
    onQrDecoded: (String) -> Unit,
    onRetryScan: () -> Unit,
) {
    if (!hasCameraPermission) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "需要相机权限以扫描配对二维码",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = "仅用于本地离线识别二维码，不上传任何画面。也可改用「粘贴 JSON」完成配对。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onRequestCameraPermission) {
                    Text("授予相机权限")
                }
                OutlinedButton(onClick = onSwitchToManual) {
                    Text("改用粘贴 JSON")
                }
            }
        }
        return
    }

    Text(
        text = "将接收端显示的配对二维码置于取景框内。",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    CameraQrPreview(
        enabled = scanEnabled,
        scanGate = scanGate,
        onQrDecoded = onQrDecoded,
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .semantics { contentDescription = "二维码扫描取景框" },
    )

    if (hasError) {
        OutlinedButton(
            onClick = onRetryScan,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("重新扫码")
        }
    }
}

@Composable
private fun PasteJsonTab(
    jsonInput: String,
    isSubmitting: Boolean,
    onJsonChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    Text(
        text = "粘贴接收端生成的 v1 配对 JSON。仅允许局域网（RFC 1918 / 127.0.0.0/8）与 Tailscale 地址（100.64.0.0/10、*.ts.net）。",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    OutlinedTextField(
        value = jsonInput,
        onValueChange = onJsonChange,
        label = { Text("配对 JSON") },
        placeholder = { Text(PAIRING_JSON_PLACEHOLDER) },
        minLines = 7,
        maxLines = 12,
        enabled = !isSubmitting,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = "配对 JSON 输入框" },
    )

    Button(
        onClick = onSubmit,
        enabled = jsonInput.isNotBlank() && !isSubmitting,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = "提交配对" },
    ) {
        Text("立即配对")
    }
}

@Composable
private fun CameraQrPreview(
    enabled: Boolean,
    scanGate: QrScanGate,
    onQrDecoded: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val previewView = remember { PreviewView(context) }
    val currentOnQrDecoded = remember { mutableStateOf(onQrDecoded) }
    val currentEnabled = remember { AtomicBoolean(enabled) }

    currentOnQrDecoded.value = onQrDecoded
    currentEnabled.set(enabled)

    DisposableEffect(lifecycleOwner, previewView, scanGate) {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        var boundProvider: ProcessCameraProvider? = null
        val analyzer = QrCodeAnalyzer { decoded ->
            if (!currentEnabled.get()) return@QrCodeAnalyzer
            val accepted = scanGate.tryAccept(decoded) ?: return@QrCodeAnalyzer
            mainExecutor.execute {
                if (currentEnabled.get()) {
                    currentOnQrDecoded.value(accepted)
                }
            }
        }

        cameraProviderFuture.addListener(
            {
                val cameraProvider = cameraProviderFuture.get()
                boundProvider = cameraProvider
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val imageAnalysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also {
                        it.setAnalyzer(analysisExecutor, analyzer)
                    }

                try {
                    cameraProvider.unbindAll()
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        imageAnalysis,
                    )
                } catch (_: Exception) {
                    // Camera unavailable on device/emulator without back camera.
                }
            },
            mainExecutor,
        )

        onDispose {
            currentEnabled.set(false)
            boundProvider?.unbindAll()
            analysisExecutor.shutdown()
        }
    }

    AndroidView(
        factory = { previewView },
        modifier = modifier,
    )
}

private class QrCodeAnalyzer(
    private val onQrDecoded: (String) -> Unit,
) : ImageAnalysis.Analyzer {

    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            ),
        )
    }

    @SuppressLint("UnsafeOptInUsageError")
    override fun analyze(image: ImageProxy) {
        try {
            val plane = image.planes.firstOrNull() ?: return
            val width = image.width
            val height = image.height
            val data = extractLumaPlane(plane, width, height)
            val source = PlanarYUVLuminanceSource(
                data,
                width,
                height,
                0,
                0,
                width,
                height,
                false,
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val result = reader.decodeWithState(bitmap)
            val text = result.text?.takeIf { it.isNotBlank() }
            if (text != null) {
                onQrDecoded(text)
            }
        } catch (_: NotFoundException) {
            // No QR code in the current frame.
        } catch (_: Exception) {
            // Ignore malformed transient frames without logging raw payloads.
        } finally {
            reader.reset()
            image.close()
        }
    }

    private fun extractLumaPlane(
        plane: ImageProxy.PlaneProxy,
        width: Int,
        height: Int,
    ): ByteArray {
        val buffer = plane.buffer
        buffer.rewind()
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride

        if (pixelStride == 1 && rowStride == width) {
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            return bytes
        }

        val output = ByteArray(width * height)
        val rowBuffer = ByteArray(rowStride)
        for (y in 0 until height) {
            val bytesToRead = minOf(rowStride, buffer.remaining())
            if (bytesToRead <= 0) break
            buffer.get(rowBuffer, 0, bytesToRead)
            val outOffset = y * width
            for (x in 0 until width) {
                val srcIndex = x * pixelStride
                if (srcIndex < bytesToRead) {
                    output[outOffset + x] = rowBuffer[srcIndex]
                }
            }
        }
        return output
    }
}
