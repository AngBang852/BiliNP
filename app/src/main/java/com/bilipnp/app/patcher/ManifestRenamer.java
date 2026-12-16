package com.bilipnp.app.patcher;

import com.reandroid.arsc.chunk.xml.AndroidManifestBlock;
import com.reandroid.arsc.chunk.xml.ResXmlAttribute;
import com.reandroid.arsc.chunk.xml.ResXmlElement;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Iterator;

/**
 * 共存版 manifest 改名：只改「包名派生」属性，不动 Java 类名（B 站组件类大量以 tv.danmaku.bili. 开头，
 * 它们是真实 Java package 的类名，改了会找不到组件）。
 *
 * 改：manifest@package、application/组件 taskAffinity、provider authorities、
 *     permission/readPermission/writePermission、自定义 permission 的 name、
 *     <action>/<category> 自定义 name（与 dex 里 tv.danmaku.bili.action.* 同步）、android:process 前缀。
 * 不改：组件 android:name / parentActivityName / manageSpaceActivity / meta-data value 等类名。
 */
public final class ManifestRenamer {
    private ManifestRenamer() {
    }

    /**
     * 与包名无关但全局唯一的 authority 前缀（manifest + dex 同步等长改名）。
     * 2026-12-15 修复：不能改成固定值（之前固定 ProvideX）——那样不同自定义包名（如 tv.danmaku.bil3 与
     * 已安装的 tv.danmaku.bil2）仍会撞 authority（INSTALL_FAILED_CONFLICTING_PROVIDER）。
     * 现在按新包名生成等长变体：[extraAuthorityReplacement] 把末 15 字符换成 newPkg。
     */
    public static final String[] EXTRA_AUTHORITIES = {
            "com.bilibili.biligame.PreDownloadProvider",
            "com.facebook.app.FacebookContentProvider",
            "com.bilibili.lib.accessbridge.BiliAccessContentProvider",
            "com.facebook.katana.provider.PlatformProvider",
    };

    /** base 的等长变体：末 newPkg.length() 个字符替换为 newPkg（随包名唯一；长度不变才能 dex 原地替换）。 */
    public static String extraAuthorityReplacement(String base, String newPkg) {
        if (base.length() <= newPkg.length()) return base;
        return base.substring(0, base.length() - newPkg.length()) + newPkg;
    }

    public static String renameAuthority(String val, String oldPkg, String newPkg) {
        String v = val.replace(oldPkg, newPkg);
        for (String base : EXTRA_AUTHORITIES) {
            v = v.replace(base, extraAuthorityReplacement(base, newPkg));
        }
        return v;
    }

    public static byte[] rename(byte[] rawManifest, String oldPkg, String newPkg) throws IOException {
        AndroidManifestBlock manifest = new AndroidManifestBlock();
        manifest.readBytes(new ByteArrayInputStream(rawManifest));
        int changed = 0;
        for (Iterator<ResXmlElement> it = manifest.recursiveElements(); it.hasNext(); ) {
            ResXmlElement e = it.next();
            String tag = e.getName();
            for (Iterator<ResXmlAttribute> ai = e.getAttributes(); ai.hasNext(); ) {
                ResXmlAttribute a = ai.next();
                String name = a.getName();
                String val = a.getValueAsString();
                if (name == null || val == null) continue;
                // authorities 即使不含旧包名也要处理（FB SDK / PreDownload / AccessBridge 等全局唯一 authority）
                if (!val.contains(oldPkg) && !"authorities".equals(name)) continue;
                String nv = decide(tag, name, val, oldPkg, newPkg);
                if (nv != null && !nv.equals(val)) {
                    a.setValueAsString(nv);
                    changed++;
                }
            }
        }
        manifest.refreshFull();
        return writeManifest(manifest, rawManifest.length + 4096, changed);
    }

    private static String decide(String tag, String attr, String val, String oldPkg, String newPkg) {
        if ("manifest".equals(tag) && "package".equals(attr) && oldPkg.equals(val)) return newPkg;
        if ("authorities".equals(attr)) {
            if (!val.contains(oldPkg)) {
                // 非包名派生的 authority（如 com.bilibili.biligame.PreDownloadProvider / Facebook SDK 的）
                String v = renameAuthority(val, oldPkg, newPkg);
                return v.equals(val) ? null : v;
            }
            return renameAuthority(val, oldPkg, newPkg);
        }
        if ("taskAffinity".equals(attr)) return replacePrefix(val, oldPkg, newPkg);
        if ("permission".equals(attr) || "readPermission".equals(attr) || "writePermission".equals(attr)) {
            return replacePrefix(val, oldPkg, newPkg);
        }
        if ("process".equals(attr)) return replacePrefix(val, oldPkg, newPkg);
        if ("name".equals(attr)) {
            if ("permission".equals(tag) || "uses-permission".equals(tag)
                    || "uses-permission-sdk-23".equals(tag) || "action".equals(tag) || "category".equals(tag)) {
                if (val.startsWith(oldPkg + ".")) return newPkg + val.substring(oldPkg.length());
            }
        }
        return null;
    }

    private static String replacePrefix(String val, String oldPkg, String newPkg) {
        if (val.equals(oldPkg)) return newPkg;
        if (val.startsWith(oldPkg + ".") || val.startsWith(oldPkg + ":")) {
            return newPkg + val.substring(oldPkg.length());
        }
        return null;
    }

    private static byte[] writeManifest(AndroidManifestBlock manifest, int expected, int changed)
            throws IOException {
        File tmp = File.createTempFile("bilipnp-coexist-manifest", ".xml");
        try {
            manifest.writeBytes(tmp);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(expected);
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
            byte[] out = bos.toByteArray();
            System.out.println("manifest renamed attrs=" + changed + " (" + tmp.length() + " bytes)");
            return out;
        } finally {
            try {
                if (!tmp.delete()) tmp.deleteOnExit();
            } catch (Throwable ignored) {
            }
        }
    }
}
