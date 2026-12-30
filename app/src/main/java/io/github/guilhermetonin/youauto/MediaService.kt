package io.github.guilhermetonin.youauto

import android.content.ContentProvider
import android.content.ContentValues
import android.media.MediaDescription
import android.media.browse.MediaBrowser
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.service.media.MediaBrowserService
import android.webkit.CookieManager
import java.io.File

internal const val THUMBS_AUTHORITY = "${BuildConfig.APPLICATION_ID}.thumbs"
internal val VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")

/**
 * Serves content://…thumbs/<videoId> as the video's i.ytimg.com thumbnail: Android Auto only loads
 * browse-list artwork from content:// URIs. Exported for the car host; callers are validated by
 * UID/package/signature, URIs are strictly validated, fetches are HTTPS-only from i.ytimg.com, and
 * the cache is bounded (LRU).
 */
class ThumbProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw java.io.FileNotFoundException("Provider context unavailable")
        if (!ClientPolicy.isAuthorizedUid(ctx, Binder.getCallingUid(), callingPackage)) {
            throw SecurityException("Unauthorized caller for ThumbProvider")
        }
        val id = ThumbCache.validateThumbId(uri.authority, THUMBS_AUTHORITY, uri.pathSegments, mode)
            ?: throw java.io.FileNotFoundException("Invalid thumbnail URI")
        val thumbsDir = File(ctx.cacheDir, "thumbs")
        val existing = synchronized(ThumbCache.lock) {
            ThumbCache.resolveSafeFile(thumbsDir, id)?.takeIf { it.exists() }?.also {
                it.setLastModified(System.currentTimeMillis())
            }
        }
        val file = existing ?: run {
            val bytes = SecureHttp.getBytes(
                url = "https://i.ytimg.com/vi/$id/mqdefault.jpg",
                isAllowed = UrlPolicy::isAllowedProviderThumbUrl,
                maxBytes = ThumbCache.MAX_FILE_BYTES,
            )
            ThumbCache.writeAndPrune(thumbsDir, id, bytes)
                ?: throw java.io.FileNotFoundException("Failed to cache thumbnail")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}

/** Title and subtitle (string ids) of the placeholder row shown when a feed has no videos. */
internal fun feedNotice(signedIn: Boolean, failed: Boolean) = when {
    !signedIn -> R.string.notice_signed_out to R.string.notice_signed_out_hint
    failed -> R.string.notice_failed to R.string.notice_failed_hint
    else -> R.string.notice_empty to R.string.notice_empty_hint
}

/**
 * Makes the app a media source for Android Auto: the now-playing card shows the session's
 * title/thumbnail, and the browse list offers history and subscriptions. Playback itself lives in
 * the navigation screen's WebView, so picking a video there needs that screen open.
 */
class MediaService : MediaBrowserService() {
    override fun onCreate() {
        super.onCreate()
        sessionToken = mediaSession(this).sessionToken
    }

    // Validate caller package, UID, and signing certificate before exposing feeds or media controls.
    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot? {
        if (!ClientPolicy.isAuthorizedUid(this, clientUid, clientPackageName)) return null
        if (notifyInstall(clientPackageName, installWarningNow())) notifyWrongInstall()
        return BrowserRoot("root", null)
    }

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowser.MediaItem>>) {
        fun folder(id: String, title: String) =
            MediaBrowser.MediaItem(MediaDescription.Builder().setMediaId(id).setTitle(title).build(), MediaBrowser.MediaItem.FLAG_BROWSABLE)
        if (parentId == "root") {
            result.sendResult((FEEDS.map { (id, feed) -> folder(id, getString(feed.first)) } +
                folder(PLAYLISTS, getString(R.string.playlists))).toMutableList())
            return
        }
        val url = if (parentId == PLAYLISTS) "https://www.youtube.com/feed/playlists" else feedUrl(parentId)
            ?: return result.sendResult(mutableListOf())
        result.detach()
        val epoch = SessionManager.currentEpoch()
        AppExecutors.executeIo(onRejected = {
            mainExecutor.execute { result.sendResult(mutableListOf()) }
        }) {
            if (!SessionManager.isCurrent(epoch)) {
                return@executeIo mainExecutor.execute { result.sendResult(mutableListOf()) }
            }
            // SAPISID is the cookie Google sets on sign-in.
            val signedIn = "SAPISID=" in CookieManager.getInstance().getCookie(url).orEmpty()
            val fetched = runCatching {
                if (parentId == PLAYLISTS) parsePlaylists(fetchHtml(url)).map { (id, title) -> folder(LIST_PREFIX + id, title) }
                else fetchFeed(url, parentId)
            }
            if (!SessionManager.isCurrent(epoch)) {
                return@executeIo mainExecutor.execute { result.sendResult(mutableListOf()) }
            }
            val items = fetched.getOrDefault(emptyList()).ifEmpty {
                val (title, subtitle) = feedNotice(signedIn, fetched.isFailure)
                listOf(
                    MediaBrowser.MediaItem(
                        MediaDescription.Builder().setMediaId("empty").setTitle(getString(title)).setSubtitle(getString(subtitle)).build(),
                        0
                    )
                )
            }
            mainExecutor.execute {
                result.sendResult(if (SessionManager.isCurrent(epoch)) items.toMutableList() else mutableListOf())
            }
        }
    }
}
