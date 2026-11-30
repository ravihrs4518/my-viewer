package com.example.myviewer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

class VaultManager(private val context: Context) {

    companion object {
        const val VAULT_FOLDER_NAME = "MyViewer_Vault"
        private const val BUFFER_SIZE = 16 * 1024
        private val INVALID_FILENAME_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")
    }

    fun getVaultDir(): File {
        val dir = File(context.filesDir, VAULT_FOLDER_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun listVaultFiles(): List<File> {
        val dir = getVaultDir()
        return dir.listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun isInsideVault(file: File): Boolean {
        return try {
            val vaultPath = getVaultDir().canonicalPath + File.separator
            file.canonicalPath.startsWith(vaultPath)
        } catch (_: IOException) {
            false
        }
    }

    fun generateUniqueFile(desiredName: String): File {
        val dir = getVaultDir()
        val sanitized = sanitizeFileName(desiredName)
        var candidate = File(dir, sanitized)
        ensurePathInsideVault(candidate)

        if (!candidate.exists()) {
            return candidate
        }

        val (base, ext) = splitBaseAndExtension(sanitized)
        var counter = 1
        while (candidate.exists()) {
            val numbered = if (ext.isNotEmpty()) "${base}_${counter}.${ext}" else "${base}_${counter}"
            candidate = File(dir, numbered)
            ensurePathInsideVault(candidate)
            counter++
        }
        return candidate
    }

    @Throws(IOException::class)
    fun importFromUri(uri: Uri): File {
        // If this URI already points to a file inside our vault via file:// scheme, reuse it directly.
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val rawPath = uri.path
            if (!rawPath.isNullOrBlank()) {
                val existing = File(rawPath)
                if (existing.exists() && existing.isFile && isInsideVault(existing)) {
                    return existing
                }
            }
        }

        val resolvedName = resolveDisplayName(uri)
        val destination = generateUniqueFile(resolvedName)

        val inputStream = when (uri.scheme?.lowercase(Locale.US)) {
            "file" -> {
                val path = uri.path ?: throw IOException("File URI has no path.")
                FileInputStream(File(path))
            }
            else -> {
                context.contentResolver.openInputStream(uri)
                    ?: throw IOException("Unable to read selected file.")
            }
        }

        try {
            inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
        } catch (e: Exception) {
            destination.delete()
            throw IOException("Failed to import file into vault: ${e.message}", e)
        }

        return destination
    }

    @Throws(IOException::class)
    fun importFromFile(source: File): File {
        if (!source.exists() || !source.isFile) {
            throw IOException("Source file does not exist.")
        }
        if (isInsideVault(source)) {
            return source
        }
        val destination = generateUniqueFile(source.name)
        source.inputStream().use { input ->
            destination.outputStream().use { output ->
                input.copyTo(output, BUFFER_SIZE)
            }
        }
        return destination
    }

    fun renameFile(file: File, newNameRaw: String): Result<File> {
        return try {
            if (!file.exists() || !isInsideVault(file)) {
                return Result.failure(IllegalArgumentException("File is not inside MyViewer_Vault."))
            }

            val trimmed = newNameRaw.trim()
            if (trimmed.isEmpty()) {
                return Result.failure(IllegalArgumentException("Filename cannot be empty."))
            }

            val sanitized = sanitizeFileName(trimmed)
            val originalExt = getExtension(file.name)
            val hasNewExt = sanitized.contains('.') && sanitized.substringAfterLast('.').isNotBlank()

            val finalName = if (!hasNewExt && originalExt.isNotEmpty()) {
                "$sanitized.$originalExt"
            } else {
                sanitized
            }

            if (finalName == file.name) {
                return Result.success(file)
            }

            val target = generateUniqueFile(finalName)
            ensurePathInsideVault(target)

            if (file.renameTo(target)) {
                Result.success(target)
            } else {
                Result.failure(IOException("Unable to rename file."))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun deleteFile(file: File): Boolean {
        return isInsideVault(file) && file.exists() && file.delete()
    }

    fun getFileProviderUri(file: File): Uri {
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
    }

    fun getMimeTypeForFile(file: File): String {
        return when (getExtension(file.name).lowercase(Locale.US)) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "pdf" -> "application/pdf"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "txt" -> "text/plain"
            "myv" -> "application/octet-stream"
            else -> "application/octet-stream"
        }
    }

    fun getExtension(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0 && dot < fileName.length - 1) {
            fileName.substring(dot + 1)
        } else {
            ""
        }
    }

    fun getBaseName(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) else fileName
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.2f MB", mb)
    }

    private fun resolveDisplayName(uri: Uri): String {
        var displayName: String? = null

        if (uri.scheme.equals("content", ignoreCase = true)) {
            try {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            displayName = cursor.getString(idx)
                        }
                    }
                }
            } catch (_: Exception) {
                // Fall back to URI path segment below.
            }
        }

        if (displayName.isNullOrBlank()) {
            displayName = uri.lastPathSegment?.substringAfterLast('/')
        }

        var candidate = sanitizeFileName(displayName ?: "imported_${System.currentTimeMillis()}")
        if (getExtension(candidate).isEmpty()) {
            val mime = try {
                context.contentResolver.getType(uri)
            } catch (_: Exception) {
                null
            }
            val inferredExt = inferExtensionFromMime(mime)
            if (inferredExt.isNotEmpty()) {
                candidate = "$candidate.$inferredExt"
            }
        }
        return candidate
    }

    private fun inferExtensionFromMime(mimeType: String?): String {
        if (mimeType.isNullOrBlank()) return ""
        return when (mimeType.lowercase(Locale.US)) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "application/pdf" -> "pdf"
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
            "text/plain" -> "txt"
            else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: ""
        }
    }

    private fun sanitizeFileName(rawName: String): String {
        val cleaned = rawName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace("..", "_")
            .replace(INVALID_FILENAME_CHARS, "_")
            .trim()
            .trimStart('.')
            .take(120)
        return if (cleaned.isEmpty()) "file_${System.currentTimeMillis()}" else cleaned
    }

    private fun splitBaseAndExtension(fileName: String): Pair<String, String> {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0 && dot < fileName.length - 1) {
            fileName.substring(0, dot) to fileName.substring(dot + 1)
        } else {
            fileName to ""
        }
    }

    @Throws(SecurityException::class)
    private fun ensurePathInsideVault(candidate: File) {
        val vaultCanonical = getVaultDir().canonicalPath + File.separator
        val candidateCanonical = candidate.canonicalPath
        if (!candidateCanonical.startsWith(vaultCanonical)) {
            throw SecurityException("Blocked path traversal outside MyViewer_Vault.")
        }
    }
}
