package com.xiaopeng.chejisr;

import java.util.List;
import java.util.Locale;

/**
 * 24 行 SR 帧 → SRFrame/v1 JSON 的编解码（纯 Java，不依赖 Android，便于本地单测）。
 *
 * 帧协议（仪表侧 srfwd 输出，一帧固定 39 行，T= 为帧起点）：
 *   T  浮点秒（uptime）  G 挡位  S 车速 km/h  SP 限速
 *   V7..V26  type,color,x,y,angle   （x 纵向 m，y 横向 m，左为正）
 *            共 20 个对象槽位；仪表实发最多 6 个（vehicle-1..6），其余留余量
 *   LS  l,r,ll,rr（0/1 有效）        LP  l,r,ll,rr（横向偏移 m → c0）
 *   LO  C1,C2,C3（四条线共用的高阶系数）  C1..C5 锥桶  S1..S6 调试旁路（忽略）
 *
 * LO 来自 get_host_elane_order_param_1/2/3，原厂是"代表性回调写入四条线"，
 * 所以四个车道共用同一组系数。它的物理量纲未标定（原厂还要乘材质系数），
 * 这里只原样透传，由前端决定是否参与绘制（默认不参与，见 sr_live.html 的 LANE_GAIN）。
 *
 * 输出契约（与前端 window.__SR.ingest 一致）：
 *   objects[].x / y 单位 mm（米 × 1000），lane.lines[].coeff[0] 单位 mm，
 *   angle 为度、0 表示车头朝前，src="meter"。
 */
public final class SrFrameCodec {

    /** 帧行数 = 4(T/G/S/SP) + OBJ_COUNT + 4(LS/LL/LP/LO) + 5(C1..C5) + 6(S1..S6) */
    public static final int OBJ_COUNT = 20;
    public static final int FRAME_LINES = 4 + OBJ_COUNT + 4 + 5 + 6;
    /**
     * 最小可解析帧行数。仪表端 srfwd 与 APK 版本可能不同步（srfwd 要单独部署），
     * 旧版 srfwd 发 29 行、新版发 39 行；按 T= 切帧 + 这个下限判断，
     * 两种行数都能解析，不会因为行数对不上而丢帧。
     */
    public static final int FRAME_LINES_MIN = 4 + 5 + 4 + 5 + 6;   // 24 行（仅 5 个对象的历史格式）
    public static final String SCHEMA = "SRFrame/v1";
    /** 对象槽位：V7..V26 → slot 7..26（仪表实发最多 6 个，其余留余量） */
    private static final int SLOT_FIRST = 7;
    /** 车道线 id 与 LP / LS 四元组的对应顺序 */
    private static final String[] LANE_IDS = {"l", "r", "ll", "rr"};

    private SrFrameCodec() {}

    /** 解析一帧（行数组）为 JSON；行数不足或无法解析返回 null。 */
    public static String toJson(List<String> lines, long tsRecvMs) {
        if (lines == null || lines.size() < FRAME_LINES_MIN) return null;

        double speed = 0, limit = 0, gear = 0;
        double[] ls = new double[4];
        double[] lp = new double[4];
        double[] ll = new double[4];
        double[] lo = new double[3];
        String[] v = new String[OBJ_COUNT];

        for (String raw : lines) {
            if (raw == null) continue;
            int i = raw.indexOf('=');
            if (i <= 0) continue;
            String k = raw.substring(0, i).trim();
            String val = raw.substring(i + 1).trim();
            // V7..V26 → v[0..19]：按数字偏移落位，新增槽位不用改 switch
            if (k.length() > 1 && k.charAt(0) == 'V' && Character.isDigit(k.charAt(1))) {
                int idx = (int) num(k.substring(1), -1) - SLOT_FIRST;
                if (idx >= 0 && idx < OBJ_COUNT) { v[idx] = val; continue; }
            }
            switch (k) {
                case "S":   speed = num(val, 0); break;
                case "SP":  limit = num(val, 0); break;
                // 档位：1=D 2=N 3=R 4=P（文档 §3.5），前端据此切 P 展示视角 / 跟车视角
                case "G":   gear = num(val, 0); break;
                case "LS":  split4(val, ls); break;
                case "LP":  split4(val, lp); break;
                case "LL":  split4(val, ll); break;
                case "LO":  split3(val, lo); break;
                default: break;   // T/G/C*/S* 暂不使用
            }
        }

        StringBuilder objs = new StringBuilder();
        for (int idx = 0; idx < OBJ_COUNT; idx++) {
            String s = v[idx];
            if (s == null || s.isEmpty()) continue;
            String[] a = s.split(",");
            if (a.length < 5) continue;
            double type = num(a[0], 0);
            double color = num(a[1], 0);
            double x = num(a[2], 0);      // 纵向 m
            double y = num(a[3], 0);      // 横向 m（左为正）
            double ang = num(a[4], 0);    // 度
            // 哨兵 / 无效：type==0 或 纵向为 0（文档 3.5 层①）
            if (type == 0 || x == 0) continue;
            if (objs.length() > 0) objs.append(',');
            objs.append(String.format(Locale.US,
                    "{\"slot\":%d,\"x\":%.1f,\"y\":%.1f,\"angle\":%.3f,\"type\":%d,\"color\":%d}",
                    SLOT_FIRST + idx, x * 1000.0, y * 1000.0, ang, (int) type, (int) color));
        }

        StringBuilder lanes = new StringBuilder();
        for (int idx = 0; idx < 4; idx++) {
            if (lanes.length() > 0) lanes.append(',');
            lanes.append(String.format(Locale.US,
                    "{\"id\":\"%s\",\"status\":%d,\"lineType\":0,\"len\":%.1f,\"coeff\":[%.1f,0,0,0]}",
                    LANE_IDS[idx], ls[idx] > 0 ? 1 : 0, ll[idx], lp[idx] * 1000.0));
        }

        return String.format(Locale.US,
                "{\"schema\":\"%s\",\"ts_recv_ms\":%d,\"valid\":true,\"src\":\"meter\","
                        + "\"ego\":{\"speed_kmh\":%.1f,\"yaw_deg\":0,\"gear\":%d},"
                        + "\"lane\":{\"lines\":[%s],\"points\":null},"
                        + "\"order\":[%.5f,%.5f,%.5f],\"objects\":[%s],\"cones\":[],"
                        + "\"traffic\":{},\"speed\":%.1f,\"errors\":[]}",
                SCHEMA, tsRecvMs, speed, (int) gear, lanes, lo[0], lo[1], lo[2], objs, limit);
    }

    /** 解析 "a,b,c" 到 3 元数组；缺失位保持 0。 */
    private static void split3(String val, double[] out) {
        String[] p = val.split(",");
        for (int i = 0; i < 3 && i < p.length; i++) out[i] = num(p[i], 0);
    }

    /** 解析 "a,b,c,d" 到 4 元数组；缺失位保持 0。 */
    private static void split4(String val, double[] out) {
        String[] p = val.split(",");
        for (int i = 0; i < 4 && i < p.length; i++) out[i] = num(p[i], 0);
    }

    private static double num(String s, double def) {
        if (s == null) return def;
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * 本地联调用：把 test/ 下的样本帧喂进来打印 JSON。
     *   javac -d out src/com/xiaopeng/chejisr/SrFrameCodec.java test/FrameCodecTest.java
     *   java -cp out FrameCodecTest
     */
    public static void main(String[] args) {
        System.out.println("SrFrameCodec ready, FRAME_LINES=" + FRAME_LINES);
    }
}
