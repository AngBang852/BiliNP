package com.bilipnp.app.feature.music

/**
 * 播放队列的**纯状态与决策**（2026-12-31，实例类状态归属重构第 1 步）。
 *
 * 背景：[MusicPlayback] 现在把「队列列表 + 当前下标 + 播放模式」三个状态与 ExoPlayer、
 * MediaSession、通知、持久化混在同一个 904 行对象里，任何队列逻辑都无法单测
 * （`nextIndex` 的四种模式分支、删除当前项后的下标修正、随机下标的去重都是纯算术，
 * 却只能靠真机点歌验证）。
 *
 * 本类只做三件事：持有队列/下标/模式、给出**下一个要播的下标**、维护下标在增删后的一致性。
 * 真正开始播放、通知 UI、持久化仍由 [MusicPlayback] 负责 —— 这一步只搬状态与决策，不改行为。
 *
 * 约定：
 * - [index] 为 `-1` 表示「空队列或没有当前项」，与旧实现一致；
 * - [nextIndex] 的 `auto = true` 表示「当前曲目播完自动进下一首」，`SEQUENCE` 模式在末尾要停（返回 null），
 *   而手动「下一首」(`auto = false`) 在 `SEQUENCE` 下要循环到 0 —— 这是旧实现里的既有差异，原样保留。
 */
internal class MusicQueue {

    private val tracks = ArrayList<MusicTrack>()

    /** 当前播放下标；`-1` = 无。 */
    var index: Int = -1
        private set

    var mode: PlayMode = PlayMode.LIST_LOOP
        private set

    val size: Int get() = tracks.size

    val isEmpty: Boolean get() = tracks.isEmpty()

    /** 队列快照（防御性拷贝，调用方随便改）。 */
    fun snapshot(): List<MusicTrack> = ArrayList(tracks)

    fun get(i: Int): MusicTrack? = tracks.getOrNull(i)

    fun current(): MusicTrack? = tracks.getOrNull(index)

    fun indexOf(bvid: String): Int = tracks.indexOfFirst { it.bvid == bvid }

    /** 整队替换（`setQueue` 语义）。 */
    fun setAll(list: List<MusicTrack>, startIndex: Int) {
        tracks.clear()
        tracks.addAll(list)
        index = if (tracks.isEmpty()) -1 else startIndex.coerceIn(0, tracks.size - 1)
    }

    /** 追加一批（不改变当前项；空队列时把下标落到 0）。 */
    fun append(list: List<MusicTrack>) {
        if (list.isEmpty()) return
        tracks.addAll(list)
        if (index < 0) index = 0
    }

    /** 追加一首。 */
    fun addOne(track: MusicTrack) {
        tracks.add(track)
        if (index < 0) index = 0
    }

    fun clear() {
        tracks.clear()
        index = -1
    }

    /** 切到指定下标；越界返回 false 且不改状态。 */
    fun moveTo(i: Int): Boolean {
        if (i !in tracks.indices) return false
        index = i
        return true
    }

    /**
     * 删除某首。
     *
     * @return `Removal`：`empty` = 删完没歌了；`wasCurrent` = 删掉的是当前项（调用方需要重新起播）；
     *   `index` = 删除后的当前下标（已修正）。
     */
    fun removeAt(i: Int): Removal? {
        if (i !in tracks.indices) return null
        val wasCurrent = i == index
        tracks.removeAt(i)
        if (tracks.isEmpty()) {
            index = -1
            return Removal(empty = true, wasCurrent = wasCurrent, index = -1)
        }
        index = when {
            wasCurrent -> i.coerceAtMost(tracks.size - 1)
            i < index -> index - 1
            else -> index
        }
        return Removal(empty = false, wasCurrent = wasCurrent, index = index)
    }

    /** 原位替换（元数据回填用）。 */
    fun replaceAt(i: Int, track: MusicTrack): Boolean {
        if (i !in tracks.indices) return false
        tracks[i] = track
        return true
    }

    /** 按 bvid 原位替换。 */
    fun replaceByBvid(bvid: String, track: MusicTrack): Boolean {
        val i = indexOf(bvid)
        if (i < 0) return false
        tracks[i] = track
        return true
    }

    fun setMode(m: PlayMode) {
        mode = m
    }

    /** 循环切换播放模式（旧实现的「模式按钮」语义）。 */
    fun cycleMode(): PlayMode {
        val vals = PlayMode.values()
        mode = vals[(mode.ordinal + 1) % vals.size]
        return mode
    }

    /** 随机挑一个**非当前**的下标；队列只有一首时返回 0。 */
    fun randomOther(random: () -> Int = { (0 until size).random() }): Int {
        if (size <= 1) return 0
        var n = index
        var guard = 0
        while (n == index && guard++ < 32) n = random()
        return if (n == index) (index + 1) % size else n
    }

    /**
     * 下一个要播的下标；没有可播项返回 null。
     *
     * @param auto true = 当前曲目播完自动续播（`SEQUENCE` 在末尾停、`SINGLE_LOOP` 原地重播）
     */
    fun nextIndex(auto: Boolean): Int? {
        if (tracks.isEmpty()) return null
        return when (mode) {
            PlayMode.SINGLE_LOOP -> if (index in tracks.indices) index else 0
            PlayMode.SHUFFLE -> randomOther()
            PlayMode.SEQUENCE -> {
                if (auto) {
                    if (index < tracks.size - 1) index + 1 else null
                } else {
                    (index + 1) % tracks.size
                }
            }
            PlayMode.LIST_LOOP -> (index + 1).coerceAtLeast(0) % tracks.size
        }
    }

    /** 上一个要播的下标（手动「上一首」，环形）。 */
    fun prevIndex(): Int? {
        if (tracks.isEmpty()) return null
        if (mode == PlayMode.SHUFFLE) return randomOther()
        return (index - 1 + tracks.size) % tracks.size
    }

    data class Removal(val empty: Boolean, val wasCurrent: Boolean, val index: Int)
}
