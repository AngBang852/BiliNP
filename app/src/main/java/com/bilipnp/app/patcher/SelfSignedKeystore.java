package com.bilipnp.app.patcher;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 本机自签名证书（免 root 打包方案）。
 *
 * <p>私钥<b>不随 APK 分发</b>：首次打包时在本机生成一对 RSA 2048 密钥 + 一张
 * 自签名 X.509 证书，存进应用私有目录（PKCS12 + 随机口令）。每台设备/每次全新安装
 * 的证书都不同，第三方无法签出「同证书更新」的包。
 *
 * <p>不引入第三方加密库：自签证书只需要一棵固定的 ASN.1 树，用 JDK 自带的
 * {@code KeyPairGenerator + Signature + CertificateFactory} 就够了（参考 SBPlus 的已验证实现）。
 */
public final class SelfSignedKeystore {

    /** 新生成的 keystore 文件名。 */
    public static final String KEYSTORE_NAME = "bilipnp-signing.p12";
    /** 口令文件名。 */
    public static final String PASS_NAME = "bilipnp-signing.pass";
    /** keystore 里的别名。 */
    public static final String ALIAS = "bilipnp";

    private static final int KEY_BITS = 2048;
    private static final long VALIDITY_MS = 20L * 365L * 24L * 3600L * 1000L;
    private static final SecureRandom RND = new SecureRandom();

    private SelfSignedKeystore() {
    }

    /** 一张可用的签名身份：文件 + 口令 + 别名。 */
    public static final class Identity {
        public final File keystore;
        public final String alias;
        public final String storePass;
        public final String keyPass;

        Identity(File keystore, String alias, String storePass, String keyPass) {
            this.keystore = keystore;
            this.alias = alias;
            this.storePass = storePass;
            this.keyPass = keyPass;
        }

        public String describe() {
            return "本机随机证书（" + keystore.getName() + "）";
        }
    }

    /**
     * 取得签名身份：已有随机证书 → 直接复用（自检能读出来才复用）；否则现场生成一张。
     */
    public static Identity obtain(File filesDir) throws Exception {
        if (!filesDir.isDirectory() && !filesDir.mkdirs()) {
            throw new IOException("无法创建目录: " + filesDir);
        }
        File keystore = new File(filesDir, KEYSTORE_NAME);
        File passFile = new File(filesDir, PASS_NAME);
        if (keystore.isFile() && keystore.length() > 0 && passFile.isFile()) {
            String pass = readText(passFile);
            if (pass != null && pass.length() > 0) {
                Identity id = new Identity(keystore, ALIAS, pass, pass);
                try {
                    loadIdentity(id);      // 自检：能读出来才复用
                    return id;
                } catch (Throwable t) {
                    // 文件损坏 / 口令丢失 → 重新生成（旧文件随后被覆盖）
                }
            }
        }
        return create(filesDir, keystore, passFile);
    }

    /** 生成一对新密钥 + 自签证书，落盘为 PKCS12，并做一次"能签能验"的自检。 */
    private static Identity create(File filesDir, File keystore, File passFile) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(KEY_BITS, RND);
        KeyPair kp = kpg.generateKeyPair();

        X509Certificate cert = buildCertificate(kp, "CN=BiliNP Patch, O=BiliNP, C=CN");
        String pass = randomPass();

        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry(ALIAS, kp.getPrivate(), pass.toCharArray(),
                new Certificate[]{cert});

        // 先写临时文件再改名：避免"keystore 写了一半、口令已落盘"的半成品状态。
        File tmp = new File(filesDir, KEYSTORE_NAME + ".tmp");
        OutputStream os = new FileOutputStream(tmp);
        try {
            ks.store(os, pass.toCharArray());
        } finally {
            closeQuietly(os);
        }

        Identity id = new Identity(keystore, ALIAS, pass, pass);
        // 自检 1：重新加载，确认私钥与证书链都在
        loadIdentityFrom(tmp, ALIAS, pass);
        // 自检 2：真签一次、真验一次，确认证书与私钥配对
        selfTest(kp.getPrivate(), cert);

        if (keystore.exists() && !keystore.delete()) {
            throw new IOException("无法替换旧 keystore: " + keystore);
        }
        if (!tmp.renameTo(keystore)) {
            throw new IOException("无法写入 keystore: " + keystore);
        }
        writeText(passFile, pass);
        return id;
    }

    /** 用已有的本机 keystore + pass 文件构造签名身份（PC 侧变体构建 / 诊断用）。 */
    public static Identity load(File keystore, File passFile, String alias) throws Exception {
        String pass = readText(passFile);
        if (pass == null || pass.isEmpty()) throw new IOException("口令文件为空: " + passFile);
        Identity id = new Identity(keystore, alias, pass, pass);
        loadIdentity(id);
        return id;
    }

    /** 读取并校验一个签名身份。 */
    public static void loadIdentity(Identity id) throws Exception {
        loadIdentityFrom(id.keystore, id.alias, id.storePass);
    }

    private static void loadIdentityFrom(File file, String alias, String pass) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        InputStream in = new FileInputStream(file);
        try {
            ks.load(in, pass.toCharArray());
        } finally {
            closeQuietly(in);
        }
        if (!ks.isKeyEntry(alias)) {
            throw new IOException("keystore 里没有别名: " + alias);
        }
        PrivateKey key = (PrivateKey) ks.getKey(alias, pass.toCharArray());
        Certificate[] chain = ks.getCertificateChain(alias);
        if (key == null || chain == null || chain.length == 0) {
            throw new IOException("keystore 缺少私钥或证书链: " + alias);
        }
    }

    /** 用私钥签一段随机数据，再用证书里的公钥验签 —— 保证两者确实配对。 */
    private static void selfTest(PrivateKey key, X509Certificate cert) throws Exception {
        byte[] probe = new byte[32];
        RND.nextBytes(probe);
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(key);
        s.update(probe);
        byte[] sig = s.sign();

        Signature v = Signature.getInstance("SHA256withRSA");
        v.initVerify(cert.getPublicKey());
        v.update(probe);
        if (!v.verify(sig)) {
            throw new IOException("自签证书自检失败：证书公钥与私钥不匹配");
        }
    }

    /** 生成自签名 X.509 证书（手写 DER，不依赖第三方库）。 */
    private static X509Certificate buildCertificate(KeyPair kp, String dn) throws Exception {
        long now = System.currentTimeMillis();
        long notBefore = now - 24L * 3600L * 1000L;   // 回拨一天，容忍设备时钟偏差
        long notAfter = now + VALIDITY_MS;

        byte[] serial = new BigInteger(63, RND).add(BigInteger.ONE).toByteArray(); // 正数

        byte[] tbs = derSeq(
                derExplicit(0, derInt(2)),                 // version: v3
                derTLV(0x02, serial),                      // serialNumber
                algorithmIdentifier(),                      // signature
                distinguishedName(dn),                      // issuer
                derSeq(derUtcTime(notBefore), derUtcTime(notAfter)),
                distinguishedName(dn),                      // subject
                subjectPublicKeyInfo(kp));                  // subjectPublicKeyInfo

        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(kp.getPrivate());
        signer.update(tbs);
        byte[] sig = signer.sign();

        byte[] certDer = derSeq(tbs, algorithmIdentifier(), derBitString(sig));
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certDer));
    }

    // ───────────────────────── ASN.1 / DER ─────────────────────────

    /** 1.2.840.113549.1.1.1 (rsaEncryption) */
    private static final byte[] OID_RSA = {
            0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x01};
    /** 1.2.840.113549.1.1.11 (sha256WithRSAEncryption) */
    private static final byte[] OID_SHA256_RSA = {
            0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B};
    /** 2.5.4.3 (commonName) */
    private static final byte[] OID_CN = {0x55, 0x04, 0x03};
    /** 2.5.4.10 (organizationName) */
    private static final byte[] OID_O = {0x55, 0x04, 0x0A};
    /** 2.5.4.6 (countryName) */
    private static final byte[] OID_C = {0x55, 0x04, 0x06};

    private static byte[] algorithmIdentifier() {
        return derSeq(derTLV(0x06, OID_SHA256_RSA), new byte[]{0x05, 0x00});
    }

    /** 解析 "CN=xxxx" 这样的简易 DN（只支持 CN/O/C，够用即可）。 */
    private static byte[] distinguishedName(String dn) {
        List<byte[]> rdns = new ArrayList<byte[]>();
        for (String part : dn.split(",")) {
            String p = part.trim();
            int eq = p.indexOf('=');
            if (eq <= 0) continue;
            String k = p.substring(0, eq).trim().toUpperCase(Locale.US);
            String v = p.substring(eq + 1).trim();
            byte[] oid;
            if ("CN".equals(k)) oid = OID_CN;
            else if ("O".equals(k)) oid = OID_O;
            else if ("C".equals(k)) oid = OID_C;
            else continue;
            rdns.add(derSet(derSeq(derTLV(0x06, oid),
                    derTLV(0x0C, v.getBytes(StandardCharsets.UTF_8)))));   // UTF8String
        }
        return derSeq(rdns.toArray(new byte[0][]));
    }

    private static byte[] subjectPublicKeyInfo(KeyPair kp) {
        RSAPublicKey pub = (RSAPublicKey) kp.getPublic();
        byte[] rsaKey = derSeq(derTLV(0x02, pub.getModulus().toByteArray()),
                derTLV(0x02, pub.getPublicExponent().toByteArray()));
        byte[] alg = derSeq(derTLV(0x06, OID_RSA), new byte[]{0x05, 0x00});
        return derSeq(alg, derBitString(rsaKey));
    }

    private static byte[] derUtcTime(long millis) throws Exception {
        SimpleDateFormat f = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return derTLV(0x17, f.format(new Date(millis)).getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] derInt(int v) {
        return derTLV(0x02, BigInteger.valueOf(v).toByteArray());
    }

    private static byte[] derBitString(byte[] data) {
        byte[] v = new byte[data.length + 1];
        v[0] = 0;                                  // 未使用位数
        System.arraycopy(data, 0, v, 1, data.length);
        return derTLV(0x03, v);
    }

    private static byte[] derSeq(byte[]... parts) {
        return derTLV(0x30, concat(parts));
    }

    private static byte[] derSet(byte[]... parts) {
        return derTLV(0x31, concat(parts));
    }

    private static byte[] derExplicit(int tag, byte[] inner) {
        return derTLV(0xA0 | tag, inner);
    }

    private static byte[] derTLV(int tag, byte[] value) {
        byte[] len = derLength(value.length);
        byte[] out = new byte[1 + len.length + value.length];
        out[0] = (byte) tag;
        System.arraycopy(len, 0, out, 1, len.length);
        System.arraycopy(value, 0, out, 1 + len.length, value.length);
        return out;
    }

    private static byte[] derLength(int n) {
        if (n < 0x80) return new byte[]{(byte) n};
        int bytes = n <= 0xFF ? 1 : n <= 0xFFFF ? 2 : n <= 0xFFFFFF ? 3 : 4;
        byte[] out = new byte[bytes + 1];
        out[0] = (byte) (0x80 | bytes);
        for (int i = 0; i < bytes; i++) {
            out[bytes - i] = (byte) ((n >>> (8 * i)) & 0xFF);
        }
        return out;
    }

    private static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    // ───────────────────────── 小工具 ─────────────────────────

    private static String randomPass() {
        byte[] b = new byte[32];
        RND.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String readText(File f) {
        try {
            InputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[(int) Math.min(f.length(), 4096)];
                int n = in.read(buf);
                if (n <= 0) return null;
                return new String(buf, 0, n, StandardCharsets.UTF_8).trim();
            } finally {
                closeQuietly(in);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeText(File f, String text) throws Exception {
        FileOutputStream os = new FileOutputStream(f);
        try {
            os.write(text.getBytes(StandardCharsets.UTF_8));
            os.flush();
        } finally {
            closeQuietly(os);
        }
        try {
            f.setReadable(false, false);
            f.setReadable(true, true);
            f.setWritable(false, false);
            f.setWritable(true, true);
        } catch (Throwable ignored) {
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Throwable ignored) {
        }
    }
}
