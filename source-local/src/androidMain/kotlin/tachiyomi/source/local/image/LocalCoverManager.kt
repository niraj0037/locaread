package tachiyomi.source.local.image

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.util.storage.DiskUtil
import mihon.core.common.archive.ZipWriter
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.source.local.io.LocalSourceFileSystem
import java.io.InputStream

private const val DEFAULT_COVER_NAME = "cover.jpg"
private const val COVER_ARCHIVE_NAME = "cover.cbi"

actual class LocalCoverManager(
    private val context: Context,
    private val fileSystem: LocalSourceFileSystem,
) {

    actual fun find(mangaUrl: String): UniFile? {
        if (mangaUrl.startsWith("content://") || mangaUrl.startsWith("file://")) {
            val file = UniFile.fromUri(context, Uri.parse(mangaUrl))
            if (file != null && file.exists()) {
                if (file.isDirectory) {
                    return file.listFiles().orEmpty()
                        .filter { it.isFile && it.nameWithoutExtension.equals("cover", ignoreCase = true) }
                        .firstOrNull { ImageUtil.isImage(it.name) { it.openInputStream() } }
                } else {
                    // Check base .covers folder for file-based manga
                    fileSystem.getBaseDirectory()?.findFile(".covers")?.let { coversDir ->
                        val hashName = mangaUrl.hashCode().toString()
                        coversDir.findFile("$hashName.jpg")?.let { return it }
                    }

                    // For files, check for a cover with the same name in the same directory
                    val parent = file.parentFile
                    val nameNoExt = file.nameWithoutExtension
                    if (!nameNoExt.isNullOrEmpty()) {
                        parent?.findFile("$nameNoExt.jpg")?.let { return it }
                        parent?.findFile("$nameNoExt.png")?.let { return it }
                    }
                }
            }
        }

        val directory = fileSystem.getMangaDirectory(mangaUrl)
        if (directory != null) {
            return directory.listFiles().orEmpty()
                // Get all file whose names start with "cover"
                .filter { it.isFile && it.nameWithoutExtension.equals("cover", ignoreCase = true) }
                // Get the first actual image
                .firstOrNull {
                    ImageUtil.isImage(it.name) { it.openInputStream() } || it.name == COVER_ARCHIVE_NAME
                }
        } else {
            // Check for a hidden cover file in the same directory as the archive
            return fileSystem.getBaseDirectory()
                ?.findFile(".covers")
                ?.findFile("$mangaUrl.jpg")
        }
    }

    actual fun update(
        manga: SManga,
        inputStream: InputStream,
        // SY -->
        encrypted: Boolean,
        // SY <--
    ): UniFile? {
        val directory = fileSystem.getMangaDirectory(manga.url)
        var targetFile: UniFile? = null

        if (directory != null) {
            targetFile = find(manga.url) ?: (if (encrypted) directory.createFile(COVER_ARCHIVE_NAME) else directory.createFile(DEFAULT_COVER_NAME))
        } else {
            // Fallback for file-based manga (imported via SAF)
            val baseDir = fileSystem.getBaseDirectory()
            if (baseDir != null && baseDir.isDirectory) {
                val coversDir = baseDir.findFile(".covers") ?: baseDir.createDirectory(".covers")
                if (coversDir != null) {
                    DiskUtil.createNoMediaFile(coversDir, context)
                    // Use a hash of the URL as filename to avoid SAF path issues
                    val fileName = manga.url.hashCode().toString()
                    targetFile = coversDir.findFile("$fileName.jpg") ?: coversDir.createFile("$fileName.jpg")
                }
            }
        }

        if (targetFile == null) {
            inputStream.close()
            return null
        }

        inputStream.use { input ->
            // SY -->
            if (encrypted) {
                ZipWriter(context, targetFile, encrypt = true).use { writer ->
                    writer.write(inputStream.readBytes(), DEFAULT_COVER_NAME)
                }
                DiskUtil.createNoMediaFile(directory, context)

                manga.thumbnail_url = targetFile.uri.toString()
                return targetFile
            } else {
                // SY <--
                targetFile.openOutputStream().use { output ->
                    input.copyTo(output)
                }
                DiskUtil.createNoMediaFile(directory, context)
                manga.thumbnail_url = targetFile.uri.toString()
                return targetFile
            }
        }
    }
}
