package com.xiaopeng.chejisr;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;

/**
 * adb 认证报文的编解码（纯 Java，不依赖 Android，方便单测）。
 *
 * adb 两个报文都有坑：
 *   1. 签名：adbd 用 SHA1 + PKCS#1 v1.5 验，要求**定长 256 字节**（RSA-2048）；
 *   2. 公钥：不是标准 X.509，而是 524 字节的自定义结构，全部**小端**：
 *        uint32 len(=524) | uint32 n0inv | uint8 n[256] | uint8 rr[256] | uint32 e
 *      n0inv = -1/n[0] mod 2^32（Montgomery 用），rr = (2^2048)^2 mod n。
 *      写错字节序或漏了这两个辅助值，adbd 会当作坏公钥静默丢弃，表现就是
 *      「弹框点了允许仍然连不上」。
 */
public final class AdbKeyCodec {

    public static final int PUBKEY_LEN = 524;
    private static final int KEY_BYTES = 256;   // RSA-2048

    private AdbKeyCodec() {
    }

    /** 对 adbd 的 token 签名，补齐成 256 字节 */
    public static byte[] sign(PrivateKey key, byte[] token) throws Exception {
        Signature s = Signature.getInstance("SHA1withRSA");
        s.initSign(key);
        s.update(token);
        byte[] raw = s.sign();
        if (raw.length == KEY_BYTES) return raw;
        byte[] out = new byte[KEY_BYTES];
        int copy = Math.min(raw.length, KEY_BYTES);
        System.arraycopy(raw, raw.length - copy, out, KEY_BYTES - copy, copy);
        return out;
    }

    /** 校验签名（单测用） */
    public static boolean verify(PublicKey key, byte[] token, byte[] sig) throws Exception {
        Signature s = Signature.getInstance("SHA1withRSA");
        s.initVerify(key);
        s.update(token);
        return s.verify(sig);
    }

    /** adb 公钥报文：base64(524 字节) + " banner\0" */
    public static String publicKeyWire(RSAPublicKey pub, String banner) {
        return Base64.getEncoder().encodeToString(publicKeyBlob(pub)) + " " + banner + "\u0000";
    }

    /** 524 字节公钥结构（不含 base64/banner） */
    public static byte[] publicKeyBlob(RSAPublicKey pub) {
        BigInteger n = pub.getModulus();
        BigInteger e = pub.getPublicExponent();

        byte[] nLe = toFixedLe(n, KEY_BYTES);

        // n0inv = -1 / n[0] mod 2^32
        BigInteger n0 = BigInteger.valueOf(n.and(BigInteger.valueOf(0xFFFFFFFFL)).longValue());
        BigInteger mod32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = n0.modInverse(mod32).negate().mod(mod32);

        // rr = R^2 mod n，R = 2^2048
        BigInteger r = BigInteger.ONE.shiftLeft(2048);
        BigInteger rr = r.multiply(r).mod(n);

        ByteBuffer b = ByteBuffer.allocate(PUBKEY_LEN).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(PUBKEY_LEN);
        b.putInt((int) (n0inv.longValue() & 0xFFFFFFFFL));
        b.put(nLe);
        b.put(toFixedLe(rr, KEY_BYTES));
        b.putInt(e.intValue());
        return b.array();
    }

    /** 大端 BigInteger → len 字节小端定长数组 */
    public static byte[] toFixedLe(BigInteger v, int len) {
        byte[] be = v.toByteArray();       // 大端，可能带符号位 0x00 或长度不足
        byte[] out = new byte[len];
        int n = Math.min(be.length, len);
        for (int i = 0; i < n; i++) {
            out[i] = be[be.length - 1 - i];
        }
        return out;
    }

    /** 小端定长数组 → BigInteger（单测校验用） */
    public static BigInteger fromLe(byte[] le) {
        byte[] be = new byte[le.length];
        for (int i = 0; i < le.length; i++) be[i] = le[le.length - 1 - i];
        return new BigInteger(1, be);
    }

    /** RSA 私钥位数（用于判断是否是 2048） */
    public static int keyBits(PrivateKey k) {
        return k instanceof RSAPrivateKey ? ((RSAPrivateKey) k).getModulus().bitLength() : -1;
    }
}
