package app.beatbridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.app.SearchManager
import android.service.notification.NotificationListenerService

/**
 * Android only lets an app see other apps' media sessions (what's playing, skip, play-from-search)
 * if the user grants it "notification access". This empty listener is that grant's anchor; we
 * never read notifications themselves.
 */
class MediaWatcher : NotificationListenerService() {
    override fun onListenerConnected() { NowPlaying.attach(this) }
}

/**
 * What the music app is playing, and remote-control of it. Used by the AI DJ.
 *
 * Limits (Android, not us): there is no API to add a song to another app's queue. "Play next"
 * uses play-from-search, which most players (Spotify, YouTube Music, Poweramp…) treat as
 * "play this now"; the DJ therefore fires it right as the current song ends.
 */
object NowPlaying {
    interface Listener { fun onTrack(track: Track?, playing: Boolean) }

    var listener: Listener? = null
    var track: Track? = null; private set
    var playing = false; private set
    private var controller: MediaController? = null
    private var msm: MediaSessionManager? = null
    private val main = Handler(Looper.getMainLooper())

    fun hasAccess(ctx: Context): Boolean {
        val flat = android.provider.Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
        return flat.split(':').any { ComponentName.unflattenFromString(it)?.packageName == ctx.packageName }
    }

    fun openAccessSettings(ctx: Context) {
        ctx.startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list -> pick(list.orEmpty()) }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = refresh()
        override fun onPlaybackStateChanged(state: PlaybackState?) = refresh()
        override fun onSessionDestroyed() { controller = null; refresh() }
    }

    /** Starts watching. Safe to call repeatedly; does nothing until access is granted. */
    fun attach(ctx: Context) {
        if (!hasAccess(ctx)) return
        val app = ctx.applicationContext
        val m = msm ?: app.getSystemService(MediaSessionManager::class.java).also { msm = it }
        val cn = ComponentName(app, MediaWatcher::class.java)
        runCatching {
            m.removeOnActiveSessionsChangedListener(sessionsListener)
            m.addOnActiveSessionsChangedListener(sessionsListener, cn, main)
            pick(m.getActiveSessions(cn))
        }
    }

    private fun pick(list: List<MediaController>) {
        // Prefer whichever session is actually playing; else the system's top one.
        val best = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
        if (best?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(callback)
            controller = best
            best?.registerCallback(callback, main)
        }
        refresh()
    }

    private fun refresh() {
        val c = controller
        val md = c?.metadata
        val t = md?.let {
            val title = it.getString(MediaMetadata.METADATA_KEY_TITLE) ?: it.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: return@let null
            Track(title, it.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: it.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: "",
                it.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "", c.packageName)
        }
        val p = c?.playbackState?.state == PlaybackState.STATE_PLAYING
        if (t != track || p != playing) {
            track = t; playing = p
            listener?.onTrack(t, p)
        }
    }

    /** Milliseconds left in the current song, or null if the app doesn't say. */
    fun remainingMs(): Long? {
        val c = controller ?: return null
        val dur = c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 } ?: return null
        val st = c.playbackState ?: return null
        val pos = st.position + if (st.state == PlaybackState.STATE_PLAYING)
            ((android.os.SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong() else 0L
        return dur - pos
    }

    fun skip() = controller?.transportControls?.skipToNext()

    /**
     * Asks the playing app to find and play [query]. Returns false if there is no media session;
     * then [searchIntent] can open the app's own search instead.
     */
    fun playFromSearch(query: String): Boolean {
        val c = controller ?: return false
        c.transportControls.playFromSearch(query, Bundle())
        return true
    }

    /** Android's standard "play from search" intent, aimed at the current music app if known. */
    fun searchIntent(query: String): Intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
        putExtra(SearchManager.QUERY, query)
        putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        track?.app?.takeIf { it.isNotBlank() }?.let { setPackage(it) }
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
