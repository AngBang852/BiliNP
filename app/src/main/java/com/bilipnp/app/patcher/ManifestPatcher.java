package com.bilipnp.app.patcher;

import com.reandroid.arsc.chunk.xml.AndroidManifestBlock;
import com.reandroid.arsc.chunk.xml.ResXmlAttribute;
import com.reandroid.arsc.chunk.xml.ResXmlElement;
import com.reandroid.arsc.value.ValueType;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * AndroidManifest.xml（二进制 AXML）改写：插入补丁入口 ContentProvider。
 *
 * <p>为什么走 ContentProvider 而不改 Application：
 * <pre>
 *   Application.attachBaseContext()
 *     ↓
 *   安装全部 ContentProvider（逐个调 onCreate）
 *     ↓
 *   Application.onCreate()
 * </pre>
 * Provider 的 onCreate 早于 Application.onCreate，正是 hook 该装好的时机；且只需改
 * manifest（二进制 XML），<b>不需要改宿主任何 dex 的字节码</b>，代价与风险都最低。
 *
 * <p>要点（ARSCLib 行为）：
 * <ul>
 *   <li>改完必须 {@code refreshFull()}，否则块链长度过期，系统解析 manifest 直接失败；</li>
 *   <li>新建的 {@code <provider>} 必须显式写 {@code android:enabled=true}
 *       （{@code ValueType.BOOLEAN + data=0xFFFFFFFF}），只调 setValueAsBoolean 可能写回 0；</li>
 *   <li>重新读取一次、二次确认 enabled，走两段式流程。</li>
 * </ul>
 */
public final class ManifestPatcher {

    /** 主进程的注入 provider 类名（必须在被注入 APK 的 dex 里）。 */
    public static final String PROVIDER_CLASS = "com.bilipnp.app.patch.PatchInitProvider";
    /** :web 子进程的注入 provider 类名（独立子类，避免两个 provider 组件同名）。 */
    public static final String PROVIDER_CLASS_WEB = "com.bilipnp.app.patch.PatchWebInitProvider";
    /** 数据共享 provider：把本宿主 files/bilipnp 里的公开目录数据（装扮/收藏集索引）暴露给其他补丁/共存宿主。 */
    public static final String PROVIDER_CLASS_SHARE = "com.bilipnp.app.patch.DataShareProvider";
    /** 原补丁宿主（未改名）的数据共享 authority；共存宿主会得到 datashare.<新包名> 后缀。 */
    public static final String PROVIDER_AUTHORITY_SHARE = "com.bilipnp.app.datashare";
    /** 主进程 provider authority（全局唯一）。 */
    public static final String PROVIDER_AUTHORITY = "com.bilipnp.app.patchinit";
    /** :web 子进程 provider authority。 */
    public static final String PROVIDER_AUTHORITY_WEB = "com.bilipnp.app.patchinit.web";

    private static final String NS_ANDROID = "http://schemas.android.com/apk/res/android";
    /** android:icon / android:roundIcon 的属性资源 id（aapt2 dump 实测）。 */
    private static final int ANDROID_ATTR_ICON = 0x01010002;
    private static final int ANDROID_ATTR_ROUND_ICON = 0x0101052c;

    private ManifestPatcher() {
    }

    /** 在 manifest 里插入 provider 节点，返回新的二进制 XML。已包含则抛 IOException。 */
    public static byte[] patchManifest(byte[] rawManifest) throws IOException {
        return patchManifest(rawManifest, "");
    }

    /**
     * patch 结果：新 manifest + 清掉的「组件级图标声明」个数。
     *
     * <p>2026-12-25 需求：**「强制 B 站使用原版纯净图标，去掉带活动、广告的图标（像购物 App 双 11 那种）」**。
     * 活动图标走的就是组件级 {@code android:icon}：服务端下发后切到带活动样式的
     * {@code activity} / {@code activity-alias}，桌面图标随之变成节日/促销款。
     * 这里把组件上的 {@code android:icon} / {@code android:roundIcon} 全删掉，
     * 图标只能继承 {@code <application>} 上的 B 站官方原版 ⇒ 远端再怎么切也切不过去。
     */
    public static final class PatchResult {
        public final byte[] manifest;
        public final int strippedComponentIcons;

        PatchResult(byte[] manifest, int strippedComponentIcons) {
            this.manifest = manifest;
            this.strippedComponentIcons = strippedComponentIcons;
        }
    }

    public static byte[] patchManifest(byte[] rawManifest, String authoritySuffix) throws IOException {
        return patch(rawManifest, authoritySuffix, false).manifest;
    }

    /**
     * @param authoritySuffix 非空时给注入的 provider authority 追加 ".&lt;suffix&gt;"（共存版/改名包必须唯一，
     *                        否则与已安装的 tv.danmaku.bili 补丁版冲突 INSTALL_FAILED_CONFLICTING_PROVIDER）
     * @param forceAppIcon    true = 删掉所有组件上的 {@code android:icon}/{@code android:roundIcon}，
     *                        强制使用 {@code <application>} 上的官方原版图标
     */
    public static PatchResult patch(byte[] rawManifest, String authoritySuffix, boolean forceAppIcon)
            throws IOException {
        String suffix = (authoritySuffix == null || authoritySuffix.isEmpty())
                ? "" : "." + authoritySuffix;
        AndroidManifestBlock manifest = new AndroidManifestBlock();
        manifest.readBytes(new ByteArrayInputStream(rawManifest));

        ResXmlElement root = manifest.getDocumentElement();
        if (root == null) {
            throw new IOException("manifest 没有根元素");
        }
        ResXmlElement application = null;
        for (ResXmlElement e : root.listElements("application")) {
            application = e;
            break;
        }
        if (application == null) {
            throw new IOException("manifest 里没有 <application>");
        }
        if (hasProvider(application)) {
            throw new IOException("AndroidManifest 已包含哔哩NP补丁入口，请选择官方原版 APK");
        }
        // 主进程 + :web（ProcessPolicy 在 :web 只放行 compat/entry 两个 feature；
        // provider 只在其声明的进程里实例化，所以 :web 需要单独声明一条，authority 必须不同）。
        addProvider(application, PROVIDER_CLASS, PROVIDER_AUTHORITY + suffix, null, false);
        addProvider(application, PROVIDER_CLASS_WEB, PROVIDER_AUTHORITY_WEB + suffix, ":web", false);
        addProvider(application, PROVIDER_CLASS_SHARE, PROVIDER_AUTHORITY_SHARE + suffix, null, true);
        // 共存版启动时要通过 ContentResolver 读原补丁宿主的 datashare provider；
        // Android 11+ 包可见性要求 caller manifest 声明 <queries><provider authorities="..."/></queries>，
        // 否则报 Failed to find provider info。
        if (!suffix.isEmpty()) addQueriesProvider(root, PROVIDER_AUTHORITY_SHARE);

        int stripped = forceAppIcon ? stripComponentIcons(application) : 0;

        manifest.refreshFull();
        byte[] out = writeManifest(manifest, rawManifest.length + 8192);
        return new PatchResult(forceProviderEnabled(out), stripped);
    }

    /**
     * 删掉所有组件上的 {@code android:icon}(0x01010002) / {@code android:roundIcon}(0x0101052c)。
     *
     * <p>为什么这就是「强制官方原版图标」：
     * <ul>
     *   <li>桌面图标解析顺序是「组件图标 → application 图标」，组件声明删掉后只能落到
     *       {@code <application android:icon>}，也就是 B 站官方原版那套资源；</li>
     *   <li>活动 / 节日 / 促销图标（双 11 那种）靠组件级 icon + 组件开关切换，
     *       去掉组件图标后远端指令切过来也还是原版图标。</li>
     * </ul>
     * 不动 {@code <application>} 的 icon / roundIcon，也不动任何资源文件。
     */
    private static int stripComponentIcons(ResXmlElement application) {
        int stripped = 0;
        stripped += stripIconsIn(application.listElements("activity"));
        stripped += stripIconsIn(application.listElements("activity-alias"));
        return stripped;
    }

    private static int stripIconsIn(java.util.List components) {
        int stripped = 0;
        if (components == null) return 0;
        for (Object componentObj : components) {
            if (!(componentObj instanceof ResXmlElement)) continue;
            ResXmlElement component = (ResXmlElement) componentObj;
            if (component.removeAttributesWithId(ANDROID_ATTR_ICON)) stripped++;
            if (component.removeAttributesWithId(ANDROID_ATTR_ROUND_ICON)) stripped++;
        }
        return stripped;
    }

    /** 判断 manifest 字节里是否已有本模块的 provider。 */
    public static boolean hasProvider(byte[] rawManifest) throws IOException {
        AndroidManifestBlock manifest = new AndroidManifestBlock();
        manifest.readBytes(new ByteArrayInputStream(rawManifest));
        ResXmlElement root = manifest.getDocumentElement();
        if (root == null) return false;
        for (ResXmlElement app : root.listElements("application")) {
            if (hasProvider(app)) return true;
        }
        return false;
    }

    /** 直接查 APK 里的 AndroidManifest.xml。 */
    public static boolean hasProviderInApk(File apk) throws IOException {
        byte[] raw = ApkInjector.readEntry(apk, "AndroidManifest.xml");
        if (raw == null) throw new IOException("APK 里没有 AndroidManifest.xml");
        return hasProvider(raw);
    }

    /** 在 <manifest> 下加 <queries><provider android:authorities="..."/></queries>，让本包能发现该 provider。 */
    private static void addQueriesProvider(ResXmlElement root, String authority) {
        ResXmlElement queries = null;
        for (ResXmlElement q : root.listElements("queries")) {
            queries = q;
            break;
        }
        if (queries == null) queries = root.newElement("queries");
        for (ResXmlElement p : queries.listElements("provider")) {
            ResXmlAttribute a = p.searchAttribute(NS_ANDROID, "authorities");
            if (a != null && authority.equals(a.getValueAsString())) return;
        }
        ResXmlElement p = queries.newElement("provider");
        ResXmlAttribute a = p.getOrCreateAndroidAttribute("authorities", 0x01010018);
        a.setValueAsString(authority);
    }

    private static boolean hasProvider(ResXmlElement application) {
        for (ResXmlElement p : application.listElements("provider")) {
            ResXmlAttribute name = p.searchAttribute(NS_ANDROID, "name");
            if (name != null) {
                String cls = name.getValueAsString();
                if (PROVIDER_CLASS.equals(cls) || PROVIDER_CLASS_WEB.equals(cls)
                        || PROVIDER_CLASS_SHARE.equals(cls)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void addProvider(ResXmlElement application, String cls, String authority,
                                    String process, boolean exportedFlag) {
        ResXmlElement provider = application.newElement("provider");

        ResXmlAttribute name = provider.getOrCreateAndroidAttribute("name", 0x01010003);
        name.setValueAsString(cls);

        ResXmlAttribute authorities = provider.getOrCreateAndroidAttribute("authorities", 0x01010018);
        authorities.setValueAsString(authority);

        // 新建节点 setValueAsBoolean 会写错（0）；统一显式 BOOLEAN + data。
        ResXmlAttribute exported = provider.getOrCreateAndroidAttribute("exported", 0x01010010);
        exported.setValueType(ValueType.BOOLEAN);
        exported.setData(exportedFlag ? 0xFFFFFFFF : 0);

        if (process != null) {
            // android:process 的属性资源 id（aapt2 dump 宿主 manifest 实测 0x01010011）。
            ResXmlAttribute proc = provider.getOrCreateAndroidAttribute("process", 0x01010011);
            proc.setValueAsString(process);
        }

        ResXmlAttribute initOrder = provider.getOrCreateAndroidAttribute("initOrder", 0x0101001a);
        initOrder.setData(1000);
        initOrder.setValueType(ValueType.DEC);

        // <provider> 默认 enabled=true，但 ARSCLib 对新建节点自动补 enabled 时会写 0（false）
        // ⇒ 必须显式写 BOOLEAN + 0xFFFFFFFF（只调 setValueAsBoolean(true) 无效）。
        ResXmlAttribute enabled = provider.getOrCreateAndroidAttribute("enabled", 0x0101000e);
        enabled.setValueType(ValueType.BOOLEAN);
        enabled.setData(0xFFFFFFFF);
    }

    /** 二次修复：重新读一遍，确保注入的 provider enabled=true。 */
    private static byte[] forceProviderEnabled(byte[] manifestBytes) throws IOException {
        AndroidManifestBlock manifest = new AndroidManifestBlock();
        manifest.readBytes(new ByteArrayInputStream(manifestBytes));
        boolean changed = false;
        ResXmlElement root = manifest.getDocumentElement();
        if (root != null) {
            for (ResXmlElement app : root.listElements("application")) {
                for (ResXmlElement p : app.listElements("provider")) {
                    ResXmlAttribute name = p.searchAttribute(NS_ANDROID, "name");
                    if (name == null) continue;
                    String cls = name.getValueAsString();
                    if (!PROVIDER_CLASS.equals(cls) && !PROVIDER_CLASS_WEB.equals(cls)
                            && !PROVIDER_CLASS_SHARE.equals(cls)) continue;
                    ResXmlAttribute enabled = p.getOrCreateAndroidAttribute("enabled", 0x0101000e);
                    if (enabled.getData() != -1) {
                        enabled.setValueType(ValueType.BOOLEAN);
                        enabled.setData(0xFFFFFFFF);
                        changed = true;
                    }
                }
            }
        }
        if (!changed) return manifestBytes;
        manifest.refreshFull();
        return writeManifest(manifest, manifestBytes.length + 4096);
    }

    /** ARSCLib 的 writeBytes 只接受 File，用临时文件中转并立刻删除。 */
    private static byte[] writeManifest(AndroidManifestBlock manifest, int expectedSize)
            throws IOException {
        File tmp = File.createTempFile("bilipnp-manifest", ".xml");
        try {
            manifest.writeBytes(tmp);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(expectedSize);
            InputStream in = new FileInputStream(tmp);
            try {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            return bos.toByteArray();
        } finally {
            try {
                if (!tmp.delete()) tmp.deleteOnExit();
            } catch (Throwable ignored) {
            }
        }
    }
}
