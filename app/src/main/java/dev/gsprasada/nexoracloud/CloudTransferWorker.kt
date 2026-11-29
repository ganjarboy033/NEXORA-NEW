package dev.gsprasada.nexoracloud

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import java.io.File
import java.io.IOException
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** Transfer cloud berjalan di WorkManager sehingga antrean tetap tersimpan saat UI ditutup. */
class CloudTransferWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getLong(KEY_TRANSFER_ID, -1L)
        val db = LocalFileDatabase(applicationContext)
        // Transfer yang dijeda tidak boleh berjalan (mis. WorkManager memicu ulang pekerjaan lama).
        if (id >= 0 && db.transferStatus(id) == "Dijeda") return Result.success()
        val backend = BackendClient(applicationContext)
        return try {
            when (inputData.getString(KEY_ACTION)) {
                ACTION_UPLOAD -> {
                    val path = inputData.getString(KEY_SOURCE_PATH) ?: return fail(db, id, "File sumber tidak ditentukan")
                    val file = File(path)
                    if (!file.isFile || !file.canRead()) return fail(db, id, "File sumber tidak tersedia (sudah dihapus atau izin baca hilang)")
                    val provider = runInterruptible(Dispatchers.IO) { CloudStorageProviderFactory.createPreferred(applicationContext, backend) }
                    db.updateTransfer(id, "Berjalan", "Mengunggah ke Nexora Cloud")
                    setProgress(Data.Builder().putInt(KEY_PROGRESS, 5).putString(KEY_MESSAGE, "Menghubungi backend").build())
                    var lastSaved = 0L
                    // runInterruptible: pembatalan WorkManager menginterupsi pemanggilan blocking dan membatalkan transfer.
                    val targetFolder = inputData.getString(KEY_FOLDER)
                    val onBytes: (Long, Long) -> Unit = { copied, total ->
                        if (copied - lastSaved >= 512 * 1024 || copied == total) {
                            db.updateTransferProgress(id, copied, total)
                            lastSaved = copied
                        }
                    }
                    val hook = NxResumeHook("t$id") { NxTransferControl.isPauseRequested(id) }
                    runInterruptible(Dispatchers.IO) {
                        if (provider is TdlibCloudProvider) provider.uploadTo(file, targetFolder, onBytes, hook)
                        else provider.upload(file, onBytes)
                    }
                    db.updateTransferProgress(id, file.length(), file.length())
                    db.updateTransfer(id, "Selesai", "Upload cloud selesai")
                    notifyTransfer(db, id, file.name, "Upload selesai")
                    Result.success()
                }
                ACTION_DOWNLOAD -> {
                    val cloudId = inputData.getLong(KEY_CLOUD_ID, -1L)
                    val tree = inputData.getString(KEY_TREE_URI) ?: return fail(db, id, "Folder tujuan belum dipilih")
                    val name = inputData.getString(KEY_NAME) ?: "berkas-cloud"
                    val mime = inputData.getString(KEY_MIME) ?: "application/octet-stream"
                    if (cloudId <= 0) return fail(db, id, "ID file cloud tidak valid")
                    val provider = runInterruptible(Dispatchers.IO) { CloudStorageProviderFactory.createPreferred(applicationContext, backend) }
                    db.updateTransfer(id, "Berjalan", "Mengunduh dari cloud")
                    val output = prepareOutput(db, id, tree, inputData.getString(KEY_SUBDIR).orEmpty(), name, mime) ?: return Result.failure()
                    try {
                        var lastSaved = 0L
                        val bytes = applicationContext.contentResolver.openOutputStream(output.first.uri, "w")!!.use { stream ->
                            runInterruptible(Dispatchers.IO) {
                                provider.download(cloudId, stream) { copied, total ->
                                    if (copied - lastSaved >= 512 * 1024 || (total > 0 && copied == total)) {
                                        db.updateTransferProgress(id, copied, total)
                                        lastSaved = copied
                                    }
                                }
                            }
                        }
                        db.updateTransferProgress(id, bytes, bytes)
                        var note = "Tersimpan sebagai ${output.second}"
                        if (inputData.getBoolean(KEY_MOVE, false)) {
                            // Pindah: sumber dipindah ke Sampah Nexora (dapat dipulihkan), hanya setelah salinan terbukti tersimpan.
                            runCatching { provider.delete(cloudId) }.onSuccess { note += " • sumber dipindah ke Sampah" }
                                .onFailure { note += " • sumber gagal dipindah: ${it.message}" }
                        }
                        db.updateTransfer(id, "Selesai", note)
                        notifyTransfer(db, id, output.second, "Unduhan selesai")
                        Result.success()
                    } catch (e: Exception) { output.first.delete(); throw e }
                }
                ACTION_REMOTE_UPLOAD -> {
                    val path = inputData.getString(KEY_SOURCE_PATH) ?: return fail(db, id, "File sumber tidak ditentukan")
                    val file = File(path)
                    if (!file.isFile || !file.canRead()) return fail(db, id, "File sumber tidak tersedia (sudah dihapus atau izin baca hilang)")
                    val store = NxRemotes.byId(applicationContext, inputData.getString(KEY_PROVIDER).orEmpty())
                        ?: return fail(db, id, "Penyedia cloud tidak dikenal")
                    if (!store.isConnected()) return fail(db, id, "${store.label} belum login/terhubung. Masuk dulu di Multi-Cloud atau Nexora Link, lalu ketuk Coba Lagi.")
                    db.updateTransfer(id, "Berjalan", "Mengunggah ke ${store.label}")
                    var lastSaved = 0L
                    val name = inputData.getString(KEY_NAME) ?: file.name
                    runInterruptible(Dispatchers.IO) {
                        store.upload(inputData.getString(KEY_FOLDER).orEmpty(), file, name) { copied, total ->
                            if (copied - lastSaved >= 512 * 1024 || copied == total) { db.updateTransferProgress(id, copied, total); lastSaved = copied }
                        }
                    }
                    db.updateTransferProgress(id, file.length(), file.length())
                    db.updateTransfer(id, "Selesai", "Berhasil diunggah ke ${store.label}")
                    notifyTransfer(db, id, name, "Upload selesai")
                    Result.success()
                }
                ACTION_REMOTE_DOWNLOAD -> {
                    val tree = inputData.getString(KEY_TREE_URI) ?: return fail(db, id, "Folder tujuan belum dipilih")
                    val store = NxRemotes.byId(applicationContext, inputData.getString(KEY_PROVIDER).orEmpty())
                        ?: return fail(db, id, "Penyedia cloud tidak dikenal")
                    if (!store.isConnected()) return fail(db, id, "${store.label} belum login/terhubung. Masuk dulu lalu ketuk Coba Lagi.")
                    val e = JSONObject(inputData.getString(KEY_ENTRY).orEmpty().ifBlank { "{}" })
                    val entry = RemoteEntry(e.optString("id"), e.optString("name"), e.optString("folder"), false, e.optLong("size"), e.optString("mime"),
                        e.optString("modified"), e.optString("sha"), e.optString("extra"))
                    db.updateTransfer(id, "Berjalan", "Mengunduh dari ${store.label}")
                    val output = prepareOutput(db, id, tree, inputData.getString(KEY_SUBDIR).orEmpty(), entry.name, entry.mime.ifBlank { nxMimeOf(entry.name) }) ?: return Result.failure()
                    try {
                        var lastSaved = 0L
                        val bytes = applicationContext.contentResolver.openOutputStream(output.first.uri, "w")!!.use { stream ->
                            runInterruptible(Dispatchers.IO) {
                                store.download(entry, stream) { copied, total ->
                                    if (copied - lastSaved >= 512 * 1024 || (total > 0 && copied == total)) { db.updateTransferProgress(id, copied, total); lastSaved = copied }
                                }
                            }
                        }
                        db.updateTransferProgress(id, bytes, bytes)
                        db.updateTransfer(id, "Selesai", "Tersimpan sebagai ${output.second}")
                        notifyTransfer(db, id, output.second, "Unduhan selesai")
                        Result.success()
                    } catch (ex: Exception) { output.first.delete(); throw ex }
                }
                else -> fail(db, id, "Jenis transfer tidak dikenal")
            }
        } catch (e: CancellationException) {
            if (NxTransferControl.isPauseRequested(id)) db.updateTransfer(id, "Dijeda", "Dijeda pengguna")
            else {
                db.updateTransfer(id, "Dibatalkan", "Transfer dibatalkan pengguna")
                runCatching { TdCloud.get(applicationContext).discardChunkResume("t$id") }
            }
            throw e
        } catch (e: Exception) {
            // Interupsi akibat jeda dapat datang sebagai InterruptedException/IOException dari lapisan jaringan.
            if (NxTransferControl.isPauseRequested(id) || isStopped) {
                if (NxTransferControl.isPauseRequested(id)) db.updateTransfer(id, "Dijeda", "Dijeda pengguna")
                return Result.failure()
            }
            if (e is IOException && e !is java.io.FileNotFoundException && runAttemptCount < MAX_ATTEMPTS) {
                db.updateTransfer(id, "Menunggu", "Percobaan ${runAttemptCount + 1}/$MAX_ATTEMPTS akan diulang otomatis • ${NxTransferControl.describeError(e)}")
                Result.retry()
            } else {
                val detail = NxTransferControl.describeError(e)
                db.updateTransfer(id, "Gagal", detail)
                notifyTransfer(db, id, inputData.getString(KEY_NAME) ?: "Berkas", "Transfer gagal")
                runCatching { TdCloud.get(applicationContext).discardChunkResume("t$id") }
                Result.failure()
            }
        }
    }

    /** Menyiapkan berkas keluaran di folder SAF (membuat subfolder bila perlu). Mengembalikan (dokumen, nama akhir) atau null setelah mencatat kegagalan. */
    private fun prepareOutput(db: LocalFileDatabase, id: Long, tree: String, sub: String, name: String, mime: String): Pair<DocumentFile, String>? {
        val root = DocumentFile.fromTreeUri(applicationContext, Uri.parse(tree))
        if (root == null) { fail(db, id, "Folder tujuan tidak dapat dibuka. Pilih ulang folder tujuan."); return null }
        if (!root.canWrite()) { fail(db, id, "Folder tujuan tidak memiliki izin tulis. Pilih ulang folder (SD Card: beri izin akses)."); return null }
        val parent = if (sub.isBlank()) root else NxSaf.ensureDir(root, sub)
        if (parent == null) { fail(db, id, "Gagal membuat subfolder \"$sub\" di folder tujuan."); return null }
        val outputName = NxSaf.uniqueName(parent, name)
        val output = parent.createFile(mime, outputName)
        if (output == null) { fail(db, id, "Gagal membuat file tujuan di folder yang dipilih."); return null }
        return output to outputName
    }

    private fun notifyTransfer(db: LocalFileDatabase, id: Long, fileName: String, title: String) {
        if (db.getSetting("transfer_notifications", "true") != "true") return
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val channelId = "nexora_transfer"
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            val channel = android.app.NotificationChannel(channelId, "Transfer Nexora", android.app.NotificationManager.IMPORTANCE_DEFAULT)
            channel.description = "Pemberitahuan hasil upload dan unduhan Nexora"
            manager.createNotificationChannel(channel)
        }
        val builder = if (android.os.Build.VERSION.SDK_INT >= 26) {
            android.app.Notification.Builder(applicationContext, channelId)
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(applicationContext)
        }
        val notification = builder.setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(title)
            .setContentText(fileName)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify((id % Int.MAX_VALUE).toInt(), notification) }
    }

    private fun fail(db: LocalFileDatabase, id: Long, message: String): Result {
        if (id >= 0) db.updateTransfer(id, "Gagal", message)
        return Result.failure()
    }

    private fun uniqueName(folder: DocumentFile, original: String): String {
        if (folder.findFile(original) == null) return original
        val base = original.substringBeforeLast('.', original)
        val ext = original.substringAfterLast('.', "")
        var n = 1
        while (true) {
            val candidate = if (ext.isBlank()) "$base ($n)" else "$base ($n).$ext"
            if (folder.findFile(candidate) == null) return candidate
            n++
        }
    }

    companion object {
        const val KEY_TRANSFER_ID = "transfer_id"
        const val KEY_ACTION = "action"
        const val KEY_SOURCE_PATH = "source_path"
        const val KEY_CLOUD_ID = "cloud_id"
        const val KEY_TREE_URI = "tree_uri"
        const val KEY_NAME = "name"
        /** Folder tujuan upload (hanya akun Telegram/TDLib; kosong = pola arsip). */
        const val KEY_FOLDER = "folder"
        const val KEY_MIME = "mime"
        const val KEY_PROGRESS = "progress"
        const val KEY_MESSAGE = "message"
        const val ACTION_UPLOAD = "upload"
        const val ACTION_DOWNLOAD = "download"
        const val ACTION_REMOTE_UPLOAD = "remote_upload"
        const val ACTION_REMOTE_DOWNLOAD = "remote_download"
        const val KEY_SUBDIR = "subdir"
        const val KEY_MOVE = "move_source"
        const val KEY_PROVIDER = "provider"
        const val KEY_ENTRY = "entry"
        /** Percobaan otomatis untuk gangguan jaringan sebelum ditandai Gagal (agar muncul di daftar Gagal + Coba Lagi). */
        const val MAX_ATTEMPTS = 5
    }
}
