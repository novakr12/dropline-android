package io.github.novakr12.dropline

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

private const val STORAGE = "com.android.externalstorage.documents"
private const val DOWNLOADS = "com.android.providers.downloads.documents"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SavedFilesTest {
    private val app get() = RuntimeEnvironment.getApplication() as DroplineApp
    private val picked get() = File(app.cacheDir, "picked").apply { mkdirs() }
    private val tree = DocumentsContract.buildTreeDocumentUri(STORAGE, "root").toString()

    @After
    fun stopReceiving() = app.engine.stop()

    private fun useStorage(storage: String = STORAGE): FatStorage {
        val info = ProviderInfo().apply {
            authority = storage
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        return Robolectric.buildContentProvider(FatStorage::class.java).create(info).get().apply { root = picked }
    }

    private fun receive(id: Long, paths: List<String>, treeUri: String?) = paths
        .mapIndexed { i, path -> app.createReceivedFile(id, i, path, treeUri) }
        .onEach { handle -> handle.output.use { it.write(1) } }

    private fun savedFiles(dir: File) = dir.walk().filter { it.isFile }.map { it.relativeTo(dir).path }.toSet()

    @Test
    fun aPickedFolderGetsOneCopyOfEachReceivedFolder() {
        useStorage()
        File(picked, "photos").mkdirs()
        File(picked, "notes").writeText("a file, not a folder")
        val names = (1..40).map { "$it.txt" }

        for (folder in listOf("Why?", "Photos", "notes")) {
            receive(folder.hashCode().toLong(), names.map { "$folder/$it" }, tree).forEach { it.commit() }
        }

        assertEquals(setOf("Why_", "photos", "notes", "notes (1)"), picked.list()!!.toSet())
        for (folder in listOf("Why_", "photos", "notes (1)")) assertEquals(names.toSet(), savedFiles(File(picked, folder)))
    }

    @Test
    fun aPickedFolderShowsUnfinishedFilesAsParts() {
        useStorage()
        val (kept, dropped) = receive(1L, listOf("video.mp4", "other.mp4"), tree)
        assertEquals(setOf("video.mp4.part", "other.mp4.part"), savedFiles(picked))

        kept.commit()
        dropped.abort()

        assertEquals(setOf("video.mp4"), savedFiles(picked))
        assertEquals("root/video.mp4", DocumentsContract.getDocumentId(Uri.parse(kept.location)))
    }

    @Test
    fun aFolderPickedInDownloadsShowsUnfinishedFilesAsPartsWhenItCanRename() {
        val storage = useStorage(DOWNLOADS)
        val downloads = DocumentsContract.buildTreeDocumentUri(DOWNLOADS, "root").toString()
        val renamed = receive(1L, listOf("video.mp4"), downloads).single()
        assertEquals(setOf("video.mp4.part"), savedFiles(picked))
        renamed.commit()
        assertEquals(setOf("video.mp4"), savedFiles(picked))

        storage.canRename = false
        receive(2L, listOf("other.mp4"), downloads).single().commit()
        assertEquals(setOf("video.mp4", "other.mp4"), savedFiles(picked))
        assertEquals(setOf("video/mp4"), storage.createdTypes)
    }

    @Test
    fun aPickedFolderTakesMoreThan32FilesOfOneName() {
        useStorage()
        for (id in 1L..40L) receive(id, listOf("image.png"), tree).single().commit()

        assertEquals(40, savedFiles(picked).size)
    }

    @Test
    fun receivedFoldersKeepTheirStructureInDownloads() {
        val media = Robolectric.buildContentProvider(Downloads::class.java).create(MediaStore.AUTHORITY).get()

        receive(1L, listOf("Trip/day1/a.txt", "a.txt"), null).forEach { it.commit() }

        assertEquals(listOf("Trip/day1/", "/"), media.rows.map { it.folder().removePrefix("Download/Dropline/") }.map { it.trimEnd('/') + "/" })
    }

    @Test
    fun aReceivedFolderAvoidsTheNameOfASavedFile() {
        val media = Robolectric.buildContentProvider(Downloads::class.java).create(MediaStore.AUTHORITY).get()

        receive(1L, listOf("notes"), null).forEach { it.commit() }
        receive(2L, listOf("notes/a.txt", "notes/sub/b.txt"), null).forEach { it.commit() }

        assertEquals(
            listOf("", "notes (1)/", "notes (1)/sub/"),
            media.rows.map { it.folder().removePrefix("Download/Dropline/") },
        )
    }

    @Test
    @Config(sdk = [26])
    fun aReceivedFolderAvoidsTheNameOfASavedFileOnOldPhones() {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

        receive(1L, listOf("notes"), null).forEach { it.commit() }
        receive(2L, listOf("notes/a.txt", "notes/sub/b.txt"), null).forEach { it.commit() }

        assertEquals(
            setOf("notes", "notes (1)/a.txt", "notes (1)/sub/b.txt"),
            savedFiles(File(downloads, "Dropline")),
        )
    }

    @Test
    fun downloadsTakeMoreThan32FilesOfOneName() {
        val media = Robolectric.buildContentProvider(Downloads::class.java).create(MediaStore.AUTHORITY).get()

        for (id in 1L..40L) receive(id, listOf("image.png"), null).single().commit()

        assertEquals(40, media.rows.count { it.getAsInteger(MediaStore.Downloads.IS_PENDING) == 0 })
    }

    @Test
    @Config(sdk = [26])
    fun receivedFoldersKeepTheirStructureOnOldPhones() {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

        receive(1L, listOf("Trip/day1/a.txt", "Trip/day2/a.txt", "a.txt"), null).forEach { it.commit() }

        assertEquals(
            setOf("Trip/day1/a.txt", "Trip/day2/a.txt", "a.txt"),
            savedFiles(File(downloads, "Dropline")),
        )
    }

    @Test
    fun resolveFileSizeTreatsNullZeroAndNegativeAsUnknown() {
        val authority = "com.example.sizes"
        val info = ProviderInfo().apply { this.authority = authority }
        val provider = Robolectric.buildContentProvider(SizeProvider::class.java).create(info).get()
        provider.sizes["null"] = null
        provider.sizes["zero"] = 0L
        provider.sizes["negative"] = -5L
        provider.sizes["positive"] = 4096L

        assertNull(resolveFileSize(app.contentResolver, Uri.parse("content://$authority/null")))
        assertNull(resolveFileSize(app.contentResolver, Uri.parse("content://$authority/zero")))
        assertNull(resolveFileSize(app.contentResolver, Uri.parse("content://$authority/negative")))
        assertEquals(4096L, resolveFileSize(app.contentResolver, Uri.parse("content://$authority/positive")))
    }

    @Test
    fun findPhotosTreatsNullAndZeroMediaStoreSizesAsUnknown() {
        val media = Robolectric.buildContentProvider(PhotoMediaProvider::class.java).create(MediaStore.AUTHORITY).get()
        media.imageRows += arrayOf(1L, "unscanned.jpg", null, 1_700_000_000L, 1_700_000_000_000L, "/storage/emulated/0/DCIM/Camera/unscanned.jpg")
        media.imageRows += arrayOf(2L, "zero.jpg", 0L, 1_700_000_001L, 1_700_000_001_000L, "/storage/emulated/0/DCIM/Camera/zero.jpg")
        media.imageRows += arrayOf(3L, "known.jpg", 2048L, 1_700_000_002L, 1_700_000_002_000L, "/storage/emulated/0/DCIM/Camera/known.jpg")

        val items = app.findPhotos("Pixel", setOf("DCIM/Camera"))

        assertEquals(3, items.size)
        assertNull(items[0].size)
        assertEquals("unscanned.jpg|0|1700000000", items[0].key)
        assertNull(items[1].size)
        assertEquals("zero.jpg|0|1700000001", items[1].key)
        assertEquals(2048L, items[2].size)
        assertEquals("known.jpg|2048|1700000002", items[2].key)
    }
}

private fun ContentValues.folder() = getAsString(MediaStore.Downloads.RELATIVE_PATH)

/** Names files like Android does: no characters FAT refuses, any case, at most 32 "name (n)". */
private fun uniqueFile(dir: File, name: String): File {
    val safe = File(name.replace(Regex("[\"*/:<>?\\\\|]"), "_"))
    val ext = if (safe.extension.isEmpty()) "" else ".${safe.extension}"
    val taken = dir.list()!!.map { it.lowercase() }
    return (0..32).map { n -> if (n == 0) safe.name else "${safe.nameWithoutExtension} ($n)$ext" }
        .firstOrNull { it.lowercase() !in taken }
        ?.let { File(dir, it) }
        ?: throw IllegalStateException("Failed to create unique file")
}

class FatStorage : DocumentsProvider() {
    lateinit var root: File
    var canRename = true
    val createdTypes = mutableSetOf<String>()

    private fun file(id: String) = File(root, id.removePrefix("root").removePrefix("/"))
    private fun id(file: File) = "root/${file.relativeTo(root).path}"

    override fun onCreate() = true
    override fun isChildDocument(parentDocumentId: String, documentId: String) = documentId.startsWith(parentDocumentId)
    override fun queryRoots(projection: Array<String>?): Cursor = MatrixCursor(emptyArray())
    override fun queryDocument(documentId: String, projection: Array<String>?) = rows(listOf(file(documentId)))
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<String>?, sortOrder: String?) =
        rows(file(parentDocumentId).listFiles()!!.toList())

    private fun rows(files: List<File>): Cursor {
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS)
        val flags = if (canRename) Document.FLAG_SUPPORTS_RENAME else 0
        return MatrixCursor(columns).apply {
            for (f in files) addRow(arrayOf(id(f), f.name, if (f.isDirectory) Document.MIME_TYPE_DIR else "text/plain", flags))
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        createdTypes += mimeType
        val created = uniqueFile(file(parentDocumentId), displayName)
        if (mimeType == Document.MIME_TYPE_DIR) created.mkdir() else created.createNewFile()
        return id(created)
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val before = file(documentId)
        val after = uniqueFile(before.parentFile!!, displayName)
        check(before.renameTo(after))
        return id(after)
    }

    override fun deleteDocument(documentId: String) {
        file(documentId).delete()
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode))
}

class Downloads : ContentProvider() {
    val rows = mutableListOf<ContentValues>()

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor {
        val (folder, name) = a!!
        val found = MatrixCursor(p!!)
        rows.forEachIndexed { id, row ->
            val matches = row.folder() == folder && row.getAsString(MediaStore.Downloads.DISPLAY_NAME) == name
            if (matches) found.addRow(arrayOf(id))
        }
        return found
    }
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        rows += ContentValues(values)
        return Uri.withAppendedPath(uri, "${rows.size - 1}")
    }

    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<String>?): Int {
        val row = rows[uri.lastPathSegment!!.toInt()]
        val name = values!!.getAsString(MediaStore.Downloads.DISPLAY_NAME)
            ?: row.getAsString(MediaStore.Downloads.DISPLAY_NAME)
        val sameName = rows.count {
            it !== row && it.folder() == row.folder() &&
                it.getAsString(MediaStore.Downloads.DISPLAY_NAME) == name &&
                it.getAsInteger(MediaStore.Downloads.IS_PENDING) == 0
        }
        check(sameName <= 32) { "Failed to build unique file" }
        row.putAll(values)
        return 1
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(File.createTempFile("download", null), ParcelFileDescriptor.MODE_READ_WRITE)
}

class SizeProvider : ContentProvider() {
    val sizes = mutableMapOf<String, Long?>()
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0
    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor = MatrixCursor(arrayOf(OpenableColumns.SIZE)).apply {
        addRow(arrayOf(sizes[uri.lastPathSegment]))
    }
}

class PhotoMediaProvider : ContentProvider() {
    val imageRows = mutableListOf<Array<Any?>>()
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0
    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor = MatrixCursor(projection ?: emptyArray()).apply {
        if (uri == MediaStore.Images.Media.EXTERNAL_CONTENT_URI) {
            for (row in imageRows) addRow(row)
        }
    }
}
