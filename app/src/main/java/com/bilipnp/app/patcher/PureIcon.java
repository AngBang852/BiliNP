package com.bilipnp.app.patcher;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import com.reandroid.arsc.chunk.TableBlock;
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock;
import com.reandroid.arsc.chunk.xml.ResXmlAttribute;
import com.reandroid.arsc.chunk.xml.ResXmlDocument;
import com.reandroid.arsc.chunk.xml.ResXmlElement;
import com.reandroid.arsc.model.ResourceEntry;
import com.reandroid.arsc.value.Entry;
import com.reandroid.arsc.value.ValueType;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 「强制官方原版图标」的**出图**半边（2026-12-25）。
 *
 * <p>背景：B 站把**带活动条的图标**当作默认图标打进 APK ——
 * 9.25.0 的 `res/o-_.png`（`android:icon` 的 xxxhdpi）底部就印着「跨年晚会」，
 * 9.20.0 印的是「BLG夺冠」。用户要的是「原版纯净图标」= 不带活动条的标准图标。
 *
 * <p>所以这里不再自绘，而是把**官方旧版本（9.24.0，图标无活动条）里的图标素材**
 * 打进模块 assets（`assets/pureicon/`），打包时按角色替换：
 * <ul>
 *   <li>`icon_&lt;px&gt;`：非自适应整体图标（`android:icon` 的 DEFAULT / 各密度）</li>
 *   <li>`round_&lt;px&gt;`：`android:roundIcon` 的非自适应整体图标</li>
 *   <li>`bg_&lt;px&gt;` / `fg_&lt;px&gt;`：自适应图标的 background / foreground 层</li>
 * </ul>
 * 替换只动**图片条目本身**，资源 ID、`resources.arsc`、manifest 都不变；
 * 出图尺寸按原图实测像素，等比缩放后再写回，所以密度目录语义不受影响。
 */
public final class PureIcon {

    private static final String NS_ANDROID = "http://schemas.android.com/apk/res/android";
    private static final String ASSET_DIR = "pureicon";

    private static final int ROLE_ICON = 0;
    private static final int ROLE_ROUND = 1;
    private static final int ROLE_BG = 2;
    private static final int ROLE_FG = 3;

    private PureIcon() {
    }

    /**
     * @return APK 内条目名 → 替换用的 PNG 文件；解析不出图标时返回空表
     */
    public static Map<String, File> prepare(Context ctx, File baseApk, File workDir) throws IOException {
        byte[] manifestBytes = ApkInjector.readEntry(baseApk, "AndroidManifest.xml");
        byte[] rawTable = ApkInjector.readEntry(baseApk, "resources.arsc");
        if (manifestBytes == null || rawTable == null) return Collections.emptyMap();

        int iconId = iconResourceId(manifestBytes, "icon");
        int roundId = iconResourceId(manifestBytes, "roundIcon");
        if (iconId == 0 && roundId == 0) return Collections.emptyMap();

        TableBlock table = new TableBlock();
        table.readBytes(new ByteArrayInputStream(rawTable));

        Map<String, Integer> roles = new LinkedHashMap<String, Integer>();
        collect(table, iconId, ROLE_ICON, roles, baseApk);
        collect(table, roundId, ROLE_ROUND, roles, baseApk);
        if (roles.isEmpty()) return Collections.emptyMap();

        AssetPools pools = new AssetPools(ctx.getAssets());
        File dir = new File(workDir, "pure-icon");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("无法创建图标临时目录: " + dir);
        }

        Map<String, File> out = new LinkedHashMap<String, File>();
        int index = 0;
        for (Map.Entry<String, Integer> job : roles.entrySet()) {
            String entryPath = job.getKey();
            int role = job.getValue();
            byte[] original = ApkInjector.readEntry(baseApk, entryPath);
            if (original == null) continue;
            int targetSize = boundsSize(original);
            Bitmap source = pools.load(role, targetSize);
            if (source == null) continue;
            Bitmap scaled = source;
            if (source.getWidth() != targetSize || source.getHeight() != targetSize) {
                scaled = Bitmap.createScaledBitmap(source, targetSize, targetSize, true);
            }
            File target = new File(dir, "pure_" + (index++) + ".png");
            writePng(target, scaled);
            if (scaled != source) scaled.recycle();
            source.recycle();
            out.put(entryPath, target);
        }
        return out;
    }

    /** 把一个图标资源展开成「条目路径 → 角色」；自适应图标继续下钻 background/foreground。 */
    private static void collect(
            TableBlock table, int resourceId, int role,
            Map<String, Integer> out, File baseApk) {
        if (resourceId == 0) return;
        for (String path : filePaths(table, resourceId)) {
            if (isXml(path)) {
                collectAdaptiveLayers(table, path, out, baseApk);
            } else if (isRaster(path)) {
                if (!out.containsKey(path)) out.put(path, role);
            }
        }
    }

    private static void collectAdaptiveLayers(
            TableBlock table, String xmlPath, Map<String, Integer> out, File baseApk) {
        byte[] xml;
        try {
            xml = ApkInjector.readEntry(baseApk, xmlPath);
        } catch (Throwable t) {
            return;
        }
        if (xml == null) return;
        ResXmlElement root;
        try {
            ResXmlDocument doc = new ResXmlDocument();
            doc.readBytes(new ByteArrayInputStream(xml));
            root = doc.getDocumentElement();
        } catch (Throwable t) {
            return;
        }
        if (root == null || !"adaptive-icon".equals(root.getName())) return;
        Iterator<?> it = root.getElements();
        while (it != null && it.hasNext()) {
            Object o = it.next();
            if (!(o instanceof ResXmlElement)) continue;
            ResXmlElement child = (ResXmlElement) o;
            int role;
            if ("background".equals(child.getName())) {
                role = ROLE_BG;
            } else if ("foreground".equals(child.getName())) {
                role = ROLE_FG;
            } else {
                continue;
            }
            ResXmlAttribute drawable = child.searchAttribute(NS_ANDROID, "drawable");
            if (drawable == null || drawable.getValueType() != ValueType.REFERENCE) continue;
            for (String layer : filePaths(table, drawable.getData())) {
                if (isRaster(layer) && !out.containsKey(layer)) out.put(layer, role);
            }
        }
    }

    private static Set<String> filePaths(TableBlock table, int resourceId) {
        Set<String> out = new LinkedHashSet<String>();
        ResourceEntry entry;
        try {
            entry = table.getResource(resourceId);
        } catch (Throwable t) {
            return out;
        }
        if (entry == null) return out;
        try {
            Iterator<Entry> it = entry.iterator();
            while (it.hasNext()) {
                Entry e = it.next();
                if (e == null || e.isComplex()) continue;
                String value;
                try {
                    value = e.getValueAsString();
                } catch (Throwable t) {
                    continue;
                }
                if (value != null && (value.startsWith("res/") || value.startsWith("assets/"))) {
                    out.add(value);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static int iconResourceId(byte[] manifestBytes, String attrName) throws IOException {
        AndroidManifestBlock manifest = new AndroidManifestBlock();
        manifest.readBytes(new ByteArrayInputStream(manifestBytes));
        ResXmlElement root = manifest.getDocumentElement();
        if (root == null) return 0;
        for (Object o : root.listElements("application")) {
            ResXmlElement application = (ResXmlElement) o;
            ResXmlAttribute attr = application.searchAttribute(NS_ANDROID, attrName);
            return attr != null && attr.getValueType() == ValueType.REFERENCE ? attr.getData() : 0;
        }
        return 0;
    }

    private static boolean isXml(String path) {
        return path.endsWith(".xml");
    }

    private static boolean isRaster(String path) {
        String p = path.toLowerCase(Locale.US);
        return p.endsWith(".png") || p.endsWith(".webp") || p.endsWith(".jpg") || p.endsWith(".jpeg");
    }

    /** 原图像素边长（读不出就用 192）。 */
    private static int boundsSize(byte[] image) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(image, 0, image.length, options);
        int size = Math.max(options.outWidth, options.outHeight);
        if (size <= 0) size = 192;
        return Math.max(24, Math.min(size, 1024));
    }

    private static void writePng(File target, Bitmap bitmap) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(16384);
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer);
        OutputStream out = new FileOutputStream(target);
        try {
            out.write(buffer.toByteArray());
        } finally {
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** assets/pureicon/&lt;role&gt;_&lt;px&gt;.png 的索引：按角色聚合并挑最接近的尺寸。 */
    private static final class AssetPools {
        private final AssetManager assets;
        private final Map<Integer, List<Integer>> sizes = new LinkedHashMap<Integer, List<Integer>>();

        AssetPools(AssetManager assets) {
            this.assets = assets;
            try {
                String[] names = assets.list(ASSET_DIR);
                if (names != null) {
                    for (String name : names) {
                        if (!name.endsWith(".png")) continue;
                        int underscore = name.lastIndexOf('_');
                        if (underscore <= 0) continue;
                        String role = name.substring(0, underscore);
                        Integer px = parseIntOrNull(name.substring(underscore + 1, name.length() - 4));
                        if (px == null) continue;
                        Integer key = roleKey(role);
                        if (key == null) continue;
                        List<Integer> list = sizes.get(key);
                        if (list == null) {
                            list = new ArrayList<Integer>();
                            sizes.put(key, list);
                        }
                        list.add(px);
                    }
                }
            } catch (Throwable ignored) {
            }
            for (List<Integer> list : sizes.values()) Collections.sort(list);
        }

        Bitmap load(int role, int targetSize) {
            List<Integer> available = sizes.get(role);
            if (available == null || available.isEmpty()) return null;
            int best = available.get(0);
            int bestDelta = Math.abs(best - targetSize);
            for (Integer px : available) {
                int delta = Math.abs(px - targetSize);
                if (delta < bestDelta) {
                    best = px;
                    bestDelta = delta;
                }
            }
            String name = ASSET_DIR + "/" + roleName(role) + "_" + best + ".png";
            try {
                InputStream in = assets.open(name);
                try {
                    return BitmapFactory.decodeStream(in);
                } finally {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable t) {
                return null;
            }
        }

        private static Integer roleKey(String role) {
            if ("icon".equals(role)) return ROLE_ICON;
            if ("round".equals(role)) return ROLE_ROUND;
            if ("bg".equals(role)) return ROLE_BG;
            if ("fg".equals(role)) return ROLE_FG;
            return null;
        }

        private static String roleName(int role) {
            switch (role) {
                case ROLE_ROUND: return "round";
                case ROLE_BG: return "bg";
                case ROLE_FG: return "fg";
                default: return "icon";
            }
        }

        private static Integer parseIntOrNull(String s) {
            try {
                return Integer.valueOf(s);
            } catch (Throwable t) {
                return null;
            }
        }
    }
}
