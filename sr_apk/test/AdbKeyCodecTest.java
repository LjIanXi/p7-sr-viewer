import com.xiaopeng.chejisr.AdbKeyCodec;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;

/**
 * adb 认证报文的结构单测（纯 JVM，不需要车机）。
 *
 *   javac -d out src/com/xiaopeng/chejisr/AdbKeyCodec.java test/AdbKeyCodecTest.java
 *   java -cp out AdbKeyCodecTest
 *
 * 为什么值得测：adbd 对公钥只做"能解析就用、不能就丢"，写错字节序/辅助值不会报错，
 * 只表现为「允许 USB 调试」点了也没用。这里把 524 字节结构逐字段反解回来比对。
 */
public class AdbKeyCodecTest {

    private static int pass = 0, fail = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("== adb 报文结构单测 ==");

        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        RSAPublicKey pub = (RSAPublicKey) kp.getPublic();
        BigInteger n = pub.getModulus();
        BigInteger e = pub.getPublicExponent();

        // ---------- 1. 长度与头部 ----------
        byte[] blob = AdbKeyCodec.publicKeyBlob(pub);
        check("公钥报文 524 字节", blob.length == 524, "len=" + blob.length);
        ByteBuffer b = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN);
        check("头部 len 字段 = 524", b.getInt(0) == 524, "got=" + b.getInt(0));

        // ---------- 2. 模数 n（offset 8，256 字节小端） ----------
        byte[] nSeg = Arrays.copyOfRange(blob, 8, 8 + 256);
        BigInteger nBack = AdbKeyCodec.fromLe(nSeg);
        check("n 段还原等于 modulus", nBack.equals(n), nBack.bitLength() + " bits");
        check("模数是 2048 位", n.bitLength() == 2048, n.bitLength() + "");

        // ---------- 3. n0inv（offset 4） ----------
        int n0invRaw = b.getInt(4);
        BigInteger n0inv = BigInteger.valueOf(n0invRaw & 0xFFFFFFFFL);
        BigInteger n0 = BigInteger.valueOf(n.and(BigInteger.valueOf(0xFFFFFFFFL)).longValue());
        BigInteger mod32 = BigInteger.ONE.shiftLeft(32);
        BigInteger prod = n0.multiply(n0inv).mod(mod32);
        BigInteger minusOne = mod32.subtract(BigInteger.ONE);
        check("n0inv 满足 n0*n0inv ≡ -1 (mod 2^32)", prod.equals(minusOne),
                "prod=" + prod + " expect=" + minusOne);

        // ---------- 4. rr（offset 264，256 字节小端） ----------
        byte[] rrSeg = Arrays.copyOfRange(blob, 264, 264 + 256);
        BigInteger rrBack = AdbKeyCodec.fromLe(rrSeg);
        BigInteger r = BigInteger.ONE.shiftLeft(2048);
        BigInteger rrExpect = r.multiply(r).mod(n);
        check("rr = (2^2048)^2 mod n", rrBack.equals(rrExpect), "bits=" + rrBack.bitLength());

        // ---------- 5. 指数（最后 4 字节小端 = 65537） ----------
        int eBack = b.getInt(520);
        check("指数 = 65537", eBack == 65537, "got=" + eBack);
        check("指数与密钥一致", BigInteger.valueOf(eBack).equals(e), e + "");

        // ---------- 6. 签名 ----------
        byte[] token = new byte[20];
        new java.util.Random(7).nextBytes(token);
        byte[] sig = AdbKeyCodec.sign(kp.getPrivate(), token);
        check("签名定长 256 字节", sig.length == 256, "len=" + sig.length);
        check("签名可被公钥验证", AdbKeyCodec.verify(pub, token, sig), "");
        // 换个 token 必须验不过（防止实现把 token 忽略了）
        byte[] token2 = token.clone();
        token2[0] ^= 0x5A;
        check("换 token 后验证失败", !AdbKeyCodec.verify(pub, token2, sig), "");

        // ---------- 7. wire 文本格式 ----------
        String wire = AdbKeyCodec.publicKeyWire(pub, "chejisr@xpeng");
        check("wire 以 ' bannner\\0' 结尾", wire.endsWith(" chejisr@xpeng\u0000"), "");
        String b64 = wire.substring(0, wire.indexOf(' '));
        byte[] decoded = Base64.getDecoder().decode(b64);
        check("wire 的 base64 解回 524 字节", decoded.length == 524, "len=" + decoded.length);
        check("wire 与 blob 一致", Arrays.equals(decoded, blob), "");

        // ---------- 8. 小端定长转换边界 ----------
        check("toFixedLe(256 位整数) 长度正确",
                AdbKeyCodec.toFixedLe(BigInteger.valueOf(0x0102), 4).length == 4, "");
        byte[] small = AdbKeyCodec.toFixedLe(BigInteger.valueOf(0x0102), 4);
        check("toFixedLe 低位在前", (small[0] & 0xFF) == 0x02 && (small[1] & 0xFF) == 0x01,
                String.format("%02x %02x", small[0], small[1]));
        check("fromLe(toFixedLe(x)) 往返一致",
                AdbKeyCodec.fromLe(AdbKeyCodec.toFixedLe(n, 256)).equals(n), "");

        System.out.println();
        System.out.println("== 结果 pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("  [PASS] " + name);
        } else {
            fail++;
            System.out.println("  [FAIL] " + name + (detail.isEmpty() ? "" : "｜" + detail));
        }
    }
}
