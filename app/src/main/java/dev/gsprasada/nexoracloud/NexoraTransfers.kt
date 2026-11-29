package dev.gsprasada.nexoracloud

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/** Satu berkas yang dipilih pengguna untuk diunggah. [relativeDir] terisi bila berasal dari pemilihan folder. */
data class NxUploadSource(val uri: Uri, val name: String, val size: Long, val relativeDir: String)

/** Penampung pilihan berkas/folder dari launcher Activity ke halaman Upload. */
object NxUploadPicker {
    val sources = MutableStateFlow<List<NxUploadSource>>(emptyList())

    fun clear() { sources.value = emptyList() }

    /** Menelusuri folder SAF secara rekursif (maksimal 5000 berkas) menjadi daftar sumber. */
    fun collectTree(context: Context, tree: Uri): List<NxUploadSource> {
        val root = DocumentFile.fromTreeUri(context, tree) ?: return emptyList()
        val out = ArrayList<NxUploadSource>()
        fun walk(dir: DocumentFile, relative: String) {
            for (child in dir.listFiles()) {
                if (out.size >= 5000) return
                if (child.isDirectory) walk(child, if (relative.isEmpty()) (child.name ?: "folder") else relative + "/" + (child.name ?: "folder"))
                else if (child.isFile) out.add(NxUploadSource(child.uri, child.name ?: "berkas", child.length(), relative))
            }
        }
        walk(root, root.name.orEmpty())
        return out
    }
}

/** Antrean transfer WorkManager yang dipakai UI baru; memakai worker dan tabel transfer yang sama dengan UI lama. */
object NxTransferEngine {
    /** Naik setiap kali folder unduhan diganti, agar dialog unduhan menyegarkan label folder. */
    val folderTick = MutableStateFlow(0)

    private fun retryPrefs(context: Context) = context.getSharedPreferences("nexora_retry", Context.MODE_PRIVATE)

    /** Mode "hanya Wi-Fi" (Kustomisasi) memakai jaringan tak berbayar; selain itu koneksi apa pun. */
    private fun networkConstraints(context: Context) = Constraints.Builder()
        .setRequiredNetworkType(if (NxPrefs.wifiOnly(context)) NetworkType.UNMETERED else NetworkType.CONNECTED).build()

    private fun saveRetry(context: Context, transferId: Long, json: JSONObject) {
        retryPrefs(context).edit().putString("t$transferId", json.toString()).apply()
    }

    fun downloadTreeUri(context: Context): String? =
        context.getSharedPreferences("nexora", Context.MODE_PRIVATE).getString("folder_uri", null)

    /** Memasukkan unggahan ke antrean. [folder] null = ikuti pola arsip. Mengembalikan ID transfer. [existingId] dipakai saat melanjutkan transfer yang dijeda. */
    fun enqueueUpload(context: Context, db: LocalFileDatabase, path: String, name: String, folder: String?, label: String = "Unggahan cloud", existingId: Long? = null): Long {
        val transferId = existingId ?: db.addTransfer(name, label)
        val data = Data.Builder().putLong(CloudTransferWorker.KEY_TRANSFER_ID, transferId)
            .putString(CloudTransferWorker.KEY_ACTION, CloudTransferWorker.ACTION_UPLOAD)
            .putString(CloudTransferWorker.KEY_SOURCE_PATH, path)
            .putString(CloudTransferWorker.KEY_NAME, name)
        if (folder != null) data.putString(CloudTransferWorker.KEY_FOLDER, folder)
        val request = OneTimeWorkRequestBuilder<CloudTransferWorker>()
            .setConstraints(networkConstraints(context))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .setInputData(data.build()).addTag("nexora-cloud-transfer-$transferId").build()
        db.attachWork(transferId, request.id.toString())
        WorkManager.getInstance(context).enqueue(request)
        saveRetry(context, transferId, JSONObject().put("type", "upload").put("path", path).put("name", name).put("folder", folder ?: JSONObject.NULL))
        return transferId
    }

    /** [subDir] = subfolder relatif di dalam folder tujuan (struktur folder dipertahankan); [moveSource] = soft-delete sumber Telegram setelah sukses. */
    fun enqueueCloudDownload(
        context: Context, db: LocalFileDatabase, cloudId: Long, name: String, mime: String, treeUri: String, label: String = "Unduhan cloud",
        subDir: String = "", moveSource: Boolean = false, existingId: Long? = null
    ): Long {
        val transferId = existingId ?: db.addTransfer(name, label)
        val request = OneTimeWorkRequestBuilder<CloudTransferWorker>()
            .setConstraints(networkConstraints(context))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .setInputData(
                Data.Builder().putLong(CloudTransferWorker.KEY_TRANSFER_ID, transferId)
                    .putString(CloudTransferWorker.KEY_ACTION, CloudTransferWorker.ACTION_DOWNLOAD)
                    .putLong(CloudTransferWorker.KEY_CLOUD_ID, cloudId).putString(CloudTransferWorker.KEY_TREE_URI, treeUri)
                    .putString(CloudTransferWorker.KEY_NAME, name).putString(CloudTransferWorker.KEY_MIME, mime)
                    .putString(CloudTransferWorker.KEY_SUBDIR, subDir).putBoolean(CloudTransferWorker.KEY_MOVE, moveSource).build()
            ).addTag("nexora-cloud-transfer-$transferId").build()
        db.attachWork(transferId, request.id.toString())
        WorkManager.getInstance(context).enqueue(request)
        saveRetry(context, transferId, JSONObject().put("type", "download").put("cloudId", cloudId).put("name", name).put("mime", mime).put("tree", treeUri)
            .put("sub", subDir).put("move", moveSource))
        return transferId
    }

    fun enqueueLocalSave(
        context: Context, db: LocalFileDatabase, path: String, name: String, treeUri: String,
        subDir: String = "", deleteSource: Boolean = false, existingId: Long? = null
    ): Long {
        val transferId = existingId ?: db.addTransfer(name, "Unduhan lokal")
        val request = OneTimeWorkRequestBuilder<LocalCopyWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 20, TimeUnit.SECONDS)
            .setInputData(
                Data.Builder().putLong(LocalCopyWorker.KEY_TRANSFER_ID, transferId)
                    .putString(LocalCopyWorker.KEY_SOURCE_PATH, path).putString(LocalCopyWorker.KEY_TREE_URI, treeUri)
                    .putString(LocalCopyWorker.KEY_SUBDIR, subDir).putBoolean(LocalCopyWorker.KEY_DELETE_SOURCE, deleteSource).build()
            ).addTag("nexora-transfer-$transferId").build()
        db.attachWork(transferId, request.id.toString())
        WorkManager.getInstance(context).enqueue(request)
        saveRetry(context, transferId, JSONObject().put("type", "local").put("path", path).put("name", name).put("tree", treeUri)
            .put("sub", subDir).put("delete", deleteSource))
        return transferId
    }

    /** Unggahan ke GitHub / Google Drive / Google Photos lewat WorkManager (dapat dijeda, dilanjutkan, dan diulang). */
    fun enqueueRemoteUpload(
        context: Context, db: LocalFileDatabase, provider: String, path: String, name: String, destFolder: String,
        label: String, existingId: Long? = null
    ): Long {
        val transferId = existingId ?: db.addTransfer(name, label)
        val request = OneTimeWorkRequestBuilder<CloudTransferWorker>()
            .setConstraints(networkConstraints(context))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .setInputData(
                Data.Builder().putLong(CloudTransferWorker.KEY_TRANSFER_ID, transferId)
                    .putString(CloudTransferWorker.KEY_ACTION, CloudTransferWorker.ACTION_REMOTE_UPLOAD)
                    .putString(CloudTransferWorker.KEY_PROVIDER, provider).putString(CloudTransferWorker.KEY_SOURCE_PATH, path)
                    .putString(CloudTransferWorker.KEY_NAME, name).putString(CloudTransferWorker.KEY_FOLDER, destFolder).build()
            ).addTag("nexora-cloud-transfer-$transferId").build()
        db.attachWork(transferId, request.id.toString())
        WorkManager.getInstance(context).enqueue(request)
        saveRetry(context, transferId, JSONObject().put("type", "remote_upload").put("provider", provider).put("path", path).put("name", name).put("folder", destFolder))
        return transferId
    }

    /** Unduhan langsung dari GitHub / Google Drive / Google Photos ke folder SAF (struktur folder lewat [subDir]). */
    fun enqueueRemoteDownload(
        context: Context, db: LocalFileDatabase, provider: String, entry: RemoteEntry, treeUri: String,
        subDir: String = "", label: String = "Unduhan cloud", existingId: Long? = null
    ): Long {
        val transferId = existingId ?: db.addTransfer(entry.name, label)
        val entryJson = JSONObject().put("id", entry.id).put("name", entry.name).put("folder", entry.folder).put("size", entry.size)
            .put("mime", entry.mime).put("modified", entry.modified).put("sha", entry.sha).put("extra", entry.extra).toString()
        val request = OneTimeWorkRequestBuilder<CloudTransferWorker>()
            .setConstraints(networkConstraints(context))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .setInputData(
                Data.Builder().putLong(CloudTransferWorker.KEY_TRANSFER_ID, transferId)
                    .putString(CloudTransferWorker.KEY_ACTION, CloudTransferWorker.ACTION_REMOTE_DOWNLOAD)
                    .putString(CloudTransferWorker.KEY_PROVIDER, provider).putString(CloudTransferWorker.KEY_ENTRY, entryJson)
                    .putString(CloudTransferWorker.KEY_TREE_URI, treeUri).putString(CloudTransferWorker.KEY_SUBDIR, subDir)
                    .putString(CloudTransferWorker.KEY_NAME, entry.name).build()
            ).addTag("nexora-cloud-transfer-$transferId").build()
        db.attachWork(transferId, request.id.toString())
        WorkManager.getInstance(context).enqueue(request)
        saveRetry(context, transferId, JSONObject().put("type", "remote_download").put("provider", provider).put("entry", JSONObject(entryJson))
            .put("tree", treeUri).put("sub", subDir))
        return transferId
    }

    /** True bila transfer lama dapat diulang/dilanjutkan (data pemicunya tersimpan). */
    fun canRetry(context: Context, record: TransferRecord): Boolean = retryPrefs(context).contains("t${record.id}")

    /** Memasukkan ulang transfer dari spesifikasi tersimpan. [existingId] != null = melanjutkan transfer yang sama. */
    internal fun dispatch(context: Context, db: LocalFileDatabase, json: JSONObject, label: String, existingId: Long?): Boolean {
        when (json.optString("type")) {
            "upload" -> {
                val path = json.optString("path")
                if (!File(path).isFile) return false
                val folder = if (json.isNull("folder")) null else json.optString("folder")
                enqueueUpload(context, db, path, json.optString("name"), folder, label, existingId)
            }
            "download" -> enqueueCloudDownload(
                context, db, json.optLong("cloudId"), json.optString("name"), json.optString("mime"), json.optString("tree"), label,
                json.optString("sub"), json.optBoolean("move"), existingId
            )
            "local" -> {
                val path = json.optString("path")
                if (!File(path).isFile) return false
                enqueueLocalSave(context, db, path, json.optString("name"), json.optString("tree"), json.optString("sub"), json.optBoolean("delete"), existingId)
            }
            "remote_upload" -> {
                val path = json.optString("path")
                if (!File(path).isFile) return false
                enqueueRemoteUpload(context, db, json.optString("provider"), path, json.optString("name"), json.optString("folder"), label, existingId)
            }
            "remote_download" -> {
                val e = json.optJSONObject("entry") ?: return false
                val entry = RemoteEntry(e.optString("id"), e.optString("name"), e.optString("folder"), false, e.optLong("size"), e.optString("mime"),
                    e.optString("modified"), e.optString("sha"), e.optString("extra"))
                enqueueRemoteDownload(context, db, json.optString("provider"), entry, json.optString("tree"), json.optString("sub"), label, existingId)
            }
            else -> return false
        }
        return true
    }

    /** Mengulang transfer gagal sebagai transfer baru dengan parameter yang sama (catatan gagal lama diganti oleh yang baru). */
    fun retry(context: Context, db: LocalFileDatabase, record: TransferRecord): Boolean {
        val raw = retryPrefs(context).getString("t${record.id}", null) ?: return false
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        if (!dispatch(context, db, json, record.direction, null)) return false
        retryPrefs(context).edit().remove("t${record.id}").apply()
        db.deleteTransfer(record.id)
        return true
    }

    /** Spesifikasi tersimpan sebuah transfer (dipakai jeda/lanjut). */
    internal fun spec(context: Context, id: Long): JSONObject? =
        retryPrefs(context).getString("t$id", null)?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }

    // ------------------------------------------------------------------ pipeline unggah

    private fun safeName(name: String): String = name.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "berkas" }

    private fun joinFolder(vararg parts: String): String =
        parts.flatMap { it.replace('\\', '/').split('/') }.map { it.trim() }.filter { it.isNotEmpty() && it != "." && it != ".." }.joinToString("/")

    /** Menyalin satu URI ke pustaka lokal (agar tetap terbaca saat worker berjalan) dan mengindeksnya. */
    private fun importToLibrary(context: Context, db: LocalFileDatabase, source: NxUploadSource): File? = runCatching {
        val library = File(context.filesDir, "berkas").apply { mkdirs() }
        var out = File(library, safeName(source.name))
        if (out.exists()) out = File(library, "${System.currentTimeMillis()}_${safeName(source.name)}")
        context.contentResolver.openInputStream(source.uri)!!.use { input -> out.outputStream().use { input.copyTo(it) } }
        db.index(out)
        out
    }.getOrNull()

    /** Ekstrak ZIP ke [outDir]; mengabaikan entri berbahaya (zip-slip) dan membatasi total ukuran (anti zip-bomb). */
    fun extractZip(zip: File, outDir: File, maxTotalBytes: Long = 4L * 1024 * 1024 * 1024, maxEntries: Int = 5000): List<Pair<File, String>> {
        val result = ArrayList<Pair<File, String>>()
        val rootPath = outDir.apply { mkdirs() }.canonicalPath + File.separator
        var total = 0L
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            var entry = zin.nextEntry
            while (entry != null && result.size < maxEntries) {
                if (!entry.isDirectory) {
                    val target = File(outDir, entry.name.replace('\\', '/')).canonicalFile
                    if (target.path.startsWith(rootPath)) {
                        target.parentFile?.mkdirs()
                        target.outputStream().buffered().use { out ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val n = zin.read(buffer)
                                if (n < 0) break
                                total += n
                                if (total > maxTotalBytes) throw IllegalStateException("Isi ZIP terlalu besar (melebihi batas aman).")
                                out.write(buffer, 0, n)
                            }
                        }
                        val relDir = target.parentFile?.canonicalPath?.removePrefix(rootPath.trimEnd(File.separatorChar)).orEmpty().trim(File.separatorChar)
                        result.add(target to relDir.replace(File.separatorChar, '/'))
                    }
                }
                zin.closeEntry()
                entry = zin.nextEntry
            }
        }
        return result
    }

    /**
     * Memproses sumber unggahan sesuai pilihan di halaman Upload. Berjalan di thread latar.
     * [provider]: "tdlib" mengantre upload ke Telegram; "lokal" hanya menyalin ke pustaka lokal.
     * Mengembalikan ringkasan untuk ditampilkan ke pengguna.
     */
    fun startUpload(context: Context, db: LocalFileDatabase, sources: List<NxUploadSource>, provider: String, destFolder: String, extract: Boolean): String {
        var queued = 0
        var imported = 0
        var failed = 0
        var tooBig = 0
        val maxBytes = NxPrefs.maxUploadMb(context).toLong() * 1024L * 1024L
        for (source in sources) {
            if (maxBytes > 0 && source.size > maxBytes) { tooBig++; continue }
            val file = importToLibrary(context, db, source)
            if (file == null) { failed++; continue }
            imported++
            if (provider != "tdlib" && provider != "lokal") {
                // Penyimpanan jarak jauh (GitHub / Google Drive / Google Photos): masuk antrean WorkManager (dapat dijeda & diulang).
                val store = NxRemotes.byId(context, provider)
                if (store == null || !store.isConnected()) { failed++; continue }
                enqueueRemoteUpload(context, db, provider, file.absolutePath, file.name, joinFolder(destFolder, source.relativeDir), "Unggahan ${store.label}")
                queued++
                continue
            }
            if (provider != "tdlib") continue
            val isZip = source.name.lowercase().endsWith(".zip")
            if (extract && isZip) {
                val stage = File(File(context.cacheDir, "upload_stage"), System.currentTimeMillis().toString())
                val zipBase = source.name.substringBeforeLast('.')
                val extracted = runCatching { extractZip(file, stage) }.getOrNull()
                if (extracted == null) { failed++; continue }
                for ((entryFile, relDir) in extracted) {
                    enqueueUpload(context, db, entryFile.absolutePath, entryFile.name, joinFolder(destFolder, source.relativeDir, zipBase, relDir))
                    queued++
                }
            } else {
                enqueueUpload(context, db, file.absolutePath, file.name, joinFolder(destFolder, source.relativeDir))
                queued++
            }
        }
        return buildString {
            append("$imported berkas disiapkan")
            if (provider == "tdlib") append(", $queued masuk antrean upload Telegram")
            else if (provider != "lokal") append(", $queued masuk antrean unggah")
            if (tooBig > 0) append(", $tooBig dilewati (melebihi batas ukuran)")
            if (failed > 0) append(", $failed gagal diproses")
            append(".")
        }
    }
}
