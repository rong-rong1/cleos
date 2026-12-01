package com.cleo.cleos.ai

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationManagerCompat
import com.cleo.cleos.NowPlayingListener
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What is playing on the phone, as its player tells the system (the same thing the lock screen
 * shows). [positionMs] was where it was at [at], an elapsedRealtime; [position] works out now.
 * [art] is for the screen only. [words] are the player's own lyrics when it hands them over
 * (PlayerLyrics), empty when it says the song has none; null when it says nothing, and LRCLIB is asked.
 */
data class NowPlaying(
    val player: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val positionMs: Long,
    val at: Long,
    val playing: Boolean,
    val speed: Float = 1f,
    val art: Bitmap? = null,
    val words: List<LyricLine>? = null,
) {
    fun position(now: Long): Long {
        val p = if (playing) positionMs + ((now - at) * speed).toLong() else positionMs
        return if (durationMs > 0) p.coerceIn(0, durationMs) else p.coerceAtLeast(0)
    }

    /** Which song: the same title and artist in another length is another recording. */
    val song: String get() = "$title|$artist|${durationMs / 1000}"
}

enum class MusicAction { Pause, Play, Next, Previous }

/**
 * The phone's music, whichever app plays it. "一起听" was asked for without the fuss other
 * companions' versions come with: they log into one music service (a cookie pasted in, a phone
 * number and password, a developer key). Every player already tells the system what it plays,
 * for the lock screen and the car; reading that needs one switch (notification access) and
 * works for all of them.
 */
interface MusicSource {
    fun allowed(): Boolean

    /** What is playing; else what was playing most recently, paused. Null with nothing, or no access. */
    fun now(): NowPlaying?

    /** Throws [ToolFailure] when there is nothing to control. */
    fun control(action: MusicAction)

    /** 不走会话，直接发系统媒体按键（跟耳机线控一样）。会话切不动时兜底用；默认不支持。 */
    fun key(action: MusicAction): Boolean = false
}

/**
 * The players whose music counts: a known list, not whatever plays. Any app that plays anything
 * can tell the system what it plays, and 抖音 does (on the phone, active beside QQ 音乐): its
 * "song" would be a video's caption and whoever posted it, going to the TA and onto the chat's
 * bar. Only music is listened to together, and only music is paused or skipped. A player missing
 * from here is added when someone finds theirs isn't picked up.
 */
object MusicApps {
    private val known = setOf(
        // 国内
        "com.tencent.qqmusic", "com.tencent.qqmusicpad", "com.tencent.qqmusiclite",
        "com.netease.cloudmusic", "com.hihonor.cloudmusic",
        "com.kugou.android", "com.kugou.android.lite",
        "cn.kuwo.player", "cn.wenyu.bodian",
        "com.luna.music", "cmccwm.mobilemusic",
        // 手机自带的
        "com.heytap.music", "com.oppo.music", "com.oneplus.music", "com.miui.player", "com.huawei.music",
        "com.hihonor.music", "com.android.bbkmusic", "com.sec.android.app.music",
        // 本地播放器
        "com.salt.music", "cn.toside.music.mobile", "com.ikunshare.music.mobile", "com.maxmpz.audioplayer",
        "in.krosbits.musicolet", "code.name.monkey.retromusic",
        // 国外
        "com.spotify.music", "com.apple.android.music", "com.google.android.apps.youtube.music", "com.amazon.mp3",
        "com.soundcloud.android", "deezer.android.app", "com.aspiro.tidal", "com.metrolist.music",
    )

    /**
     * 放视频、短视频的 App：它们也向系统报告「在放什么」，但那是视频标题和 UP 主，
     * 不是歌。绝不当作音乐。
     */
    private val video = setOf(
        "com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite", "com.ss.android.ugc.live",
        "tv.danmaku.bili", "com.bilibili.app.in", "com.bilibili.app.bilibili",
        "com.smile.gifmaker", "com.kuaishou.nebula", "com.sina.weibo",
        "com.google.android.youtube", "com.tencent.weishi", "com.xingin.xhs",
        "com.tencent.qqlive", "com.qiyi.video", "com.youku.phone",
    )

    /** 包名里带这些字样的也当音乐（白名单没列到的新播放器、改名的概念版等）。 */
    private val hints = listOf(
        "music", "kugou", "qqmusic", "cloudmusic", "kuwo", "netease",
        "spotify", "ting", "yinyue", "audioplayer", "musicolet",
    )

    fun counts(player: String): Boolean {
        if (player in video) return false
        if (player in known) return true
        val p = player.lowercase()
        return hints.any { p.contains(it) }
    }
}

/** What the TA reads about the music, and what music_control says back. */
object MusicText {
    fun clock(ms: Long): String {
        val s = ms / 1000
        return "${s / 60}:%02d".format(s % 60)
    }

    fun song(np: NowPlaying): String = "《${np.title}》" + (if (np.artist.isNotBlank()) "—${np.artist}" else "")

    /**
     * Beside the person's message while a song plays (Prompt.messages): which, how far in, and
     * the line being sung when the words are known. Only while it plays; a song paused an hour
     * ago isn't being listened to.
     */
    fun listening(np: NowPlaying, words: List<LyricLine>?, positionMs: Long): String = buildString {
        append("（你们正在一起听").append(song(np)).append("，放到 ").append(clock(positionMs))
        if (np.durationMs > 0) append(" / ").append(clock(np.durationMs))
        if (!words.isNullOrEmpty()) {
            val i = Lrc.at(words, positionMs)
            when {
                i < 0 -> append("，还在前奏")
                words[i].text.isBlank() -> append("，这会儿没在唱")
                else -> append("，这会儿唱到：「").append(words[i].text).append("」")
            }
        }
        append("）")
    }

    /** What the model asked for, in English or not. */
    fun action(text: String?): MusicAction? = when (text?.trim()?.lowercase()) {
        "pause", "stop", "暂停", "停" -> MusicAction.Pause
        "play", "resume", "继续", "接着放", "播放" -> MusicAction.Play
        "next", "skip", "下一首" -> MusicAction.Next
        "previous", "prev", "back", "上一首" -> MusicAction.Previous
        else -> null
    }

    /** 读不到歌（鸿蒙原生播放器）时的盲控：只知道命令发出去了，没法确认生效。 */
    fun blind(action: MusicAction): String = when (action) {
        MusicAction.Pause -> "媒体按键（暂停）发出去了。这台手机的播放器没把歌交给安卓，看不到歌名，也没法确认真的停了。"
        MusicAction.Play -> "媒体按键（播放）发出去了。这台手机的播放器没把歌交给安卓，看不到歌名，也没法确认真的响了。"
        MusicAction.Next -> "媒体按键（下一首）发出去了。这台手机的播放器没把歌交给安卓，看不到歌名，也没法确认真的换了。"
        MusicAction.Previous -> "媒体按键（上一首）发出去了。这台手机的播放器没把歌交给安卓，看不到歌名，也没法确认真的换了。"
    }

    fun blindNote(action: MusicAction): String = when (action) {
        MusicAction.Pause -> "按了暂停键"
        MusicAction.Play -> "按了播放键"
        MusicAction.Next -> "按了下一首键"
        MusicAction.Previous -> "按了上一首键"
    }

    /** What the model is told once it is done, [after] being what plays then. */
    fun done(action: MusicAction, before: NowPlaying, after: NowPlaying?): String = when (action) {
        MusicAction.Pause -> "暂停了${song(before)}。"
        MusicAction.Play -> "接着放了${song(after ?: before)}。"
        MusicAction.Next, MusicAction.Previous -> {
            val which = if (action == MusicAction.Next) "下一首" else "上一首"
            if (after == null || after.song == before.song) "让播放器切了$which，还没看到换成了哪首。"
            else "切到${which}了，现在放的是${song(after)}。"
        }
    }

    /** The chat's line. */
    fun note(action: MusicAction, before: NowPlaying, after: NowPlaying?): String = when (action) {
        MusicAction.Pause -> "暂停了音乐"
        MusicAction.Play -> "接着放了${song(after ?: before)}"
        MusicAction.Next, MusicAction.Previous -> {
            val which = if (action == MusicAction.Next) "下一首" else "上一首"
            if (after == null || after.song == before.song) "切了$which" else "切到$which：${song(after)}"
        }
    }
}

/**
 * [MusicSource] from the phone's media sessions. Reading them takes an enabled notification
 * listener ([NowPlayingListener]), which is all it is for: no notification is ever looked at.
 */
class PhoneMusic(private val context: Context) : MusicSource {
    private val listener = ComponentName(context, NowPlayingListener::class.java)

    /** A build being tried out also takes the stand-in player it is tried with. */
    private val trying = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    private fun counts(player: String) = MusicApps.counts(player) || (trying && player == TEST_PLAYER)
    private val manager get() = context.getSystemService(MediaSessionManager::class.java)

    override fun allowed(): Boolean = allowed(context)

    private fun controllers(): List<MediaController> {
        if (!allowed()) return emptyList()
        return runCatching { manager.getActiveSessions(listener) }.getOrDefault(emptyList())
            .filter { counts(it.packageName) }
    }

    private fun seen(): List<Seen> = controllers().mapNotNull { runCatching { Seen(it) }.getOrNull() }

    override fun now(): NowPlaying? = pick(seen())?.let(::describe)

    override fun control(action: MusicAction) {
        val c = pick(seen())?.controller ?: throw ToolFailure("对方手机上现在没有在放的音乐。", "没在放歌")
        val t = c.transportControls
        when (action) {
            MusicAction.Pause -> t.pause()
            MusicAction.Play -> t.play()
            MusicAction.Next -> t.skipToNext()
            MusicAction.Previous -> t.skipToPrevious()
        }
    }

    /**
     * 不走会话，直接发系统媒体按键（跟耳机线控同一套）。会话能读到、但切不动的播放器
     * （有的精简版、鸿蒙兼容层里的）用这个兜底。
     */
    override fun key(action: MusicAction): Boolean {
        val am = context.getSystemService(AudioManager::class.java) ?: return false
        val code = when (action) {
            MusicAction.Pause, MusicAction.Play -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            MusicAction.Next -> KeyEvent.KEYCODE_MEDIA_NEXT
            MusicAction.Previous -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        var sent = false
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            sent = true
        }
        // 老式播放器只听广播（ACTION_MEDIA_BUTTON），一并发一次；鸿蒙原生播放器两者都可能不接。
        val broadcast = runCatching {
            context.sendBroadcast(Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, code)))
            context.sendBroadcast(Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_UP, code)))
            true
        }.getOrDefault(false)
        return sent || broadcast
    }

    /**
     * The player's own screen, the way tapping its notification opens it. The intent is the
     * player's; since Android 14 an app sending another's has to lend it its own leave to open
     * a screen (Cleos is in front then), or nothing opens.
     */
    fun open(): Boolean {
        val intent = pick(seen())?.controller?.sessionActivity ?: return false
        val options = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE
            } else {
                @Suppress("DEPRECATION")
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
            }
            ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(mode).toBundle()
        } else {
            null
        }
        return runCatching { intent.send(context, 0, null, null, null, null, options) }.isSuccess
    }

    /**
     * What is playing, for as long as it is collected: follows players starting and stopping, and
     * each one's songs and pauses. What each last said is kept from its callbacks, so a player that
     * reports its position every second doesn't send its cover over again each time.
     */
    fun watch(): Flow<NowPlaying?> = callbackFlow {
        val handler = Handler(Looper.getMainLooper())
        var watched = emptyList<Seen>()
        fun update() {
            trySend(pick(watched)?.let(::describe))
        }
        fun follow(list: List<MediaController>) {
            watched.forEach { runCatching { it.controller.unregisterCallback(it.callback) } }
            // One player that can't be followed is left out, not the rest with it (see describe).
            watched = list.filter { counts(it.packageName) }.mapNotNull { c ->
                runCatching {
                    Seen(c).also { seen ->
                        seen.callback = object : MediaController.Callback() {
                            override fun onMetadataChanged(metadata: MediaMetadata?) {
                                seen.metadata = metadata
                                update()
                            }

                            override fun onPlaybackStateChanged(state: PlaybackState?) {
                                seen.state = state
                                update()
                            }

                            override fun onSessionDestroyed() {
                                seen.metadata = null
                                seen.state = null
                                update()
                            }
                        }
                        c.registerCallback(seen.callback, handler)
                    }
                }.onFailure { Log.w(TAG, "can't follow ${c.packageName}", it) }.getOrNull()
            }
            update()
        }
        val sessions = MediaSessionManager.OnActiveSessionsChangedListener { follow(it.orEmpty()) }
        val m = manager
        try {
            m.addOnActiveSessionsChangedListener(sessions, listener, handler)
            follow(m.getActiveSessions(listener))
        } catch (e: Exception) {
            // Notification access not given (or taken back), or the phone's media service failing to
            // say: nothing to show, rather than a crash.
            if (e !is SecurityException) Log.w(TAG, "can't watch the players", e)
            trySend(null)
        }
        awaitClose {
            runCatching { m.removeOnActiveSessionsChangedListener(sessions) }
            watched.forEach { runCatching { it.controller.unregisterCallback(it.callback) } }
        }
    }.distinctUntilChanged()

    /** A player and what it last said. */
    private class Seen(val controller: MediaController) {
        var metadata: MediaMetadata? = controller.metadata
        var state: PlaybackState? = controller.playbackState
        lateinit var callback: MediaController.Callback
    }

    /** The one playing; else the most recent with a song (sessions come most recent first). */
    private fun pick(list: List<Seen>): Seen? =
        list.firstOrNull { it.state?.state == PlaybackState.STATE_PLAYING && it.metadata != null } ?: list.firstOrNull { it.metadata != null }

    /** The last song whose metadata went to the log: once a song, not at every pause. */
    @Volatile
    private var logged: String? = null

    /** What went wrong reading a player last, logged once rather than at every one of its callbacks. */
    @Volatile
    private var failed: String? = null

    /**
     * What [seen] says is playing; null when it says nothing, or what it says can't be read. Another
     * app's data, read on the main thread from its callbacks: anything in it that throws would take
     * Cleos down with it, at every start while that player is up (a report: with QQ 音乐 in the
     * background, Cleos closed itself as it opened). Not knowing the song is the most that can come of it.
     */
    private fun describe(seen: Seen): NowPlaying? = try {
        read(seen)
    } catch (e: Exception) {
        val what = "${seen.controller.packageName}: ${e.javaClass.name}: ${e.message}"
        if (what != failed) {
            failed = what
            Log.w(TAG, "can't read what $what", e)
        }
        null
    }

    private fun read(seen: Seen): NowPlaying? {
        val m = seen.metadata ?: return null
        // The player's own account first: with car or Bluetooth lyrics on, QQ 音乐 puts the line being
        // sung in the title and "歌名-歌手" in the artist (the phone showed "I don't wanna slow dance"
        // by "SLOW DANCING IN THE DARK (Explicit)-Joji"), and the song's name is only right in here.
        val own = PlayerLyrics.parse(m.getString(PlayerLyrics.KEY))
        val title = (own?.song ?: m.getString(MediaMetadata.METADATA_KEY_TITLE) ?: m.description.title?.toString()).orEmpty().trim()
        if (title.isEmpty()) return null
        val artist = (own?.artist ?: m.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: m.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: m.description.subtitle?.toString()).orEmpty().trim()
        val state = seen.state
        // What each player tells, for when a song's words or length come out wrong on some phone:
        // the names of what it sets, never what it sets them to; and whether it gave its own lyrics.
        val song = "${seen.controller.packageName}|$title|$artist"
        if (song != logged) {
            logged = song
            val words = when {
                own == null -> "none of its own"
                own.words != null -> "${own.words.size} lines of its own"
                own.noWords -> "says there are none"
                else -> "lyricInfo without lines"
            }
            Log.i(TAG, "${seen.controller.packageName}: ${m.keySet().sorted().joinToString(",") { it.substringAfterLast('.') }}; " +
                "length ${m.getLong(MediaMetadata.METADATA_KEY_DURATION) / 1000} s; words: $words")
        }
        return NowPlaying(
            player = seen.controller.packageName,
            title = title,
            artist = artist,
            album = (own?.album ?: m.getString(MediaMetadata.METADATA_KEY_ALBUM)).orEmpty().trim(),
            durationMs = m.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0),
            positionMs = state?.position?.coerceAtLeast(0) ?: 0,
            at = state?.lastPositionUpdateTime?.takeIf { it > 0 } ?: SystemClock.elapsedRealtime(),
            playing = state?.state == PlaybackState.STATE_PLAYING,
            speed = state?.playbackSpeed?.takeIf { it > 0f } ?: 1f,
            art = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: m.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON),
            words = own?.words ?: if (own?.noWords == true) emptyList() else null,
        )
    }

    companion object {
        private const val TAG = "PhoneMusic"
        private const val TEST_PLAYER = "com.cleo.testplayer"

        fun allowed(context: Context): Boolean = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)

        /**
         * 设置页「一起听歌」下面的诊断：把「通知使用权开没开 / 系统给了几个会话 / 每个是谁、
         * 认不认 / 在放什么」一次说清，方便定位手机上的问题。
         */
        fun diagnose(context: Context): String {
            if (!allowed(context)) return "通知使用权：未开（要在这里把 Cleos 的开关打开）"
            val manager = context.getSystemService(MediaSessionManager::class.java)
                ?: return "这台手机没有媒体会话服务"
            val listener = ComponentName(context, NowPlayingListener::class.java)
            val sessions = runCatching { manager.getActiveSessions(listener) }
                .getOrElse { return "读媒体会话失败：${it.javaClass.simpleName}${it.message?.let { m -> "：$m" }.orEmpty()}" }
            if (sessions.isEmpty()) {
                return "通知使用权：已开\n系统里的媒体会话：0 个\n（放歌时还是 0 个：播放器是鸿蒙原生的，安卓看不到它的会话；歌名读不到，切歌只能盲发媒体按键）"
            }
            return buildString {
                append("通知使用权：已开\n系统里的媒体会话：").append(sessions.size).append(" 个\n")
                sessions.forEach { c ->
                    val mark = if (MusicApps.counts(c.packageName)) "✓" else "✗"
                    val title = c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
                    val state = c.playbackState?.state
                    append("· ").append(mark).append(' ').append(c.packageName)
                    if (title.isNotBlank()) append("《").append(title).append('》')
                    if (state != null) append(" 状态").append(state)
                    append('\n')
                }
            }.trimEnd()
        }

        /**
         * Straight to Cleos's own switch where the phone has that page (Android 11 on), else the
         * list of apps with notification access.
         */
        fun accessIntent(context: Context): Intent =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(context, NowPlayingListener::class.java).flattenToString())
            } else {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            }
    }
}

/** The line a reply gets about the music (Prompt.messages), when a song is playing. */
class Listening(private val music: MusicSource, private val lyrics: Lyrics) {
    suspend fun line(): String? {
        if (!music.allowed()) return null
        val np = music.now()?.takeIf { it.playing } ?: return null
        // Usually known already (the chat's bar asked when the song began). Not worth holding a reply up
        // long for; a lookup not done by then goes on, for the next message.
        val words = np.words ?: withTimeoutOrNull(WORDS_WAIT_MS) { lyrics.of(np.title, np.artist, np.durationMs) }
        return MusicText.listening(np, words, np.position(SystemClock.elapsedRealtime()))
    }

    private companion object {
        const val WORDS_WAIT_MS = 4_000L
    }
}
