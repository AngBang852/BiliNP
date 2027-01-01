package com.bilipnp.app.ui.nativeui

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentResolver
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HOST_PACKAGE
import com.bilipnp.app.core.framework.ModuleInfo
import java.io.IOException
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Configuration rows for the existing, foreground host menu. No global/document tree permissions,
 * fixed filenames in Downloads, private import copies, retained grants or artifact extraction. */
internal object MenuBackupActions {
    // Reserve a slot for a whole round trip rather than reusing the same code for a cancelled picker.
    // A stale result (even from the same foreground Activity) cannot claim a subsequent request.
    private const val FIRST = 0x6E20
    private const val LAST = 0x6EFF
    private val sequence = AtomicInteger(0)
    private fun nextCode(export: Boolean): Int {
        val slot = Math.floorMod(sequence.getAndIncrement(), (LAST-FIRST+1)/2)
        return FIRST + slot*2 + if(export) 0 else 1
    }
    private const val STYLE_FILE = "bilipnp_native_ui_style"
    private val appearanceKeys = AppearanceValues().toMap().keys + "font"
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r,"BiliNP-config-file").apply { isDaemon=true } }
    private class Session(a: Activity, val code: Int, var changed: (() -> Unit)?) {
        val activity=WeakReference(a);var dialog:android.app.Dialog?=null;var waiting=false
    }
    @Volatile private var current:Session?=null
    private fun ui(block:()->Unit) { if(Looper.myLooper()==Looper.getMainLooper())block() else main.post { block() } }
    private fun usable(a:Activity) = !a.isFinishing && !a.isDestroyed && a.packageName!=com.bilipnp.app.BuildConfig.APPLICATION_ID
    private fun live(s:Session,a:Activity) = current===s && s.activity.get()===a && usable(a)
    private fun toast(a:Activity,msg:String){ if(usable(a)) Toast.makeText(a,msg,Toast.LENGTH_LONG).show() }
    private fun end(s:Session){ if(current===s)current=null;s.waiting=false;s.changed=null;val d=s.dialog;s.dialog=null;d?.dismiss() }
    fun cancel(activity:Activity) = ui { current?.takeIf{it.activity.get()===activity}?.let(::end) }
    private fun begin(a:Activity,code:Int,onChanged:(()->Unit)?,action:(Session)->Unit) = ui {
        if(!usable(a))return@ui
        if(!a.hasWindowFocus()){toast(a,"请回到哔哩NP菜单再试。");return@ui}
        current?.let{ old-> if(old.activity.get()?.let(::usable)==true){toast(a,"请先完成或取消上一次配置操作。");return@ui};end(old) }
        val s=Session(a,code,onChanged);current=s
        try {action(s)} catch(_:Exception){end(s);toast(a,"配置操作未能启动，设置保持不变。")}
    }
    fun requestExport(activity:Activity) = begin(activity,nextCode(true),null) { s ->
        val stamp=SimpleDateFormat("yyyyMMdd-HHmmss",Locale.ROOT).format(Date())
        s.waiting=true
        activity.startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE);type="application/json"
            putExtra(Intent.EXTRA_TITLE,"bilipnp-config-$stamp.json")
        },s.code)
    }
    fun requestImport(activity:Activity,onChanged:()->Unit={}) = begin(activity,nextCode(false),onChanged) { s ->
        s.waiting=true
        activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE);type="*/*"
            putExtra(Intent.EXTRA_MIME_TYPES,arrayOf("application/json","text/json","text/plain","application/zip","application/x-zip-compressed","application/octet-stream"))
        },s.code)
    }
    /** Preview/confirm, never the clearing operation itself. Only our portable preferences, not media or account data. */
    fun requestClear(activity:Activity,onChanged:()->Unit={}) = begin(activity,0,onChanged) { s ->
        // 2027-01-02：模块主题弹窗（NoticeDialog）——跟随模块界面风格/深浅/主题色/字体；
        // 不再用系统 AlertDialog（标题栏/按钮/底色由宿主主题决定，和模块菜单不搭）。
        // onDismiss：点遮罩/返回键关窗时也要结束会话，否则 current 残留会挡住下一次配置操作。
        val d=NoticeDialog.show(
            activity,
            title="清空哔哩NP配置？",
            body="将模块可迁移的功能开关、档位、界面外观和导航选项恢复默认。账号、凭证、个人列表、设备路径、本地图片与素材、日志和备份文件均保留。不会更改系统设置。",
            positive="确认清空",
            onPositive={ if(live(s,activity)) commit(activity,s,null,true,true,true) },
            negative="取消",
            onNegative={ end(s) },
            onDismiss={ end(s) },
        )
        if(d!=null){ s.dialog=d; return@begin }
        // 极少数弹不出模块弹窗的情况兜底：保留原来的系统确认框，避免按钮点了没反应。
        val fallback=AlertDialog.Builder(UiTheme.controlContext(activity)).setTitle("清空哔哩NP配置？")
            .setMessage("将模块可迁移的功能开关、档位、界面外观和导航选项恢复默认。账号、凭证、个人列表、设备路径、本地图片与素材、日志和备份文件均保留。不会更改系统设置。")
            .setNegativeButton("取消") {_,_->end(s)}.setPositiveButton("确认清空") { _,_->if(live(s,activity)) commit(activity,s,null,true,true,true) }
            .setOnCancelListener { end(s) }.create()
        s.dialog=fallback;fallback.show()
    }
    /** Return true ONLY to the module's after-result fan-out, not to the host framework's callback. */
    fun handleResult(activity:Activity,code:Int,result:Int,data:Intent?):Boolean {
        if(code !in FIRST..LAST || Looper.myLooper()!=Looper.getMainLooper())return false
        val s=current ?: return false
        if(s.code!=code || s.activity.get()!==activity || !s.waiting)return false
        s.waiting=false // claim once even when the framework bridge observes both dispatch and onActivityResult
        if(!usable(activity)){end(s);return true}
        if(result!=Activity.RESULT_OK){end(s);toast(activity,"已取消，设置未更改。");return true}
        val uri=data?.data
        if(uri==null || uri.scheme!=ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank() ||
            !runCatching { android.provider.DocumentsContract.isDocumentUri(activity,uri) }.getOrDefault(false)){
            end(s);toast(activity,"系统未返回可用文档，设置未更改。");return true
        }
        if(code%2==0) write(activity,s,uri) else read(activity,s,uri)
        return true
    }
    private fun read(a:Activity,s:Session,uri:Uri){
        io.execute {
            if(!live(s,a))return@execute
            val decoded=runCatching { a.contentResolver.openInputStream(uri)?.use(MenuBackupCodec::read) ?: throw IOException() }
            ui { if(live(s,a)) decoded.fold(onSuccess={ parsed ->
                try { preview(a,s,parsed) }catch(_:Exception){ end(s);toast(a,"导入预览未打开，设置未更改。") }
            },onFailure={end(s);toast(a,"未导入：文档损坏、格式不受支持、超过 1 MiB 或不可读。")}) }
        }
    }
    private fun write(a:Activity,s:Session,uri:Uri){
        io.execute {
            if(!live(s,a))return@execute
            val result=runCatching {
                // 本地装扮库列表（skin-index.json）与当前应用的装扮数据（静图 / 动图 / 主题）随配置一起备份。
                val skins = runCatching {
                    com.bilipnp.app.feature.roam.SkinLibraryStore.allForBackup(a).map { e ->
                        mapOf<String, Any>(
                            "id" to e.id, "name" to e.name, "cover" to e.cover, "parts" to e.parts,
                            "verifiedAt" to e.verifiedAt, "kind" to e.kind,
                            "pkg" to (if (e.hasPkg) 1 else 0), "source" to e.source,
                        )
                    }
                }.getOrDefault(emptyList())
                val activeSkin = LinkedHashMap<String, Map<String, String>>()
                fun putActive(part: String, key: String, value: String) {
                    if (value.isEmpty()) return
                    val m = LinkedHashMap(activeSkin[part].orEmpty())
                    m[key] = value
                    activeSkin[part] = m
                }
                putActive("static", "roam.space_bg_local_file", Prefs.string("roam.space_bg_local_file"))
                putActive("motion", "roam.space_bg_motion_file", Prefs.string("roam.space_bg_motion_file"))
                putActive("theme", "roam.theme_garb", Prefs.string("roam.theme_garb"))
                putActive("theme", "roam.theme_json", Prefs.string(Prefs.K_ROAM_THEME_JSON))
                val exported=MenuBackupCodec.export(Prefs.checkedBackupStore().all,
                    synchronized(UiPrefs){UiPrefs.checkedBackupStore(a);UiPrefs.values.toMap()},
                    a.getSharedPreferences(STYLE_FILE,Activity.MODE_PRIVATE).all.let { stored ->
                        MenuBackupCodec.navigationDefaults + stored.filterKeys { it in MenuBackupCodec.navigationDefaults }
                    },System.currentTimeMillis(),ModuleInfo.VERSION, skins = skins, activeSkin = activeSkin)
                // ACTION_CREATE_DOCUMENT creates a new document. Do not replace a non-empty document even
                // if a provider unexpectedly returns one; this code never writes to any other location.
                val size=readSize(a.contentResolver,uri)
                check((size==null || size==0L) && isEmptyDocument(a.contentResolver,uri))
                // If this screen has been dismissed during I/O, do not begin a write.
                check(live(s,a))
                a.contentResolver.openOutputStream(uri,"w")?.use { it.write(exported.bytes);it.flush() } ?: throw IOException()
                exported
            }
            ui { if(live(s,a)) { end(s);result.fold(onSuccess={ toast(a,"已导出 ${it.included} 项；${it.skipped} 项不属于可迁移配置。") },
                onFailure={ toast(a,"导出未完成。请选择新的空白文档，并检查其写入权限。") }) } }
        }
    }
    private fun readSize(cr:ContentResolver,u:Uri):Long? = runCatching {
        cr.query(u,arrayOf(android.provider.OpenableColumns.SIZE),null,null,null)?.use { c ->
            val i=c.getColumnIndex(android.provider.OpenableColumns.SIZE)
            if(c.moveToFirst() && i>=0 && !c.isNull(i))c.getLong(i).takeIf{it>=0L} else null
        }
    }.getOrNull()
    private fun isEmptyDocument(cr:ContentResolver,u:Uri):Boolean = runCatching { cr.openInputStream(u)?.use{it.read()==-1}==true }.getOrDefault(false)
    private fun preview(a:Activity,s:Session,data:MenuBackupCodec.Data){
        val activeCount=data.activeSkin.values.sumOf { it.size }
        val counts=listOf(data.features.size,data.appearance.size,data.navigation.size,data.skins.size,activeCount)
        if(counts.sum()==0){end(s);toast(a,"这份文件没有可导入的设置；未作更改。");return}
        val names=listOf("功能设置","界面外观","导航样式","本地装扮库","当前应用装扮");val slots=counts.indices.filter{counts[it]>0}
        val selected=BooleanArray(slots.size){true};val labels=slots.map { "${names[it]}（${counts[it]} 项）" }.toTypedArray()
        val title="导入预览 · ${counts.sum()} 项";val builder=AlertDialog.Builder(UiTheme.controlContext(a)).setTitle(title)
            .setMultiChoiceItems(labels,selected){dialog,index,yes-> selected[index]=yes;(dialog as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled=selected.any{it} }
            .setNegativeButton("取消"){_,_->end(s)}.setPositiveButton("下一步",null).setOnCancelListener{end(s)}
        val d=builder.create();s.dialog=d;d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if(!live(s,a)||selected.none{it})return@setOnClickListener
            val enabled=BooleanArray(5);slots.forEachIndexed { i,slot->enabled[slot]=selected[i] }
            val summary=enabled.indices.filter{enabled[it]}.joinToString("、"){"${names[it]} ${counts[it]} 项"}
            val confirm=AlertDialog.Builder(UiTheme.controlContext(a)).setTitle("确认导入配置？")
                .setMessage("$summary。仅覆盖文件中包含且已勾选的设置；未选择的现有设置不变。已跳过 ${data.skipped} 项。不会还原账号、文件、素材或系统设置。")
                .setNegativeButton("取消"){_,_->end(s)}.setPositiveButton("确认导入"){_,_->if(live(s,a))commit(a,s,data,enabled[0],enabled[1],enabled[2],enabled[3],enabled[4])}
                .setOnCancelListener {end(s)}.create()
            d.dismiss();s.dialog=confirm
            try{confirm.show()}catch(_:Exception){end(s);toast(a,"确认未完成，设置未更改。")}
        }
    }
    private data class Write(val store:SharedPreferences,val patch:Map<String,Any?>)
    private fun commit(a:Activity,s:Session,data:MenuBackupCodec.Data?,features:Boolean,appearance:Boolean,nav:Boolean,skins:Boolean=false,activeSkin:Boolean=false){
        // All input parsing/validation/selection is complete. Commit synchronously on one worker;
        // SharedPreferences.commit, unlike the old applyBatch, reports actual write failures.
        io.execute {
            if(!live(s,a))return@execute
            val outcome=runCatching { synchronized(UiPrefs) {
                val writes=mutableListOf<Write>()
                if(features){val store=Prefs.checkedBackupStore();val patch=data?.features ?: store.all.keys.filter(MenuBackupCodec::portableFeatureKey).associateWith { null }
                    if(patch.isNotEmpty())writes+=Write(store,patch)}
                if(appearance){val store=UiPrefs.checkedBackupStore(a);val old=store.all
                    val patch=if(data==null) old.keys.filter { it in appearanceKeys }.associateWith { null }
                    else if ((old["schema"] as? Number)?.toInt()==AppearanceValues.SCHEMA) data.appearance
                    // Preserve the effective values of missing fields from an older appearance schema.
                    // Merely writing a new schema flag beside old defaults would change those fields.
                    else AppearanceValues.fromMap(old).toMap()+data.appearance
                    if(patch.isNotEmpty())writes+=Write(store,patch)}
                if(nav){val store=a.getSharedPreferences(STYLE_FILE,Activity.MODE_PRIVATE);val patch=data?.navigation ?: store.all.keys.filter{it in MenuBackupCodec.navigationDefaults}.associateWith { null }
                    if(patch.isNotEmpty())writes+=Write(store,patch)}
                // 当前应用装扮（静图 / 动图 / 主题主数据）与本地装扮库列表（2026-12-17）
                if(activeSkin && data!=null && data.activeSkin.isNotEmpty()){
                    val store=Prefs.checkedBackupStore()
                    val patch=LinkedHashMap<String,Any?>()
                    for((_,m) in data.activeSkin) for((k,v) in m) patch[k]=v
                    if(patch.isNotEmpty())writes+=Write(store,patch)
                }
                val undo=writes.map { w->val old=w.store.all;Write(w.store,w.patch.keys.associateWith { old[it] }) }
                var touched=0
                try { for(w in writes){ check(live(s,a));touched++;check(apply(w)) };if(appearance)UiPrefs.reloadAfterBackup()
                    if(skins && data!=null && data.skins.isNotEmpty()){
                        val store=com.bilipnp.app.feature.roam.SkinLibraryStore
                        val merged=LinkedHashMap<Long,com.bilipnp.app.feature.roam.SkinLibraryStore.Entry>()
                        for(e in store.all(a)) merged[e.id]=e
                        for(m in data.skins){
                            val id=(m["id"] as? Number)?.toLong() ?: continue
                            merged[id]=com.bilipnp.app.feature.roam.SkinLibraryStore.Entry(
                                id=id,
                                name=(m["name"] as? String)?.ifBlank { "item_$id" } ?: "item_$id",
                                cover=(m["cover"] as? String).orEmpty(),
                                parts=(m["parts"] as? String).orEmpty(),
                                verifiedAt=(m["verifiedAt"] as? Number)?.toLong() ?: 0L,
                                kind=(m["kind"] as? String).orEmpty(),
                                hasPkg=(m["pkg"] as? Number)?.toInt()==1,
                                source=(m["source"] as? String)?.ifBlank { "catalog" } ?: "catalog",
                            )
                        }
                        check(store.write(a, merged.values.toList())) { "本地装扮库写入失败" }
                    }
                    // 导入直接写 SharedPreferences，绕过了 Prefs.write；必须手动刷新代次，
                    // 否则按 generation 缓存的首页过滤/挂件/主题会继续使用旧配置。
                    Prefs.bumpGeneration()
                }
                catch(e:Exception){var ok=true;for(i in touched-1 downTo 0)ok=runCatching{apply(undo[i])}.getOrDefault(false)&&ok
                    if(appearance)runCatching{UiPrefs.reloadAfterBackup()};if(!ok)throw RecoveryFailure();throw e}
            } }
            ui { if(live(s,a)) { val changed=s.changed;end(s)
                outcome.fold(onSuccess={toast(a,if(data==null)"模块可迁移配置已恢复默认。" else "所选配置已导入。界面立即刷新；需重载的功能在下次启动 B站时生效。");runCatching{changed?.invoke()}},
                    onFailure={toast(a,if(it is RecoveryFailure)"存储异常，回退结果未能确认。请检查存储空间和配置。" else "写入失败，已保留原配置。")}) } }
        }
    }
    private class RecoveryFailure:Exception()
    private fun apply(w:Write):Boolean {
        val e=w.store.edit();for((key,v) in w.patch)when(v){
            null->e.remove(key);is Boolean->e.putBoolean(key,v);is Int->e.putInt(key,v);is Long->e.putLong(key,v);is String->e.putString(key,v)
            is Float->e.putFloat(key,v) // undo of an old/wrong-typed field only
            is Set<*>->{if(v.any { it !is String })error("Unsupported previous type");@Suppress("UNCHECKED_CAST") e.putStringSet(key,(v as Set<String>).toSet())}
            else->error("Unsupported preference type")
        };return e.commit()
    }
}

