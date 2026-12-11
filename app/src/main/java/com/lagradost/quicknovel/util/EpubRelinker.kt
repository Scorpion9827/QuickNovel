package com.lagradost.quicknovel.util

import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import android.net.Uri
import android.provider.DocumentsContract
import com.lagradost.quicknovel.BookDownloader2Helper.generateId
import com.lagradost.quicknovel.CommonActivity
import com.lagradost.quicknovel.R
import com.lagradost.quicknovel.DOWNLOAD_FOLDER
import com.lagradost.quicknovel.DOWNLOAD_TOTAL
import com.lagradost.quicknovel.DataStore.getKey
import com.lagradost.quicknovel.DataStore.getKeys
import com.lagradost.quicknovel.DataStore.setKey
import com.lagradost.quicknovel.downloader.BookFileHandle
import com.lagradost.quicknovel.mvvm.logError
import com.lagradost.quicknovel.ui.download.DownloadFragment
import com.lagradost.quicknovel.util.Coroutines.ioSafe
import com.lagradost.quicknovel.util.Coroutines.runOnMainThread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.ag2s.epublib.domain.EpubBook
import me.ag2s.epublib.epub.EpubReader
import me.ag2s.epublib.util.zip.AndroidZipFile
import org.jsoup.Jsoup
import javax.xml.namespace.QName

/**
 * Rebuilds downloaded chapters from epub files that QuickNovel generated earlier.
 *
 * Downloaded chapters live in the app's private storage, which a backup does not include and
 * another app (or a reinstall) cannot read. The epubs QuickNovel generates keep every chapter as
 * `chapter<index>.html`, with the same index the downloader uses, so the chapter files can be
 * written back and the novel continues downloading from where it left off.
 */
object EpubRelinker {
    private const val QN_ID = "QuickNovel-id"
    private val chapterHrefRegex = Regex("""(?:^|/)chapter(\d+)\.html$""", RegexOption.IGNORE_CASE)

    data class RelinkResult(
        /** Epub files found in the folder */
        val epubsFound: Int,
        /** Downloaded novels that got chapters back */
        val novelsRelinked: Int,
        /** Chapter files written */
        val chaptersWritten: Int,
        /** Downloaded novels with no chapters on this device and no matching epub */
        val novelsWithoutEpub: Int,
    )

    private data class DownloadEntry(
        val id: Int,
        val data: DownloadFragment.DownloadData,
    )

    private data class EpubDoc(
        val uri: Uri,
        val name: String,
        val lastModified: Long,
    )

    private data class Candidate(
        val doc: EpubDoc,
        val chapterCount: Int,
    )

    private fun normalize(name: String?): String =
        BookFileHandle.sanitizeFilename(name ?: "").trim().lowercase()

    private fun fileHandle(context: Context, entry: DownloadEntry) = BookFileHandle(
        apiName = entry.data.apiName,
        author = entry.data.author,
        name = entry.data.name,
        fileDir = context.filesDir,
        cacheDir = context.cacheDir,
    )

    /** Chapter indexes the epub holds, from the resource names QuickNovel gives them */
    private fun chapterResources(book: EpubBook) =
        book.resources.all.mapNotNull { resource ->
            val href = resource.href ?: return@mapNotNull null
            val index = chapterHrefRegex.find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: return@mapNotNull null
            index to resource
        }

    private fun authorOf(book: EpubBook): String? =
        book.metadata.authors?.firstOrNull()?.let { author ->
            if (author.firstname.isNullOrBlank()) author.lastname
            else "${author.firstname} ${author.lastname}"
        }?.trim()

    private inline fun <T> withEpub(context: Context, uri: Uri, block: (EpubBook) -> T): T? {
        val fd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
        return fd.use {
            val zip = AndroidZipFile(fd, "")
            try {
                val book = EpubReader().readEpubLazy(zip, "utf-8") ?: return null
                block(book)
            } finally {
                try {
                    zip.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun listEpubs(context: Context, treeUri: Uri): List<EpubDoc> {
        val resolver = context.contentResolver
        val out = mutableListOf<EpubDoc>()
        val folders = mutableListOf(DocumentsContract.getTreeDocumentId(treeUri))
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        var visited = 0
        while (folders.isNotEmpty() && visited++ < 500) {
            val parent = folders.removeAt(folders.lastIndex)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parent)
            resolver.query(children, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: ""
                    val mime = cursor.getString(2) ?: ""
                    val modified = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        folders.add(docId)
                    } else if (name.endsWith(".epub", ignoreCase = true) || mime == "application/epub+zip") {
                        out.add(
                            EpubDoc(
                                DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                                name,
                                modified
                            )
                        )
                    }
                }
            }
        }
        return out
    }

    private fun matchEntry(
        book: EpubBook,
        byId: Map<Int, DownloadEntry>,
        byName: Map<String, List<DownloadEntry>>,
    ): DownloadEntry? {
        book.metadata.otherProperties?.get(QName(QN_ID))?.trim()?.toIntOrNull()?.let { id ->
            byId[id]?.let { return it }
        }
        val title = book.metadata.firstTitle?.takeIf { it.isNotBlank() } ?: book.title
        val sameName = byName[normalize(title)] ?: return null
        if (sameName.size == 1) return sameName.first()
        val author = normalize(authorOf(book))
        return sameName.firstOrNull { normalize(it.data.author) == author }
    }

    suspend fun relinkFromFolder(context: Context, treeUri: Uri): RelinkResult =
        withContext(Dispatchers.IO) {
            val entries = (context.getKeys(DOWNLOAD_FOLDER)).mapNotNull { key ->
                val data = context.getKey<DownloadFragment.DownloadData>(key) ?: return@mapNotNull null
                DownloadEntry(generateId(data.apiName, data.author, data.name), data)
            }
            val byId = entries.associateBy { it.id }
            val byName = entries.groupBy { normalize(it.data.name) }

            // 1. Find the best epub for each downloaded novel: the one with the most chapters,
            // and the newest when there are copies like "Name (1).epub"
            val epubs = listEpubs(context, treeUri)
            val best = HashMap<Int, Candidate>()
            for (doc in epubs) {
                try {
                    withEpub(context, doc.uri) { book ->
                        val entry = matchEntry(book, byId, byName) ?: return@withEpub
                        val count = chapterResources(book).size
                        if (count == 0) return@withEpub
                        val current = best[entry.id]
                        if (current == null || count > current.chapterCount ||
                            (count == current.chapterCount && doc.lastModified > current.doc.lastModified)
                        ) {
                            best[entry.id] = Candidate(doc, count)
                        }
                    }
                } catch (t: Throwable) {
                    logError(t)
                }
            }

            // 2. Write the chapters back
            var novelsRelinked = 0
            var chaptersWritten = 0
            for (entry in entries) {
                val candidate = best[entry.id] ?: continue
                val files = fileHandle(context, entry)
                try {
                    val written = withEpub(context, candidate.doc.uri) { book ->
                        val dir = files.directoryFile()
                        if (!dir.exists()) dir.mkdirs()
                        var count = 0
                        var maxIndex = -1
                        for ((index, resource) in chapterResources(book)) {
                            maxIndex = maxOf(maxIndex, index)
                            val target = files.chapterFile(index)
                            if (target.exists() && target.length() > 0) continue
                            val document = Jsoup.parse(String(resource.data, Charsets.UTF_8))
                            val title = document.title().replace('\n', ' ').trim()
                                .ifBlank { "Chapter ${index + 1}" }
                            val body = document.body().html()
                            if (body.isBlank()) continue
                            target.writeText("$title\n$body")
                            count++
                        }
                        val poster = files.posterFile()
                        if (!poster.exists()) {
                            book.coverImage?.data?.let { bytes ->
                                if (bytes.isNotEmpty()) poster.writeBytes(bytes)
                            }
                        }
                        val total = context.getKey<Int>(DOWNLOAD_TOTAL, entry.id.toString())
                        if ((total ?: 0) < maxIndex + 1) {
                            context.setKey(DOWNLOAD_TOTAL, entry.id.toString(), maxIndex + 1)
                        }
                        count
                    } ?: 0
                    if (written > 0) {
                        novelsRelinked++
                        chaptersWritten += written
                    }
                } catch (t: Throwable) {
                    logError(t)
                }
            }

            val withoutEpub = entries.count { entry ->
                if (best.containsKey(entry.id)) return@count false
                val dir = fileHandle(context, entry).directoryFile()
                val hasChapters = dir.listFiles()?.any { it.nameWithoutExtension.toIntOrNull() != null } == true
                !hasChapters
            }

            RelinkResult(
                epubsFound = epubs.size,
                novelsRelinked = novelsRelinked,
                chaptersWritten = chaptersWritten,
                novelsWithoutEpub = withoutEpub,
            )
        }

    /** Runs the relink outside the settings screen's scope and shows the result when done */
    fun relinkInBackground(context: Context, treeUri: Uri) = ioSafe {
        val result = try {
            relinkFromFolder(context, treeUri)
        } catch (t: Throwable) {
            logError(t)
            runOnMainThread {
                CommonActivity.showToast(
                    context.getString(R.string.relink_failed_format, t.message ?: t.toString()),
                    Toast.LENGTH_LONG
                )
            }
            return@ioSafe
        }
        runOnMainThread {
            val message = context.getString(
                R.string.relink_result_format,
                result.novelsRelinked,
                result.chaptersWritten,
                result.epubsFound,
                result.novelsWithoutEpub,
            )
            val activity = CommonActivity.activity
            if (activity == null) {
                CommonActivity.showToast(message, Toast.LENGTH_LONG)
                return@runOnMainThread
            }
            try {
                val builder = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                    .setTitle(R.string.relink_settings)
                    .setMessage(message)
                if (result.novelsRelinked > 0) {
                    builder.setCancelable(false)
                        .setPositiveButton(R.string.restore_restart) { _, _ ->
                            BackupUtils.restartApp(activity)
                        }
                } else {
                    builder.setPositiveButton(android.R.string.ok, null)
                }
                builder.show()
            } catch (t: Throwable) {
                logError(t)
                CommonActivity.showToast(message, Toast.LENGTH_LONG)
            }
        }
    }
}
