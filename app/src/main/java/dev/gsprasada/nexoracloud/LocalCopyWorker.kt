package dev.gsprasada.nexoracloud

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.Data
import java.io.File

/** Menyalin file pustaka ke folder SAF menggunakan WorkManager agar antrean tahan proses aplikasi ditutup. */
class LocalCopyWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val transferId = inputData.getLong(KEY_TRANSFER_ID, -1L)
        val sourcePath = inputData.getString(KEY_SOURCE_PATH) ?: return fail(transferId, "Lokasi sumber tidak tersedia")
        val treeString = inputData.getString(KEY_TREE_URI) ?: return fail(transferId, "Folder tujuan tidak tersedia")
        val source = File(sourcePath)
        if (!source.isFile) return fail(transferId, "File sumber sudah tidak tersedia")
        val db = LocalFileDatabase(applicationContext)
        if (transferId >= 0 && db.transferStatus(transferId) == "Dijeda") return Result.success()
        return try {
            db.updateTransfer(transferId, "Berjalan", "Menyiapkan transfer")
            val treeUri = Uri.parse(treeString)
            val folder = DocumentFile.fromTreeUri(applicationContext, treeUri)
                ?: return fail(transferId, "Folder tujuan tidak dapat dibuka")
            if (!folder.canWrite()) return fail(transferId, "Folder tujuan tidak memiliki izin tulis")
            val ext = source.extension.lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            val sub = inputData.getString(KEY_SUBDIR).orEmpty()
            val parent = if (sub.isBlank()) folder else NxSaf.ensureDir(folder, sub) ?: return fail(transferId, "Gagal membuat subfolder \"$sub\" di folder tujuan")
            val outputName = uniqueName(parent, source.name)
            val output = parent.createFile(mime, outputName) ?: return fail(transferId, "Gagal membuat file tujuan")
            try {
                val total = source.length().coerceAtLeast(1L)
                var copied = 0L
                source.inputStream().buffered().use { input ->
                    applicationContext.contentResolver.openOutputStream(output.uri, "w")?.buffered()?.use { out ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            if (isStopped) throw InterruptedException("Transfer dibatalkan")
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                            copied += count
                            val percent = ((copied * 100L) / total).toInt().coerceIn(0, 100)
                            setProgress(Data.Builder().putInt(KEY_PROGRESS, percent).putLong(KEY_COPIED, copied).putLong(KEY_TOTAL, total).build())
                            if (percent % 2 == 0 || copied == total) db.updateTransferProgress(transferId, copied, total)
                        }
                        out.flush()
                    } ?: throw IllegalStateException("Tidak dapat membuka aliran keluaran")
                }
                var note = "Tersimpan sebagai $outputName"
                if (inputData.getBoolean(KEY_DELETE_SOURCE, false)) {
                    // Pindah: hapus sumber pustaka hanya setelah salinan selesai.
                    if (source.delete()) { note += " • sumber dihapus dari pustaka"; runCatching { db.reconcile(source.parentFile ?: File(applicationContext.filesDir, "berkas")) } }
                    else note += " • sumber gagal dihapus"
                }
                db.updateTransfer(transferId, "Selesai", note)
                Result.success()
            } catch (e: Exception) {
                output.delete()
                throw e
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (NxTransferControl.isPauseRequested(transferId)) db.updateTransfer(transferId, "Dijeda", "Dijeda pengguna")
            else db.updateTransfer(transferId, "Dibatalkan", "Transfer dibatalkan pengguna")
            throw e
        } catch (e: InterruptedException) {
            if (NxTransferControl.isPauseRequested(transferId)) db.updateTransfer(transferId, "Dijeda", "Dijeda pengguna")
            else db.updateTransfer(transferId, "Dibatalkan", e.message ?: "Transfer dibatalkan")
            Result.failure()
        } catch (e: java.io.IOException) {
            if (runAttemptCount < CloudTransferWorker.MAX_ATTEMPTS) {
                db.updateTransfer(transferId, "Menunggu", "Percobaan ${runAttemptCount + 1}/${CloudTransferWorker.MAX_ATTEMPTS} akan diulang otomatis • ${NxTransferControl.describeError(e)}")
                Result.retry()
            } else {
                db.updateTransfer(transferId, "Gagal", NxTransferControl.describeError(e))
                Result.failure()
            }
        } catch (e: Exception) {
            db.updateTransfer(transferId, "Gagal", NxTransferControl.describeError(e))
            Result.failure()
        }
    }

    private fun fail(id: Long, message: String): Result {
        if (id >= 0) LocalFileDatabase(applicationContext).updateTransfer(id, "Gagal", message)
        return Result.failure()
    }

    private fun uniqueName(folder: DocumentFile, original: String): String {
        if (folder.findFile(original) == null) return original
        val base = original.substringBeforeLast('.', original)
        val ext = original.substringAfterLast('.', "")
        var index = 1
        while (true) {
            val candidate = if (ext.isBlank()) "$base ($index)" else "$base ($index).$ext"
            if (folder.findFile(candidate) == null) return candidate
            index++
        }
    }

    companion object {
        const val KEY_TRANSFER_ID = "transfer_id"
        const val KEY_SOURCE_PATH = "source_path"
        const val KEY_TREE_URI = "tree_uri"
        const val KEY_SUBDIR = "subdir"
        const val KEY_DELETE_SOURCE = "delete_source"
        const val KEY_PROGRESS = "progress"
        const val KEY_COPIED = "copied"
        const val KEY_TOTAL = "total"
    }
}
