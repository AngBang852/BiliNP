package com.bilipnp.app.patch;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 免 root 打包模式的引导器（**纯 Java**，刻意不依赖 Kotlin 标准库）。
 *
 * <h3>为什么需要它</h3>
 * 补丁模式把模块 dex 追加进宿主 APK，模块类因此和宿主共用同一个 ClassLoader：
 * <ul>
 *   <li>模块自带的 kotlin/androidx/material 会解析到**宿主**的（被 R8 裁过）副本 →
 *       `NoSuchMethodError: Intrinsics.checkNotNullParameter`；</li>
 *   <li>R8 混淆后的短名会和宿主自己的短名撞车 →
 *       `VerifyError: attempts to sub-type erroneous class ...`。</li>
 * </ul>
 *
 * <h3>做法</h3>
 * 打包器把模块 dex 额外放进 `assets/bilipnp/module*.dex`。这里把它解到私有目录
 * （**只读**，Android 14+ 拒绝加载可写 dex），用 {@link ChildFirstLoader} 加载：
 * <ul>
 *   <li>宿主/框架包（`android.*`、`java.*`、`tv.danmaku.*`、`com.bilibili.*` …）先问宿主；</li>
 *   <li>其余（`com.bilipnp.*`、`kotlin.*`、`androidx.*`、material …）先问模块自己的 dex。</li>
 * </ul>
 * 关键点：模块类必须由**这个** loader 定义（`findClass`），这样它后续的引用解析也走
 * 同一套子优先逻辑；如果先把类交给 DexClassLoader 再用普通 ClassLoader 包一层，
 * 类的 defining loader 仍是 DexClassLoader（父优先），子优先就失效了（实测踩过）。
 */
public final class PatchBootstrap {

    private static final String TAG = "BiliNP-Patch";
    private static final String RUNTIME_CLASS = "com.bilipnp.app.patch.PatchRuntime";

    /** 宿主与系统框架：这些一律交给宿主的 ClassLoader（父优先）。 */
    private static final List<String> PARENT_FIRST = Arrays.asList(
            "java.", "javax.", "android.", "dalvik.", "sun.", "libcore.",
            "org.json.", "org.w3c.", "org.xml.", "junit.",
            "tv.danmaku.", "com.bilibili.", "com.bapis.", "com.mall.", "video.biz.",
            "kntr.", "com.opensource.svgaplayer.", "com.facebook.", "com.tencent."
    );

    private static volatile boolean started = false;

    private PatchBootstrap() {
    }

    /** @return true = 模块已启动 */
    public static boolean start(Context ctx) {
        if (started) return true;
        synchronized (PatchBootstrap.class) {
            if (started) return true;
            try {
                ClassLoader host = PatchBootstrap.class.getClassLoader();
                File dexDir = new File(ctx.getFilesDir(), "bilipnp/runtime-dex");
                if (!dexDir.isDirectory() && !dexDir.mkdirs()) {
                    Log.e(TAG, "cannot create " + dexDir);
                    return false;
                }
                List<File> dexFiles = extractModuleDex(ctx, dexDir);
                if (dexFiles.isEmpty()) {
                    Log.e(TAG, "no module dex in assets (repack with newer patcher?)");
                    return false;
                }
                StringBuilder path = new StringBuilder();
                for (File f : dexFiles) {
                    if (path.length() > 0) path.append(File.pathSeparator);
                    path.append(f.getAbsolutePath());
                }
                ChildFirstLoader loader = new ChildFirstLoader(path.toString(), dexDir.getAbsolutePath(), ctx.getApplicationInfo().nativeLibraryDir, host);
                Class<?> runtime = Class.forName(RUNTIME_CLASS, true, loader);
                Object instance = runtime.getField("INSTANCE").get(null);
                Method bootstrap = runtime.getMethod("bootstrap", Context.class);
                Object r = bootstrap.invoke(instance, ctx);
                boolean ok = Boolean.TRUE.equals(r);
                Log.i(TAG, "bootstrap via isolated loader ok=" + ok
                        + " runtimeCL=" + runtime.getClassLoader().getClass().getName());
                if (ok) started = true;
                return ok;
            } catch (Throwable t) {
                Log.e(TAG, "isolated bootstrap failed", t);
                return false;
            }
        }
    }

    /** 子优先的 DexClassLoader：自己就是定义模块类的 loader，引用解析也走同一套规则。 */
    private static final class ChildFirstLoader extends dalvik.system.DexClassLoader {
        private final ClassLoader host;

        ChildFirstLoader(String dexPath, String optimizedDir, String nativeLibDir, ClassLoader host) {
            // nativeLibDir 必须带上：模块自己的 System.loadLibrary("bilipnp_patch") 走的是
            // 这个 loader 的 nativeLibraryDirectories，传 null 会 UnsatisfiedLinkError。
            super(dexPath, optimizedDir, nativeLibDir, host);
            this.host = host;
        }

        private static boolean parentFirst(String name) {
            for (String p : PARENT_FIRST) {
                if (name.startsWith(p)) return true;
            }
            return false;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (parentFirst(name)) return super.loadClass(name, resolve);
            synchronized (this) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    try {
                        c = findClass(name);
                    } catch (ClassNotFoundException e) {
                        c = super.loadClass(name, resolve);
                    }
                }
                if (resolve) resolveClass(c);
                return c;
            }
        }
    }

    /** 把 assets/bilipnp/module*.dex 解到私有目录（内容不变则跳过），并置为只读。 */
    private static List<File> extractModuleDex(Context ctx, File dexDir) {
        List<File> out = new ArrayList<File>();
        String[] names = new String[]{"module.dex", "module2.dex", "module3.dex", "module4.dex"};
        long apkStamp = new File(ctx.getApplicationInfo().sourceDir).lastModified();
        for (String n : names) {
            InputStream in = null;
            try {
                in = ctx.getAssets().open("bilipnp/" + n);
            } catch (IOException e) {
                break; // 没有这个分片了
            }
            try {
                File dst = new File(dexDir, n);
                if (dst.length() > 0 && dst.lastModified() >= apkStamp) {
                    dst.setReadOnly();
                    out.add(dst);
                    continue;
                }
                File tmp = new File(dexDir, n + ".tmp");
                FileOutputStream fos = new FileOutputStream(tmp);
                try {
                    byte[] buf = new byte[64 * 1024];
                    int r;
                    while ((r = in.read(buf)) > 0) fos.write(buf, 0, r);
                } finally {
                    try { fos.close(); } catch (Throwable ignored) { }
                }
                if (dst.exists() && !dst.delete()) Log.w(TAG, "cannot replace " + dst);
                if (!tmp.renameTo(dst)) {
                    Log.w(TAG, "rename failed " + tmp);
                    continue;
                }
                dst.setReadOnly(); // Android 14+ 拒绝加载可写的 dex 文件
                out.add(dst);
            } catch (IOException e) {
                Log.w(TAG, "extract " + n + " failed: " + e.getMessage());
                break;
            } finally {
                try { in.close(); } catch (Throwable ignored) { }
            }
        }
        return out;
    }
}

