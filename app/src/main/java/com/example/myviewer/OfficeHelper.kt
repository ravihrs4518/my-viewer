package com.example.myviewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object OfficeHelper {

    private const val MAX_UNCOMPRESSED_XML_BYTES = 16 * 1024 * 1024 // 16 MB zip-bomb guard
    private const val A4_WIDTH_PT = 595
    private const val A4_HEIGHT_PT = 842
    private const val PAGE_MARGIN_PT = 48
    private val SLIDE_REGEX = Regex("^ppt/slides/slide(\\d+)\\.xml$", RegexOption.IGNORE_CASE)

    @Throws(IOException::class)
    fun readTxtText(file: File): String {
        return file.readText(StandardCharsets.UTF_8)
    }

    @Throws(IOException::class)
    fun writeTextToTxt(text: String, outputFile: File) {
        outputFile.writeText(text, StandardCharsets.UTF_8)
    }

    @Throws(IOException::class)
    fun extractDocxText(file: File): String {
        ZipInputStream(FileInputStream(file)).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.equals("word/document.xml", ignoreCase = true)) {
                    val xmlBytes = readZipEntryBounded(zis)
                    return parseWordDocumentXml(xmlBytes)
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        throw IOException("Invalid DOCX archive: word/document.xml not found.")
    }

    @Throws(IOException::class)
    fun extractPptxText(file: File): String {
        val slides = sortedMapOf<Int, String>()
        ZipInputStream(FileInputStream(file)).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val match = SLIDE_REGEX.matchEntire(entry.name)
                    if (match != null) {
                        val slideNum = match.groupValues[1].toIntOrNull() ?: 0
                        val xmlBytes = readZipEntryBounded(zis)
                        val slideText = parsePowerPointSlideXml(xmlBytes).trim()
                        slides[slideNum] = slideText
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        if (slides.isEmpty()) {
            throw IOException("Invalid PPTX archive: no slide XML files found.")
        }
        return slides.entries.joinToString("\n\n") { (num, content) ->
            buildString {
                append("--- Slide ").append(num).append(" ---\n")
                append(if (content.isNotEmpty()) content else "(No text on this slide)")
            }
        }
    }

    @Throws(IOException::class)
    fun writeTextToDocx(text: String, outputFile: File) {
        val paragraphs = text.replace("\r\n", "\n").split("\n")
        val documentXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append(
                """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">"""
            )
            append("<w:body>")
            for (line in paragraphs) {
                append("<w:p><w:r><w:t xml:space=\"preserve\">")
                append(escapeXml(line))
                append("</w:t></w:r></w:p>")
            }
            append(
                """<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>"""
            )
            append("</w:body></w:document>")
        }

        val contentTypesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>""".trimIndent()

        val rootRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>""".trimIndent()

        val documentRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>""".trimIndent()

        ZipOutputStream(FileOutputStream(outputFile)).use { zos ->
            writeZipEntry(zos, "[Content_Types].xml", contentTypesXml)
            writeZipEntry(zos, "_rels/.rels", rootRelsXml)
            writeZipEntry(zos, "word/_rels/document.xml.rels", documentRelsXml)
            writeZipEntry(zos, "word/document.xml", documentXml)
        }
    }

    @Throws(IOException::class)
    fun writeTextToPdf(text: String, outputFile: File) {
        val pdfDocument = PdfDocument()
        try {
            val contentWidth = A4_WIDTH_PT - PAGE_MARGIN_PT * 2
            val contentHeight = A4_HEIGHT_PT - PAGE_MARGIN_PT * 2 - 20

            val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 12f
            }
            val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.DKGRAY
                textSize = 9f
                textAlign = Paint.Align.CENTER
            }

            val safeText = if (text.isEmpty()) " " else text.replace("\r\n", "\n")
            val fullLayout = StaticLayout.Builder
                .obtain(safeText, 0, safeText.length, textPaint, contentWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(4f, 1.15f)
                .setIncludePad(true)
                .build()

            var currentLine = 0
            var pageNumber = 1
            val totalLines = fullLayout.lineCount

            do {
                val pageInfo = PdfDocument.PageInfo.Builder(A4_WIDTH_PT, A4_HEIGHT_PT, pageNumber).create()
                val page = pdfDocument.startPage(pageInfo)
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)

                val pageTopY = if (currentLine < totalLines) fullLayout.getLineTop(currentLine) else 0
                var lastLineOnPage = currentLine
                while (lastLineOnPage < totalLines) {
                    val lineBottom = fullLayout.getLineBottom(lastLineOnPage)
                    if (lineBottom - pageTopY > contentHeight && lastLineOnPage > currentLine) {
                        break
                    }
                    lastLineOnPage++
                }

                val sliceHeight = if (lastLineOnPage > currentLine) {
                    fullLayout.getLineBottom(lastLineOnPage - 1) - pageTopY
                } else {
                    0
                }

                if (sliceHeight > 0) {
                    canvas.save()
                    canvas.translate(PAGE_MARGIN_PT.toFloat(), PAGE_MARGIN_PT.toFloat())
                    canvas.clipRect(0, 0, contentWidth, sliceHeight)
                    canvas.translate(0f, -pageTopY.toFloat())
                    fullLayout.draw(canvas)
                    canvas.restore()
                }

                canvas.drawText(
                    "Page $pageNumber",
                    A4_WIDTH_PT / 2f,
                    (A4_HEIGHT_PT - 22).toFloat(),
                    footerPaint
                )

                pdfDocument.finishPage(page)
                currentLine = lastLineOnPage
                pageNumber++
            } while (currentLine < totalLines)

            FileOutputStream(outputFile).use { fos ->
                pdfDocument.writeTo(fos)
                fos.flush()
            }
        } finally {
            pdfDocument.close()
        }
    }

    @Throws(IOException::class)
    fun decodeBitmapSafely(imageFile: File, maxDimension: Int = 2048): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(imageFile.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IOException("Unable to decode image file.")
        }

        var sampleSize = 1
        while ((bounds.outWidth / sampleSize) > maxDimension || (bounds.outHeight / sampleSize) > maxDimension) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(imageFile.absolutePath, decodeOpts)
            ?: throw IOException("Failed to decode bitmap.")

        return applyExifOrientation(decoded, imageFile)
    }

    @Throws(IOException::class)
    fun convertImageToPdf(imageFile: File, outputFile: File) {
        val bitmap = decodeBitmapSafely(imageFile, maxDimension = 2400)
        val pdfDocument = PdfDocument()
        try {
            val isLandscape = bitmap.width > bitmap.height
            val pageW = if (isLandscape) A4_HEIGHT_PT else A4_WIDTH_PT
            val pageH = if (isLandscape) A4_WIDTH_PT else A4_HEIGHT_PT
            val margin = 24f

            val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, 1).create()
            val page = pdfDocument.startPage(pageInfo)
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)

            val availW = pageW - margin * 2f
            val availH = pageH - margin * 2f
            val scale = min(availW / bitmap.width.toFloat(), availH / bitmap.height.toFloat())
            val drawW = bitmap.width * scale
            val drawH = bitmap.height * scale
            val left = (pageW - drawW) / 2f
            val top = (pageH - drawH) / 2f

            val destRect = RectF(left, top, left + drawW, top + drawH)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(bitmap, null, destRect, paint)

            pdfDocument.finishPage(page)
            FileOutputStream(outputFile).use { fos ->
                pdfDocument.writeTo(fos)
                fos.flush()
            }
        } finally {
            pdfDocument.close()
            bitmap.recycle()
        }
    }

    @Throws(IOException::class)
    fun convertPdfFirstPageToPng(pdfFile: File, outputFile: File) {
        val pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            PdfRenderer(pfd).use { renderer ->
                if (renderer.pageCount <= 0) {
                    throw IOException("PDF document contains no pages.")
                }
                renderer.openPage(0).use { page ->
                    val scale = computeRenderScale(page.width, page.height, maxDim = 2200)
                    val outW = max(1, (page.width * scale).roundToInt())
                    val outH = max(1, (page.height * scale).roundToInt())

                    val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                    try {
                        bitmap.eraseColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        FileOutputStream(outputFile).use { fos ->
                            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                                throw IOException("Failed to encode PNG output.")
                            }
                            fos.flush()
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        } finally {
            pfd.close()
        }
    }

    @Throws(IOException::class)
    fun saveAnnotatedPdf(
        sourcePdf: File,
        annotationsByPage: Map<Int, List<AnnotationCanvasView.AnnotationItem>>,
        outputFile: File
    ) {
        val pfd = ParcelFileDescriptor.open(sourcePdf, ParcelFileDescriptor.MODE_READ_ONLY)
        val pdfDocument = PdfDocument()
        try {
            PdfRenderer(pfd).use { renderer ->
                val totalPages = renderer.pageCount
                if (totalPages <= 0) {
                    throw IOException("Source PDF has no pages.")
                }

                val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                for (index in 0 until totalPages) {
                    renderer.openPage(index).use { srcPage ->
                        val pageW = max(1, srcPage.width)
                        val pageH = max(1, srcPage.height)
                        val scale = computeRenderScale(pageW, pageH, maxDim = 1800)
                        val bmpW = max(1, (pageW * scale).roundToInt())
                        val bmpH = max(1, (pageH * scale).roundToInt())

                        val rendered = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                        var flattened: Bitmap? = null
                        try {
                            rendered.eraseColor(Color.WHITE)
                            srcPage.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

                            val pageItems = annotationsByPage[index].orEmpty()
                            val finalBmp = if (pageItems.isNotEmpty()) {
                                AnnotationCanvasView.renderFlattenedBitmap(
                                    source = rendered,
                                    annotations = pageItems,
                                    isGrayscale = false
                                ).also { flattened = it }
                            } else {
                                rendered
                            }

                            val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, index + 1).create()
                            val outPage = pdfDocument.startPage(pageInfo)
                            val dest = RectF(0f, 0f, pageW.toFloat(), pageH.toFloat())
                            outPage.canvas.drawBitmap(finalBmp, null, dest, drawPaint)
                            pdfDocument.finishPage(outPage)
                        } finally {
                            flattened?.recycle()
                            rendered.recycle()
                        }
                    }
                }
            }

            FileOutputStream(outputFile).use { fos ->
                pdfDocument.writeTo(fos)
                fos.flush()
            }
        } finally {
            pdfDocument.close()
            pfd.close()
        }
    }

    fun computeRenderScale(pageWidth: Int, pageHeight: Int, maxDim: Int = 1800): Float {
        val longest = max(1, max(pageWidth, pageHeight))
        return min(2.0f, maxDim.toFloat() / longest.toFloat()).coerceAtLeast(0.5f)
    }

    private fun parseWordDocumentXml(xmlBytes: ByteArray): String {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(ByteArrayInputStream(xmlBytes), "UTF-8")
        }

        val sb = StringBuilder()
        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "t" -> sb.append(parser.nextText())
                        "tab" -> sb.append("\t")
                        "br", "cr" -> sb.append("\n")
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "p") {
                        sb.append("\n")
                    }
                }
            }
            eventType = parser.next()
        }
        return sb.toString().trimEnd()
    }

    private fun parsePowerPointSlideXml(xmlBytes: ByteArray): String {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(ByteArrayInputStream(xmlBytes), "UTF-8")
        }

        val sb = StringBuilder()
        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "t" -> sb.append(parser.nextText())
                        "br" -> sb.append("\n")
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "p") {
                        sb.append("\n")
                    }
                }
            }
            eventType = parser.next()
        }
        return sb.toString().trimEnd()
    }

    @Throws(IOException::class)
    private fun readZipEntryBounded(zis: ZipInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = zis.read(buffer)
            if (read <= 0) break
            total += read
            if (total > MAX_UNCOMPRESSED_XML_BYTES) {
                throw IOException("Document XML exceeds safe size limit.")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun writeZipEntry(zos: ZipOutputStream, entryName: String, content: String) {
        zos.putNextEntry(ZipEntry(entryName))
        zos.write(content.toByteArray(StandardCharsets.UTF_8))
        zos.closeEntry()
    }

    private fun escapeXml(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun applyExifOrientation(bitmap: Bitmap, imageFile: File): Bitmap {
        val orientation = try {
            ExifInterface(imageFile.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return bitmap
        }

        val oriented = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (oriented != bitmap) {
            bitmap.recycle()
        }
        return oriented
    }
}
