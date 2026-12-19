package com.suisuisui.launcherx

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Materializes a user-selected SAF tree into app-private storage.
 * The Engine process cannot open content:// URIs, so the complete folder
 * is copied while preserving paths relative to the selected game root.
 */
internal class GameFolderImporter(private val context: Context) {

    data class Progress(
        val phase: String,
        val completedFiles: Int,
        val totalFiles: Int,
        val copiedBytes: Long,
        val totalBytes: Long?,
        val currentPath: String = ""
    )

    data class Result(
        val directory: File,
        val folderName: String,
        val executables: List<File>,
        val relativeExecutablePaths: List<String>,
        val copiedBytes: Long
    )

    class ImportCancelledException : IOException("Impor folder game dibatalkan.")

    private data class Node(
        val documentId: String,
        val relativePath: String,
        val isDirectory: Boolean,
        val size: Long
    )

    private data class Child(
        val documentId: String,
        val name: String,
        val mimeType: String?,
        val size: Long
    )

    fun importFolder(
        treeUri: Uri,
        cancellation: AtomicBoolean,
        onProgress: (Progress) -> Unit
    ): Result {
        checkCancelled(cancellation)
        onProgress(Progress("Memindai folder game", 0, 0, 0L, null))

        val rootId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (error: Exception) {
            throw IOException("Folder SAF tidak valid atau izinnya sudah dicabut.", error)
        }
        val rootDocumentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        val root = queryDocument(rootDocumentUri)
            ?: throw IOException("Folder game tidak dapat dibaca.")
        if (root.mimeType != DocumentsContract.Document.MIME_TYPE_DIR) {
            throw IOException("Pilih folder game, bukan file.")
        }

        val nodes = ArrayList<Node>()
        val visited = HashSet<String>()
        visited.add(rootId)
        collectChildren(treeUri, rootId, "", 0, visited, nodes, cancellation)

        val files = nodes.filterNot { it.isDirectory }
        val executableNodes = files.filter { it.relativePath.endsWith(".exe", ignoreCase = true) }
        if (executableNodes.isEmpty()) {
            throw IOException("Folder yang dipilih tidak berisi file .exe.")
        }

        val totalBytes = if (files.all { it.size >= 0L }) files.sumOf { it.size } else null
        val gamesRoot = File(context.filesDir, "games")
        ensurePrivateGamesRoot(gamesRoot)
        if (totalBytes != null && totalBytes > StatFs(gamesRoot.absolutePath).availableBytes) {
            throw IOException(
                "Ruang penyimpanan tidak cukup. Ukuran folder sekitar " +
                    (totalBytes / (1024L * 1024L)) + " MiB."
            )
        }

        val token = UUID.randomUUID().toString()
        val staging = File(gamesRoot, ".staging-" + token)
        val destination = File(gamesRoot, "game-" + token)
        if (!staging.mkdir()) throw IOException("Tidak dapat membuat folder impor sementara.")

        var copiedBytes = 0L
        var completedFiles = 0
        var lastProgressBytes = 0L

        try {
            for (node in nodes) {
                checkCancelled(cancellation)
                val target = safeDestination(staging, node.relativePath)
                if (node.isDirectory) {
                    if (!target.exists() && !target.mkdirs()) {
                        throw IOException("Tidak dapat membuat folder game: " + node.relativePath)
                    }
                    if (!target.isDirectory || Files.isSymbolicLink(target.toPath())) {
                        throw IOException("Struktur folder game tidak aman: " + node.relativePath)
                    }
                    continue
                }

                val parent = target.parentFile ?: throw IOException("Path file game tidak valid.")
                if (!parent.exists() && !parent.mkdirs()) {
                    throw IOException("Tidak dapat membuat direktori: " + node.relativePath)
                }
                if (!parent.isDirectory || Files.isSymbolicLink(parent.toPath())) {
                    throw IOException("Direktori tujuan tidak aman: " + node.relativePath)
                }
                if (target.exists() || Files.isSymbolicLink(target.toPath())) {
                    throw IOException("Nama file duplikat: " + node.relativePath)
                }

                val sourceUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, node.documentId)
                val input = context.contentResolver.openInputStream(sourceUri)
                    ?: throw IOException("Tidak dapat membuka file: " + node.relativePath)
                input.use { stream ->
                    FileOutputStream(target).use { output ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        while (true) {
                            checkCancelled(cancellation)
                            val count = stream.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            copiedBytes += count.toLong()
                            if (copiedBytes - lastProgressBytes >= PROGRESS_BYTE_INTERVAL) {
                                onProgress(
                                    Progress(
                                        "Menyalin folder game",
                                        completedFiles,
                                        files.size,
                                        copiedBytes,
                                        totalBytes,
                                        node.relativePath
                                    )
                                )
                                lastProgressBytes = copiedBytes
                            }
                        }
                        output.fd.sync()
                    }
                }
                target.setReadable(true, true)
                target.setWritable(true, true)
                completedFiles++
                onProgress(
                    Progress(
                        "Menyalin folder game",
                        completedFiles,
                        files.size,
                        copiedBytes,
                        totalBytes,
                        node.relativePath
                    )
                )
            }

            checkCancelled(cancellation)
            try {
                Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staging.toPath(), destination.toPath())
            }

            val relativePaths = executableNodes.map { it.relativePath }.sorted()
            val executableFiles = relativePaths.map { safeDestination(destination, it) }
            onProgress(Progress("Import folder selesai", files.size, files.size, copiedBytes, totalBytes))
            return Result(
                destination,
                root.name.ifBlank { "Game PC" },
                executableFiles,
                relativePaths,
                copiedBytes
            )
        } catch (error: Exception) {
            staging.deleteRecursively()
            if (destination.exists()) destination.deleteRecursively()
            if (error is ImportCancelledException) throw error
            if (cancellation.get()) throw ImportCancelledException()
            if (error is IOException) throw error
            throw IOException("Gagal menyalin folder game.", error)
        }
    }

    private fun collectChildren(
        treeUri: Uri,
        parentId: String,
        parentPath: String,
        depth: Int,
        visited: MutableSet<String>,
        nodes: MutableList<Node>,
        cancellation: AtomicBoolean
    ) {
        checkCancelled(cancellation)
        if (depth >= MAX_DEPTH) throw IOException("Struktur folder terlalu dalam.")
        if (nodes.size >= MAX_ENTRIES) throw IOException("Folder berisi terlalu banyak entri.")

        val childUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        val children = ArrayList<Child>()
        context.contentResolver.query(childUri, projection, null, null, null)?.use { cursor ->
            val idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            if (idIndex < 0 || nameIndex < 0 || mimeIndex < 0) {
                throw IOException("Penyedia dokumen tidak memberikan metadata folder yang diperlukan.")
            }
            while (cursor.moveToNext()) {
                checkCancelled(cancellation)
                val id = cursor.getString(idIndex) ?: continue
                val name = cursor.getString(nameIndex) ?: continue
                val mime = cursor.getString(mimeIndex)
                val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else -1L
                children.add(Child(id, name, mime, size))
            }
        } ?: throw IOException("Tidak dapat membaca isi folder game.")

        val siblingNames = HashSet<String>()
        for (child in children) {
            checkCancelled(cancellation)
            if (!visited.add(child.documentId)) {
                throw IOException("Penyedia dokumen mengembalikan entri folder berulang.")
            }
            val safeName = validateName(child.name)
            if (!siblingNames.add(safeName.lowercase(Locale.ROOT))) {
                throw IOException("Ada nama file/folder yang bentrok: " + safeName)
            }
            val relative = if (parentPath.isEmpty()) safeName else parentPath + "/" + safeName
            val isDirectory = child.mimeType == DocumentsContract.Document.MIME_TYPE_DIR
            nodes.add(Node(child.documentId, relative, isDirectory, child.size))
            if (nodes.size > MAX_ENTRIES) throw IOException("Folder berisi terlalu banyak entri.")
            if (isDirectory) {
                collectChildren(treeUri, child.documentId, relative, depth + 1, visited, nodes, cancellation)
            }
        }
    }

    private fun queryDocument(uri: Uri): Child? {
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            if (idIndex < 0 || nameIndex < 0 || mimeIndex < 0) return null
            return Child(
                cursor.getString(idIndex) ?: return null,
                cursor.getString(nameIndex) ?: "Game PC",
                cursor.getString(mimeIndex),
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else -1L
            )
        }
        return null
    }

    private fun ensurePrivateGamesRoot(root: File) {
        val expectedParent = context.filesDir.canonicalFile
        if (Files.isSymbolicLink(root.toPath())) throw IOException("Folder games tidak boleh berupa symlink.")
        if (!root.exists() && !root.mkdir()) throw IOException("Tidak dapat membuat penyimpanan game privat.")
        if (!root.isDirectory || root.canonicalFile.parentFile != expectedParent) {
            throw IOException("Lokasi penyimpanan game privat tidak valid.")
        }
        // Remove incomplete staging trees left behind by process death or force-stop.
        root.listFiles()?.filter { it.name.startsWith(".staging-") }?.forEach { stale ->
            if (Files.isSymbolicLink(stale.toPath())) {
                throw IOException("Folder staging impor tidak aman.")
            }
            if (stale.isDirectory) {
                if (!stale.deleteRecursively()) {
                    throw IOException("Folder impor sementara lama tidak dapat dibersihkan.")
                }
            } else if (!stale.delete()) {
                throw IOException("File impor sementara lama tidak dapat dibersihkan.")
            }
        }
    }

    private fun safeDestination(root: File, relative: String): File {
        if (relative.isBlank() || relative.startsWith("/") || relative.contains('\\') ||
            relative.split('/').any { it.isBlank() || it == "." || it == ".." }) {
            throw IOException("Path game tidak aman.")
        }
        val base = root.canonicalFile.toPath()
        val result = File(root, relative).canonicalFile
        if (!result.toPath().startsWith(base)) throw IOException("Path game keluar dari folder impor.")
        return result
    }

    private fun validateName(name: String): String {
        if (name.isBlank() || name == "." || name == ".." ||
            name.contains('/') || name.contains('\\') ||
            name.any { it.code < 0x20 || it.code == 0x7f }) {
            throw IOException("Nama file/folder tidak aman.")
        }
        return name
    }

    private fun checkCancelled(cancellation: AtomicBoolean) {
        if (cancellation.get() || Thread.currentThread().isInterrupted) throw ImportCancelledException()
    }

    private companion object {
        const val COPY_BUFFER_SIZE = 256 * 1024
        const val PROGRESS_BYTE_INTERVAL = 16L * 1024L * 1024L
        const val MAX_DEPTH = 64
        const val MAX_ENTRIES = 100_000
    }
}
