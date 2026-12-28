package com.bilipnp.app.feature.music

import com.bilipnp.app.core.util.Logger
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 音乐播放引擎（进程级单例，2026-12-18）。
 *
 * - ExoPlayer 只播 B 站 DASH 音频流（fMP4/m4s，ProgressiveMediaSource；MediaPlayer 播不了）。
 * - 队列/播放模式自管，逐首 setMediaSource。
 * - 平台 `MediaSession` + `Notification.MediaStyle`：封面、标题、进度（PlaybackState）、
 *   上一首/播放暂停/下一首；通知按钮 PendingIntent 走进程内动态注册的 BroadcastReceiver。
 * - 前台保活：借用宿主 manifest 已声明的 `kntr.common.player.mediasession.MediaPlaybackService`
 *   （foregroundServiceType=mediaPlayback，startForeground id=2333），随后用同 id 覆盖通知。
 * - 所有公开方法可从任意线程调用（内部 post 到主线程）。
 */
internal object MusicPlayback {

    private const val TAG = "BiliNP-Music"
    private const val CHANNEL_ID = "bilinp_music_playback"
    private const val NOTIF_ID = 2333
    private const val ACTION_PREV = "com.bilipnp.app.music.PREV"
    private const val ACTION_TOGGLE = "com.bilipnp.app.music.TOGGLE"
    private const val ACTION_NEXT = "com.bilipnp.app.music.NEXT"
    private const val ACTION_STOP = "com.bilipnp.app.music.STOP"
    private const val HOST_FGS = "kntr.common.player.mediasession.MediaPlaybackService"

    enum class State { IDLE, LOADING, PLAYING, PAUSED, ERROR }

    interface Listener {
        fun onStateChanged() {}
        fun onTrackChanged() {}
        fun onPositionChanged(positionMs: Long) {}
        fun onQueueChanged() {}
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "BiliNP-Music-IO").apply { isDaemon = true }
    }

    private var app: Context? = null
    private var exo: ExoPlayer? = null
    private var session: MediaSession? = null
    private var receiver: BroadcastReceiver? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var initialized = false
    private var serviceStarted = false

    private val queue = ArrayList<MusicTrack>()
    private var index = -1
    private var mode = PlayMode.LIST_LOOP
    private var state = State.IDLE
    private var currentUrl = ""
    private var retried = false
    private var loadSeq = 0
    private var cover: Bitmap? = null
    private var coverUrl = ""
    private val coverCache = HashMap<String, Bitmap>()
    private var currentDurationMs = 0L
    private var currentError = ""
    private var wasPlayingBeforeFocusLoss = false
    private var noteIcon: Bitmap? = null
    private var lastNotifyAt = 0L

    private data class Resolved(
        val track: MusicTrack,
        val url: String,
        val durationMs: Long,
        val backups: List<String> = emptyList(),
    )

    private var lastResolved: Resolved? = null
    private var candidates: List<String> = emptyList()
    private var candidateIdx = 0

    // ---------------------------------------------------------------- 生命周期

    fun init(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (initialized) return
        initialized = true
        app = appCtx
        main.post {
            runCatching { setupMain(appCtx) }.onFailure { Logger.d("music", "init failed ${it.javaClass.simpleName}") }
        }
    }

    private fun setupMain(ctx: Context) {
        exo = ExoPlayer.Builder(ctx).build().also { it.addListener(playerListener) }
        session = MediaSession(ctx, "BiliNP-Music").apply {
            setCallback(sessionCallback)
            isActive = true
        }
        registerReceiver(ctx)
        ensureChannel(ctx)
        runCatching {
            val saved = MusicStore.loadQueue(ctx)
            if (saved.isNotEmpty()) {
                // 2026-12-28：清掉旧版本歌词源回填错歌留下的 songTitle/songArtist（如 Susan说→飞机场的10:30）
                val cleaned = saved.map { it.withStaleLyricMetaCleared() }
                queue.clear(); queue.addAll(cleaned)
                if (cleaned != saved) saveQueueAsync()
                val st = MusicStore.loadState(ctx)
                index = (st?.index ?: 0).coerceIn(0, saved.size - 1)
                st?.mode?.let { name -> PlayMode.values().firstOrNull { it.name == name }?.let { mode = it } }
            }
        }
        Logger.d("music", "playback init queue=${queue.size} index=$index mode=${mode.name}")
        listeners.forEach { runCatching { it.onQueueChanged() } }
        listeners.forEach { runCatching { it.onTrackChanged() } }
        listeners.forEach { runCatching { it.onStateChanged() } }
    }

    private fun registerReceiver(ctx: Context) {
        if (receiver != null) return
        val rcv = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    ACTION_PREV -> prev()
                    ACTION_TOGGLE -> toggle()
                    ACTION_NEXT -> next()
                    ACTION_STOP -> stop()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_PREV); addAction(ACTION_TOGGLE)
            addAction(ACTION_NEXT); addAction(ACTION_STOP)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rcv, filter, Context.RECEIVER_NOT_EXPORTED)
            else ctx.registerReceiver(rcv, filter)
            receiver = rcv
        }.onFailure { Logger.d("music", "registerReceiver failed ${it.javaClass.simpleName}") }
    }

    fun addListener(l: Listener) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    // ---------------------------------------------------------------- 对外状态

    fun queueSnapshot(): List<MusicTrack> = ArrayList(queue)
    fun currentTrack(): MusicTrack? = queue.getOrNull(index)
    fun currentIndex(): Int = index
    fun mode(): PlayMode = mode
    fun state(): State = state
    fun currentError(): String = currentError
    fun positionMs(): Long = runCatching { exo?.currentPosition ?: 0L }.getOrDefault(0L)
    fun durationMs(): Long {
        val d = runCatching { exo?.duration ?: 0L }.getOrDefault(0L)
        return when {
            d > 0L && d != C.TIME_UNSET -> d
            currentDurationMs > 0L -> currentDurationMs
            else -> 0L
        }
    }

    // ---------------------------------------------------------------- 控制

    fun setQueue(tracks: List<MusicTrack>, startIndex: Int = 0, autoplay: Boolean = true) {
        main.post {
            queue.clear(); queue.addAll(tracks)
            index = if (tracks.isEmpty()) -1 else startIndex.coerceIn(0, tracks.size - 1)
            saveQueueAsync()
            listeners.forEach { runCatching { it.onQueueChanged() } }
            if (tracks.isEmpty()) { stopInternal(); return@post }
            if (autoplay) playAtInternal(index) else { state = State.PAUSED; publish() }
        }
    }

    /**
     * 回填歌名/歌手。
     * @param manual true = 用户手动改（打上 metaManual，自动匹配不再覆盖）；false = 歌词源匹配结果（手动过的跳过）。
     */
    fun updateTrackMeta(bvid: String, songTitle: String, songArtist: String, manual: Boolean = false) {
        main.post {
            val i = queue.indexOfFirst { it.bvid == bvid }
            if (i < 0) return@post
            val t = queue[i]
            if (!manual && t.metaManual) return@post
            if (t.songTitle == songTitle && t.songArtist == songArtist && t.metaManual == manual) return@post
            queue[i] = t.copy(songTitle = songTitle, songArtist = songArtist, metaManual = manual || t.metaManual)
            saveQueueAsync()
            if (i == index) {
                updateMetadata()
                listeners.forEach { runCatching { it.onTrackChanged() } }
            } else {
                listeners.forEach { runCatching { it.onQueueChanged() } }
            }
        }
    }

    /** 回填视频简介（编辑歌名弹窗里要用，抓到后存下来避免每次重拉）。 */
    fun updateTrackDesc(bvid: String, desc: String) {
        main.post {
            val i = queue.indexOfFirst { it.bvid == bvid }
            if (i < 0) return@post
            if (queue[i].desc == desc) return@post
            queue[i] = queue[i].copy(desc = desc)
            saveQueueAsync()
        }
    }

    /** 恢复自动识别（清掉手动改过的歌名/歌手）。 */
    fun resetTrackMeta(bvid: String) {
        main.post {
            val i = queue.indexOfFirst { it.bvid == bvid }
            if (i < 0) return@post
            queue[i] = queue[i].copy(songTitle = "", songArtist = "", metaManual = false)
            saveQueueAsync()
            if (i == index) {
                updateMetadata()
                listeners.forEach { runCatching { it.onTrackChanged() } }
            } else {
                listeners.forEach { runCatching { it.onQueueChanged() } }
            }
        }
    }

    /** 清空播放队列（停止播放 + 清空 + 存盘）。与 [stop]（只停播放、保留队列）不同。 */
    fun clearQueue() {
        main.post {
            stopInternal()
            queue.clear()
            index = -1
            saveQueueAsync()
            listeners.forEach { runCatching { it.onQueueChanged() } }
            publish()
        }
    }

    /** 批量入队（不打断当前播放）。 */
    fun addMany(tracks: List<MusicTrack>) {
        if (tracks.isEmpty()) return
        main.post {
            queue.addAll(tracks)
            saveQueueAsync()
            listeners.forEach { runCatching { it.onQueueChanged() } }
            if (index < 0) index = 0
            publish()
        }
    }

    fun addToQueue(track: MusicTrack) {
        main.post {
            queue.add(track)
            saveQueueAsync()
            listeners.forEach { runCatching { it.onQueueChanged() } }
            if (index < 0) index = 0
            publish()
        }
    }

    fun playAt(i: Int) {
        main.post { playAtInternal(i) }
    }

    fun toggle() {
        main.post {
            if (state == State.PLAYING) { wasPlayingBeforeFocusLoss = false; pauseInternal() }
            else playInternal()
        }
    }

    fun play() {
        main.post { playInternal() }
    }

    fun pause() {
        main.post { wasPlayingBeforeFocusLoss = false; pauseInternal() }
    }

    fun next() {
        main.post { nextInternal() }
    }

    fun prev() {
        main.post { prevInternal() }
    }

    fun seekTo(ms: Long) {
        main.post {
            val e = exo ?: return@post
            if (e.mediaItemCount == 0) return@post
            val d = durationMs()
            val pos = if (d > 0L) ms.coerceIn(0L, d) else ms.coerceAtLeast(0L)
            e.seekTo(pos)
            updateSessionState()
            listeners.forEach { runCatching { it.onPositionChanged(pos) } }
        }
    }

    fun cycleMode() {
        main.post {
            val vals = PlayMode.values()
            mode = vals[(mode.ordinal + 1) % vals.size]
            publish()
        }
    }

    fun removeAt(i: Int) {
        main.post { removeAtInternal(i) }
    }

    /** 按 bvid 移除队列项（异步网络返回后队列可能已变，避免依赖旧下标）。 */
    fun removeByBvid(bvid: String) {
        main.post {
            val i = queue.indexOfFirst { it.bvid == bvid }
            if (i >= 0) removeAtInternal(i)
        }
    }

    private fun removeAtInternal(i: Int) {
        if (i !in queue.indices) return
        val wasCurrent = i == index
        queue.removeAt(i)
        saveQueueAsync()
        listeners.forEach { runCatching { it.onQueueChanged() } }
        if (queue.isEmpty()) { index = -1; stopInternal(); return }
        if (wasCurrent) {
            index = i.coerceAtMost(queue.size - 1)
            playAtInternal(index)
        } else {
            if (i < index) index--
            publish()
        }
    }

    fun stop() {
        main.post { stopInternal() }
    }

    // ---------------------------------------------------------------- 内部播放

    private fun playAtInternal(i: Int) {
        if (i !in queue.indices) return
        val track = queue[i]
        index = i
        retried = false
        currentError = ""
        currentDurationMs = track.durationMs
        state = State.LOADING
        listeners.forEach { runCatching { it.onTrackChanged() } }
        publish()
        val seq = ++loadSeq
        worker.execute {
            val resolved = resolveTrack(track)
            main.post {
                if (seq != loadSeq) return@post
                if (resolved == null) {
                    state = State.ERROR
                    currentError = "获取音频地址失败"
                    publish()
                } else {
                    startStream(resolved)
                }
            }
        }
    }

    private fun resolveTrack(track: MusicTrack): Resolved? {
        var t = track
        val needView = t.cid <= 0L || (t.desc.isBlank() && t.songTitle.isBlank() && !t.metaManual)
        if (needView) {
            val v = BiliMusicApi.view(t.bvid)
            if (v != null) {
                t = t.copy(
                    cid = if (t.cid > 0L) t.cid else v.cid,
                    title = t.title.ifBlank { v.title },
                    artist = t.artist.ifBlank { v.artist },
                    cover = t.cover.ifBlank { v.cover },
                    durationMs = if (t.durationMs > 0L) t.durationMs else v.durationMs,
                    desc = t.desc.ifBlank { v.desc },
                )
            } else if (t.cid <= 0L) {
                return null
            }
        }
        val pu = BiliMusicApi.playUrl(t.bvid, t.cid) ?: run {
            Logger.d("music", "playurl failed bvid=${t.bvid} cid=${t.cid}")
            return null
        }
        val stream = pickStream(pu.streams) ?: run {
            Logger.d("music", "playurl no stream bvid=${t.bvid} n=${pu.streams.size}")
            return null
        }
        val q = stream.url.substringAfter('?', "").split('&').associate {
            it.substringBefore('=') to it.substringAfter('=', "")
        }
        val dl = q["deadline"]?.toLongOrNull() ?: 0L
        Logger.d("music", "resolved bvid=${t.bvid} cid=${t.cid} streams=${pu.streams.size} id=${stream.id} bw=${stream.bandwidth} scheme=${stream.url.substringBefore("://")} platform=${q["platform"]} os=${q["os"]} uipk=${q["uipk"]} mid=${q["mid"]} deadline=${dl} now=${System.currentTimeMillis() / 1000L}")
        return Resolved(t, stream.url, if (pu.durationMs > 0L) pu.durationMs else t.durationMs, stream.backups)
    }

    private fun pickStream(list: List<AudioStream>): AudioStream? {
        // 音质偏好（设置页）：0=自动最高，192/132/64 对应 DASH id
        val pref = runCatching {
            com.bilipnp.app.core.config.Prefs.int(
                com.bilipnp.app.core.config.Prefs.K_ROAM_MUSIC_QUALITY, 0,
            )
        }.getOrDefault(0)
        val want = when (pref) {
            192 -> 30280
            132 -> 30232
            64 -> 30216
            else -> 0
        }
        val byId = list.associateBy { it.id }
        if (want != 0) byId[want]?.let { return it }
        return byId[30280] ?: byId[30232] ?: byId[30216] ?: list.maxByOrNull { it.bandwidth }
    }

    private fun startStream(r: Resolved, idx: Int = 0) {
        val e = exo ?: return
        if (index in queue.indices) queue[index] = r.track
        lastResolved = r
        candidates = (listOf(r.url) + r.backups).filter { it.isNotBlank() }.distinct()
        candidateIdx = idx.coerceIn(0, (candidates.size - 1).coerceAtLeast(0))
        val url = candidates.getOrElse(candidateIdx) { r.url }
        currentDurationMs = if (r.durationMs > 0L) r.durationMs else r.track.durationMs
        currentUrl = url
        state = State.LOADING
        val headers = BiliMusicApi.mediaHeaders(r.track.bvid)
        val ds = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
        val media = ProgressiveMediaSource.Factory(ds).createMediaSource(MediaItem.fromUri(url))
        e.stop()
        e.volume = 0f
        e.setMediaSource(media)
        e.prepare()
        e.playWhenReady = true
        fadeIn(e)
        requestFocus()
        loadCover(r.track)
        session?.isActive = true
        updateMetadata()
        ensureHostForeground()
        saveQueueAsync()
        publish()
    }

    /** 切歌淡入（300ms，参考 Azusa 的 fade transition；避免硬切「啪」一下）。 */
    private fun fadeIn(e: ExoPlayer) {
        val startAt = SystemClock.elapsedRealtime()
        val tick = object : Runnable {
            override fun run() {
                val t = ((SystemClock.elapsedRealtime() - startAt).toFloat() / 300f).coerceIn(0f, 1f)
                runCatching { e.volume = t }
                if (t < 1f) main.postDelayed(this, 25L)
            }
        }
        main.postDelayed(tick, 25L)
    }

    private fun playInternal() {
        val e = exo ?: return
        if (queue.isEmpty()) return
        if (state == State.PLAYING) return
        if (state == State.PAUSED && e.mediaItemCount > 0 && currentUrl.isNotBlank()) {
            requestFocus()
            e.playWhenReady = true
            state = State.PLAYING
            ensureHostForeground()
            publish()
        } else {
            playAtInternal(if (index in queue.indices) index else 0)
        }
    }

    private fun pauseInternal() {
        exo?.playWhenReady = false
        if (state == State.PLAYING || state == State.LOADING) {
            state = State.PAUSED
            publish()
        }
    }

    private fun nextInternal() {
        if (queue.isEmpty()) return
        val n = if (mode == PlayMode.SHUFFLE) randomOther() else (index + 1) % queue.size
        playAtInternal(n)
    }

    private fun prevInternal() {
        if (queue.isEmpty()) return
        if (positionMs() > 3000L) { seekTo(0L); return }
        val n = if (mode == PlayMode.SHUFFLE) randomOther() else (index - 1 + queue.size) % queue.size
        playAtInternal(n)
    }

    private fun randomOther(): Int {
        if (queue.size <= 1) return 0
        var n = index
        var guard = 0
        while (n == index && guard++ < 32) n = (0 until queue.size).random()
        return if (n == index) (index + 1) % queue.size else n
    }

    private fun stopInternal() {
        loadSeq++
        runCatching { exo?.stop() }
        runCatching { exo?.clearMediaItems() }
        currentUrl = ""
        currentError = ""
        state = State.IDLE
        stopHostForeground()
        session?.isActive = false
        publish()
    }

    private fun onEnded() {
        when (mode) {
            PlayMode.SINGLE_LOOP -> {
                exo?.seekTo(0L)
                exo?.playWhenReady = true
            }
            PlayMode.SHUFFLE -> playAtInternal(randomOther())
            PlayMode.SEQUENCE -> {
                if (index < queue.size - 1) playAtInternal(index + 1)
                else { state = State.PAUSED; publish() }
            }
            PlayMode.LIST_LOOP -> playAtInternal((index + 1) % queue.size)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    if (state == State.LOADING) {
                        state = if (exo?.playWhenReady == true) State.PLAYING else State.PAUSED
                        publish()
                    }
                }
                Player.STATE_ENDED -> onEnded()
                else -> {}
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (state == State.ERROR) return
            val next = when {
                isPlaying -> State.PLAYING
                state == State.LOADING -> State.LOADING
                else -> State.PAUSED
            }
            if (next != state) {
                state = next
                publish()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val cause = error.cause
            val invalid = cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
            val httpCode = invalid?.responseCode
            val host = runCatching { java.net.URI(currentUrl).host }.getOrNull()
            val body = invalid?.responseBody?.let { runCatching { String(it, Charsets.UTF_8).take(120) }.getOrNull() }
            Logger.d("music", "player error code=${error.errorCodeName} http=$httpCode host=$host cause=${cause?.javaClass?.simpleName} body=${body?.replace('\n', ' ')}")
            // ① 同一档位的备用 CDN（backupUrl）逐个尝试
            if (candidateIdx + 1 < candidates.size) {
                val nextIdx = candidateIdx + 1
                val r = lastResolved
                if (r != null) {
                    Logger.d("music", "try backup host=${hostOf(candidates[nextIdx])} idx=$nextIdx/${candidates.size}")
                    startStream(r, nextIdx)
                    return
                }
            }
            // ② 重新解析一次（URL 过期/换 CDN）
            if (!retried && index in queue.indices) {
                retried = true
                val seq = ++loadSeq
                val track = queue[index]
                worker.execute {
                    val resolved = resolveTrack(track)
                    main.post {
                        if (seq != loadSeq) return@post
                        if (resolved != null) startStream(resolved)
                        else { state = State.ERROR; currentError = "播放失败"; publish() }
                    }
                }
            } else {
                state = State.ERROR
                currentError = "播放失败：${error.errorCodeName}"
                publish()
            }
        }
    }

    private fun hostOf(url: String): String? = runCatching { java.net.URI(url).host }.getOrNull()

    // ---------------------------------------------------------------- 发布：状态 / 会话 / 通知

    private fun publish() {
        listeners.forEach { runCatching { it.onStateChanged() } }
        updateSessionState()
        updateNotification()
        saveStateAsync()
        main.removeCallbacks(ticker)
        if (state == State.PLAYING) {
            main.postDelayed(ticker, 500L)
        } else {
            listeners.forEach { runCatching { it.onPositionChanged(positionMs()) } }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (state != State.PLAYING) return
            val pos = positionMs()
            listeners.forEach { runCatching { it.onPositionChanged(pos) } }
            updateSessionState()
            val now = SystemClock.elapsedRealtime()
            if (now - lastNotifyAt > 1000L) {
                lastNotifyAt = now
                updateNotification()
            }
            main.postDelayed(this, 500L)
        }
    }

    private fun saveStateAsync() {
        val ctx = app ?: return
        val snap = MusicStore.SavedState(index, mode.name)
        worker.execute { MusicStore.saveState(ctx, snap) }
    }

    private fun saveQueueAsync() {
        val ctx = app ?: return
        val snap = ArrayList(queue)
        worker.execute { MusicStore.saveQueue(ctx, snap) }
    }

    private fun updateMetadata() {
        val s = session ?: return
        val t = queue.getOrNull(index) ?: return
        // 2026-12-28：通知/锁屏与播放页保持一致（歌名/歌手用 shownTitle/shownArtist）
        val b = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, t.shownTitle)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, t.shownArtist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, "哔哩NP 音乐播放器")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs())
        cover?.let { b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
        runCatching { s.setMetadata(b.build()) }
    }

    private fun updateSessionState() {
        val s = session ?: return
        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_STOP
        val st = when (state) {
            State.PLAYING -> PlaybackState.STATE_PLAYING
            State.PAUSED -> PlaybackState.STATE_PAUSED
            State.LOADING -> PlaybackState.STATE_BUFFERING
            State.ERROR -> PlaybackState.STATE_ERROR
            else -> PlaybackState.STATE_STOPPED
        }
        val b = PlaybackState.Builder().setActions(actions)
            .setState(st, positionMs(), if (state == State.PLAYING) 1f else 0f)
        val d = durationMs()
        if (d > 0L) b.setBufferedPosition(d)
        runCatching { s.setPlaybackState(b.build()) }
    }

    private val sessionCallback = object : MediaSession.Callback() {
        override fun onPlay() = play()
        override fun onPause() = pause()
        override fun onSkipToNext() = next()
        override fun onSkipToPrevious() = prev()
        override fun onSeekTo(pos: Long) = seekTo(pos)
        override fun onStop() = stop()
    }

    private fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            val ch = NotificationChannel(CHANNEL_ID, "音乐播放器", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            nm.createNotificationChannel(ch)
        }
    }

    private fun updateNotification() {
        val ctx = app ?: return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val t = queue.getOrNull(index)
        if (t == null || state == State.IDLE) {
            runCatching { nm.cancel(NOTIF_ID) }
            return
        }
        val s = session ?: return
        runCatching {
            val playing = state == State.PLAYING
            val builder = Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(Icon.createWithBitmap(noteIcon(ctx)))
                .setContentTitle(t.displayTitle)
                .setContentText(t.artist.ifBlank { "哔哩NP 音乐播放器" })
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(playing)
                .setContentIntent(contentIntent(ctx))
            cover?.let { builder.setLargeIcon(it) }
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(ctx, android.R.drawable.ic_media_previous),
                    "上一首", actionPI(ctx, ACTION_PREV),
                ).build(),
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(
                        ctx,
                        if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                    ),
                    if (playing) "暂停" else "播放", actionPI(ctx, ACTION_TOGGLE),
                ).build(),
            )
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(ctx, android.R.drawable.ic_media_next),
                    "下一首", actionPI(ctx, ACTION_NEXT),
                ).build(),
            )
            builder.setStyle(
                Notification.MediaStyle().setMediaSession(s.sessionToken).setShowActionsInCompactView(0, 1, 2),
            )
            nm.notify(NOTIF_ID, builder.build())
        }.onFailure { Logger.d("music", "notify failed ${it.javaClass.simpleName}") }
    }

    private fun contentIntent(ctx: Context): PendingIntent? {
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            ctx, 0, launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun actionPI(ctx: Context, action: String): PendingIntent {
        val i = Intent(action).setPackage(ctx.packageName)
        return PendingIntent.getBroadcast(
            ctx, action.hashCode(), i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun noteIcon(ctx: Context): Bitmap {
        noteIcon?.let { return it }
        val size = (ctx.resources.displayMetrics.density * 24f).toInt().coerceAtLeast(24)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        c.scale(size / 48f, size / 48f)
        p.style = Paint.Style.FILL
        c.drawOval(6f, 30f, 20f, 42f, p)
        c.drawOval(26f, 26f, 40f, 38f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 3f
        p.strokeCap = Paint.Cap.ROUND
        c.drawLine(19f, 36f, 19f, 10f, p)
        c.drawLine(39f, 32f, 39f, 6f, p)
        c.drawLine(19f, 10f, 39f, 6f, p)
        noteIcon = bmp
        return bmp
    }

    private fun loadCover(track: MusicTrack) {
        if (track.cover == coverUrl && cover != null) return
        coverUrl = track.cover
        cover = coverCache[track.cover]
        if (cover != null) { updateMetadata(); return }
        if (track.cover.isBlank()) return
        worker.execute {
            val bytes = BiliMusicApi.fetchBytes(track.cover) ?: return@execute
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@execute
            main.post {
                coverCache[track.cover] = bmp
                if (coverUrl == track.cover) {
                    cover = bmp
                    updateMetadata()
                    updateNotification()
                }
            }
        }
    }

    // ---------------------------------------------------------------- 前台服务借用（宿主 MediaPlaybackService）

    private fun ensureHostForeground() {
        val ctx = app ?: return
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val running = runCatching {
            am?.getRunningServices(64)?.any { it.service?.className == HOST_FGS } == true
        }.getOrDefault(false)
        if (running) { serviceStarted = true; return }
        val ok = runCatching {
            ctx.startForegroundService(Intent().setClassName(ctx.packageName, HOST_FGS))
            true
        }.getOrDefault(false)
        if (ok) {
            serviceStarted = true
            main.postDelayed({ updateNotification() }, 600L)
            Logger.d("music", "host foreground service requested")
        } else {
            Logger.d("music", "host foreground service unavailable")
        }
    }

    private fun stopHostForeground() {
        val ctx = app ?: return
        if (!serviceStarted) return
        serviceStarted = false
        runCatching { ctx.stopService(Intent().setClassName(ctx.packageName, HOST_FGS)) }
    }

    // ---------------------------------------------------------------- 音频焦点

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        main.post {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    wasPlayingBeforeFocusLoss = false
                    pauseInternal()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    wasPlayingBeforeFocusLoss = state == State.PLAYING
                    if (wasPlayingBeforeFocusLoss) pauseInternal()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> exo?.volume = 0.3f
                AudioManager.AUDIOFOCUS_GAIN -> {
                    exo?.volume = 1f
                    if (wasPlayingBeforeFocusLoss) {
                        wasPlayingBeforeFocusLoss = false
                        playInternal()
                    }
                }
            }
        }
    }

    private fun requestFocus() {
        val ctx = app ?: return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(focusListener, main)
            .build()
        audioFocusRequest = req
        runCatching { am.requestAudioFocus(req) }
    }
}
