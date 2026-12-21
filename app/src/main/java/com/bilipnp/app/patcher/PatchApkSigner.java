package com.bilipnp.app.patcher;

import com.android.apksig.ApkSigner;

import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

/**
 * APK 签名（v1 + v2 + v3）。
 *
 * <p>用 Android SDK 官方 apksig 库（{@code libs/apksig-only.jar}，从 build-tools 剥离，不依赖 conscrypt）。
 * 输入与输出用不同文件：避免把 250MB+ 的 APK in-place 签名时整个读进内存。
 *
 * <p>签名证书是本机随机生成的自签证书（见 {@link SelfSignedKeystore}）。重签名后与官方
 * B 站证书不同，所以设备上必须先卸载官方包才能安装（INSTALL_FAILED_UPDATE_INCOMPATIBLE）。
 *
 * <p>★ 2026-12-20：真机出现 `SignatureException: Failed to sign using signer "BILIPNP"`。
 * 官方包 minSdk 是 24（Android 7.0），**v1 签名不是必需**（≥24 用 v2/v3 即可）。
 * 所以这里先按 v1+v2+v3 签，失败就退回 v2+v3 再签一次；两次都失败才向上抛，
 * 并把内层异常链带到日志里。
 */
public final class PatchApkSigner {

    private static final String TAG = "BiliNP-Patch";

    private PatchApkSigner() {
    }

    public static void sign(File in, File out, SelfSignedKeystore.Identity identity) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        FileInputStream fis = new FileInputStream(identity.keystore);
        try {
            ks.load(fis, identity.storePass.toCharArray());
        } finally {
            try {
                fis.close();
            } catch (Throwable ignored) {
            }
        }
        if (!ks.isKeyEntry(identity.alias)) {
            throw new java.io.IOException("keystore 里没有别名: " + identity.alias);
        }
        PrivateKey key = (PrivateKey) ks.getKey(identity.alias, identity.keyPass.toCharArray());
        Certificate[] chain = ks.getCertificateChain(identity.alias);
        if (key == null || chain == null || chain.length == 0) {
            throw new java.io.IOException("无法读取私钥或证书链: " + identity.alias);
        }
        List<X509Certificate> certs = new ArrayList<X509Certificate>();
        for (Certificate c : chain) {
            certs.add((X509Certificate) c);
        }

        ApkSigner.SignerConfig signerConfig =
                new ApkSigner.SignerConfig.Builder(identity.alias, key, certs).build();
        List<ApkSigner.SignerConfig> signers = new ArrayList<ApkSigner.SignerConfig>();
        signers.add(signerConfig);

        try {
            signOnce(in, out, signers, true);
        } catch (Throwable first) {
            android.util.Log.e(TAG, "v1+v2+v3 sign failed, retry without v1", first);
            try {
                out.delete();
            } catch (Throwable ignored) {
            }
            try {
                signOnce(in, out, signers, false);
            } catch (Throwable second) {
                android.util.Log.e(TAG, "v2+v3 sign failed as well", second);
                Exception wrapped = new IllegalStateException(
                        "签名失败：" + first.getClass().getSimpleName() + " / " + second.getMessage());
                wrapped.addSuppressed(first);
                wrapped.addSuppressed(second);
                throw wrapped;
            }
        }
    }

    private static void signOnce(File in, File out, List<ApkSigner.SignerConfig> signers, boolean v1)
            throws Exception {
        ApkSigner signer = new ApkSigner.Builder(signers)
                .setInputApk(in)
                .setOutputApk(out)
                .setV1SigningEnabled(v1)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .build();
        signer.sign();
    }
}
