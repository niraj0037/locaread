package tachiyomi.domain.local.interactor

import android.content.Context
import com.hippo.unifile.UniFile
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.category.interactor.CreateCategoryWithName
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.local.service.LocalPreferences
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import android.util.Log
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat

class ImportLocalFolder(
    private val context: Context,
    private val getCategories: GetCategories,
    private val createCategoryWithName: CreateCategoryWithName,
    private val networkToLocalManga: NetworkToLocalManga,
    private val setMangaCategories: SetMangaCategories,
    private val localPreferences: LocalPreferences,
    private val getLibraryManga: GetLibraryManga,
    private val mangaRepository: MangaRepository,
) {
    private val SUPPORTED_ARCHIVE_TYPES = listOf("zip", "cbz", "rar", "cbr", "7z", "cb7", "tar", "cbt", "epub")

    suspend fun await(uri: String) = withIOContext {
        Log.i("LOCAREAD", "Importing local folder: $uri")
        val root = UniFile.fromUri(context, android.net.Uri.parse(uri)) ?: return@withIOContext

        // Pin the folder
        val pinned = localPreferences.pinnedFolders.get()
        if (uri !in pinned) {
            Log.i("LOCAREAD", "Pinning new folder: $uri")
            localPreferences.pinnedFolders.set(pinned + uri)
        }

        val sourceId = (uri.hashCode().toLong() and 0x00FFFFFFFFFFFFFFL) or 0x7C00000000000000L
        Log.i("LOCAREAD", "Generated sourceId: $sourceId")

        val library = getLibraryManga.await()

        scanRecursive(root, root, sourceId, "", library)
    }

    private suspend fun scanRecursive(
        root: UniFile,
        current: UniFile,
        sourceId: Long,
        relativePath: String,
        library: List<tachiyomi.domain.library.model.LibraryManga>
    ) {
        Log.d("LOCAREAD", "Scanning directory: ${current.uri}")
        val children = current.listFiles().orEmpty()

        // Files in this directory
        val files = children.filter { it.isFile && it.name?.substringAfterLast('.')?.lowercase() in SUPPORTED_ARCHIVE_TYPES }
        if (files.isNotEmpty()) {
            // Category name: immediate subfolder of root, or root name if files are in root
            val categoryName = if (relativePath.isEmpty()) {
                root.name ?: "Imported"
            } else {
                relativePath.substringBefore('/')
            }
            importFiles(files, sourceId, categoryName, library)
        }

        // Subdirectories
        children.filter { it.isDirectory }.forEach { subDir ->
            val subName = subDir.name ?: return@forEach
            val newRelativePath = if (relativePath.isEmpty()) subName else "$relativePath/$subName"
            scanRecursive(root, subDir, sourceId, newRelativePath, library)
        }
    }

    private suspend fun importFiles(
        files: List<UniFile>,
        sourceId: Long,
        categoryName: String,
        library: List<tachiyomi.domain.library.model.LibraryManga>
    ) {
        // 1. Create or get category
        val categories = getCategories.await()
        var category = categories.find { it.name == categoryName }
        if (category == null) {
            createCategoryWithName.await(categoryName)
            category = getCategories.await().find { it.name == categoryName }
        }
        val categoryId = category?.id ?: return

        // 2. Import each file
        files.forEach { file ->
            val fileName = file.name ?: return@forEach
            val fileUri = file.uri.toString()

            val existing = library.find { it.manga.url == fileUri }
            if (existing != null) {
                Log.d("LOCAREAD", "File already in library, updating category: $fileName")
                // Already in library, just ensure it's in the correct category
                setMangaCategories.await(existing.manga.id, listOf(categoryId))
                return@forEach
            }

            Log.i("LOCAREAD", "Importing new local manga: $fileName")
            val manga = Manga.create().copy(
                source = sourceId,
                url = fileUri,
                ogTitle = fileName.substringBeforeLast('.'),
                favorite = true,
                dateAdded = System.currentTimeMillis(),
            )

            // Try to find cover immediately
            val coverFile = if (file.isDirectory) {
                file.listFiles().orEmpty()
                    .filter { it.isFile && it.nameWithoutExtension.equals("cover", ignoreCase = true) }
                    .firstOrNull { ImageUtil.isImage(it.name) { it.openInputStream() } }
            } else {
                null
            }

            val localManga = networkToLocalManga.invoke(
                if (coverFile != null) manga.copy(ogThumbnailUrl = coverFile.uri.toString()) else manga
            )

            // If it existed in DB but wasn't favorite, set it back to favorite
            if (!localManga.favorite) {
                mangaRepository.update(MangaUpdate(id = localManga.id, favorite = true, dateAdded = System.currentTimeMillis()))
            }

            setMangaCategories.await(localManga.id, listOf(categoryId))
        }
    }
}
