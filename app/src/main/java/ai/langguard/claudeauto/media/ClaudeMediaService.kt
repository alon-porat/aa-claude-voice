package ai.langguard.claudeauto.media

import ai.langguard.claudeauto.R
import ai.langguard.claudeauto.assistant.CarState
import ai.langguard.claudeauto.assistant.ClaudeAssistant
import ai.langguard.claudeauto.assistant.ClaudeEnder
import ai.langguard.claudeauto.assistant.ClaudeSession
import ai.langguard.claudeauto.assistant.WakeMessages
import ai.langguard.claudeauto.assistant.WakeReporter
import ai.langguard.claudeauto.assistant.WakeState
import ai.langguard.claudeauto.assistant.WakeStatus
import ai.langguard.claudeauto.ui.MainActivity
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.browse.MediaBrowser.MediaItem
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import android.service.media.MediaBrowserService
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/**
 * "Claude Voice" in Android Auto's app launcher, presented as a media app because Android Auto's
 * "Unknown sources" setting lets sideloaded media apps run (template apps need Google Play).
 *
 * It never plays audio. Its buttons follow Claude ([PlayerMode]): ▶ while Claude isn't running wakes
 * it; ■ while Claude is being woken or is awake ends it. The steering-wheel play/pause button toggles
 * the same way. Claude's own voice reaches the car through Android Auto's normal phone audio.
 *
 * Built on the framework MediaBrowserService/MediaSession (no player needed; androidx.media is
 * deprecated).
 */
class ClaudeMediaService : MediaBrowserService() {
    private lateinit var session: MediaSession
    private lateinit var callers: TrustedCallers
    private val scope = MainScope()
    private val createdAt = SystemClock.elapsedRealtime()
    private var shown = WakeStatus(WakeState.IDLE)
    private var lastKeyAt = 0L

    /** The car connection whose first play was taken for Android Auto's automatic play. */
    private var autoplayConnection = -1

    /** A play was set aside as possibly automatic: the player asks for another press. */
    private var askPlayAgain = false
    private val art: Bitmap by lazy {
        ContextCompat.getDrawable(this, R.drawable.ic_talk_art)!!.toBitmap(ART_SIZE, ART_SIZE)
    }

    override fun onCreate() {
        super.onCreate()
        callers = TrustedCallers(this)
        session = MediaSession(this, "ClaudeVoice").apply {
            setCallback(callback)
            isActive = true
        }
        sessionToken = session.sessionToken
        show(WakeStatus(WakeState.IDLE))
        // Only this drive's results: never replay an old error when Android Auto reconnects.
        scope.launch {
            WakeReporter.status.filter { it.at >= createdAt }.collect {
                askPlayAgain = false
                show(it)
            }
        }
        // Claude waking up, or going quiet for good, changes the buttons.
        scope.launch { ClaudeSession.phase.drop(1).collect { show(shown) } }
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot? {
        if (!callers.isTrusted(clientPackageName, clientUid)) {
            Log.i(TAG, "Refusing media browser connection from $clientPackageName")
            return null
        }
        // System media resumption connects with EXTRA_RECENT and then presses play, which must not
        // wake Claude at random. There is nothing to resume, so decline it.
        if (rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true) return null
        val rootFlags = rootHints?.getInt(KEY_ROOT_CHILDREN_SUPPORTED_FLAGS, 0) ?: 0
        val playableAtRoot = (rootFlags and MediaItem.FLAG_PLAYABLE) != 0
        return BrowserRoot(if (playableAtRoot) ROOT_FLAT_ID else ROOT_ID, null)
    }

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaItem>>) {
        val items = when (parentId) {
            // The host can show playable items at the top level: one tap to talk.
            ROOT_FLAT_ID, FOLDER_ID -> mutableListOf(talkItem())
            // Otherwise the top level must be browsable: one folder holding the talk item.
            ROOT_ID -> mutableListOf(folderItem())
            else -> mutableListOf()
        }
        result.sendResult(items)
    }

    private fun talkItem() = MediaItem(
        MediaDescription.Builder()
            .setMediaId(TALK_ID)
            .setTitle(getString(R.string.media_talk_title))
            .setSubtitle(getString(R.string.media_talk_subtitle))
            .setIconBitmap(art)
            .build(),
        MediaItem.FLAG_PLAYABLE,
    )

    private fun folderItem() = MediaItem(
        MediaDescription.Builder()
            .setMediaId(FOLDER_ID)
            .setTitle(getString(R.string.car_title))
            .setIconBitmap(art)
            .build(),
        MediaItem.FLAG_BROWSABLE,
    )

    private fun mode() = PlayerMode.of(shown.state, ClaudeSession.phase.value)

    private val callback = object : MediaSession.Callback() {
        // Choosing "Talk to Claude" always wakes Claude, also to talk again while it's awake.
        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            if (mediaId == TALK_ID) wakeClaude()
        }

        // "Hey Google, play Claude Voice" lands here.
        override fun onPlayFromSearch(query: String?, extras: Bundle?) = wakeClaude()

        // ▶ wakes Claude while it isn't running.
        override fun onPlay() = play()

        override fun onPrepare() = Unit
        override fun onPrepareFromMediaId(mediaId: String?, extras: Bundle?) = Unit
        override fun onPrepareFromSearch(query: String?, extras: Bundle?) = Unit

        // ■ ends Claude while it is being woken or is awake. Android Auto also pauses and stops the
        // old app by itself when the driver switches to another media app, so ClaudeEnder doesn't
        // take over the audio on this first try (see its fromCarPause).
        override fun onPause() = endClaude()
        override fun onStop() = endClaude()

        // The steering-wheel buttons, handled here so a press acts at once: the default handling
        // waits to see whether a second press follows. Presses close together count as one.
        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            val event = IntentCompat.getParcelableExtra(mediaButtonIntent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            if (event == null || event.keyCode !in HANDLED_KEYS) return super.onMediaButtonEvent(mediaButtonIntent)
            if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return true
            val now = SystemClock.elapsedRealtime()
            if (now - lastKeyAt < KEY_GUARD_MS) return true
            lastKeyAt = now
            val mode = mode()
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY -> play()
                KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> endClaude()
                // Play/pause: whichever the player offers now.
                else -> if (mode.offersStop) endClaude() else play()
            }
            return true
        }
    }

    /**
     * The play button or key. Android Auto (its "Start music automatically") or the car can also
     * press play by itself as a drive starts, which must not wake Claude. So the first play in the
     * first seconds of a car connection is set aside, once, and the player asks for another press,
     * which then always works. (A process started mid-drive can't tell when the car connected, and
     * treats its start as the connection.) Choosing "Talk to Claude" is never set aside.
     */
    private fun play() {
        if (!mode().offersPlay || !trustedCaller()) return
        val connection = CarState.connection
        if (autoplayConnection != connection && CarState.connectedWithin(AUTOPLAY_GRACE_MS)) {
            autoplayConnection = connection
            Log.i(TAG, "Setting aside a play right after the car connected (it may be Android Auto's automatic play)")
            askPlayAgain = true
            show(shown)
            return
        }
        wakeClaude()
    }

    private fun endClaude() {
        if (mode().offersStop && trustedCaller()) ClaudeEnder.end(this, fromCarPause = true)
    }

    private fun wakeClaude() {
        if (!trustedCaller()) return
        askPlayAgain = false
               scope.launch {
            kotlinx.coroutines.delay(1_500L)
            ClaudeAssistant.wake(this@ClaudeMediaService)
        }
    }

    /** The session token also reaches apps with notification access, so check every command too. */
    private fun trustedCaller(): Boolean {
        val caller = session.currentControllerInfo
        return callers.isTrusted(caller.packageName, caller.uid).also { trusted ->
            if (!trusted) Log.i(TAG, "Ignoring a command from ${caller.packageName}")
        }
    }

    /** Mirrors Claude's state on Android Auto's player screen. */
    private fun show(reported: WakeStatus) {
        shown = reported
        val mode = mode()
        // The message follows the mode once earlier messages have settled.
        val status = when {
            mode == PlayerMode.AWAKE && reported.state in SETTLED_WHILE_ACTIVE -> WakeStatus(WakeState.LISTENING)
            mode == PlayerMode.STARTING && reported.state == WakeState.IDLE -> WakeStatus(WakeState.SENT)
            else -> reported
        }
        val detail = when {
            mode.offersStop -> WakeMessages.detail(this, status) + " " + getString(R.string.media_stop_to_end)
            mode == PlayerMode.READY && askPlayAgain -> getString(R.string.media_play_again)
            // After an end or a cancel, the player's own way to start again is play.
            mode == PlayerMode.READY && status.state in SHOWS_PLAY_HINT -> getString(R.string.media_idle_play)
            else -> WakeMessages.detail(this, status)
        }
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, TALK_ID)
                .putString(MediaMetadata.METADATA_KEY_TITLE, WakeMessages.title(this, status))
                .putString(MediaMetadata.METADATA_KEY_ARTIST, detail)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                .build()
        )
        // Android Auto's main button: play when play is offered and not playing; while "playing",
        // pause if offered, else stop. Never offering pause makes it a stop button.
        var actions = PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PLAY_FROM_SEARCH
        if (mode.offersPlay) actions = actions or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE
        if (mode.offersStop) actions = actions or PlaybackState.ACTION_STOP
        val state = PlaybackState.Builder().setActions(actions)
        when (mode) {
            PlayerMode.READY -> state.setState(PlaybackState.STATE_PAUSED, 0, 0f)
            PlayerMode.STARTING -> state.setState(PlaybackState.STATE_CONNECTING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
            PlayerMode.AWAKE -> state.setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
            PlayerMode.ENDING -> state.setState(PlaybackState.STATE_BUFFERING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
            // Something to fix in setup: Android Auto shows the message and a button that opens setup.
            // It settles back after a few seconds; play meanwhile tries again.
            PlayerMode.SETUP_PROBLEM -> state.setState(PlaybackState.STATE_ERROR, 0, 0f)
                .setErrorMessage(WakeMessages.detail(this, status))
                .setExtras(Bundle().apply {
                    putString(KEY_ERROR_RESOLUTION_LABEL, getString(R.string.media_open_setup))
                    putParcelable(KEY_ERROR_RESOLUTION_INTENT, setupIntent())
                })
        }
        session.setPlaybackState(state.build())
    }

    private fun setupIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    override fun onDestroy() {
        scope.cancel()
        session.release()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "ClaudeMediaService"
        const val ROOT_ID = "root"
        const val ROOT_FLAT_ID = "root_flat"
        const val FOLDER_ID = "claude"
        const val TALK_ID = "talk_to_claude"
        const val ART_SIZE = 256

        /** Android Auto's automatic play at the start of a drive comes within this of connecting. */
        const val AUTOPLAY_GRACE_MS = 5_000L

        /** Steering-wheel presses closer together than this (a double press) count as one. */
        const val KEY_GUARD_MS = 1_500L

        val HANDLED_KEYS = setOf(
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK,
        )

        /** Results after which the player just invites a press of play. */
        val SHOWS_PLAY_HINT = setOf(
            WakeState.IDLE, WakeState.ENDED, WakeState.AUTO_ENDED, WakeState.NOT_RUNNING, WakeState.CANCELLED,
        )

        /** Messages that just mean "nothing new": while Claude is awake, show it as listening. */
        val SETTLED_WHILE_ACTIVE = setOf(WakeState.IDLE, WakeState.WAKING, WakeState.SENT)

        // Keys shared with Android Auto (androidx.media.utils.MediaConstants values).
        const val KEY_ROOT_CHILDREN_SUPPORTED_FLAGS = "androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_SUPPORTED_FLAGS"
        const val KEY_ERROR_RESOLUTION_LABEL = "android.media.extras.ERROR_RESOLUTION_ACTION_LABEL"
        const val KEY_ERROR_RESOLUTION_INTENT = "android.media.extras.ERROR_RESOLUTION_ACTION_INTENT"
    }
}
