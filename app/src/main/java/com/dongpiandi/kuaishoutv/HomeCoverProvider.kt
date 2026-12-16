package com.dongpiandi.kuaishoutv

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

internal const val GEN_TV_PACKAGE = "com.gentv.tv"

class HomeCoverProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
        val asset = shortcutAsset(uri) ?: return super.openAssetFile(uri, mode)
        if (callingPackage != GEN_TV_PACKAGE || mode != "r") throw SecurityException()
        return requireNotNull(context).assets.openFd("home-shortcuts/$asset")
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (callingPackage != GEN_TV_PACKAGE || mode != "r") throw SecurityException()
        val cover = coverFile(uri) ?: throw FileNotFoundException()
        return ParcelFileDescriptor.open(cover, ParcelFileDescriptor.MODE_READ_ONLY).also {
            cover.setLastModified(System.currentTimeMillis())
        }
    }

    private fun coverFile(uri: Uri): File? {
        val app = requireNotNull(context)
        val token = uri.pathSegments.singleOrNull()
        if (uri.authority != "${app.packageName}.homecovers" ||
            token == null || !TOKEN.matches(token) || uri.query != null || uri.fragment != null
        ) return null
        return File(File(app.cacheDir, "home-covers"), "$token.jpg").takeIf { it.isFile }
            ?: File(File(app.cacheDir, "home-shortcut-placeholders"), "$token.png").takeIf { it.isFile }
    }

    private fun shortcutAsset(uri: Uri): String? {
        val app = requireNotNull(context)
        if (uri.authority != "${app.packageName}.homecovers" || uri.query != null || uri.fragment != null) return null
        val segments = uri.pathSegments
        if (segments.size != 2 || segments[0] != "shortcut") return null
        return SHORTCUT_ASSETS[segments[1]]
    }

    override fun getType(uri: Uri): String? {
        if (shortcutAsset(uri) != null) return "image/png"
        return when (coverFile(uri)?.extension) {
            "jpg" -> "image/jpeg"
            "png" -> "image/png"
            else -> null
        }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    private companion object {
        val TOKEN = Regex("[a-f0-9]{32}")
        val SHORTCUT_ASSETS = mapOf(
            HomeShortcut.RESUME.actionId to "entry-resume.png",
            HomeShortcut.RECOMMEND.actionId to "entry-recommend.png",
            HomeShortcut.HOT_LIVE.actionId to "entry-hotlive.png",
            HomeShortcut.HISTORY_LIST.actionId to "entry-history.png",
            HomeShortcut.FAVORITES.actionId to "entry-favorites.png",
            HomeShortcut.LIVE_CATEGORIES.actionId to "entry-categories.png",
        )
    }
}
