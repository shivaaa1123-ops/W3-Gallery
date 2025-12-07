package org.fossify.gallery.activities

import android.content.Intent
import org.fossify.commons.activities.BaseSplashActivity
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.favoritesDB
import org.fossify.gallery.extensions.getFavoriteFromPath
import org.fossify.gallery.extensions.mediaDB
import org.fossify.gallery.models.Favorite
import java.io.File

class SplashActivity : BaseSplashActivity() {
    override fun initActivity() {

        cleanupOldTempSharedFiles();
        // check if previously selected favorite items have been properly migrated into the new Favorites table
        if (config.wereFavoritesMigrated) {
            launchActivity()
        } else {
            if (config.appRunCount == 0) {
                config.wereFavoritesMigrated = true
                launchActivity()
            } else {
                config.wereFavoritesMigrated = true
                ensureBackgroundThread {
                    val favorites = ArrayList<Favorite>()
                    val favoritePaths = mediaDB.getFavorites().map { it.path }.toMutableList() as ArrayList<String>
                    favoritePaths.forEach {
                        favorites.add(getFavoriteFromPath(it))
                    }
                    favoritesDB.insertAll(favorites)

                    cleanupOldTempSharedFiles()

                    runOnUiThread {
                        launchActivity()
                    }
                }
            }
        }
    }


    private fun cleanupOldTempSharedFiles() {
        try {
            val dir = File(cacheDir, "jxl_share_temp")
            if (!dir.exists()) return

            dir.listFiles()?.forEach { file ->
                try {
                    if (file.exists()) file.delete()
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }
    private fun launchActivity() {
        startActivity(Intent(this,  MainActivity::class.java))
        finish()
    }
}
