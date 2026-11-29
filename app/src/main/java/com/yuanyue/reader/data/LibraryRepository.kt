package com.yuanyue.reader.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.yuanyue.reader.core.db.BookDao
import com.yuanyue.reader.data.parser.BookTextParser
import com.yuanyue.reader.data.parser.ComicPage
import com.yuanyue.reader.data.parser.EpubComicParser
import com.yuanyue.reader.data.parser.EpubParser
import com.yuanyue.reader.data.parser.TextFileReader
import com.yuanyue.reader.data.parser.TxtChapterParser
import com.yuanyue.reader.model.BookChapter
import com.yuanyue.reader.model.BookEntity
import com.yuanyue.reader.model.BookFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class LibraryRepository(
    private val context: Context,
    private val bookDao: BookDao,
) {
    private val chapterMemory = ConcurrentHashMap<Long, List<BookChapter>>()
    val books: Flow<List<BookEntity>> = bookDao.observeAll()

    private companion object {
        const val CHAPTER_CACHE_VERSION = 1
    }

    fun observeBook(bookId: Long): Flow<BookEntity?> =
        bookDao.observeAll().map { list -> list.firstOrNull { it.id == bookId } }

    suspend fun getBook(bookId: Long): BookEntity? = bookDao.getById(bookId)

    suspend fun importBook(uri: Uri, suggestedName: String? = null): OperationResult<Long> =
        withContext(Dispatchers.IO) {
            runCatching {
                val name = queryDisplayName(uri) ?: suggestedName ?: "未命名书籍"
                val extension = name.substringAfterLast('.', "").lowercase()
                val format = when (extension) {
                    "epub" -> BookFormat.EPUB
                    "pdf" -> BookFormat.PDF
                    "docx" -> BookFormat.DOCX
                    "rtf" -> BookFormat.RTF
                    "html", "htm", "xhtml" -> BookFormat.HTML
                    "fb2" -> BookFormat.FB2
                    "mobi" -> BookFormat.MOBI
                    "azw3" -> BookFormat.AZW3
                    "txt", "text", "md", "markdown" -> BookFormat.TXT
                    "doc" -> throw IllegalArgumentException("暂不支持旧版 .doc，请另存为 .docx 后再导入")
                    "" -> BookFormat.TXT
                    else -> throw IllegalArgumentException("暂不支持 .$extension 格式")
                }

                val bookDir = File(context.filesDir, "books").apply { mkdirs() }
                val safeName = sanitizeFileName(name)
                val destFile = File(bookDir, "${System.currentTimeMillis()}_$safeName")
                copyUriToFile(uri, destFile)

                val book = when (format) {
                    BookFormat.EPUB -> {
                        val coverDir = File(context.filesDir, "covers").apply { mkdirs() }
                        val parsed = EpubParser().parse(destFile, coverDir)
                        val isComic = EpubComicParser.isComic(destFile)
                        BookEntity(
                            title = parsed.title,
                            author = parsed.author,
                            localPath = destFile.absolutePath,
                            fileName = name,
                            format = if (isComic) BookFormat.EPUB_COMIC else BookFormat.EPUB,
                            coverPath = parsed.coverPath,
                        )
                    }

                    BookFormat.TXT -> {
                        BookEntity(
                            title = name.substringBeforeLast('.', name),
                            author = null,
                            localPath = destFile.absolutePath,
                            fileName = name,
                            format = format,
                        )
                    }

                    else -> {
                        BookEntity(
                            title = name.substringBeforeLast('.', name),
                            author = null,
                            localPath = destFile.absolutePath,
                            fileName = name,
                            format = format,
                        )
                    }
                }
                bookDao.insert(book)
            }.fold(
                onSuccess = { OperationResult.Success(it) },
                onFailure = { OperationResult.Error(it.message ?: "导入失败") },
            )
        }

    suspend fun loadChapters(book: BookEntity): List<BookChapter> = withContext(Dispatchers.IO) {
        val file = File(book.localPath)
        if (!file.exists()) return@withContext emptyList()

        chapterMemory[book.id]?.let { return@withContext it }

        val stamp = "${file.length()}:${file.lastModified()}"
        val cache = chapterCacheFile(book.id)
        val cached = runCatching { readChapterCache(cache, stamp) }.getOrNull()
        if (cached != null) {
            chapterMemory[book.id] = cached
            return@withContext cached
        }

        val chapters = when (book.format) {
            BookFormat.TXT -> runCatching {
                val content = TextFileReader.readSmart(file)
                TxtChapterParser.split(content).ifEmpty {
                    if (content.isBlank()) {
                        emptyList()
                    } else {
                        listOf(BookChapter(title = book.title, content = content))
                    }
                }
            }.getOrDefault(emptyList())

            BookFormat.EPUB -> runCatching {
                EpubParser().parse(file, File(context.filesDir, "covers")).chapters
            }.getOrDefault(emptyList())

            BookFormat.EPUB_COMIC -> emptyList()

            else -> BookTextParser.parse(context, file, book.format.name)
        }

        if (chapters.isNotEmpty()) {
            if (chapterMemory.size >= 3) chapterMemory.clear()
            chapterMemory[book.id] = chapters
            runCatching { writeChapterCache(cache, stamp, chapters) }
        }
        chapters
    }

    suspend fun loadComicPages(book: BookEntity): List<ComicPage> = withContext(Dispatchers.IO) {
        if (book.format != BookFormat.EPUB_COMIC) {
            throw IllegalArgumentException("这不是图片型 EPUB 漫画")
        }
        val file = File(book.localPath)
        if (!file.exists()) throw IllegalArgumentException("漫画文件不存在")
        EpubComicParser.extract(
            file = file,
            cacheDir = File(context.filesDir, "comic_cache/${book.id}"),
        )
    }

    suspend fun updateProgress(
        bookId: Long,
        chapterIndex: Int,
        chapterCount: Int,
        pageIndex: Int,
        pageCount: Int,
        readingDeltaSeconds: Long = 0L,
    ) {
        if (chapterCount <= 0) return
        val pageProgress = if (pageCount > 0) {
            (pageIndex + 1).toFloat() / pageCount.toFloat()
        } else {
            0f
        }
        val progress = ((chapterIndex + pageProgress.coerceIn(0f, 1f)) / chapterCount)
            .coerceIn(0f, 1f)
        bookDao.updateProgress(
            bookId = bookId,
            chapterIndex = chapterIndex,
            pageIndex = pageIndex,
            progress = progress,
            lastReadAt = System.currentTimeMillis(),
            readingDelta = readingDeltaSeconds.coerceIn(0L, 300L),
        )
    }

    suspend fun updateBookInfo(
        bookId: Long,
        title: String,
        author: String?,
        description: String?,
        tags: String,
    ) {
        val cleanTitle = title.trim().ifBlank { return }
        bookDao.updateInfo(
            bookId = bookId,
            title = cleanTitle,
            author = author?.trim()?.takeIf { it.isNotBlank() },
            description = description?.trim()?.takeIf { it.isNotBlank() },
            tags = tags.trim(),
        )
    }

    suspend fun updateFavorite(bookId: Long, favorite: Boolean) {
        bookDao.updateFavorite(bookId, favorite)
    }

    suspend fun deleteBook(book: BookEntity) {
        withContext(Dispatchers.IO) {
            runCatching { File(book.localPath).delete() }
            book.coverPath?.let { runCatching { File(it).delete() } }
            bookDao.delete(book)
        }
    }

    private fun chapterCacheFile(bookId: Long): File =
        File(File(context.cacheDir, "chapters"), "$bookId.bin")

    private fun readChapterCache(file: File, stamp: String): List<BookChapter>? {
        if (!file.exists()) return null
        DataInputStream(GZIPInputStream(BufferedInputStream(file.inputStream()))).use { input ->
            if (input.readInt() != CHAPTER_CACHE_VERSION) return null
            if (input.readUTF() != stamp) return null
            val count = input.readInt()
            if (count !in 0..200_000) return null
            val chapters = ArrayList<BookChapter>(count)
            repeat(count) {
                chapters += BookChapter(
                    title = input.readCacheString(),
                    content = input.readCacheString(),
                )
            }
            return chapters
        }
    }

    private fun writeChapterCache(file: File, stamp: String, chapters: List<BookChapter>) {
        val parent = file.parentFile ?: return
        parent.mkdirs()
        val temp = File(parent, "${file.name}.tmp")
        synchronized(this) {
            DataOutputStream(GZIPOutputStream(BufferedOutputStream(temp.outputStream()))).use { output ->
                output.writeInt(CHAPTER_CACHE_VERSION)
                output.writeUTF(stamp)
                output.writeInt(chapters.size)
                chapters.forEach {
                    output.writeCacheString(it.title)
                    output.writeCacheString(it.content)
                }
            }
            if (!temp.renameTo(file)) {
                file.delete()
                temp.renameTo(file)
            }
        }
    }

    private fun DataInputStream.readCacheString(): String {
        val length = readInt()
        require(length in 0..20_000_000) { "章节缓存损坏" }
        val bytes = ByteArray(length)
        readFully(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun DataOutputStream.writeCacheString(value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
        }.getOrNull()
    }

    private fun copyUriToFile(uri: Uri, dest: File) {
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output)
            }
        } ?: throw IllegalArgumentException("无法读取所选文件")
    }

    private fun sanitizeFileName(name: String): String {
        return name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
    }
}
