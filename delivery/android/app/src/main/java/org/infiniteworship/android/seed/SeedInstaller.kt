package org.infiniteworship.android.seed

import android.content.Context
import android.content.res.AssetManager
import org.infiniteworship.android.model.Song
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException

/**
 * One-time atomic installation of the bundled seed Song (v3 §2):
 *
 * - First launch copies every `assets/seed/` entries entry into a temp directory
 *   beside `filesDir/seed/`, fsyncs nothing (copy is local), then renames the
 *   temp directory into place so a partial copy (process death mid-copy) is
 *   never exposed as `filesDir/seed/`.
 * - A complete `filesDir/seed/` always contains `song.json`; later launches
 *   reuse the existing copies and never overwrite them. Preserving the
 *   first-installed seed across app updates is intentional: only fresh
 *   installs receive the currently bundled Song.
 * - `filesDir/seed/` is never deleted by the app (the seed Song can be removed
 *   from the Library but its assets stay for a later catalog re-import).
 */
object SeedInstaller {

    const val ASSET_DIR = "seed"
    private const val MARKER_FILE = "song.json"
    private const val INSTALLED_PREFS = "iw_seed"
    private const val KEY_INSTALLED = "installed"

    @Synchronized
    fun ensureInstalled(context: Context): File {
        val appContext = context.applicationContext
        val target = File(appContext.filesDir, SeedSongParser.SEED_DIR_NAME)
        if (isComplete(target)) {
            markInstalled(appContext, target)
            return target
        }

        val parent = appContext.filesDir
        parent.mkdirs()
        val temp = File(parent, "${SeedSongParser.SEED_DIR_NAME}.tmp-${System.nanoTime()}")
        try {
            if (temp.exists()) temp.deleteRecursively()
            if (!temp.mkdirs()) throw IOException("Cannot create seed temp dir ${temp.absolutePath}")
            copyAssets(appContext.assets, ASSET_DIR, temp)
            if (!isComplete(temp)) throw IOException("Seed assets incomplete after copy (missing $MARKER_FILE)")
            // Rename is atomic within filesDir; remove a stale partial target first.
            if (target.exists()) target.deleteRecursively()
            if (!temp.renameTo(target)) {
                throw IOException("Atomic rename of seed assets failed: ${temp.absolutePath} -> ${target.absolutePath}")
            }
            markInstalled(appContext, target)
            return target
        } catch (e: IOException) {
            temp.deleteRecursively()
            throw e
        } catch (e: RuntimeException) {
            temp.deleteRecursively()
            throw e
        }
    }

    /** Ensure installed, parse `song.json`, and expose the seed [Song]. */
    fun loadSeedSong(context: Context): Song {
        val seedDir = ensureInstalled(context)
        return SeedSongParser.parse(seedDir)
    }

    /** True when `filesDir/seed/` is present and complete (`song.json` exists). */
    fun isInstalled(context: Context): Boolean =
        isComplete(File(context.applicationContext.filesDir, SeedSongParser.SEED_DIR_NAME))

    private fun isComplete(dir: File): Boolean =
        dir.isDirectory && File(dir, MARKER_FILE).isFile

    private fun markInstalled(context: Context, dir: File) {
        val prefs = context.getSharedPreferences(INSTALLED_PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_INSTALLED, false)) {
            prefs.edit().putBoolean(KEY_INSTALLED, true).apply()
        }
    }

    private fun copyAssets(assets: AssetManager, assetPath: String, outDir: File) {
        val entries = try {
            assets.list(assetPath)
        } catch (e: IOException) {
            throw IOException("Cannot list assets/$assetPath", e)
        } ?: throw FileNotFoundException("Missing assets/$assetPath")

        if (entries.isEmpty()) {
            // Some devices report a single file as an empty list from list(); copy it directly.
            copyAssetFile(assets, assetPath, File(outDir, File(assetPath).name))
            return
        }
        for (name in entries) {
            val childAsset = "$assetPath/$name"
            val nested = try {
                assets.list(childAsset)
            } catch (_: IOException) {
                null
            }
            if (nested != null && nested.isNotEmpty()) {
                val nestedDir = File(outDir, name)
                if (!nestedDir.mkdirs() && !nestedDir.isDirectory) {
                    throw IOException("Cannot create ${nestedDir.absolutePath}")
                }
                copyAssets(assets, childAsset, nestedDir)
            } else {
                copyAssetFile(assets, childAsset, File(outDir, name))
            }
        }
    }

    private fun copyAssetFile(assets: AssetManager, assetPath: String, outFile: File) {
        outFile.parentFile?.mkdirs()
        assets.open(assetPath).use { input ->
            FileOutputStream(outFile).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                }
                output.flush()
                output.fd.sync()
            }
        }
    }
}
