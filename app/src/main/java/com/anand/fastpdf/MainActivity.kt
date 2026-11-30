package com.anand.fastpdf

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_PDF
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                FastPdfScreen()
            }
        }
    }
}

private data class PickedPdf(val uri: Uri, val name: String)

private data class PendingScannedPdf(
    val pdfUri: Uri,
    val fileName: String,
    val pageCount: Int,
    val sizeBytes: Long
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FastPdfScreen() {
    val context = LocalContext.current
    val activity = context as? Activity
    val scope = rememberCoroutineScope()

    val queue = remember { mutableStateListOf<PickedPdf>() }
    val results = remember { mutableStateListOf<CompressResult>() }

    var selectedMode by remember { mutableStateOf(CompressionMode.BALANCED) }
    var quality by remember { mutableFloatStateOf(72f) }
    var scale by remember { mutableFloatStateOf(0.72f) }
    var grayscale by remember { mutableStateOf(false) }
    var targetKbText by remember { mutableStateOf("500") }
    var pageRangeText by remember { mutableStateOf("") }

    var isRunning by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var statusText by remember { mutableStateOf("Pick PDFs or scan a document with camera") }

    var pendingScan by remember { mutableStateOf<PendingScannedPdf?>(null) }

    val scannerOptions = remember {
        GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(50)
            .setResultFormats(RESULT_FORMAT_PDF)
            .setScannerMode(SCANNER_MODE_FULL)
            .build()
    }
    val scannerClient = remember { GmsDocumentScanning.getClient(scannerOptions) }

    val scanLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { activityResult ->
        if (activityResult.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(activityResult.data)
            val pdfResult = scanResult?.pdf
            if (pdfResult != null) {
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val scanName = "Scan_$timestamp.pdf"
                val sizeBytes = queryUriBytes(context, pdfResult.uri)
                pendingScan = PendingScannedPdf(
                    pdfUri = pdfResult.uri,
                    fileName = scanName,
                    pageCount = pdfResult.pageCount,
                    sizeBytes = sizeBytes
                )
                statusText = "Scanned ${pdfResult.pageCount} page(s) (${formatKb(sizeBytes)})"
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                val name = resolveDisplayName(context, uri)
                if (queue.none { it.uri == uri }) {
                    queue.add(PickedPdf(uri, name))
                }
            }
            statusText = "${queue.size} PDF(s) ready in queue"
        }
    }

    pendingScan?.let { scanned ->
        AlertDialog(
            onDismissRequest = { pendingScan = null },
            title = { Text("Document Scanned") },
            text = {
                Text(
                    "Created ${scanned.fileName} (${scanned.pageCount} page(s), ${formatKb(scanned.sizeBytes)}).\n\n" +
                    "Would you like to compress this PDF now or save it as-is?"
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingScan = null
                        isRunning = true
                        results.clear()
                        val targetKb = targetKbText.toIntOrNull()
                        scope.launch {
                            val req = CompressRequest(
                                sourceUri = scanned.pdfUri,
                                displayName = scanned.fileName,
                                mode = selectedMode,
                                quality = quality.toInt(),
                                scale = scale,
                                grayscale = grayscale,
                                targetSizeKb = targetKb
                            )
                            val res = PdfEngine.compress(context, req) { p, msg ->
                                progress = p.coerceIn(0f, 1f)
                                statusText = "${scanned.fileName}: $msg"
                            }
                            results.add(res)
                            progress = 1f
                            statusText = "Scan compressed (-${res.savedPercent}%)"
                            isRunning = false
                        }
                    }
                ) {
                    Text("Compress PDF")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingScan = null
                        val saved = saveScannedUriDirectly(context, scanned.pdfUri, scanned.fileName)
                        Toast.makeText(
                            context,
                            if (saved != null) "Saved uncompressed to Downloads/FastPDF" else "Save failed",
                            Toast.LENGTH_SHORT
                        ).show()
                        statusText = "Saved ${scanned.fileName} without compression"
                    }
                ) {
                    Text("Save As-Is")
                }
            }
        )
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "FastPDF Compressor",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = {
                        if (activity == null) return@Button
                        scannerClient.getStartScanIntent(activity)
                            .addOnSuccessListener { intentSender ->
                                scanLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
                            }
                            .addOnFailureListener { err ->
                                Toast.makeText(
                                    context,
                                    "Scanner unavailable: ${err.localizedMessage}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                    },
                    enabled = !isRunning,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Scan Document")
                }

                OutlinedButton(
                    onClick = { filePicker.launch(arrayOf("application/pdf")) },
                    enabled = !isRunning,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Pick PDFs (${queue.size})")
                }
            }

            if (queue.isNotEmpty()) {
                Button(
                    onClick = {
                        isRunning = true
                        results.clear()
                        val (startP, endP) = parsePageRange(pageRangeText)
                        val targetKb = targetKbText.toIntOrNull()

                        scope.launch {
                            queue.forEachIndexed { index, item ->
                                val req = CompressRequest(
                                    sourceUri = item.uri,
                                    displayName = item.name,
                                    mode = selectedMode,
                                    quality = quality.toInt(),
                                    scale = scale,
                                    grayscale = grayscale,
                                    targetSizeKb = targetKb,
                                    startPage = startP,
                                    endPage = endP
                                )
                                val res = PdfEngine.compress(context, req) { p, msg ->
                                    val overall = ((index + p) / queue.size).coerceIn(0f, 1f)
                                    progress = overall
                                    statusText = "[${index + 1}/${queue.size}] ${item.name}: $msg"
                                }
                                results.add(res)
                            }
                            progress = 1f
                            statusText = "Completed ${results.size} file(s)"
                            isRunning = false
                        }
                    },
                    enabled = !isRunning,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (isRunning) "Compressing..." else "Compress Queued PDFs (${queue.size})")
                }
            }

            if (isRunning || progress > 0f) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Text(text = statusText, style = MaterialTheme.typography.bodyMedium)

            Text("Compression Mode", fontWeight = FontWeight.SemiBold)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CompressionMode.entries.forEach { mode ->
                    FilterChip(
                        selected = selectedMode == mode,
                        onClick = {
                            selectedMode = mode
                            if (mode != CompressionMode.TARGET_KB) {
                                quality = mode.defaultQuality.toFloat()
                                scale = mode.defaultScale
                            }
                        },
                        label = { Text(mode.label) }
                    )
                }
            }

            if (selectedMode == CompressionMode.TARGET_KB) {
                OutlinedTextField(
                    value = targetKbText,
                    onValueChange = { targetKbText = it.filter(Char::isDigit) },
                    label = { Text("Target Max Size (KB)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                Text("Image Quality: ${quality.toInt()}%")
                Slider(
                    value = quality,
                    onValueChange = { quality = it },
                    valueRange = 20f..95f
                )

                Text("Page Scale / DPI Factor: ${String.format(Locale.US, "%.2f", scale)}x")
                Slider(
                    value = scale,
                    onValueChange = { scale = it },
                    valueRange = 0.30f..1.0f
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = pageRangeText,
                    onValueChange = { pageRangeText = it },
                    label = { Text("Pages (e.g. 1-4 or blank=all)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Grayscale", style = MaterialTheme.typography.labelMedium)
                    Switch(checked = grayscale, onCheckedChange = { grayscale = it })
                }
            }

            results.forEach { res ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(res.sourceName, fontWeight = FontWeight.Bold)
                        Text(
                            "Before: ${formatKb(res.originalBytes)}  →  After: ${formatKb(res.compressedBytes)} (-${res.savedPercent}%)"
                        )
                        Text(
                            "Time: ${res.elapsedMs} ms",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Button(
                            onClick = {
                                val savedUri = PdfEngine.saveToDownloads(
                                    context,
                                    res.outputFile,
                                    res.sourceName
                                )
                                Toast.makeText(
                                    context,
                                    if (savedUri != null) "Saved to Downloads/FastPDF" else "Save failed",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        ) {
                            Text("Save to Downloads")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

private fun saveScannedUriDirectly(context: android.content.Context, pdfUri: Uri, fileName: String): Uri? {
    val tempFile = File(context.cacheDir, fileName)
    context.contentResolver.openInputStream(pdfUri)?.use { input ->
        FileOutputStream(tempFile).use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
    } ?: return null
    val saved = PdfEngine.saveToDownloads(context, tempFile, fileName.removeSuffix(".pdf"))
    tempFile.delete()
    return saved
}

private fun queryUriBytes(context: android.content.Context, uri: Uri): Long {
    return context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        ?: context.contentResolver.openInputStream(uri)?.use { it.available().toLong() }
        ?: 0L
}

private fun resolveDisplayName(context: android.content.Context, uri: Uri): String {
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (nameIdx >= 0 && cursor.moveToFirst()) {
            return cursor.getString(nameIdx) ?: "document.pdf"
        }
    }
    return uri.lastPathSegment ?: "document.pdf"
}

private fun parsePageRange(input: String): Pair<Int?, Int?> {
    val trimmed = input.trim()
    if (trimmed.isEmpty()) return null to null
    val parts = trimmed.split("-", "–", "to").map { it.trim().toIntOrNull() }
    return if (parts.size >= 2) parts[0] to parts[1] else parts[0] to parts[0]
}

private fun formatKb(bytes: Long): String {
    val kb = bytes / 1024.0
    return if (kb >= 1024.0) {
        String.format(Locale.US, "%.2f MB", kb / 1024.0)
    } else {
        String.format(Locale.US, "%.0f KB", kb)
    }
}
