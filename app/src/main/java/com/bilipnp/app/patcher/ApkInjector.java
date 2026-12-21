package com.bilipnp.app.patcher;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * APK 注入核心（免 root 打包方案）—— 纯 Java，可在 PC 上跑测试。
 *
 * <p>做法：把运行时整包注入 APK，再走本模块已验证的重打包与签名流程：
 * <ol>
 *   <li>改写 manifest（见 {@link ManifestPatcher}）：插入自启动 provider；</li>
 *   <li>按<b>原条目顺序</b>逐个复制原 APK 的全部条目，替换 manifest；</li>
 *   <li>追加宿主运行时：模块自己的 {@code classes*.dex}（改名接在宿主 dex 之后）
 *       + 原生库（libbilipnp_patch.so / liblsplant.so / libdexkit.so）。</li>
 * </ol>
 *
 * <p><b>为什么必须自己拼 ZIP</b>：{@code java.util.zip.ZipOutputStream} 对条目名判重
 * （重名直接 ZipException），而真实 APK 里有大量同名条目（本机 B 站 9.21.0 实测 1939 组，
 * ZIP 规范允许、资源表按偏移引用）。所以必须走 {@link ApkZipWriter} 按条目序列写。
 *
 * <p><b>为什么不做 ZIP64</b>：B 站 9.21.0 约 253MB / 2.4 万条目，远低于 4GB / 65535 的上限；
 * 超出时写入器会主动抛异常而不是静默写坏。
 */
public final class ApkInjector {

    private ApkInjector() {
    }

    /**
     * 执行注入：读入 {@code baseApk}，产出未签名的 {@code outApk}。
     *
     * @param baseApk      官方原版 APK
     * @param outApk       输出（未签名）
     * @param newManifest  已改好的二进制 AndroidManifest.xml
     * @param runtimeDexes 待追加的运行时 dex 文件（按顺序命名成 classesN.dex）
     * @param nativeLibs   待注入的原生库：APK 内路径（如 lib/arm64-v8a/liblsplant.so）→ 本地文件
     */
    public static void inject(File baseApk, File outApk, byte[] newManifest,
                              List<File> runtimeDexes, Map<String, File> nativeLibs)
            throws IOException {
        inject(baseApk, outApk, newManifest, runtimeDexes, nativeLibs,
                java.util.Collections.<String, File>emptyMap());
    }

    /**
     * 带「替换已有条目」的注入（共存版改名用）：replaceEntries 里的条目（如改名后的 classes*.dex、
     * resources.arsc、lib*.so）在按原顺序复制时用替换文件写入（STORED + 对齐）。
     */
    public static void inject(File baseApk, File outApk, byte[] newManifest,
                              List<File> runtimeDexes, Map<String, File> nativeLibs,
                              Map<String, File> replaceEntries)
            throws IOException {
        final List<String> dexNames = nextDexNames(baseApk, runtimeDexes.size());
        ZipFile zf = new ZipFile(baseApk);
        ApkZipWriter zw = new ApkZipWriter(outApk);
        boolean manifestWritten = false;
        Set<String> remainingLibs = new LinkedHashSet<String>(nativeLibs.keySet());
        try {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String name = e.getName();

                if ("AndroidManifest.xml".equals(name)) {
                    if (manifestWritten) continue;
                    putStoredBytes(zw, name, newManifest, 4);
                    manifestWritten = true;
                    continue;
                }
                if (replaceEntries != null && replaceEntries.containsKey(name)) {
                    putStoredFile(zw, name, replaceEntries.get(name), alignmentFor(name));
                    continue;
                }
                if (nativeLibs.containsKey(name)) {
                    // 同名 .so 存在时替换成我们的（B 站原包没有 liblsplant/libdexkit/libbilipnp_patch）
                    putStoredFile(zw, name, nativeLibs.get(name), 4096);
                    remainingLibs.remove(name);
                    continue;
                }
                if (e.isDirectory()) {
                    zw.putStored(name, 0, 0, 1, EMPTY);
                    continue;
                }
                InputStream in = zf.getInputStream(e);
                try {
                    zw.putEntry(e, in, alignmentFor(name));
                } finally {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (!manifestWritten) {
                putStoredBytes(zw, "AndroidManifest.xml", newManifest, 4);
            }
            for (String name : remainingLibs) {
                putStoredFile(zw, name, nativeLibs.get(name), 4096);
            }
            // 2026-12-20：模块 dex 同时以 **assets 形式**再放一份。
            //   patch 模式改用独立 DexClassLoader 加载这份拷贝（见 PatchBootstrap）：
            //   如果继续只塞进 classesN.dex，DexClassLoader 在同一个 APK 里 findClass 会
            //   先命中宿主自己的同名/同短名类，子优先形同虚设。
            for (int i = 0; i < runtimeDexes.size(); i++) {
                String assetName = i == 0 ? "assets/bilipnp/module.dex"
                        : "assets/bilipnp/module" + (i + 1) + ".dex";
                putStoredFile(zw, assetName, runtimeDexes.get(i), 4);
            }
            for (int i = 0; i < runtimeDexes.size(); i++) {
                putStoredFile(zw, dexNames.get(i), runtimeDexes.get(i), 4);
            }
            zw.close();
        } catch (IOException ioe) {
            try {
                zw.close();
            } catch (Throwable ignored) {
            }
            throw ioe;
        } finally {
            try {
                zf.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 读 APK 内某个条目的全部字节。 */
    public static byte[] readEntry(File apk, String name) throws IOException {
        ZipFile zf = new ZipFile(apk);
        try {
            ZipEntry e = zf.getEntry(name);
            if (e == null) return null;
            InputStream in = zf.getInputStream(e);
            try {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(
                        (int) Math.max(1024, e.getSize()));
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                return bos.toByteArray();
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        } finally {
            try {
                zf.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 找出接在宿主现有 dex 之后的一组可用 {@code classesN.dex} 名字。 */
    public static List<String> nextDexNames(File apk, int count) throws IOException {
        int max = 0;
        Set<String> existing = new LinkedHashSet<String>();
        ZipFile zf = new ZipFile(apk);
        try {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                existing.add(n);
                if (!n.endsWith(".dex") || n.contains("/")) continue;
                if ("classes.dex".equals(n)) {
                    max = Math.max(max, 1);
                } else if (n.startsWith("classes")) {
                    String num = n.substring("classes".length(), n.length() - 4);
                    try {
                        max = Math.max(max, Integer.parseInt(num));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        } finally {
            try {
                zf.close();
            } catch (Throwable ignored) {
            }
        }
        List<String> names = new ArrayList<String>(count);
        int next = max + 1;
        while (names.size() < count) {
            String candidate = "classes" + next + ".dex";
            if (!existing.contains(candidate)) names.add(candidate);
            next++;
        }
        return names;
    }

    /** 判断 APK 是否已包含哔哩NP补丁原生库（快速幂等检查）。 */
    public static boolean looksPatched(File apk) {
        ZipFile zf = null;
        try {
            zf = new ZipFile(apk);
            return zf.getEntry("lib/arm64-v8a/libbilipnp_patch.so") != null;
        } catch (IOException e) {
            return false;
        } finally {
            if (zf != null) {
                try {
                    zf.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    static void putStoredFile(ApkZipWriter zw, String name, File f, int alignment)
            throws IOException {
        long size = f.length();
        CRC32 crc = new CRC32();
        InputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) crc.update(buf, 0, n);
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
        in = new FileInputStream(f);
        try {
            zw.putStored(name, crc.getValue(), size, alignment, in);
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void putStoredBytes(ApkZipWriter zw, String name, byte[] data, int alignment)
            throws IOException {
        CRC32 crc = new CRC32();
        crc.update(data, 0, data.length);
        zw.putStored(name, crc.getValue(), data.length, alignment,
                new java.io.ByteArrayInputStream(data));
    }

    private static final InputStream EMPTY = new InputStream() {
        @Override
        public int read() {
            return -1;
        }
    };

    /** {@code .so} 页对齐；{@code .dex} / {@code resources.arsc} 4 字节对齐。 */
    static int alignmentFor(String name) {
        if (name.endsWith(".so")) return 4096;
        return 4;
    }
}
