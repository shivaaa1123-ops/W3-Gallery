package org.fossify.gallery.jobs

import android.app.job.JobInfo
import android.app.job.JobInfo.TriggerContentUri
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.provider.MediaStore
import android.provider.MediaStore.Images
import android.provider.MediaStore.Video
import android.provider.MediaStore.MediaColumns
import android.widget.Toast
import org.fossify.commons.extensions.getParentPath
import org.fossify.commons.extensions.getStringValue
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.gallery.extensions.addPathToDB
import org.fossify.gallery.extensions.updateDirectoryPath
import org.fossify.gallery.helpers.JxlConverter
import java.io.File
import java.util.Locale

// This service automatically runs whenever a new photo or video is added to the device
// It uses Android JobScheduler with TriggerContentUri monitoring MediaStore DB changes
class NewPhotoFetcher : JobService() {

    companion object {

        // Unique ID for scheduling the job in JobScheduler
        const val PHOTO_VIDEO_CONTENT_JOB = 1

        // 30 days in milliseconds
        private const val THIRTY_DAYS_MS = 30L * 24 * 60 * 60 * 1000L
        private const val THREE_DAYS_MS = 3L * 24 * 60 * 60 * 1000L

        private const val MODEE = true


        // Base MediaStore URI: content://media/
        private val MEDIA_URI = Uri.parse("content://${MediaStore.AUTHORITY}/")

        // Example:
        // content://media/external/images/media/123
        // pathSegments = ["media","external","images","media","123"]
        private val PHOTO_PATH_SEGMENTS = Images.Media.EXTERNAL_CONTENT_URI.pathSegments
        private val VIDEO_PATH_SEGMENTS = Video.Media.EXTERNAL_CONTENT_URI.pathSegments
    }

    // Used to schedule delayed work and finish jobs properly
    private val mHandler = Handler()

    // Holds JobParameters while processing in background thread
    private var mRunningParams: JobParameters? = null

    // Runnable executed after background processing is done
    private val mWorker = Runnable {
        // Re-schedule the job to keep observing changes forever
        scheduleJob(this@NewPhotoFetcher)

        // Tells Android the job is finished
        mRunningParams?.let { jobFinished(it, false) }
    }

    // Schedules this JobService with JobScheduler
    fun scheduleJob(context: Context) {
        val componentName = ComponentName(context, NewPhotoFetcher::class.java)

        val photoUri = Images.Media.EXTERNAL_CONTENT_URI
        val videoUri = Video.Media.EXTERNAL_CONTENT_URI

        JobInfo.Builder(PHOTO_VIDEO_CONTENT_JOB, componentName).apply {

            // Watch images
            addTriggerContentUri(
                TriggerContentUri(photoUri, TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS)
            )

            // Watch videos (we may ignore them in conversion, but we still track changes)
            addTriggerContentUri(
                TriggerContentUri(videoUri, TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS)
            )

            // Optionally watch whole MediaStore
            addTriggerContentUri(
                TriggerContentUri(MEDIA_URI, 0)
            )

            try {
                context.getSystemService(JobScheduler::class.java)?.schedule(build())
            } catch (_: Exception) {
            }
        }
    }

    // Helper to check if job is currently scheduled
    fun isScheduled(context: Context): Boolean {
        val jobScheduler = context.getSystemService(JobScheduler::class.java)
        val jobs = jobScheduler.allPendingJobs
        return jobs.any { it.id == PHOTO_VIDEO_CONTENT_JOB }
    }

    // Called automatically when MediaStore content changes
    override fun onStartJob(params: JobParameters): Boolean {

        Toast.makeText(this, "Job Triggered!", Toast.LENGTH_SHORT).show()

        // Keep reference for when job finishes
        mRunningParams = params

        // JobService callback runs on MAIN THREAD – do heavy work in background
        ensureBackgroundThread {

            val affectedFolderPaths = HashSet<String>()
            val now = System.currentTimeMillis()

            val triggeredUris = params.triggeredContentUris
            if (triggeredUris != null && triggeredUris.isNotEmpty()) {

                val ids = arrayListOf<String>()

                // Extract MediaStore IDs from URIs like content://media/external/images/media/123
                for (uri in triggeredUris) {
                    val segments = uri.pathSegments

                    if (segments != null && (
                            segments.size == PHOTO_PATH_SEGMENTS.size + 1 ||
                                segments.size == VIDEO_PATH_SEGMENTS.size + 1)
                    ) {
                        ids.add(segments.last())
                    }
                }

                if (ids.isNotEmpty()) {
                    // WHERE _ID='14' OR _ID='27' ...
                    val selection = ids.joinToString(" OR ") { "${Images.ImageColumns._ID} = '$it'" }

                    val batchList = mutableListOf<String>()

                    var cursor: Cursor? = null
                    try {
                        val projection = arrayOf(
                            MediaColumns.DATA,
                            MediaColumns.DATE_ADDED,
                            MediaColumns.DATE_TAKEN
                        )

                        val uris = arrayListOf(
                            Images.Media.EXTERNAL_CONTENT_URI,
                            Video.Media.EXTERNAL_CONTENT_URI
                        )

                        uris.forEach { mediaUri ->

                            cursor = contentResolver.query(
                                mediaUri,
                                projection,
                                selection,
                                null,
                                null
                            )

                            cursor?.use { c ->
                                while (c.moveToNext()) {
                                    val path = c.getStringValue(MediaColumns.DATA)
                                    if (path.isNullOrEmpty()) continue

                                    // Save parent folder for gallery refresh later
                                    affectedFolderPaths.add(path.getParentPath())

                                    // Store media path to app database
                                    addPathToDB(path)

                                    // Timestamp for this media
                                    val timeMs = getTimestamp(c, path)
                                    val ageMs = now - timeMs

                                    val isImage = isConvertibleImage(path)
                                    val isFromCamera = isCameraMedia(path)
                                    val isOlderThan30Days = ageMs > THIRTY_DAYS_MS
                                    val isOlderThan3Days = ageMs > THREE_DAYS_MS



                                    // --- FINAL RULES ---
                                    // 1) Camera photos: convert immediately (no age check)
                                    // 2) Other app images: convert ONLY if older than 30 days
                                    // ==========================================

                                    // ----------------------------
// BATCH COLLECTION LOGIC
// ----------------------------
                                    if (isImage) {
                                        val shouldConvert = isFromCamera || isOlderThan30Days

                                        if (shouldConvert) {
                                            batchList.add(path)
                                        }
                                    }
// ARRAY MODE CONVERSION (single or multiple)
// ==========================================
                                }
                            }
                        }

                        // ----------------------------
// EXECUTE BATCH CONVERSION
// ----------------------------
                        if (batchList.isNotEmpty()) {
                            try {
                                val inputArray = batchList.toTypedArray()
                                val outputArray = batchList.map { it.substringBeforeLast(".") + "_HD.jxl" }.toTypedArray()

                                org.fossify.gallery.jxl.JxlNative.convertMultipleFiles(
                                    inputArray,
                                    outputArray,
                                    2000,
                                    90
                                )
                            } catch (e: Exception) {
                                // fallback to single conversions
                                batchList.forEach { p ->
                                    try {
                                        JxlConverter.convertToJxl(applicationContext, p, true)
                                    } catch (_: Exception) {}
                                }
                            }
                        }


                    } catch (_: Exception) {
                    } finally {
                        cursor?.close()
                    }
                }
            }

            // Refresh affected folders in gallery database
            affectedFolderPaths.forEach {
                updateDirectoryPath(it)
            }
        }

        // Post the worker callback which finishes the job
        mHandler.post(mWorker)

        // true = we are still working on background thread
        return true
    }

    // Called if job is cancelled
    override fun onStopJob(params: JobParameters): Boolean {
        // Remove callbacks to avoid double finishing
        mHandler.removeCallbacks(mWorker)
        // Returning false = do not reschedule automatically here
        return false
    }

    // --- Helpers ---

    // Get best-guess timestamp for a media item
    private fun getTimestamp(cursor: Cursor, path: String): Long {
        val dateAddedSec = runCatching {
            cursor.getLong(cursor.getColumnIndexOrThrow(MediaColumns.DATE_ADDED))
        }.getOrDefault(0L)

        val dateTakenMs = runCatching {
            cursor.getLong(cursor.getColumnIndexOrThrow(MediaColumns.DATE_TAKEN))
        }.getOrDefault(0L)

        return when {
            dateTakenMs > 0L -> dateTakenMs
            dateAddedSec > 0L -> dateAddedSec * 1000L
            else -> File(path).lastModified()
        }
    }

    // Which files we consider as images to convert
    private fun isConvertibleImage(path: String): Boolean {
        val p = path.lowercase(Locale.ROOT)
        return p.endsWith(".jpg") ||
            p.endsWith(".jpeg") ||
            p.endsWith(".png") ||
            p.endsWith(".bmp")
    }

    // Detect if media is from camera (DCIM/Camera or OEM variants)
    private fun isCameraMedia(path: String): Boolean {
        val p = path.lowercase(Locale.ROOT)

        // Covers common camera locations:
        // /DCIM/Camera, /DCIM/OpenCamera, /DCIM/100MEDIA, etc.
        return p.contains("/dcim/") || p.contains("/camera/")
    }
}
