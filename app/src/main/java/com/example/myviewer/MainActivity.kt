package com.example.myviewer

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.print.PrintHelper
import com.example.R
import com.example.databinding.ActivityMainBinding
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private enum class ViewerMode {
        EMPTY,
        IMAGE,
        PDF,
        TEXT_OFFICE,
        NEW_DOC,
        LOCKED_MYV
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var vaultManager: VaultManager

    private var viewerMode: ViewerMode = ViewerMode.EMPTY
    private var currentFile: File? = null

    // PDF rendering state (guarded by pdfMutex because PdfRenderer is single-threaded)
    private val pdfMutex = Mutex()
    private var pdfPfd: ParcelFileDescriptor? = null
    private var pdfRenderer: PdfRenderer? = null
    private var pdfPageCount: Int = 0
    private var currentPdfPageIndex: Int = 0
    private val pdfAnnotationsByPage = mutableMapOf<Int, MutableList<AnnotationCanvasView.AnnotationItem>>()

    // Retained WebView reference during HTML/Text print jobs so GC does not cancel printing
    private var activePrintWebView: WebView? = null

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importAndOpenUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        vaultManager = VaultManager(this)
        vaultManager.getVaultDir() // Ensure MyViewer_Vault exists immediately

        setupWindowInsets()
        setupListeners()
        refreshVaultBadges()
        updateUiForMode()

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        closePdfResourcesSync()
        activePrintWebView?.destroy()
        activePrintWebView = null
        super.onDestroy()
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { root, insets ->
            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.appBarLayout.updatePadding(top = systemBars.top)
            root.updatePadding(
                left = systemBars.left,
                right = systemBars.right,
                bottom = max(systemBars.bottom, imeInsets.bottom)
            )
            insets
        }
    }

    private fun setupListeners() {
        // Primary action bar
        binding.btnOpen.setOnClickListener { launchFilePicker() }
        binding.btnVault.setOnClickListener { showVaultDialog() }
        binding.btnNewDoc.setOnClickListener { openNewDocumentEditor() }
        binding.btnSave.setOnClickListener { saveCurrentContent() }
        binding.btnConvert.setOnClickListener { showConvertDialog() }
        binding.btnCrypto.setOnClickListener { handleCryptoButtonClick() }
        binding.btnShare.setOnClickListener { shareCurrentFile() }
        binding.btnPrint.setOnClickListener { printCurrentFile() }

        // Empty & Locked state CTAs
        binding.btnEmptyOpen.setOnClickListener { launchFilePicker() }
        binding.btnEmptyNewDoc.setOnClickListener { openNewDocumentEditor() }
        binding.btnEmptyVault.setOnClickListener { showVaultDialog() }
        binding.btnUnlockNow.setOnClickListener { showDecryptDialog() }

        // PDF navigation
        binding.btnPrevPage.setOnClickListener {
            if (viewerMode == ViewerMode.PDF && currentPdfPageIndex > 0) {
                renderPdfPage(currentPdfPageIndex - 1)
            }
        }
        binding.btnNextPage.setOnClickListener {
            if (viewerMode == ViewerMode.PDF && currentPdfPageIndex < pdfPageCount - 1) {
                renderPdfPage(currentPdfPageIndex + 1)
            }
        }

        // Image-only transform tools
        binding.btnRotate.setOnClickListener {
            if (viewerMode == ViewerMode.IMAGE) {
                binding.annotationCanvasView.rotate90()
            }
        }
        binding.btnCrop.setOnClickListener {
            if (viewerMode == ViewerMode.IMAGE) {
                binding.annotationCanvasView.centerCrop()
            }
        }
        binding.btnGrayscale.setOnClickListener {
            if (viewerMode == ViewerMode.IMAGE) {
                binding.annotationCanvasView.toggleGrayscale()
                updateToolButtonStyles()
            }
        }

        // Shared Image & PDF annotation tools
        binding.btnPen.setOnClickListener {
            toggleCanvasTool(AnnotationCanvasView.ToolMode.PEN)
        }
        binding.btnHighlighter.setOnClickListener {
            toggleCanvasTool(AnnotationCanvasView.ToolMode.HIGHLIGHTER)
        }
        binding.btnStamp.setOnClickListener {
            binding.annotationCanvasView.setToolMode(AnnotationCanvasView.ToolMode.TEXT_STAMP)
            updateToolButtonStyles()
            showTextStampDialog(nx = 0.5f, ny = 0.5f)
        }
        binding.btnUndo.setOnClickListener {
            binding.annotationCanvasView.undo()
            updateUndoButtonState()
        }

        // Canvas callbacks
        binding.annotationCanvasView.onStampTapRequested = { nx, ny ->
            showTextStampDialog(nx, ny)
        }
        binding.annotationCanvasView.onStateChanged = {
            updateUndoButtonState()
        }
    }

    private fun launchFilePicker() {
        openDocumentLauncher.launch(arrayOf("*/*"))
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        if (incoming.action == Intent.ACTION_VIEW) {
            val uri = incoming.data ?: return
            importAndOpenUri(uri)
        }
    }

    private fun importAndOpenUri(uri: Uri) {
        lifecycleScope.launch {
            showLoading("Importing into MyViewer_Vault…")
            try {
                val importedFile = withContext(Dispatchers.IO) {
                    vaultManager.importFromUri(uri)
                }
                refreshVaultBadges()
                openVaultFile(importedFile)
            } catch (e: Exception) {
                hideLoading()
                showToast("Unable to open file: ${e.message ?: "Unknown error"}")
            }
        }
    }

    private fun openVaultFile(file: File) {
        if (!file.exists()) {
            showToast("File no longer exists in vault.")
            refreshVaultBadges()
            return
        }

        val ext = vaultManager.getExtension(file.name).lowercase(Locale.US)
        when (ext) {
            "jpg", "jpeg", "png", "webp" -> loadImageFile(file)
            "pdf" -> loadPdfFile(file)
            "docx", "pptx", "txt" -> loadTextOrOfficeFile(file, ext)
            "myv" -> loadLockedMyvFile(file)
            else -> {
                // Attempt plain-text open as graceful fallback for extensionless notes
                loadTextOrOfficeFile(file, ext.ifEmpty { "txt" })
            }
        }
    }

    private fun loadImageFile(file: File) {
        lifecycleScope.launch {
            showLoading("Loading image…")
            try {
                closePdfResources()
                val bitmap = withContext(Dispatchers.IO) {
                    OfficeHelper.decodeBitmapSafely(file, maxDimension = 2200)
                }
                currentFile = file
                viewerMode = ViewerMode.IMAGE
                binding.annotationCanvasView.setBitmap(bitmap, resetState = true)
                binding.annotationCanvasView.setToolMode(AnnotationCanvasView.ToolMode.NONE)
                updateUiForMode()
                hideLoading()
            } catch (e: Exception) {
                hideLoading()
                showToast("Failed to load image: ${e.message}")
            }
        }
    }

    private fun loadPdfFile(file: File) {
        lifecycleScope.launch {
            showLoading("Opening PDF…")
            try {
                closePdfResources()
                val total = withContext(Dispatchers.IO) {
                    pdfMutex.withLock {
                        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                        val renderer = PdfRenderer(pfd)
                        pdfPfd = pfd
                        pdfRenderer = renderer
                        renderer.pageCount
                    }
                }
                if (total <= 0) {
                    closePdfResources()
                    hideLoading()
                    showToast("This PDF has no pages.")
                    return@launch
                }

                currentFile = file
                viewerMode = ViewerMode.PDF
                pdfPageCount = total
                currentPdfPageIndex = 0
                pdfAnnotationsByPage.clear()
                binding.annotationCanvasView.setToolMode(AnnotationCanvasView.ToolMode.NONE)
                updateUiForMode()
                renderPdfPage(0)
            } catch (e: Exception) {
                closePdfResources()
                hideLoading()
                showToast("Failed to open PDF: ${e.message}")
            }
        }
    }

    private fun renderPdfPage(pageIndex: Int) {
        lifecycleScope.launch {
            showLoading("Rendering page ${pageIndex + 1}…")
            try {
                val renderedBitmap = withContext(Dispatchers.IO) {
                    pdfMutex.withLock {
                        val renderer = pdfRenderer ?: throw IllegalStateException("PDF renderer closed.")
                        renderer.openPage(pageIndex).use { page ->
                            val scale = OfficeHelper.computeRenderScale(page.width, page.height, maxDim = 2000)
                            val bmpW = max(1, (page.width * scale).roundToInt())
                            val bmpH = max(1, (page.height * scale).roundToInt())
                            val bitmap = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                            bitmap.eraseColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            bitmap
                        }
                    }
                }
                currentPdfPageIndex = pageIndex
                val pageList = pdfAnnotationsByPage.getOrPut(pageIndex) { mutableListOf() }
                binding.annotationCanvasView.setPageBitmapAndAnnotations(renderedBitmap, pageList)
                updatePdfPageBar()
                updateUndoButtonState()
                hideLoading()
            } catch (e: Exception) {
                hideLoading()
                showToast("Error rendering page: ${e.message}")
            }
        }
    }

    private fun loadTextOrOfficeFile(file: File, ext: String) {
        lifecycleScope.launch {
            showLoading("Parsing ${ext.uppercase(Locale.US)} document…")
            try {
                closePdfResources()
                val textContent = withContext(Dispatchers.IO) {
                    when (ext) {
                        "docx" -> OfficeHelper.extractDocxText(file)
                        "pptx" -> OfficeHelper.extractPptxText(file)
                        else -> OfficeHelper.readTxtText(file)
                    }
                }
                currentFile = file
                viewerMode = ViewerMode.TEXT_OFFICE
                binding.etDocumentEditor.setText(textContent)
                binding.tvEditorFormatBadge.text =
                    "${ext.uppercase(Locale.US)} Document • Editable (${vaultManager.formatFileSize(file.length())})"
                updateUiForMode()
                hideLoading()
            } catch (e: Exception) {
                hideLoading()
                showToast("Unable to parse document: ${e.message}")
            }
        }
    }

    private fun loadLockedMyvFile(file: File) {
        lifecycleScope.launch {
            closePdfResources()
            currentFile = file
            viewerMode = ViewerMode.LOCKED_MYV
            binding.tvLockedFileName.text = file.name
            binding.tvLockedFileInfo.text =
                "Size: ${vaultManager.formatFileSize(file.length())} • Encrypted with AES-256-GCM & PBKDF2.\nTap Decrypt to unlock and view."
            updateUiForMode()
        }
    }

    private fun openNewDocumentEditor() {
        lifecycleScope.launch {
            closePdfResources()
            currentFile = null
            viewerMode = ViewerMode.NEW_DOC
            binding.etDocumentEditor.setText("")
            binding.tvEditorFormatBadge.text = "New Document • Save as DOCX, PDF, or TXT"
            updateUiForMode()
            binding.etDocumentEditor.requestFocus()
        }
    }

    private fun saveCurrentContent() {
        when (viewerMode) {
            ViewerMode.IMAGE -> saveFlattenedImage()
            ViewerMode.PDF -> saveFlattenedPdf()
            ViewerMode.TEXT_OFFICE, ViewerMode.NEW_DOC -> showSaveOfficeDocumentDialog()
            else -> showToast("Nothing to save right now.")
        }
    }

    private fun saveFlattenedImage() {
        val baseName = currentFile?.let { vaultManager.getBaseName(it.name) } ?: "image"
        lifecycleScope.launch {
            showLoading("Flattening & saving JPG…")
            try {
                val flattened = binding.annotationCanvasView.exportFlattenedBitmap()
                    ?: throw IllegalStateException("No image loaded.")
                val outputFile = withContext(Dispatchers.IO) {
                    val dest = vaultManager.generateUniqueFile("${baseName}_edited.jpg")
                    FileOutputStream(dest).use { fos ->
                        if (!flattened.compress(Bitmap.CompressFormat.JPEG, 92, fos)) {
                            throw IllegalStateException("JPEG compression failed.")
                        }
                        fos.flush()
                    }
                    flattened.recycle()
                    dest
                }
                refreshVaultBadges()
                showToast("Saved ${outputFile.name} to MyViewer_Vault")
                loadImageFile(outputFile)
            } catch (e: Exception) {
                hideLoading()
                showToast("Failed to save image: ${e.message}")
            }
        }
    }

    private fun saveFlattenedPdf() {
        val sourcePdf = currentFile ?: return
        val baseName = vaultManager.getBaseName(sourcePdf.name)
        // Snapshot annotations across all pages before background work
        val annotationsSnapshot: Map<Int, List<AnnotationCanvasView.AnnotationItem>> =
            pdfAnnotationsByPage.mapValues { (_, list) -> list.toList() }

        lifecycleScope.launch {
            showLoading("Flattening all PDF pages…")
            try {
                val savedPdf = withContext(Dispatchers.IO) {
                    val dest = vaultManager.generateUniqueFile("${baseName}_annotated.pdf")
                    OfficeHelper.saveAnnotatedPdf(sourcePdf, annotationsSnapshot, dest)
                    dest
                }
                refreshVaultBadges()
                showToast("Saved ${savedPdf.name} to MyViewer_Vault")
                loadPdfFile(savedPdf)
            } catch (e: Exception) {
                hideLoading()
                showToast("Failed to save annotated PDF: ${e.message}")
            }
        }
    }

    private fun showSaveOfficeDocumentDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dpToPx(20)
            setPadding(pad, dpToPx(12), pad, dpToPx(4))
        }

        val defaultBase = currentFile?.let { vaultManager.getBaseName(it.name) }
            ?: "Document_${SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())}"

        val nameInput = EditText(this).apply {
            hint = "Filename (without extension)"
            setText(defaultBase)
            setSingleLine(true)
            setSelection(text.length)
        }

        val formatLabel = TextView(this).apply {
            text = "Output Format"
            setPadding(0, dpToPx(14), 0, dpToPx(6))
            textSize = 14f
        }

        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        val rbDocx = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Word Document (.docx)"
        }
        val rbPdf = RadioButton(this).apply {
            id = View.generateViewId()
            text = "PDF Document (.pdf)"
        }
        val rbTxt = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Plain Text (.txt)"
        }
        radioGroup.addView(rbDocx)
        radioGroup.addView(rbPdf)
        radioGroup.addView(rbTxt)

        val currentExt = currentFile?.let { vaultManager.getExtension(it.name).lowercase(Locale.US) }
        when (currentExt) {
            "txt" -> rbTxt.isChecked = true
            else -> rbDocx.isChecked = true
        }

        container.addView(nameInput)
        container.addView(formatLabel)
        container.addView(radioGroup)

        MaterialAlertDialogBuilder(this)
            .setTitle("Save Document to Vault")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val rawBase = nameInput.text.toString().trim().ifEmpty { defaultBase }
                val cleanBase = vaultManager.getBaseName(rawBase).ifEmpty { rawBase }
                val targetExt = when (radioGroup.checkedRadioButtonId) {
                    rbPdf.id -> "pdf"
                    rbTxt.id -> "txt"
                    else -> "docx"
                }
                val contentText = binding.etDocumentEditor.text?.toString().orEmpty()
                performSaveTextDocument(cleanBase, targetExt, contentText)
            }
            .show()
    }

    private fun performSaveTextDocument(baseName: String, ext: String, text: String) {
        lifecycleScope.launch {
            showLoading("Saving .${ext.uppercase(Locale.US)}…")
            try {
                val outFile = withContext(Dispatchers.IO) {
                    val dest = vaultManager.generateUniqueFile("$baseName.$ext")
                    when (ext) {
                        "docx" -> OfficeHelper.writeTextToDocx(text, dest)
                        "pdf" -> OfficeHelper.writeTextToPdf(text, dest)
                        else -> OfficeHelper.writeTextToTxt(text, dest)
                    }
                    dest
                }
                refreshVaultBadges()
                showToast("Saved ${outFile.name}")
                openVaultFile(outFile)
            } catch (e: Exception) {
                hideLoading()
                showToast("Save failed: ${e.message}")
            }
        }
    }

    private fun showConvertDialog() {
        val file = currentFile
        val ext = when {
            viewerMode == ViewerMode.NEW_DOC -> "txt"
            file != null -> vaultManager.getExtension(file.name).lowercase(Locale.US)
            else -> ""
        }

        val options: List<Pair<String, String>> = when (ext) {
            "docx" -> listOf("PDF Document (.pdf)" to "pdf")
            "pptx" -> listOf("Word Document (.docx)" to "docx", "PDF Document (.pdf)" to "pdf")
            "txt" -> listOf("Word Document (.docx)" to "docx", "PDF Document (.pdf)" to "pdf")
            "jpg", "jpeg", "png", "webp" -> listOf("PDF Document (.pdf)" to "pdf")
            "pdf" -> listOf("PNG Image — Page 1 (.png)" to "png")
            else -> emptyList()
        }

        if (options.isEmpty()) {
            showToast("Conversion is not available for this file type.")
            return
        }

        val labels = options.map { it.first }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Convert As…")
            .setItems(labels) { _, which ->
                val targetFormat = options[which].second
                executeConversion(sourceExt = ext, targetExt = targetFormat)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun executeConversion(sourceExt: String, targetExt: String) {
        val sourceFile = currentFile
        val baseName = sourceFile?.let { vaultManager.getBaseName(it.name) } ?: "Document"
        val liveEditorText = binding.etDocumentEditor.text?.toString().orEmpty()

        lifecycleScope.launch {
            showLoading("Converting to ${targetExt.uppercase(Locale.US)}…")
            try {
                val convertedFile = withContext(Dispatchers.IO) {
                    val outputName = if (sourceExt == "pdf" && targetExt == "png") {
                        "${baseName}_page1.png"
                    } else {
                        "${baseName}_converted.$targetExt"
                    }
                    val dest = vaultManager.generateUniqueFile(outputName)

                    when {
                        sourceExt in setOf("docx", "pptx", "txt") && targetExt == "pdf" -> {
                            OfficeHelper.writeTextToPdf(liveEditorText, dest)
                        }
                        sourceExt in setOf("pptx", "txt") && targetExt == "docx" -> {
                            OfficeHelper.writeTextToDocx(liveEditorText, dest)
                        }
                        sourceExt in setOf("jpg", "jpeg", "png", "webp") && targetExt == "pdf" -> {
                            val imgFile = sourceFile ?: throw IllegalStateException("No image loaded.")
                            OfficeHelper.convertImageToPdf(imgFile, dest)
                        }
                        sourceExt == "pdf" && targetExt == "png" -> {
                            val pdfFile = sourceFile ?: throw IllegalStateException("No PDF loaded.")
                            OfficeHelper.convertPdfFirstPageToPng(pdfFile, dest)
                        }
                        else -> throw UnsupportedOperationException("Unsupported conversion.")
                    }
                    dest
                }
                refreshVaultBadges()
                hideLoading()
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("Conversion Complete")
                    .setMessage("Saved ${convertedFile.name} into MyViewer_Vault.")
                    .setPositiveButton("Open Now") { _, _ -> openVaultFile(convertedFile) }
                    .setNegativeButton("Stay Here", null)
                    .show()
            } catch (e: Exception) {
                hideLoading()
                showToast("Conversion failed: ${e.message}")
            }
        }
    }

    private fun handleCryptoButtonClick() {
        val file = currentFile ?: run {
            showToast("Save or open a file before encrypting.")
            return
        }
        val isEncrypted = vaultManager.getExtension(file.name).equals("myv", ignoreCase = true)
        if (isEncrypted) {
            showDecryptDialog()
        } else {
            showEncryptDialog(file)
        }
    }

    private fun showEncryptDialog(sourceFile: File) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dpToPx(20)
            setPadding(pad, dpToPx(12), pad, dpToPx(4))
        }

        val pwdInput = EditText(this).apply {
            hint = "Enter encryption password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val confirmInput = EditText(this).apply {
            hint = "Confirm password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(pwdInput)
        container.addView(confirmInput)

        MaterialAlertDialogBuilder(this)
            .setTitle("Encrypt with AES-256-GCM")
            .setMessage("Lock \"${sourceFile.name}\" as a password-protected .myv vault file.")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Encrypt") { _, _ ->
                val pwd = pwdInput.text.toString()
                val confirm = confirmInput.text.toString()
                if (pwd.length < 4) {
                    showToast("Please use a password of at least 4 characters.")
                    return@setPositiveButton
                }
                if (pwd != confirm) {
                    showToast("Passwords do not match.")
                    return@setPositiveButton
                }
                performEncrypt(sourceFile, pwd)
            }
            .show()
    }

    private fun performEncrypt(sourceFile: File, password: String) {
        lifecycleScope.launch {
            showLoading("Encrypting with AES-256-GCM…")
            try {
                val encryptedFile = withContext(Dispatchers.IO) {
                    val dest = vaultManager.generateUniqueFile("${sourceFile.name}.myv")
                    CryptoHelper.encryptFile(sourceFile, dest, password)
                    dest
                }
                refreshVaultBadges()
                hideLoading()
                showToast("Encrypted to ${encryptedFile.name}")
                openVaultFile(encryptedFile)
            } catch (e: Exception) {
                hideLoading()
                showToast("Encryption failed: ${e.message}")
            }
        }
    }

    private fun showDecryptDialog() {
        val lockedFile = currentFile ?: return
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dpToPx(20)
            setPadding(pad, dpToPx(12), pad, dpToPx(4))
        }
        val pwdInput = EditText(this).apply {
            hint = "Enter decryption password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(pwdInput)

        MaterialAlertDialogBuilder(this)
            .setTitle("Decrypt Vault File")
            .setMessage("Unlock \"${lockedFile.name}\" into MyViewer_Vault.")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Decrypt") { _, _ ->
                val pwd = pwdInput.text.toString()
                if (pwd.isEmpty()) {
                    showToast("Password is required.")
                    return@setPositiveButton
                }
                performDecrypt(lockedFile, pwd)
            }
            .show()
    }

    private fun performDecrypt(lockedFile: File, password: String) {
        lifecycleScope.launch {
            showLoading("Decrypting file…")
            try {
                val decryptedFile = withContext(Dispatchers.IO) {
                    CryptoHelper.decryptFile(lockedFile, vaultManager, password)
                }
                refreshVaultBadges()
                hideLoading()
                showToast("Decrypted to ${decryptedFile.name}")
                openVaultFile(decryptedFile)
            } catch (e: Exception) {
                hideLoading()
                showToast(e.message ?: "Decryption failed.")
            }
        }
    }

    private fun showVaultDialog() {
        val files = vaultManager.listVaultFiles()
        if (files.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("MyViewer_Vault")
                .setMessage("Your vault is currently empty. Open any file or create a new document to store it here.")
                .setPositiveButton("Open File") { _, _ -> launchFilePicker() }
                .setNeutralButton("New Doc") { _, _ -> openNewDocumentEditor() }
                .setNegativeButton("Close", null)
                .show()
            return
        }

        val dateFormat = SimpleDateFormat("MMM dd, HH:mm", Locale.getDefault())
        var dialogRef: AlertDialog? = null

        val adapter = object : ArrayAdapter<File>(this, 0, files) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val file = getItem(position)!!
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dpToPx(16), dpToPx(12), dpToPx(12), dpToPx(12))
                }

                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvName = TextView(context).apply {
                    text = file.name
                    textSize = 15f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                }
                val extLabel = vaultManager.getExtension(file.name).uppercase(Locale.US).ifEmpty { "FILE" }
                val tvMeta = TextView(context).apply {
                    text = "$extLabel • ${vaultManager.formatFileSize(file.length())} • ${dateFormat.format(Date(file.lastModified()))}"
                    textSize = 12f
                    alpha = 0.75f
                }
                textCol.addView(tvName)
                textCol.addView(tvMeta)

                val btnRename = MaterialButton(
                    context,
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = "Rename"
                    textSize = 12f
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(dpToPx(10), 0, dpToPx(10), 0)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        dpToPx(40)
                    ).apply { marginStart = dpToPx(8) }
                    setOnClickListener {
                        dialogRef?.dismiss()
                        showRenameFileDialog(file)
                    }
                }

                row.addView(textCol)
                row.addView(btnRename)
                row.setOnClickListener {
                    dialogRef?.dismiss()
                    openVaultFile(file)
                }
                row.setOnLongClickListener {
                    dialogRef?.dismiss()
                    showVaultFileOptionsDialog(file)
                    true
                }
                return row
            }
        }

        dialogRef = MaterialAlertDialogBuilder(this)
            .setTitle("MyViewer_Vault (${files.size} files)")
            .setAdapter(adapter, null)
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showVaultFileOptionsDialog(file: File) {
        val actions = arrayOf("Open", "Rename", "Share", "Delete")
        MaterialAlertDialogBuilder(this)
            .setTitle(file.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> openVaultFile(file)
                    1 -> showRenameFileDialog(file)
                    2 -> shareFile(file)
                    3 -> confirmDeleteFile(file)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRenameFileDialog(file: File) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dpToPx(20)
            setPadding(pad, dpToPx(12), pad, dpToPx(4))
        }
        val input = EditText(this).apply {
            setText(file.name)
            setSingleLine(true)
            val baseEnd = vaultManager.getBaseName(file.name).length
            setSelection(0, baseEnd.coerceAtMost(text.length))
        }
        container.addView(input)

        MaterialAlertDialogBuilder(this)
            .setTitle("Rename Vault File")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rename") { _, _ ->
                val newName = input.text.toString()
                val wasCurrent = currentFile?.canonicalPath == file.canonicalPath
                if (wasCurrent && viewerMode == ViewerMode.PDF) {
                    closePdfResourcesSync()
                }
                val result = vaultManager.renameFile(file, newName)
                result.onSuccess { renamed ->
                    refreshVaultBadges()
                    showToast("Renamed to ${renamed.name}")
                    if (wasCurrent) {
                        currentFile = renamed
                        if (viewerMode == ViewerMode.PDF) {
                            loadPdfFile(renamed)
                        } else {
                            updateUiForMode()
                        }
                    }
                }.onFailure { err ->
                    showToast("Rename failed: ${err.message}")
                    if (wasCurrent && viewerMode == ViewerMode.PDF) {
                        loadPdfFile(file)
                    }
                }
            }
            .show()
    }

    private fun confirmDeleteFile(file: File) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete File?")
            .setMessage("Permanently delete \"${file.name}\" from MyViewer_Vault?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                val wasCurrent = currentFile?.canonicalPath == file.canonicalPath
                if (wasCurrent) {
                    closePdfResourcesSync()
                }
                if (vaultManager.deleteFile(file)) {
                    showToast("Deleted ${file.name}")
                    if (wasCurrent) {
                        currentFile = null
                        viewerMode = ViewerMode.EMPTY
                        binding.annotationCanvasView.setBitmap(null, resetState = true)
                        updateUiForMode()
                    }
                    refreshVaultBadges()
                } else {
                    showToast("Could not delete file.")
                }
            }
            .show()
    }

    private fun shareCurrentFile() {
        val file = currentFile ?: run {
            showToast("Save or open a file first to share it.")
            return
        }
        shareFile(file)
    }

    private fun shareFile(file: File) {
        try {
            val uri = vaultManager.getFileProviderUri(file)
            val mimeType = vaultManager.getMimeTypeForFile(file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                clipData = ClipData.newUri(contentResolver, file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Share ${file.name}"))
        } catch (e: Exception) {
            showToast("Unable to share file: ${e.message}")
        }
    }

    private fun printCurrentFile() {
        when (viewerMode) {
            ViewerMode.IMAGE -> {
                val bmp = binding.annotationCanvasView.exportFlattenedBitmap()
                if (bmp == null) {
                    showToast("No image available to print.")
                    return
                }
                val jobName = currentFile?.name ?: "MyViewer_Image"
                val printHelper = PrintHelper(this).apply {
                    scaleMode = PrintHelper.SCALE_MODE_FIT
                }
                printHelper.printBitmap(jobName, bmp)
            }

            ViewerMode.PDF -> {
                val pdfFile = currentFile ?: return
                val hasEdits = pdfAnnotationsByPage.values.any { it.isNotEmpty() }
                if (!hasEdits) {
                    launchPdfPrintAdapter(pdfFile, pdfFile.name)
                } else {
                    val snapshot = pdfAnnotationsByPage.mapValues { it.value.toList() }
                    lifecycleScope.launch {
                        showLoading("Preparing annotated PDF for print…")
                        try {
                            val tempPrintFile = withContext(Dispatchers.IO) {
                                val temp = File(cacheDir, "print_annotated_${System.currentTimeMillis()}.pdf")
                                OfficeHelper.saveAnnotatedPdf(pdfFile, snapshot, temp)
                                temp
                            }
                            hideLoading()
                            launchPdfPrintAdapter(tempPrintFile, pdfFile.name)
                        } catch (e: Exception) {
                            hideLoading()
                            showToast("Unable to prepare PDF for printing: ${e.message}")
                        }
                    }
                }
            }

            ViewerMode.TEXT_OFFICE, ViewerMode.NEW_DOC -> {
                val jobName = currentFile?.name ?: "MyViewer_Document"
                val rawText = binding.etDocumentEditor.text?.toString().orEmpty()
                printTextViaWebView(jobName, rawText)
            }

            else -> showToast("Open a document or image before printing.")
        }
    }

    private fun launchPdfPrintAdapter(fileToPrint: File, jobName: String) {
        val printManager = getSystemService(Context.PRINT_SERVICE) as PrintManager
        val adapter = PdfFilePrintDocumentAdapter(fileToPrint, jobName)
        printManager.print(jobName, adapter, PrintAttributes.Builder().build())
    }

    private fun printTextViaWebView(jobName: String, textContent: String) {
        val escapedTitle = TextUtils.htmlEncode(jobName)
        val escapedBody = TextUtils.htmlEncode(textContent).replace("\n", "<br/>")
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
                <meta charset="utf-8" />
                <style>
                    body {
                        font-family: sans-serif;
                        font-size: 12pt;
                        line-height: 1.5;
                        color: #111827;
                        margin: 28px;
                        word-wrap: break-word;
                    }
                    h2 {
                        margin-top: 0;
                        padding-bottom: 8px;
                        border-bottom: 1px solid #cbd5e1;
                        font-size: 14pt;
                        color: #1b3a5c;
                    }
                    .content { white-space: pre-wrap; }
                </style>
            </head>
            <body>
                <h2>$escapedTitle</h2>
                <div class="content">$escapedBody</div>
            </body>
            </html>
        """.trimIndent()

        activePrintWebView?.destroy()
        val webView = WebView(this)
        activePrintWebView = webView
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                val printManager = getSystemService(Context.PRINT_SERVICE) as PrintManager
                val printAdapter = view.createPrintDocumentAdapter(jobName)
                printManager.print(jobName, printAdapter, PrintAttributes.Builder().build())
            }
        }
        webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    private fun showTextStampDialog(nx: Float, ny: Float) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dpToPx(20)
            setPadding(pad, dpToPx(12), pad, dpToPx(4))
        }
        val input = EditText(this).apply {
            hint = "e.g., APPROVED, CONFIDENTIAL, Reviewed"
            setSingleLine(true)
        }
        container.addView(input)

        MaterialAlertDialogBuilder(this)
            .setTitle("Add Text Stamp")
            .setMessage("Enter overlay text. While Stamp mode is active, tap anywhere on the page to place another stamp.")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Place Stamp") { _, _ ->
                val stampText = input.text.toString().trim()
                if (stampText.isNotEmpty()) {
                    binding.annotationCanvasView.addTextStamp(stampText, nx, ny)
                    updateUndoButtonState()
                }
            }
            .show()
    }

    private fun toggleCanvasTool(mode: AnnotationCanvasView.ToolMode) {
        val next = if (binding.annotationCanvasView.getToolMode() == mode) {
            AnnotationCanvasView.ToolMode.NONE
        } else {
            mode
        }
        binding.annotationCanvasView.setToolMode(next)
        updateToolButtonStyles()
    }

    private fun updateUiForMode() {
        val file = currentFile
        val isMyv = file != null && vaultManager.getExtension(file.name).equals("myv", ignoreCase = true)

        // Update Top App Bar title & subtitle
        when (viewerMode) {
            ViewerMode.EMPTY -> {
                binding.topAppBar.title = getString(R.string.app_name)
                binding.topAppBar.subtitle =
                    "MyViewer_Vault • ${vaultManager.listVaultFiles().size} stored files"
            }
            ViewerMode.NEW_DOC -> {
                binding.topAppBar.title = "Untitled Document"
                binding.topAppBar.subtitle = "New Document • Unsaved"
            }
            else -> {
                binding.topAppBar.title = file?.name ?: getString(R.string.app_name)
                val extLabel = file?.let { vaultManager.getExtension(it.name).uppercase(Locale.US) }.orEmpty()
                val sizeLabel = file?.let { vaultManager.formatFileSize(it.length()) }.orEmpty()
                binding.topAppBar.subtitle = when (viewerMode) {
                    ViewerMode.PDF -> "$extLabel • $pdfPageCount pages • $sizeLabel"
                    ViewerMode.LOCKED_MYV -> "LOCKED VAULT FILE • $sizeLabel"
                    else -> "$extLabel • $sizeLabel"
                }
            }
        }

        // Toggle stage visibility
        binding.emptyStateContainer.visibility = if (viewerMode == ViewerMode.EMPTY) View.VISIBLE else View.GONE
        binding.lockedStateContainer.visibility = if (viewerMode == ViewerMode.LOCKED_MYV) View.VISIBLE else View.GONE
        binding.canvasStageContainer.visibility =
            if (viewerMode == ViewerMode.IMAGE || viewerMode == ViewerMode.PDF) View.VISIBLE else View.GONE
        binding.textEditorContainer.visibility =
            if (viewerMode == ViewerMode.TEXT_OFFICE || viewerMode == ViewerMode.NEW_DOC) View.VISIBLE else View.GONE

        // Contextual bottom editor dock
        val showCanvasDock = viewerMode == ViewerMode.IMAGE || viewerMode == ViewerMode.PDF
        binding.editorToolbarContainer.visibility = if (showCanvasDock) View.VISIBLE else View.GONE
        binding.groupImageTools.visibility = if (viewerMode == ViewerMode.IMAGE) View.VISIBLE else View.GONE
        binding.pdfPageBar.visibility = if (viewerMode == ViewerMode.PDF) View.VISIBLE else View.GONE

        // Enable / disable primary toolbar actions
        val canSave = viewerMode in setOf(ViewerMode.IMAGE, ViewerMode.PDF, ViewerMode.TEXT_OFFICE, ViewerMode.NEW_DOC)
        val canConvert = viewerMode in setOf(ViewerMode.IMAGE, ViewerMode.PDF, ViewerMode.TEXT_OFFICE, ViewerMode.NEW_DOC)
        val hasVaultFile = file != null
        val canPrint = viewerMode in setOf(ViewerMode.IMAGE, ViewerMode.PDF, ViewerMode.TEXT_OFFICE, ViewerMode.NEW_DOC)

        binding.btnSave.isEnabled = canSave
        binding.btnConvert.isEnabled = canConvert
        binding.btnCrypto.isEnabled = hasVaultFile
        binding.btnShare.isEnabled = hasVaultFile
        binding.btnPrint.isEnabled = canPrint

        // Dynamically toggle Encrypt / Decrypt button
        if (isMyv) {
            binding.btnCrypto.text = getString(R.string.action_decrypt)
            binding.btnCrypto.icon = ContextCompat.getDrawable(this, R.drawable.ic_lock_open)
        } else {
            binding.btnCrypto.text = getString(R.string.action_encrypt)
            binding.btnCrypto.icon = ContextCompat.getDrawable(this, R.drawable.ic_lock)
        }

        updatePdfPageBar()
        updateToolButtonStyles()
        updateUndoButtonState()
    }

    private fun updatePdfPageBar() {
        if (viewerMode != ViewerMode.PDF) return
        binding.tvPageIndicator.text = getString(R.string.pdf_page_format, currentPdfPageIndex + 1, pdfPageCount)
        binding.btnPrevPage.isEnabled = currentPdfPageIndex > 0
        binding.btnNextPage.isEnabled = currentPdfPageIndex < pdfPageCount - 1
    }

    private fun updateToolButtonStyles() {
        val activeTool = binding.annotationCanvasView.getToolMode()
        val activeBg = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorPrimaryContainer)
        val defaultBg = Color.TRANSPARENT

        binding.btnPen.setBackgroundColor(if (activeTool == AnnotationCanvasView.ToolMode.PEN) activeBg else defaultBg)
        binding.btnHighlighter.setBackgroundColor(
            if (activeTool == AnnotationCanvasView.ToolMode.HIGHLIGHTER) activeBg else defaultBg
        )
        binding.btnStamp.setBackgroundColor(
            if (activeTool == AnnotationCanvasView.ToolMode.TEXT_STAMP) activeBg else defaultBg
        )
        binding.btnGrayscale.setBackgroundColor(
            if (binding.annotationCanvasView.isGrayscaleEnabled()) activeBg else defaultBg
        )

        val hintText = when (activeTool) {
            AnnotationCanvasView.ToolMode.PEN -> "Red Pen active — draw freely on the document"
            AnnotationCanvasView.ToolMode.HIGHLIGHTER -> "Yellow Highlighter active — drag to highlight"
            AnnotationCanvasView.ToolMode.TEXT_STAMP -> "Stamp mode active — tap anywhere on the page to place text"
            AnnotationCanvasView.ToolMode.NONE -> null
        }
        if (hintText != null && (viewerMode == ViewerMode.IMAGE || viewerMode == ViewerMode.PDF)) {
            binding.tvToolHint.text = hintText
            binding.tvToolHint.visibility = View.VISIBLE
        } else {
            binding.tvToolHint.visibility = View.GONE
        }
    }

    private fun updateUndoButtonState() {
        binding.btnUndo.isEnabled = binding.annotationCanvasView.canUndo()
    }

    private fun refreshVaultBadges() {
        val count = vaultManager.listVaultFiles().size
        binding.btnVault.text = if (count > 0) "Vault ($count)" else getString(R.string.action_vault)
        binding.btnEmptyVault.text = if (count > 0) "Vault ($count)" else getString(R.string.empty_btn_vault)
        if (viewerMode == ViewerMode.EMPTY) {
            binding.topAppBar.subtitle = "MyViewer_Vault • $count stored files"
        }
    }

    private suspend fun closePdfResources() {
        withContext(Dispatchers.IO) {
            pdfMutex.withLock {
                closePdfResourcesSync()
            }
        }
    }

    private fun closePdfResourcesSync() {
        try {
            pdfRenderer?.close()
        } catch (_: Exception) {
        }
        pdfRenderer = null
        try {
            pdfPfd?.close()
        } catch (_: Exception) {
        }
        pdfPfd = null
        pdfPageCount = 0
        currentPdfPageIndex = 0
        pdfAnnotationsByPage.clear()
    }

    private fun showLoading(message: String) {
        binding.tvProgressMessage.text = message
        binding.progressOverlay.visibility = View.VISIBLE
    }

    private fun hideLoading() {
        binding.progressOverlay.visibility = View.GONE
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).roundToInt()
    }

    private class PdfFilePrintDocumentAdapter(
        private val pdfFile: File,
        private val jobName: String
    ) : PrintDocumentAdapter() {

        override fun onLayout(
            oldAttributes: PrintAttributes?,
            newAttributes: PrintAttributes,
            cancellationSignal: CancellationSignal?,
            callback: LayoutResultCallback,
            extras: Bundle?
        ) {
            if (cancellationSignal?.isCanceled == true) {
                callback.onLayoutCancelled()
                return
            }
            val info = PrintDocumentInfo.Builder(jobName)
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(PrintDocumentInfo.PAGE_COUNT_UNKNOWN)
                .build()
            callback.onLayoutFinished(info, true)
        }

        override fun onWrite(
            pages: Array<out PageRange>,
            destination: ParcelFileDescriptor,
            cancellationSignal: CancellationSignal?,
            callback: WriteResultCallback
        ) {
            try {
                FileInputStream(pdfFile).use { input ->
                    FileOutputStream(destination.fileDescriptor).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            if (cancellationSignal?.isCanceled == true) {
                                callback.onWriteCancelled()
                                return
                            }
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                    }
                }
                callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
            } catch (e: Exception) {
                callback.onWriteFailed(e.message ?: "Failed to stream PDF to printer.")
            }
        }
    }
}
