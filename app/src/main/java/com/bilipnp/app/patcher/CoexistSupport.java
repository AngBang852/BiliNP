package com.bilipnp.app.patcher;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Adler32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 共存版（改包名）预处理：与 PC 侧 CoexistCli 同一套规则，供设备端 PatchEngine 在「构建共存版」开关打开时调用。
 *
 * 同长度 15 字符包名原地替换（tv.danmaku.bili → 例如 tv.danmaku.bil2）：
 *  - dex：全量 UTF-8 等长替换 + EXTRA_AUTHORITIES 前缀替换，重算 SHA-1/Adler32；
 *  - resources.arsc：只替换独立包名字符串项（后随 NUL）与包名头 UTF-16 字段（不动类名字符串）；
 *  - lib/*.so：等长替换包名字符串；
 *  - AndroidManifest.xml：ManifestRenamer 精准改包名派生属性（不动类名）。
 */
public final class CoexistSupport {

    public static final String OFFICIAL_PACKAGE = "tv.danmaku.bili";
    /** 设备端「构建共存版」使用的目标包名（与官方 15 字符等长，原地替换）。 */
    public static final String COEXIST_PACKAGE = "tv.danmaku.bil2";

    public static final class Result {
        public final byte[] manifest;
        public final Map<String, File> replacements;
        public final int skippedRawAssets;

        Result(byte[] manifest, Map<String, File> replacements, int skippedRawAssets) {
            this.manifest = manifest;
            this.replacements = replacements;
            this.skippedRawAssets = skippedRawAssets;
        }
    }

    private CoexistSupport() {
    }

    /**
     * 准备改名后的 manifest 与需替换的条目文件（写入 workDir/coexist-repl/）。
     * 之后由 PatchEngine 调 ManifestPatcher.patchManifest(manifest, newPkg) 并 ApkInjector.inject(..., replacements)。
     */
    public static Result prepare(File hostApk, File workDir, String newPkg) throws Exception {
        if (newPkg.length() != OFFICIAL_PACKAGE.length()
                || !newPkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) {
            throw new IllegalArgumentException("共存包名必须是与 " + OFFICIAL_PACKAGE
                    + " 等长（15 个 ASCII 字符）的合法包名（每段字母开头）: " + newPkg);
        }
        final byte[] oldB = OFFICIAL_PACKAGE.getBytes(StandardCharsets.US_ASCII);
        final byte[] newB = newPkg.getBytes(StandardCharsets.US_ASCII);
        final byte[] old16 = utf16(oldB);
        final byte[] new16 = utf16(newB);
        File replDir = new File(workDir, "coexist-repl");
        if (!replDir.isDirectory() && !replDir.mkdirs()) throw new IOException("mkdir " + replDir);

        Map<String, File> replace = new LinkedHashMap<>();
        int skippedAssets = 0;
        ZipFile zf = new ZipFile(hostApk);
        try {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String name = e.getName();
                if (e.isDirectory() || "AndroidManifest.xml".equals(name)) continue;
                boolean isDex = name.matches("classes\\d*\\.dex");
                boolean isArsc = "resources.arsc".equals(name);
                boolean isSo = name.startsWith("lib/") && name.endsWith(".so");
                boolean isRaw = name.startsWith("res/raw/") || name.startsWith("assets/");
                if (!(isDex || isArsc || isSo || isRaw)) continue;
                byte[] data = readAll(zf.getInputStream(e));
                byte[] mod = data;
                boolean changed = false;
                if (isDex || isSo || isRaw) {
                    byte[] a = replaceBytes(mod, oldB, newB);
                    if (a != null) { mod = a; changed = true; }
                }
                if (isDex) {
                    for (String base : ManifestRenamer.EXTRA_AUTHORITIES) {
                        String repl = ManifestRenamer.extraAuthorityReplacement(base, newPkg);
                        byte[] eb = replaceBytes(mod, base.getBytes(StandardCharsets.US_ASCII),
                                repl.getBytes(StandardCharsets.US_ASCII));
                        if (eb != null) { mod = eb; changed = true; }
                    }
                }
                if (isArsc) {
                    byte[] b = replaceStandaloneNul(mod, oldB, newB);
                    if (b != null) { mod = b; changed = true; }
                    byte[] c = replaceBytes(mod, old16, new16);
                    if (c != null) { mod = c; changed = true; }
                }
                if (!changed) continue;
                // raw/assets 只改写可严格按 UTF-8 解码的文本；二进制资源保持原样并计数，
                // 由 PatchEngine 明确中止构建，避免生成仍引用官方包名的共存包。
                if (isRaw && !isSafeText(mod)) { skippedAssets++; continue; }
                if (isDex) mod = fixDexChecksums(mod);
                File f = new File(replDir, name.replace('/', '_'));
                writeFile(f, mod);
                replace.put(name, f);
            }
        } finally {
            zf.close();
        }
        byte[] rawManifest = ApkInjector.readEntry(hostApk, "AndroidManifest.xml");
        if (rawManifest == null) throw new IOException("host missing AndroidManifest.xml");
        byte[] renamedManifest = ManifestRenamer.rename(rawManifest, OFFICIAL_PACKAGE, newPkg);
        return new Result(renamedManifest, replace, skippedAssets);
    }

    private static byte[] utf16(byte[] ascii) {
        byte[] r = new byte[ascii.length * 2];
        for (int i = 0; i < ascii.length; i++) r[i * 2] = ascii[i];
        return r;
    }

    /** 严格 UTF-8 文本判定：拒绝 NUL 与非法编码，避免把二进制资源当文本改写。 */
    private static boolean isSafeText(byte[] data) {
        for (byte b : data) if (b == 0) return false;
        try {
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            decoder.decode(ByteBuffer.wrap(data));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    private static byte[] replaceBytes(byte[] src, byte[] find, byte[] repl) {
        if (find.length != repl.length) throw new IllegalArgumentException("length mismatch");
        byte[] out = null;
        int from = 0;
        while (true) {
            int i = indexOf(src, find, from);
            if (i < 0) break;
            if (out == null) out = src.clone();
            System.arraycopy(repl, 0, out, i, repl.length);
            from = i + find.length;
        }
        return out;
    }

    /** 只替换独立字符串（后面紧跟 NUL）——防误伤 resources.arsc 里 tv.danmaku.bili.widget.* 类名字符串。 */
    private static byte[] replaceStandaloneNul(byte[] src, byte[] find, byte[] repl) {
        byte[] out = null;
        int from = 0;
        while (true) {
            int i = indexOf(src, find, from);
            if (i < 0) break;
            if (i + find.length < src.length && src[i + find.length] == 0) {
                if (out == null) out = src.clone();
                System.arraycopy(repl, 0, out, i, repl.length);
            }
            from = i + find.length;
        }
        return out;
    }

    private static int indexOf(byte[] hay, byte[] needle, int from) {
        outer:
        for (int i = from; i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static byte[] fixDexChecksums(byte[] d) throws Exception {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        sha1.update(d, 32, d.length - 32);
        byte[] sig = sha1.digest();
        System.arraycopy(sig, 0, d, 12, 20);
        Adler32 ad = new Adler32();
        ad.update(d, 12, d.length - 12);
        long v = ad.getValue();
        d[8] = (byte) v;
        d[9] = (byte) (v >> 8);
        d[10] = (byte) (v >> 16);
        d[11] = (byte) (v >> 24);
        return d;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }

    private static void writeFile(File f, byte[] data) throws IOException {
        FileOutputStream os = new FileOutputStream(f);
        try {
            os.write(data);
        } finally {
            os.close();
        }
    }
}
