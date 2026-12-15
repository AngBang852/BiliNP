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
 */
public final class PatchApkSigner {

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

        ApkSigner signer = new ApkSigner.Builder(signers)
                .setInputApk(in)
                .setOutputApk(out)
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .build();
        signer.sign();
    }
}
