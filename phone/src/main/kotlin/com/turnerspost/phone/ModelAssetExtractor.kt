package com.turnerspost.phone

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream

/**
 * One-time streaming extractor from APK assets to internal filesDir (64 KB buffer).
 * Safely handles empty subdirectories inside espeak-ng-data and guards partial runs
 * with an atomic .ready marker.
 */
object ModelAssetExtractor {

    private const val TAG = "ModelAssetExtractor"
    private const val BUFFER_BYTES = 64 * 1024

    fun ensureExtracted(context: Context, assetDirName: String, markerVersion: String): File {
        val targetDir = File(context.filesDir, assetDirName)
        val readyMarker = File(targetDir, ".ready_$markerVersion")
        if (readyMarker.exists()) {
            return targetDir
        }

        Log.i(TAG, "Extracting $assetDirName to internal storage (one-time)...")
        if (targetDir.exists()) {
            targetDir.deleteRecursively()
        }
        targetDir.mkdirs()

        copyAssetTree(context.assets, assetDirName, targetDir)
        readyMarker.writeText("ok")
        Log.i(TAG, "Extraction complete for $assetDirName")
        return targetDir
    }

    private fun copyAssetTree(assets: AssetManager, assetPath: String, destDir: File) {
        val entries = assets.list(assetPath) ?: return
        if (entries.isEmpty()) {
            destDir.parentFile?.mkdirs()
            val buf = ByteArray(BUFFER_BYTES)
            try {
                assets.open(assetPath).use { input ->
                    FileOutputStream(destDir).use { output ->
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                        }
                    }
                }
            } catch (_: FileNotFoundException) {
                // AssetManager.list() returns empty array for empty folders too — create dir cleanly
                destDir.mkdirs()
            }
        } else {
            destDir.mkdirs()
            for (child in entries) {
                copyAssetTree(assets, "$assetPath/$child", File(destDir, child))
            }
        }
    }
}
