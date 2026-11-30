package app.hushpod.background.work

import android.content.Context
import app.hushpod.SettingsRepository
import app.hushpod.api.db.AppDatabase
import app.hushpod.manager.DownloadManager
import kotlinx.coroutines.flow.first

class DeleteOldDownloadsWork(
    val context: Context,
    val db: AppDatabase,
    val settingsRepository: SettingsRepository = SettingsRepository(context)
) {

    suspend fun doWork(): Boolean {
        val afterSeconds = settingsRepository.behavior.deleteDownloadsAfterSeconds.first()
        if(afterSeconds == -1) return true

        val bundles = db.podcastEpisodeDownloads()
            .getOlderThanSync(System.currentTimeMillis() - (afterSeconds * 1000L))

        for(bundle in bundles) {
            val episode = bundle.episode
            if (episode == null) {
                db.podcastEpisodeDownloads().delete(bundle.download.episodeId)
                continue
            }
            DownloadManager.deleteEpisodeDownload(
                context = context,
                db = db,
                episode = episode
            )
        }

        return true
    }

}