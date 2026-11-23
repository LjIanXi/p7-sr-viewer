import com.xiaopeng.chejisr.SrFrameCodec;

import java.util.Arrays;
import java.util.List;

/**
 * SrFrameCodec 本地单测（不依赖 Android）。
 *
 *   javac -d out src/com/xiaopeng/chejisr/SrFrameCodec.java test/FrameCodecTest.java
 *   java -cp out FrameCodecTest
 *
 * 样本取自《P7Show SR 实现技术文档》3.8 实测帧（65 km/h 巡航），
 * 补齐为 24 行以便走完整帧契约。
 */
public class FrameCodecTest {

    private static int fail = 0, pass = 0;

    public static void main(String[] args) {
        // 24 行：T/G/S/SP + V7..V11 + LS/LL/LP/LO + C1..C5 + S1..S6
        List<String> frame = Arrays.asList(
                "T=48213.66",
                "G=1",
                "S=65.0",
                "SP=80",
                "V7=2,0,41.9,0.3,0",
                "V8=4,0,35.1,-3.2,0",
                "V9=2,0,43.1,-2.3,0",
                "V10=0,0,-60,-8.0,-128",
                "V11=0,0,-60,-8.0,-128",
                "LS=1,1,1,1",
                "LL=75,75,68,68",
                "LP=1.7,-1.8,0.4,-0.4",
                "LO=0.02,-0.0004,0.0002",
                "C1=0", "C2=0", "C3=0", "C4=0", "C5=0",
                "S1=2,41.9,0.3", "S2=4,35.1,-3.2", "S3=2,43.1,-2.3",
                "S4=0,0,0", "S5=0,0,0", "S6=0,0,0"
        );

        System.out.println("== 输入行数 " + frame.size() + "（契约要求 24）");
        String json = SrFrameCodec.toJson(frame, 1763700000000L);
        check(json != null && json.contains("\"order\":[0.02000,-0.00040,0.00020]"),
                "LO 行透传为 order[c1,c2,c3]");
        System.out.println("== 输出 JSON");
        System.out.println(json);
        System.out.println();

        // 目标物：3 个有效，V10/V11 哨兵被过滤；米 → 毫米
        check(json.contains("\"slot\":7,\"x\":41900.0,\"y\":300.0,\"angle\":0.000,\"type\":2"),
                "槽 7：41.9m/0.3m → 41900/300 mm，type=2");
        check(json.contains("\"slot\":8,\"x\":35100.0,\"y\":-3200.0,\"angle\":0.000,\"type\":4"),
                "槽 8：35.1m/-3.2m → 35100/-3200 mm，type=4");
        check(json.contains("\"slot\":9,\"x\":43100.0,\"y\":-2300.0"), "槽 9：43.1m/-2.3m");
        check(!json.contains("\"slot\":10") && !json.contains("\"slot\":11"),
                "槽 10/11 哨兵（type=0,x=0）已过滤");

        // 车道线：LP 顺序 l,r,ll,rr；米 → 毫米
        check(json.contains("{\"id\":\"l\",\"status\":1,\"lineType\":0,\"len\":75.0,\"coeff\":[1700.0,0,0,0]}"),
                "车道线 l：c0=1.7m → 1700mm");
        check(json.contains("{\"id\":\"r\",\"status\":1,\"lineType\":0,\"len\":75.0,\"coeff\":[-1800.0,0,0,0]}"),
                "车道线 r：c0=-1.8m → -1800mm");
        check(json.contains("{\"id\":\"ll\",\"status\":1,\"lineType\":0,\"len\":68.0,\"coeff\":[400.0,0,0,0]}"),
                "车道线 ll：c0=0.4m");
        check(json.contains("{\"id\":\"rr\",\"status\":1,\"lineType\":0,\"len\":68.0,\"coeff\":[-400.0,0,0,0]}"),
                "车道线 rr：c0=-0.4m");

        // 车速 / 限速 / schema
        check(json.contains("\"ego\":{\"speed_kmh\":65.0"), "车速 65.0 km/h");
        check(json.contains("\"speed\":80.0"), "限速 80");
        check(json.contains("\"schema\":\"SRFrame/v1\""), "schema=SRFrame/v1");
        check(json.contains("\"src\":\"meter\""), "src=meter");

        // 行数不足必须拒收
        List<String> shortFrame = frame.subList(0, 23);
        check(SrFrameCodec.toJson(shortFrame, 1L) == null, "23 行 → 拒收（返回 null）");

        // 空车道线状态（LS 全 0）→ status=0，前端据此隐藏
        List<String> noLane = new java.util.ArrayList<>(frame);
        noLane.set(9, "LS=0,0,0,0");
        String j2 = SrFrameCodec.toJson(noLane, 2L);
        check(j2 != null && j2.contains("{\"id\":\"l\",\"status\":0"), "LS=0 → status=0");

        System.out.println();
        System.out.println("== 结果：pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    private static void check(boolean ok, String what) {
        if (ok) {
            pass++;
            System.out.println("  [PASS] " + what);
        } else {
            fail++;
            System.out.println("  [FAIL] " + what);
        }
    }
}
