package com.bilipnp.app.feature.music

/**
 * 音乐播放器数据模型（2026-12-18，2026-12-19 增补）。
 *
 * 一首曲目 = B 站一个视频（取它的 DASH 音频流来播）。所有字段都可序列化到
 * `filesDir/bilipnp/music/` 下的 JSON；队列/歌词缓存不放 Prefs（单值上限 256KB）。
 */
internal data class MusicTrack(
    val bvid: String,
    val cid: Long = 0L,
    val title: String = "",
    val artist: String = "",
    val cover: String = "",
    val durationMs: Long = 0L,
    val aid: Long = 0L,
    /** 视频简介（用于识别歌名/歌手，见 [MetaInfer]）。 */
    val desc: String = "",
    /** 歌词源匹配到的曲名（有值就优先展示）。 */
    val songTitle: String = "",
    /** 歌词源匹配到的歌手。 */
    val songArtist: String = "",
    /** 用户手动改过歌名/歌手：自动匹配不再覆盖。 */
    val metaManual: Boolean = false,
) {
    /** 搜索/列表用的清洗标题（去掉「官方MV/4K/完整版」等噪声）。 */
    val displayTitle: String get() = TitleClean.clean(title).ifBlank { title }

    /** 标题 + 简介的推断结果（纯本地计算，不依赖网络）。 */
    val inferred: MetaInfer.Result get() = MetaInfer.infer(title, desc, artist)

    /**
     * 播放页展示的歌名（2026-12-28 调整优先级）：
     * 手动 > 标题/简介的**明确**推断 > 歌词源匹配到的曲名 > 推断兜底 > 清洗标题。
     * 歌词源经常匹配到别的歌（如《Susan说》→《飞机场的10:30》），不能再让它盖过标题本身。
     */
    val shownTitle: String
        get() {
            if (metaManual && songTitle.isNotBlank()) return songTitle
            val inf = inferred
            if (inf.confident && inf.title.isNotBlank()) return inf.title
            return songTitle.ifBlank { inf.title }.ifBlank { title }
        }

    /** 播放页展示的歌手：手动 > 明确推断 > 歌词源匹配结果 > 推断兜底 > UP 主。 */
    val shownArtist: String
        get() {
            if (metaManual && songArtist.isNotBlank()) return songArtist
            val inf = inferred
            if (inf.confident && inf.artist.isNotBlank()) return inf.artist
            return songArtist.ifBlank { inf.artist }.ifBlank { artist }
        }

    /**
     * 搜歌词用的查询歌名/歌手：手动值优先，否则用标题推断，不用歌词源回填的名字
     * （否则歌词源一旦匹配错，下一次搜索会拿错名字当关键词，越错越远）。
     */
    val queryTitle: String
        get() = if (metaManual && songTitle.isNotBlank()) songTitle
        else inferred.title.ifBlank { displayTitle }.ifBlank { title }

    val queryArtist: String
        get() = if (metaManual && songArtist.isNotBlank()) songArtist
        else inferred.artist.ifBlank { artist }
}

/**
 * 清掉「歌词源回填」留下的错歌名/歌手（2026-12-28）。
 *
 * 旧版本里歌词源匹配错歌时会把错曲名写进队列（如《Susan说》被回填成《飞机场的10:30》）。
 * 现在展示已改为「明确推断优先」，但队列里仍存着旧错值——加载队列时顺手清掉：
 * 仅当没手动改过、标题/简介推断有明确结论、且回填值与推断冲突时才清。
 */
internal fun MusicTrack.withStaleLyricMetaCleared(): MusicTrack {
    if (metaManual) return this
    val inf = inferred
    if (!inf.confident) return this
    val badTitle = songTitle.isNotBlank() && !songTitle.equals(inf.title, ignoreCase = true)
    val badArtist = songArtist.isNotBlank() && inf.artist.isNotBlank() &&
        !songArtist.equals(inf.artist, ignoreCase = true)
    return if (badTitle || badArtist) copy(songTitle = "", songArtist = "") else this
}

/** 登录信息 + WBI 签名用的两个 key。 */
internal data class NavInfo(
    val isLogin: Boolean,
    val mid: Long,
    val uname: String,
    val imgKey: String,
    val subKey: String,
)

/** 我的收藏夹（B 站账号的视频收藏夹）。 */
internal data class FavFolder(val id: Long, val title: String, val count: Int)

/** DASH 音频流。id：30280=192K、30232=132K、30216=64K。 */
internal data class AudioStream(
    val url: String,
    val bandwidth: Long,
    val id: Int,
    val backups: List<String> = emptyList(),
)

internal data class PlayUrlResult(val streams: List<AudioStream>, val durationMs: Long = 0L)

internal enum class PlayMode(val label: String) {
    SEQUENCE("顺序"),
    LIST_LOOP("列表循环"),
    SINGLE_LOOP("单曲循环"),
    SHUFFLE("随机"),
}

/** 逐字歌词的一个词（时间为毫秒，绝对歌曲时间）。 */
internal data class LyricWord(val startMs: Long, val endMs: Long, val text: String)

/** 一行歌词；[words] 非空表示逐字歌词。 */
internal data class LyricLine(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val words: List<LyricWord> = emptyList(),
)

internal data class LyricDoc(
    val source: String,
    val lines: List<LyricLine>,
    val offsetMs: Long = 0L,
    /** 歌词源给出的曲名/歌手（用于校正 B 站视频标题）。 */
    val songTitle: String = "",
    val songArtist: String = "",
    /** 这份歌词的稳定标识（`source|id`），用于按歌词文件分别保存偏移。 */
    val key: String = "",
    /** 译文行（时间轴与 [lines] 对应；来自网易云 tlyric / QQ trans / TTML x-translation）。 */
    val translations: List<LyricLine> = emptyList(),
    /** 罗马音/音译行（网易云 romalrc / QQ roma / TTML x-roman）。 */
    val roman: List<LyricLine> = emptyList(),
)

/** 歌词显示模式（2026-12-19）：原文 / 译文 / 双语。 */
internal enum class LyricMode(val label: String) {
    ORIGINAL("原文"),
    TRANSLATION("译文"),
    BILINGUAL("双语"),
}

/** 一个可选的歌词候选（播放页「歌词来源」里给用户挑）。 */
internal data class LyricCandidate(
    val source: String,
    val id: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val score: Int = 0,
    /** 副标题/备注（如字幕语言）。 */
    val note: String = "",
) {
    val key: String get() = "$source|$id"
    /** 是否来自当前视频本身（B 站字幕）——时长天然一致。 */
    val isSubtitle: Boolean get() = source.contains("字幕")
}

/**
 * URL 的 host 是否属于 B 站自有域名（含 CDN）。
 * 只看 host，避免拿整串 URL 做 contains：`https://evil.example/?bilibili.com` 会误带账号 Cookie。
 */
internal fun isBiliOwnedHost(url: String): Boolean {
    val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: return false
    return host == "bilibili.com" || host.endsWith(".bilibili.com") ||
        host == "hdslb.com" || host.endsWith(".hdslb.com") ||
        host == "bilivideo.com" || host.endsWith(".bilivideo.com")
}

/** 逐字歌词的填充进度：0=未唱，1=唱完；字内按起止时间线性推进。 */
internal fun karaokeFill(posMs: Long, startMs: Long, endMs: Long): Float {
    if (endMs <= startMs) return if (posMs >= startMs) 1f else 0f
    return ((posMs - startMs).toDouble() / (endMs - startMs).toDouble()).toFloat().coerceIn(0f, 1f)
}

/** 歌单页可见收藏夹：过滤隐藏 id，并把默认收藏夹置顶。 */
internal fun visibleFolders(
    folders: List<FavFolder>,
    hiddenIds: Set<String>,
    defaultId: Long,
): List<FavFolder> = folders
    .filter { it.id.toString() !in hiddenIds }
    .sortedByDescending { it.id == defaultId }
