package com.bilipnp.app.patcher;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;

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
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 「纯净图标」：把被注入 APK 的桌面图标换成一张干净的自绘图标（2026-12-25）。
 *
 * <p><b>做法：只换图片条目，不碰 resources.arsc、也不自己写 AXML。</b>
 *
 * <p>B 站 9.25 的桌面图标是<b>自适应图标</b>：
 * <pre>
 *   android:icon 0x7f0e0058 ─┬─ res/*.png ×6（旧版启动器用的整体图标）
 *                            └─ res/BWP.xml（&lt;adaptive-icon&gt;）
 *                                 ├─ background → 5 张 PNG
 *                                 └─ foreground → 5 张 PNG
 * </pre>
 * 所以按层替换 PNG 即可：背景铺满 #FB7299、前景画安全区内的白色播放三角，
 * 旧版启动器用的那 6 张整体图则直接画成「粉底 + 三角」。
 *
 * <p><b>为什么不用「把图标 XML 换成自制 vector」这条路</b>（本会话真机踩过）：
 * 手写的二进制 AXML 里 android 属性是<b>按资源 ID</b> 解析的，缺了属性 ID 就会在
 * {@code DrawableInflater} 里抛
 * {@code Binary XML file line #2<vector> tag requires viewportWidth > 0} ——
 * 图标直接变成系统默认图。改 PNG 不需要编译 AXML，零解析风险。
 */
public final class IconPurifier {

    private static final String NS_ANDROID = "http://schemas.android.com/apk/res/android";

    /** 底色（B 站粉）与前景色。 */
    private static final int COLOR_BG = 0xFFFB7299;
    private static final int COLOR_FG = Color.WHITE;

    /** 画布基准尺寸：vector 时代的 108 单位画布，前景三角落在安全区（18..90）内。 */
    private static final float CANVAS = 108f;

    private IconPurifier() {
    }

    /** 每张图层要画成什么。 */
    private enum Art {
        /** 自适应图标的 background 层：满幅纯色。 */
        BACKGROUND,
        /** 自适应图标的 foreground 层：透明底 + 白色三角。 */
        FOREGROUND,
        /** 旧版启动器用的整体图标：纯色底 + 白色三角。 */
        COMPOSED,
    }

    /**
     * 解析图标条目并生成替换图片。
     *
     * @return APK 内条目名 → 替换文件；解析不出图标时返回空表（调用方照常打包，图标保持原样）
     */
    public static Map<String, File> prepare(File baseApk, File workDir) throws IOException {
        byte[] manifestBytes = ApkInjector.readEntry(baseApk, "AndroidManifest.xml");
        byte[] rawTable = ApkInjector.readEntry(baseApk, "resources.arsc");
        if (manifestBytes == null || rawTable == null) return Collections.emptyMap();

        List<Integer> iconIds = iconResourceIds(manifestBytes);
        if (iconIds.isEmpty()) return Collections.emptyMap();

        TableBlock table = new TableBlock();
        table.readBytes(new ByteArrayInputStream(rawTable));

        // 条目名 → 画法；先收集全部再统一出图（背景/前景层可能被 icon 与 roundIcon 共用）。
        Map<String, Art> jobs = new LinkedHashMap<String, Art>();
        for (Integer id : iconIds) {
            if (id == null || id == 0) continue;
            for (String path : filePaths(table, id)) {
                if (isXml(path)) {
                    collectLayers(baseApk, table, path, jobs);
                } else if (isRaster(path)) {
                    putIfAbsent(jobs, path, Art.COMPOSED);
                }
            }
        }
        if (jobs.isEmpty()) return Collections.emptyMap();

        File dir = new File(workDir, "clean-icon");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("无法创建图标临时目录: " + dir);
        }

        Map<String, File> out = new LinkedHashMap<String, File>();
        int index = 0;
        for (Map.Entry<String, Art> job : jobs.entrySet()) {
            String path = job.getKey();
            int size = rasterSize(baseApk, path);
            File target = new File(dir, "icon_" + (index++) + ".png");
            writeFile(target, rasterPng(size, job.getValue()));
            out.put(path, target);
        }
        return out;
    }

    /** 自适应图标 XML：把 background / foreground 指向的层图片登记进来。 */
    private static void collectLayers(File baseApk, TableBlock table, String xmlPath, Map<String, Art> jobs) {
        byte[] xml = null;
        try {
            xml = ApkInjector.readEntry(baseApk, xmlPath);
        } catch (Throwable ignored) {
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
        Iterator<ResXmlElement> it = root.getElements();
        while (it != null && it.hasNext()) {
            ResXmlElement child = it.next();
            if (child == null) continue;
            String name = child.getName();
            Art art;
            if ("background".equals(name)) {
                art = Art.BACKGROUND;
            } else if ("foreground".equals(name)) {
                art = Art.FOREGROUND;
            } else {
                continue;
            }
            ResXmlAttribute drawable = child.searchAttribute(NS_ANDROID, "drawable");
            if (drawable == null || drawable.getValueType() != ValueType.REFERENCE) continue;
            for (String layerPath : filePaths(table, drawable.getData())) {
                if (isRaster(layerPath)) putIfAbsent(jobs, layerPath, art);
            }
        }
    }

    /** 资源 ID → APK 内文件路径（同一资源可能有多套密度）。 */
    private static Set<String> filePaths(TableBlock table, int resourceId) {
        Set<String> out = new LinkedHashSet<String>();
        ResourceEntry entry;
        try {
            entry = table.getResource(resourceId);
        } catch (Throwable ignored) {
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
                } catch (Throwable ignored) {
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

    private static void putIfAbsent(Map<String, Art> jobs, String path, Art art) {
        if (!jobs.containsKey(path)) jobs.put(path, art);
    }

    /** 从 manifest 里读 {@code android:icon} / {@code android:roundIcon} 的资源 ID。 */
    private static List<Integer> iconResourceIds(byte[] manifestBytes) throws IOException {
        List<Integer> ids = new ArrayList<Integer>(2);
        AndroidManifestBlock manifest = new AndroidManifestBlock();
        manifest.readBytes(new ByteArrayInputStream(manifestBytes));
        ResXmlElement root = manifest.getDocumentElement();
        if (root == null) return ids;
        for (Object o : root.listElements("application")) {
            ResXmlElement application = (ResXmlElement) o;
            addReferenceId(application, "icon", ids);
            addReferenceId(application, "roundIcon", ids);
            break;
        }
        return ids;
    }

    private static void addReferenceId(ResXmlElement application, String name, List<Integer> out) {
        ResXmlAttribute attr = application.searchAttribute(NS_ANDROID, name);
        if (attr == null) return;
        if (attr.getValueType() != ValueType.REFERENCE) return;
        int id = attr.getData();
        if (id != 0 && !out.contains(id)) out.add(id);
    }

    private static boolean isXml(String path) {
        return path.endsWith(".xml");
    }

    private static boolean isRaster(String path) {
        String p = path.toLowerCase(java.util.Locale.US);
        return p.endsWith(".png") || p.endsWith(".webp") || p.endsWith(".jpg") || p.endsWith(".jpeg");
    }

    /** 原始图片的像素边长（读不出就退回目录密度档位），上限 1024，避免被启动器放大后发虚。 */
    private static int rasterSize(File baseApk, String path) {
        int size = 0;
        try {
            byte[] original = ApkInjector.readEntry(baseApk, path);
            if (original != null) {
                android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeByteArray(original, 0, original.length, options);
                size = Math.max(options.outWidth, options.outHeight);
            }
        } catch (Throwable ignored) {
        }
        if (size <= 0) size = densityOf(path);
        return Math.max(24, Math.min(size, 1024));
    }

    private static int densityOf(String path) {
        String p = path.toLowerCase(java.util.Locale.US);
        if (p.contains("-xxxhdpi")) return 192;
        if (p.contains("-xxhdpi")) return 144;
        if (p.contains("-xhdpi")) return 96;
        if (p.contains("-hdpi")) return 72;
        if (p.contains("-mdpi")) return 48;
        if (p.contains("-ldpi")) return 36;
        return 192;
    }

    /** 按画法出图（PNG 字节）。 */
    static byte[] rasterPng(int size, Art art) {
        int px = Math.max(24, size);
        Bitmap bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        float unit = px / CANVAS;
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (art != Art.FOREGROUND) {
            // 背景层 / 整体图标：铺满底色（自适应图标由启动器自己裁形状，满幅才不会出现双层圆角）。
            paint.setColor(COLOR_BG);
            canvas.drawRect(0f, 0f, px, px, paint);
        }
        Path triangle = new Path();
        triangle.moveTo(40f * unit, 30f * unit);
        triangle.lineTo(76f * unit, 54f * unit);
        triangle.lineTo(40f * unit, 78f * unit);
        triangle.close();
        paint.setColor(COLOR_FG);
        canvas.drawPath(triangle, paint);
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(4096);
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer);
        bitmap.recycle();
        return buffer.toByteArray();
    }

    private static void writeFile(File target, byte[] bytes) throws IOException {
        OutputStream out = new FileOutputStream(target);
        try {
            out.write(bytes);
        } finally {
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
