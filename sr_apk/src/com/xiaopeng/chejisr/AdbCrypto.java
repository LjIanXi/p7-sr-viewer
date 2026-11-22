package com.xiaopeng.chejisr;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.util.Log;

import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

/**
 * 本地 adb 通道的密钥管理。
 *
 * **APK 里不内置任何私钥**：密钥首次使用时在车机上随机生成（RSA 2048），
 * 存入 SharedPreferences，之后一直沿用。第一次连接 adbd 会在车机屏幕弹
 * 「允许 USB 调试」，用户点允许后 adbd 把公钥写进 /data/misc/adb/adb_keys，长期有效。
 *
 * 存档必须校验「私钥与公钥是同一对」：早期如果有并发写坏了存档，
 * 会出现签名的私钥 A、上报的公钥 B，用户点多少次「允许」都连不上。
 */
final class AdbCrypto {

    private static final String TAG = "AdbCrypto";
    private static final String SP = "sr_adb";
    private static final String K_PRIV = "priv";
    private static final String K_PUB = "pub";

    /** adb 的 host 身份串，固定 */
    static final String BANNER = "chejisr@xpeng";

    private static volatile KeyPair cached;

    private AdbCrypto() {
    }

    /** 取密钥对（没有就生成并落盘），失败返回 null */
    static synchronized KeyPair keyPair(Context ctx) {
        if (cached != null) return cached;
        SharedPreferences sp = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE);
        KeyPair kp = restore(sp.getString(K_PRIV, null), sp.getString(K_PUB, null));
        if (kp != null) {
            cached = kp;
            return cached;
        }
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            KeyPair kg = g.generateKeyPair();
            sp.edit()
                    .putString(K_PRIV, Base64.encodeToString(kg.getPrivate().getEncoded(), Base64.NO_WRAP))
                    .putString(K_PUB, Base64.encodeToString(kg.getPublic().getEncoded(), Base64.NO_WRAP))
                    .commit();
            cached = kg;
            Log.i(TAG, "已在本机生成 adb 密钥（未内置，未外传）");
            return cached;
        } catch (Throwable t) {
            Log.w(TAG, "密钥生成失败: " + t);
            return null;
        }
    }

    /** 丢弃密钥（用户点「重新授权」时用，下次会换一把新钥匙重新弹框） */
    static synchronized void reset(Context ctx) {
        cached = null;
        try {
            ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit()
                    .remove(K_PRIV).remove(K_PUB).commit();
        } catch (Throwable ignored) {
        }
    }

    private static KeyPair restore(String privB64, String pubB64) {
        if (privB64 == null || pubB64 == null) return null;
        try {
            KeyFactory kf = KeyFactory.getInstance("RSA");
            PrivateKey pv = kf.generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(privB64, Base64.NO_WRAP)));
            PublicKey pb = kf.generatePublic(new X509EncodedKeySpec(Base64.decode(pubB64, Base64.NO_WRAP)));
            if (pv instanceof RSAPrivateCrtKey && pb instanceof RSAPublicKey) {
                if (!((RSAPrivateCrtKey) pv).getModulus().equals(((RSAPublicKey) pb).getModulus())) {
                    Log.w(TAG, "存档里的私钥与公钥不是一对，已丢弃");
                    return null;
                }
            }
            return new KeyPair(pb, pv);
        } catch (Throwable t) {
            return null;
        }
    }
}
