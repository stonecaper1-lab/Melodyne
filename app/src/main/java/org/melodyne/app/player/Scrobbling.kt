package org.melodyne.app.player

import org.melodyne.app.data.listenbrainz.ListenBrainz
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.melodyne.app.data.lastfm.LastFmClient

/**
 * Last.fm rules: track longer than 30 s, scrobble after 50 % of its length or 4 minutes of
 * actual listening, whichever comes first. Time only accrues while playing.
 */
class Scrobbling(
    private val player: Player,
    private val scope: CoroutineScope,
    private val lastFm: LastFmClient,
    private val listenBrainz: ListenBrainz,
) {
    private var item: MediaItem? = null
    private var startedAtSec = 0L
    private var playedMs = 0L                 // listening time banked from earlier stretches of this song
    private var playingSince = 0L             // when the current stretch began (0 = not playing)
    private var scrobbled = false
    private var threshold: Job? = null
    private var retries = 0

    fun attach() {
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = begin(mediaItem)

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    if (item == null) begin(player.currentMediaItem)
                    playingSince = SystemClock.elapsedRealtime()
                    arm()
                } else {
                    threshold?.cancel(); threshold = null
                    if (playingSince != 0L) { playedMs += SystemClock.elapsedRealtime() - playingSince; playingSince = 0L }
                }
            }
        })
    }

    private fun listenedMs(): Long = playedMs + if (playingSince != 0L) SystemClock.elapsedRealtime() - playingSince else 0L

    /** Sets one timer for the moment the song qualifies, instead of checking every second. */
    private fun arm() {
        threshold?.cancel(); threshold = null
        if (scrobbled) return
        val dur = durationSec(item)
        if (dur <= 0) {                                                   // length not known yet: look again shortly, a few times at most
            if (retries++ < 8) threshold = scope.launch { delay(4_000); arm() }
            return
        }
        if (dur < 30) return
        val need = minOf(dur * 1000L / 2, 240_000L) - listenedMs()
        threshold = scope.launch { delay(need.coerceAtLeast(0L)); maybeScrobble() }
    }

    private fun durationSec(mi: MediaItem?): Int {
        val fromApi = mi?.mediaMetadata?.extras?.getInt(Keys.DURATION_SEC, 0) ?: 0
        if (fromApi > 0) return fromApi
        val live = player.duration                       // fall back to what the decoder reports
        return if (live > 0) (live / 1000).toInt() else 0
    }

    private fun begin(mi: MediaItem?) {
        item = mi
        playedMs = 0
        playingSince = if (player.isPlaying) SystemClock.elapsedRealtime() else 0L
        scrobbled = false
        retries = 0
        startedAtSec = System.currentTimeMillis() / 1000
        threshold?.cancel(); threshold = null
        if (player.isPlaying) arm()
        val m = mi?.mediaMetadata ?: return
        scope.launch {
            lastFm.nowPlaying(m.artist?.toString().orEmpty(), m.title?.toString().orEmpty(), m.albumTitle?.toString(), durationSec(mi))
        }
        scope.launch {
            listenBrainz.playingNow(m.artist?.toString().orEmpty(), m.title?.toString().orEmpty(), m.albumTitle?.toString(), durationSec(mi))
        }
    }

    private fun maybeScrobble() {
        val mi = item ?: return
        val dur = durationSec(mi)
        if (scrobbled || dur < 30) return
        if (listenedMs() < minOf(dur * 1000L / 2, 240_000L) - 500L) return
        scrobbled = true
        val m = mi.mediaMetadata
        val started = startedAtSec
        scope.launch {
            lastFm.scrobble(m.artist?.toString().orEmpty(), m.title?.toString().orEmpty(), m.albumTitle?.toString(), started, dur)
        }
        scope.launch {
            listenBrainz.scrobble(m.artist?.toString().orEmpty(), m.title?.toString().orEmpty(), m.albumTitle?.toString(), started, dur)
        }
    }
}
