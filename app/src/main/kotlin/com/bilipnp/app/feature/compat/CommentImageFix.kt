package com.bilipnp.app.feature.compat

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import io.github.libxposed.api.XposedInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 批次2 site2「图文评论 + 图片查看器」（上游 bili-part-fix CommentImageFix 语义移植）。
 *
 * 锚点 7.4.0 全量实测（2026-10-14 dump）：
 * - com.bilibili.app.comm.comment2.comments.viewmodel.v0（c13.cls.txt:62583）
 * - com.bilibili.app.comm.comment2.model.BiliComment（c13.cls.txt:63082）
 * - vvmadapter.v1 + q0()L...viewmodel/v0;（classes14_dump.txt:449298）
 * - comment2.databinding.w；两个 PrimaryComment*ViewHolder.p2(w,v1)V（c13.cls.txt）
 * - image2.BiliImageView/BiliImageLoader、imageviewer.ImageViewerModel(d/g/f/c/e)、
 *   imageviewer.data.ImageItem（classes3_dump.txt:220967）
 *
 * 纯逻辑（marker 识别/区间计算/URL 归一/图片解析）JVM 可测；视图与网络部分
 * 保持上游行为：3 槽位替换、回退恢复、有界重试、失败静默降级。
 */
internal object CommentImageFix {
    private const val F = HookRegistry.FEATURE_COMPAT
    private const val SITE = 2

    internal const val VIEW_MODEL = "com.bilibili.app.comm.comment2.comments.viewmodel.v0"
    internal const val BILI_COMMENT = "com.bilibili.app.comm.comment2.model.BiliComment"
    internal const val ADAPTER = "com.bilibili.app.comm.comment2.comments.vvmadapter.v1"
    internal const val BINDING = "com.bilibili.app.comment2.databinding.w"
    internal const val NORMAL_HOLDER =
        "com.bilibili.app.comm.comment2.comments.view.viewholder.PrimaryCommentNormalViewHolder"
    internal const val REPLY_HOLDER =
        "com.bilibili.app.comm.comment2.comments.view.viewholder.PrimaryCommentNormalWithReplyViewHolder"
    internal const val BILI_IMAGE_VIEW = "com.bilibili.lib.image2.view.BiliImageView"
    internal const val BILI_IMAGE_LOADER = "com.bilibili.lib.image2.BiliImageLoader"
    internal const val IMAGE_VIEWER_MODEL = "com.bilibili.lib.imageviewer.ImageViewerModel"
    internal const val IMAGE_ITEM = "com.bilibili.lib.imageviewer.data.ImageItem"
    internal const val CONTEXT_CLASS = "com.bilibili.app.comm.comment2.CommentContext"
    internal const val MESSAGE_ID = "comment_message"
    private const val MARKER_CORE = "请升级到App最新版本查看图文评论"
    private const val MARKER_PHRASE = "查看图文评论"
    private const val MARKER_SHORT = "[请升"
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
    private const val MAX_REPLY_PAGES = 3
    private const val MAX_PENDING_TARGETS_PER_KEY = 24
    internal val SLOT_NAMES =
        arrayOf("pre_triple_image_first", "pre_triple_image_second", "pre_triple_image_third")

    // Weak-keyed state（视图/ViewModel 由宿主回收，静态侧只留弱边）。
    private val commentsByViewModel =
        Collections.synchronizedMap(WeakHashMap<Any, Any>())
    private val boundKeys = Collections.synchronizedMap(WeakHashMap<View, String>())
    private val renderedKeys = Collections.synchronizedMap(WeakHashMap<View, String>())
    private val bindGenerations = Collections.synchronizedMap(WeakHashMap<View, Int>())
    private val slotStates =
        Collections.synchronizedMap(WeakHashMap<View, java.lang.ref.WeakReference<SlotState>>())
    private val markerWatchers =
        Collections.synchronizedMap(WeakHashMap<TextView, MarkerWatchState>())
    private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val pendingTargets = ConcurrentHashMap<String, MutableList<RenderTarget>>()
    private val cache = ReplyCache()
    private val network: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "BiliNP-comment-img").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val site = "$SITE"
        if (!Prefs.bool(Prefs.K_COMPAT_COMMENT_IMAGE)) {
            HookRegistry.register(F, SITE, "comment2 holders p2", resolved = true, armed = false,
                reason = "disabled by user (compat.comment_image=false)")
            return
        }
        val hooked = ArrayList<String>()
        val failures = ArrayList<String>()
        try {
            val viewModelClass = cl.loadClass(VIEW_MODEL)
            val commentClass = cl.loadClass(BILI_COMMENT)
            val bindingClass = cl.loadClass(BINDING)
            val adapterClass = cl.loadClass(ADAPTER)

            // 1) ViewModel 构造器 after：维护 comment↔viewModel 映射（上游 hookAllConstructors）。
            var ctorCount = 0
            for (ctor in viewModelClass.declaredConstructors) {
                try {
                    xp.hook(ctor).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("compat.$SITE.ctor.${ctorCount++}")
                        .intercept { chain ->
                            val result = chain.proceed()
                            try {
                                var comment: Any? = null
                                var source: Any? = null
                                for (i in chain.args.indices) {
                                    val arg = chain.getArg(i) ?: continue
                                    if (commentClass.isInstance(arg)) { comment = arg; break }
                                    if (viewModelClass.isInstance(arg)) source = arg
                                }
                                if (comment == null && source != null) {
                                    comment = commentsByViewModel[source]
                                }
                                if (comment != null) commentsByViewModel[chain.thisObject] = comment
                            } catch (_: Throwable) {
                            }
                            result
                        }
                } catch (t: Throwable) {
                    failures.add("ctor:${t.javaClass.simpleName}")
                }
            }
            hooked.add("ctors=$ctorCount")

            // 2) 两个 holder 的 p2(binding, adapter) after：绑定时机拿行视图。
            val bindHook: (XposedInterface.Chain) -> Any? = { chain ->
                val result = chain.proceed()
                try {
                    if (chain.args.size >= 2 && chain.getArg(1) != null) {
                        onBound(chain.thisObject, chain.getArg(1)!!)
                    }
                } catch (_: Throwable) {
                }
                result
            }
            var p2ok = 0
            for (holderName in arrayOf(NORMAL_HOLDER, REPLY_HOLDER)) {
                try {
                    val holderClass = cl.loadClass(holderName)
                    val m = CompatReflect.findMethod(holderClass, "p2", 2)
                    if (m != null) {
                        xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("compat.$SITE.p2.${holderName.substringAfterLast('.')}")
                            .intercept(bindHook)
                        p2ok++
                    } else {
                        failures.add("p2 missing @ ${holderName.substringAfterLast('.')}")
                    }
                } catch (t: Throwable) {
                    failures.add("p2 ${holderName.substringAfterLast('.')}:${t.javaClass.simpleName}")
                }
            }
            hooked.add("p2=$p2ok/2")
            val armed = p2ok > 0 && ctorCount > 0
            HookRegistry.register(F, SITE, "comment2 p2(w,v1) x2 + v0 ctors", resolved = true,
                armed = armed,
                reason = "hooked ${hooked.joinToString(",")}" +
                    (if (failures.isEmpty()) "" else "; partial=${failures.joinToString(",")}"))
        } catch (t: Throwable) {
            HookRegistry.register(F, SITE, "comment2 p2(w,v1) x2 + v0 ctors", resolved = true,
                armed = false, reason = "install failed: ${t.javaClass.name}: ${t.message}")
        }
    }

    // ---------------------------------------------------------------- bind

    private fun onBound(holder: Any, adapter: Any) {
        try {
            val itemView = CompatReflect.getField(holder, "itemView") as? View ?: return
            val rawMessage = itemView.findViewById<View>(id(itemView, MESSAGE_ID))
            val messageView = rawMessage as? TextView ?: return
            val viewModel = CompatReflect.callMethod(adapter, "q0") ?: return
            val comment = commentsByViewModel[viewModel]
            val pinnedOrCopied = comment == null
            val identity = if (comment != null) {
                CommentIdentity(
                    rpid = num(CompatReflect.getField(comment, "mRpId")),
                    oid = num(CompatReflect.getField(comment, "mOid")),
                    root = num(CompatReflect.getField(comment, "mRootId")),
                    type = num(CompatReflect.getField(comment, "mType")).toInt(),
                )
            } else {
                identityFromViewModel(viewModel)
            } ?: return
            var root = identity.root
            val (rpid, oid, type) = Triple(identity.rpid, identity.oid, identity.type)
            if (rpid <= 0 || oid <= 0 || type <= 0) return
            if (root <= 0) root = rpid

            val key = "$type:$oid:$root:$rpid"
            val previousKey = boundKeys.put(itemView, key)
            val generation = nextGeneration(itemView, previousKey, key)
            if (previousKey != null && previousKey != key) {
                clearMarkerWatcher(messageView)
                restoreOriginalSlots(itemView)
            }
            // 同 key 复绑视为新的渲染机会（上游语义：本地缓存负责幂等）。
            renderedKeys.remove(itemView)
            val cached = cache.get(key)
            if (cached.present) {
                if (cached.value != null) {
                    resetImageSlots(itemView)
                    renderIfCurrent(messageView, itemView, key, generation, cached.value!!)
                }
                return
            }
            val rawMarker = containsUpgradeMarker(rawCommentMessage(comment))
            if (!rawMarker && !containsUpgradeMarker(messageView.text) && !pinnedOrCopied) {
                if (key != renderedKeys[itemView]) {
                    scheduleMarkerChecks(messageView, itemView, key, generation, type, oid, root, rpid)
                }
                return
            }
            resetImageSlots(itemView)
            requestOrRender(messageView, itemView, key, generation, type, oid, root, rpid)
        } catch (_: Throwable) {
        }
    }

    private fun rawCommentMessage(comment: Any?): CharSequence? {
        if (comment == null) return null
        return runCatching {
            val content = CompatReflect.getField(comment, "mContent") ?: return@runCatching null
            CompatReflect.getField(content, "mMsg") as? CharSequence
        }.getOrNull()
    }

    private fun identityFromViewModel(viewModel: Any): CommentIdentity? {
        if (viewModel == null) return null
        return runCatching {
            var metaField: java.lang.reflect.Field? = null
            var contextField: java.lang.reflect.Field? = null
            var cur: Class<*>? = viewModel.javaClass
            while (cur != null && cur != Any::class.java) {
                for (field in cur.declaredFields) {
                    when (field.type.name) {
                        "$VIEW_MODEL\$k" -> metaField = field
                        CONTEXT_CLASS -> contextField = field
                    }
                }
                cur = cur.superclass
            }
            val meta = metaField?.apply { isAccessible = true }?.get(viewModel) ?: return@runCatching null
            val context = contextField?.apply { isAccessible = true }?.get(viewModel)
                ?: return@runCatching null
            CommentIdentity(
                rpid = num(CompatReflect.getField(meta, "a")),
                root = num(CompatReflect.getField(meta, "c")),
                oid = num(CompatReflect.callMethod(context, "getOid")),
                type = num(CompatReflect.callMethod(context, "getType")).toInt(),
            )
        }.getOrNull()
    }

    // ------------------------------------------------------------ scheduling

    private fun scheduleMarkerChecks(
        messageView: TextView, itemView: View, key: String, generation: Int,
        type: Int, oid: Long, root: Long, rpid: Long,
    ) {
        for (delay in longArrayOf(32L, 120L, 400L, 1000L)) {
            main.postDelayed({
                try {
                    if (key == boundKeys[itemView] && generation == currentGeneration(itemView) &&
                        key != renderedKeys[itemView] && containsUpgradeMarker(messageView.text)
                    ) {
                        requestOrRender(messageView, itemView, key, generation, type, oid, root, rpid)
                    }
                } catch (_: Throwable) {
                }
            }, delay)
        }
    }

    private fun requestOrRender(
        messageView: TextView, itemView: View, key: String, generation: Int,
        type: Int, oid: Long, root: Long, rpid: Long,
    ) {
        val cached = cache.get(key)
        if (cached.present) {
            if (cached.value != null) {
                renderIfCurrent(messageView, itemView, key, generation, cached.value!!)
            }
            return
        }
        if (cache.backoff(key)) return
        queueRenderTarget(key, messageView, itemView, generation)
        val again = cache.get(key)
        if (again.present) {
            if (again.value != null) deliverRenderTargets(key, again.value!!) else pendingTargets.remove(key)
            return
        }
        if (cache.backoff(key)) {
            pendingTargets.remove(key)
            return
        }
        if (!inFlight.add(key)) return
        network.execute {
            try {
                val result = fetch(type, oid, root, rpid)
                when (result.status) {
                    FetchStatus.SUCCESS -> {
                        cache.put(key, result.pictures)
                        deliverRenderTargets(key, result.pictures!!)
                    }

                    FetchStatus.DEFINITIVE_EMPTY -> {
                        cache.put(key, null)
                        pendingTargets.remove(key)
                    }

                    FetchStatus.TRANSIENT -> {
                        cache.markBackoff(key)
                        pendingTargets.remove(key)
                    }
                }
            } catch (_: Throwable) {
                cache.markBackoff(key)
                pendingTargets.remove(key)
            } finally {
                inFlight.remove(key)
            }
        }
    }

    private fun queueRenderTarget(key: String, messageView: TextView, itemView: View, generation: Int) {
        pendingTargets.compute(key) { _, existing ->
            val targets = existing ?: ArrayList()
            synchronized(targets) {
                for (i in targets.indices.reversed()) {
                    val target = targets[i]
                    if (target.isDead()) {
                        targets.removeAt(i)
                    } else if (target.matches(itemView, generation)) {
                        targets[i] = RenderTarget(messageView, itemView, generation)
                        return@compute targets
                    }
                }
                if (targets.size >= MAX_PENDING_TARGETS_PER_KEY) targets.removeAt(0)
                targets.add(RenderTarget(messageView, itemView, generation))
            }
            targets
        }
    }

    private fun deliverRenderTargets(key: String, result: ReplyPictures) {
        val targets = pendingTargets.remove(key) ?: return
        val snapshot: List<RenderTarget>
        synchronized(targets) { snapshot = ArrayList(targets) }
        for (target in snapshot) {
            for (delay in longArrayOf(0L, 80L, 300L)) {
                main.postDelayed({ target.render(key, result) }, delay)
            }
        }
    }

    // -------------------------------------------------------------- rendering

    private fun renderIfCurrent(
        messageView: TextView, itemView: View, key: String, generation: Int, result: ReplyPictures,
    ) {
        if (key != boundKeys[itemView] || generation != currentGeneration(itemView) ||
            key == renderedKeys[itemView]
        ) {
            return
        }
        try {
            val slots = ensureBiliImageSlots(itemView)
            resetImageSlots(itemView)
            var availableWidth = messageView.width
            if (availableWidth <= 0) {
                availableWidth = messageView.resources.displayMetrics.widthPixels - dp(messageView, 72)
            }
            val maxHeight = dp(messageView, 480)
            val first = slots[0] ?: error("picture slots unavailable")
            val pictures = result.pictures
            val count = min(pictures.size, slots.size)
            configureSlots(slots, count, availableWidth, maxHeight, pictures)
            for (i in 0 until count) {
                val picture = pictures[i]
                val image = slots[i]!!
                image.setBackgroundColor(Color.rgb(238, 238, 238))
                image.visibility = View.VISIBLE
                image.contentDescription =
                    if (pictures.size > slots.size) "共${pictures.size}张图片，点击查看全部"
                    else "评论图片，点击查看大图"
                val clickedIndex = i
                image.setOnClickListener { v -> showNativePictureViewer(v, result, clickedIndex) }
                loadWithBiliImageLoader(messageView, image, picture.url)
            }
            stripUpgradeMarker(messageView)
            messageView.postDelayed({ stripUpgradeMarker(messageView) }, 120)
            messageView.postDelayed({ stripUpgradeMarker(messageView) }, 500)
            installMarkerWatcher(messageView, itemView, key, generation)
            itemView.requestLayout()
            itemView.invalidate()
            renderedKeys[itemView] = key
        } catch (_: Throwable) {
            restoreOriginalSlots(itemView)
        }
    }

    private fun ensureBiliImageSlots(itemView: View): Array<View?> {
        slotStates[itemView]?.get()?.let { return it.replacements }
        val originals = arrayOfNulls<View>(SLOT_NAMES.size)
        val replacements = arrayOfNulls<View>(SLOT_NAMES.size)
        val biliImageViewClass = itemView.context.classLoader.loadClass(BILI_IMAGE_VIEW)
        for (i in SLOT_NAMES.indices) {
            val original = itemView.findViewById<View>(id(itemView, SLOT_NAMES[i])) ?: continue
            val parent = original.parent as? ViewGroup ?: continue
            val index = parent.indexOfChild(original)
            val params = original.layoutParams
            parent.removeViewAt(index)
            val replacement = biliImageViewClass
                .getConstructor(Context::class.java).newInstance(itemView.context) as View
            replacement.id = original.id
            replacement.visibility = View.GONE
            parent.addView(replacement, index, params)
            originals[i] = original
            replacements[i] = replacement
        }
        val state = SlotState(originals, replacements)
        itemView.addOnAttachStateChangeListener(state)
        slotStates[itemView] = java.lang.ref.WeakReference(state)
        return replacements
    }

    private fun restoreOriginalSlots(itemView: View) {
        renderedKeys.remove(itemView)
        val state = slotStates.remove(itemView)?.get() ?: return
        itemView.removeOnAttachStateChangeListener(state)
        for (i in state.replacements.indices) {
            val replacement = state.replacements[i] ?: continue
            val original = state.originals[i] ?: continue
            val parent = replacement.parent as? ViewGroup ?: continue
            val index = parent.indexOfChild(replacement)
            parent.removeViewAt(index)
            parent.addView(original, index, original.layoutParams)
        }
        itemView.requestLayout()
    }

    private fun nextGeneration(itemView: View, previousKey: String?, key: String): Int =
        synchronized(bindGenerations) {
            var current = bindGenerations[itemView] ?: 0
            if (previousKey == null || previousKey != key) {
                current++
                bindGenerations[itemView] = current
            }
            current
        }

    private fun currentGeneration(itemView: View): Int =
        synchronized(bindGenerations) { bindGenerations[itemView] ?: -1 }

    private fun configureSlots(
        slots: Array<View?>, count: Int, availableWidth: Int, maxHeight: Int,
        pictures: List<Picture>,
    ) {
        val itemView = slots[0]?.rootView ?: slots.firstOrNull { it != null } ?: return
        val firstId = id(itemView, SLOT_NAMES[0])
        val secondId = id(itemView, SLOT_NAMES[1])
        val thirdId = id(itemView, SLOT_NAMES[2])
        val height = if (count == 1) {
            val p = pictures[0]
            var h = if (p.width > 0 && p.height > 0) {
                (availableWidth * (p.height.toFloat() / p.width)).roundToInt()
            } else availableWidth
            h = max(dp(itemView, 120), min(h, maxHeight))
            h
        } else {
            max(dp(itemView, 100), (availableWidth - dp(itemView, 8)) / count)
        }
        for (i in slots.indices) {
            val slot = slots[i] ?: continue
            val params = slot.layoutParams
            params.width = 0
            params.height = height
            runCatching {
                CompatReflect.setField(params, "dimensionRatio", null)
                when (i) {
                    0 -> {
                        CompatReflect.setIntField(params, "rightToLeft", if (count >= 2) secondId else -1)
                        CompatReflect.setIntField(params, "rightToRight", if (count == 1) 0 else -1)
                    }

                    1 -> {
                        CompatReflect.setIntField(params, "leftToRight", firstId)
                        CompatReflect.setIntField(params, "rightToLeft", if (count >= 3) thirdId else -1)
                        CompatReflect.setIntField(params, "rightToRight", if (count == 2) 0 else -1)
                    }

                    else -> {
                        CompatReflect.setIntField(params, "leftToRight", secondId)
                        CompatReflect.setIntField(params, "rightToRight", 0)
                    }
                }
            }
            slot.layoutParams = params
        }
    }

    private fun resetImageSlots(itemView: View) {
        for (name in SLOT_NAMES) {
            val slot = itemView.findViewById<View>(id(itemView, name)) ?: continue
            slot.visibility = View.GONE
            slot.setOnClickListener(null)
            slot.contentDescription = null
            runCatching { CompatReflect.callMethod(slot, "setImageDrawable", null as Any?) }
        }
    }

    private fun showNativePictureViewer(anchor: View, result: ReplyPictures, clickedIndex: Int) {
        try {
            if (result.pictures.isEmpty()) return
            val activity = findActivity(anchor.context) ?: return
            if (activity.isFinishing || activity.isDestroyed) return
            val cl = anchor.context.classLoader
            val imageItemClass = cl.loadClass(IMAGE_ITEM)
            val itemCtor = imageItemClass.constructors.firstOrNull { it.parameterCount == 7 }
                ?: return
            val items = ArrayList<Any>(result.pictures.size)
            for (picture in result.pictures) {
                val url = normalizeUrl(picture.url)
                if (url.isEmpty()) return
                items.add(
                    itemCtor.newInstance(
                        url, null, url, url, max(0, picture.width), max(0, picture.height), 0,
                    )
                )
            }
            if (items.isEmpty()) return
            val modelClass = cl.loadClass(IMAGE_VIEWER_MODEL)
            val modelCtor = modelClass.constructors.firstOrNull { c ->
                c.parameterCount == 1 && c.parameterTypes[0].isAssignableFrom(activity.javaClass)
            } ?: return
            val model = modelCtor.newInstance(activity)
            CompatReflect.callMethod(model, "d", items as Any)
            CompatReflect.callMethod(model, "g", max(0, min(clickedIndex, items.size - 1)))
            CompatReflect.callMethod(model, "f")
            CompatReflect.callMethod(model, "c")
            CompatReflect.callMethod(model, "e")
        } catch (_: Throwable) {
        }
    }

    private fun loadWithBiliImageLoader(contextView: View, image: View, rawUrl: String) {
        val url = normalizeUrl(rawUrl)
        val cl = contextView.context.classLoader
        val loaderClass = cl.loadClass(BILI_IMAGE_LOADER)
        val loader = loaderClass.getField("INSTANCE").get(null)
        var builder = CompatReflect.callMethod(loader, "with", contextView.context)
            ?: error("BiliImageLoader.with returned null")
        CompatReflect.callMethod(builder, "url", url)?.let { builder = it }
        runCatching { CompatReflect.callMethod(builder, "smallCacheStrategy")?.let { builder = it } }
        var into: java.lang.reflect.Method? = null
        for (method in builder.javaClass.methods) {
            val p = method.parameterTypes
            if (method.name == "into" && p.size == 1 && p[0].isAssignableFrom(image.javaClass)) {
                into = method
                break
            }
        }
        into ?: error("ImageRequestBuilder.into")
        into.isAccessible = true
        into.invoke(builder, image)
    }

    private fun findActivity(context: Context): Activity? {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            val base = current.baseContext
            if (base === current) break
            current = base
        }
        return current as? Activity
    }

    // ----------------------------------------------------------------- marker

    /** 纯逻辑：服务端「升级查看图文评论」占位文本识别（含行折叠后的 "[请升" 短形态）。 */
    internal fun containsUpgradeMarker(value: CharSequence?): Boolean {
        if (value == null) return false
        val text = value.toString()
        return text.contains(MARKER_CORE) ||
            (text.contains("请升级") && text.contains(MARKER_PHRASE)) ||
            text.contains(MARKER_SHORT)
    }

    /**
     * 纯逻辑：计算占位文本的删除区间 [start,end)（含包裹的「[」与折叠尾）。
     * 返回 null 表示该文本不含可删除的 marker。
     */
    internal fun markerRange(text: String): IntRange? {
        var coreStart = text.indexOf(MARKER_CORE)
        var upgrade = -1
        if (coreStart < 0) {
            upgrade = text.indexOf("请升级")
            if (upgrade < 0) {
                val partial = text.indexOf(MARKER_SHORT)
                if (partial < 0) return null
                upgrade = partial + 1
            } else {
                coreStart = upgrade
            }
            val picture = text.indexOf(MARKER_PHRASE, upgrade)
            // 折叠态（"[请升\n展开"）只认带「[」的短片段，避免误伤普通文案。
            if (picture < 0 && (upgrade == 0 || text[upgrade - 1] != '[')) return null
            coreStart = upgrade
        }
        var start = coreStart
        if (start > 0 && text[start - 1] == '[') start--
        var end = text.indexOf(']', coreStart)
        if (end < 0) {
            val expand = text.indexOf("展开", coreStart)
            end = if (expand < 0) text.length else expand
            while (end > coreStart && text[end - 1].isWhitespace()) end--
        } else {
            end++
        }
        while (start > 0 && text[start - 1].isWhitespace()) start--
        if (end <= start) return null
        return start until end
    }

    private fun stripUpgradeMarker(view: TextView) {
        val value = view.text
        val range = markerRange(value.toString())
        if (range != null) {
            // ImageSpannableTextView#setText 会解绑旧 span，用 SPANNABLE 保持表情正常重载。
            val builder = SpannableStringBuilder(value)
            builder.delete(range.first, min(range.last + 1, builder.length))
            view.text = builder
            runCatching { CompatReflect.callMethod(view, "onAttach") }
        }
        val description = view.contentDescription
        val descRange = markerRange(description?.toString() ?: return)
        if (descRange != null) {
            val d = description.toString()
            view.contentDescription = d.removeRange(descRange.first, min(descRange.last + 1, d.length))
        }
    }

    // ------------------------------------------------------------------ fetch

    private enum class FetchStatus { SUCCESS, DEFINITIVE_EMPTY, TRANSIENT }

    private class FetchResult(val status: FetchStatus, val pictures: ReplyPictures?) {
        companion object {
            fun success(p: ReplyPictures) = FetchResult(FetchStatus.SUCCESS, p)
            fun definitiveEmpty() = FetchResult(FetchStatus.DEFINITIVE_EMPTY, null)
            fun transient() = FetchResult(FetchStatus.TRANSIENT, null)
        }
    }

    private class TransientLookupException(message: String) : Exception(message)

    private fun fetch(type: Int, oid: Long, root: Long, rpid: Long): FetchResult {
        val detailEndpoint =
            "https://api.bilibili.com/x/v2/reply/detail?type=$type&oid=$oid&root=$root&ps=20&pn=1"
        val data = requestReplyData(detailEndpoint)
        var reply = findReply(data.optJSONObject("root"), rpid)
            ?: findReply(data.optJSONArray("replies"), rpid)
        // reply/detail 对 pn>1 恒返首页；仅已知子评论需要分页兜底。
        if (reply == null && rpid != root) {
            for (page in 1..MAX_REPLY_PAGES) {
                val endpoint =
                    "https://api.bilibili.com/x/v2/reply/reply?type=$type&oid=$oid&root=$root&ps=20&pn=$page"
                val pageData = requestReplyData(endpoint)
                val replies = pageData.optJSONArray("replies")
                reply = findReply(replies, rpid)
                if (reply != null) break
                if (replies == null || replies.length() == 0 || isLastReplyPage(pageData, page)) break
            }
        }
        if (reply == null) return FetchResult.transient()
        val content = reply.optJSONObject("content") ?: return FetchResult.transient()
        if (!content.has("pictures") || content.isNull("pictures")) return FetchResult.definitiveEmpty()
        val picturesJson = content.optJSONArray("pictures") ?: return FetchResult.transient()
        if (picturesJson.length() == 0) return FetchResult.definitiveEmpty()
        val pictures = ArrayList<Picture>()
        for (i in 0 until min(picturesJson.length(), 9)) {
            val pictureJson = picturesJson.optJSONObject(i) ?: continue
            val url = pictureJson.optString("img_src", "")
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            pictures.add(Picture(url, pictureJson.optInt("img_width"), pictureJson.optInt("img_height")))
        }
        return if (pictures.isEmpty()) FetchResult.transient()
        else FetchResult.success(ReplyPictures(rpid, pictures))
    }

    /** 纯逻辑：从 reply/detail 或 reply/reply 的 data JSON 解析图片列表（≤9 张）。 */
    internal fun parsePictures(data: JSONObject, rpid: Long): List<Picture> {
        var reply = findReply(data.optJSONObject("root"), rpid)
            ?: findReply(data.optJSONArray("replies"), rpid)
        reply ?: return emptyList()
        val content = reply.optJSONObject("content") ?: return emptyList()
        val picturesJson = content.optJSONArray("pictures") ?: return emptyList()
        val pictures = ArrayList<Picture>()
        for (i in 0 until min(picturesJson.length(), 9)) {
            val pj = picturesJson.optJSONObject(i) ?: continue
            val url = pj.optString("img_src", "")
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            pictures.add(Picture(url, pj.optInt("img_width"), pj.optInt("img_height")))
        }
        return pictures
    }

    private fun requestReplyData(endpoint: String): JSONObject {
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 10000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("User-Agent", "BiliNP/1.0 (compat picture comment)")
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw TransientLookupException("HTTP $code")
            val bytes = readBounded(connection)
            val envelope = JSONObject(String(bytes, Charsets.UTF_8))
            val apiCode = envelope.optInt("code", -1)
            if (apiCode != 0) throw TransientLookupException("API $apiCode")
            return envelope.optJSONObject("data") ?: throw TransientLookupException("missing data")
        } finally {
            connection.disconnect()
        }
    }

    private fun isLastReplyPage(data: JSONObject, pageNumber: Int): Boolean {
        val page = data.optJSONObject("page") ?: return false
        val count = page.optInt("count", -1)
        val size = page.optInt("size", 20)
        return count >= 0 && size > 0 && pageNumber * size >= count
    }

    private fun readBounded(connection: HttpURLConnection): ByteArray {
        BufferedInputStream(connection.inputStream).use { input ->
            val output = ByteArrayOutputStream(32 * 1024)
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                total += count
                if (total > MAX_RESPONSE_BYTES) error("reply response too large")
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }

    private fun findReply(reply: JSONObject?, rpid: Long): JSONObject? {
        if (reply == null) return null
        if (reply.optLong("rpid") == rpid) return reply
        return findReply(reply.optJSONArray("replies"), rpid)
    }

    private fun findReply(replies: JSONArray?, rpid: Long): JSONObject? {
        if (replies == null) return null
        for (i in 0 until replies.length()) {
            findReply(replies.optJSONObject(i), rpid)?.let { return it }
        }
        return null
    }

    /** 纯逻辑：http→https 归一。 */
    internal fun normalizeUrl(rawUrl: String?): String {
        if (rawUrl == null) return ""
        return if (rawUrl.startsWith("http://")) "https://" + rawUrl.substring("http://".length)
        else rawUrl
    }

    // ----------------------------------------------------------------- helpers

    private fun id(view: View, name: String): Int =
        view.resources.getIdentifier(name, "id", "tv.danmaku.bili")

    private fun dp(view: View, value: Int): Int =
        (value * view.resources.displayMetrics.density).roundToInt()

    private fun num(any: Any?): Long = when (any) {
        null -> 0L
        is Number -> any.toLong()
        is Char -> any.code.toLong()
        else -> 0L
    }

    internal class Picture(val url: String, val width: Int, val height: Int)
    internal class ReplyPictures(val rpid: Long, val pictures: List<Picture>)
    private class CommentIdentity(val rpid: Long, val root: Long, val oid: Long, val type: Int)

    private class SlotState(
        val originals: Array<View?>,
        val replacements: Array<View?>,
    ) : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        // 离屏不恢复：回收行重新入场不允许闪烁或再次网络绑定。
        override fun onViewDetachedFromWindow(v: View) {}
    }

    private class RenderTarget(
        messageView: TextView, itemView: View, val generation: Int,
    ) {
        private val messageRef = java.lang.ref.WeakReference(messageView)
        private val itemRef = java.lang.ref.WeakReference(itemView)

        fun matches(item: View, otherGeneration: Int): Boolean =
            generation == otherGeneration && itemRef.get() === item

        fun isDead(): Boolean = messageRef.get() == null || itemRef.get() == null

        fun render(key: String, result: ReplyPictures) {
            val message = messageRef.get()
            val item = itemRef.get()
            if (message != null && item != null) renderIfCurrent(message, item, key, generation, result)
        }
    }

    private class MarkerWatchState(val key: String, val generation: Int, val listener: View.OnLayoutChangeListener)

    private fun installMarkerWatcher(messageView: TextView, itemView: View, key: String, generation: Int) {
        synchronized(markerWatchers) {
            val existing = markerWatchers[messageView]
            if (existing != null && existing.key == key && existing.generation == generation) return
            if (existing != null) messageView.removeOnLayoutChangeListener(existing.listener)
            val itemRef = java.lang.ref.WeakReference(itemView)
            val listener = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                val currentItem = itemRef.get()
                if (currentItem != null && view is TextView &&
                    key == boundKeys[currentItem] && generation == currentGeneration(currentItem)
                ) {
                    val cached = cache.get(key)
                    if (cached.present && cached.value != null) stripUpgradeMarker(view)
                }
            }
            messageView.addOnLayoutChangeListener(listener)
            markerWatchers[messageView] = MarkerWatchState(key, generation, listener)
        }
    }

    private fun clearMarkerWatcher(messageView: TextView) {
        synchronized(markerWatchers) {
            markerWatchers.remove(messageView)?.let { messageView.removeOnLayoutChangeListener(it.listener) }
        }
    }

    /**
     * 有界 LRU+TTL 缓存（上游 MemoryCache 语义子集）：
     * value 可为 null（ definitive empty 占位），TTL 内 backoff 键独立记位。
     */
    internal class ReplyCache(
        private val maxEntries: Int = 192,
        private val ttlMs: Long = 10 * 60 * 1000,
    ) {
        class Lookup<T>(val present: Boolean, val value: T?)

        private data class Entry(val value: ReplyPictures?, val at: Long)

        private val map = HashMap<String, Entry>()
        private val backoffs = HashMap<String, Long>()

        @Synchronized
        fun get(key: String): Lookup<ReplyPictures> {
            purge()
            val e = map[key] ?: return Lookup(false, null)
            if (System.currentTimeMillis() - e.at > ttlMs) {
                map.remove(key)
                return Lookup(false, null)
            }
            return Lookup(true, e.value)
        }

        @Synchronized
        fun put(key: String, value: ReplyPictures?) {
            purge()
            if (map.size >= maxEntries) {
                map.entries.minByOrNull { it.value.at }?.let { map.remove(it.key) }
            }
            map[key] = Entry(value, System.currentTimeMillis())
        }

        @Synchronized
        fun markBackoff(key: String) {
            backoffs[key] = System.currentTimeMillis()
        }

        @Synchronized
        fun backoff(key: String): Boolean {
            purge()
            val at = backoffs[key] ?: return false
            if (System.currentTimeMillis() - at > ttlMs) {
                backoffs.remove(key)
                return false
            }
            return true
        }

        private fun purge() {
            val now = System.currentTimeMillis()
            map.entries.removeAll { now - it.value.at > ttlMs }
            backoffs.entries.removeAll { now - it.value > ttlMs }
        }
    }
}
