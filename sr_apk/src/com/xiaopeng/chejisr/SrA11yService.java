package com.xiaopeng.chejisr;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * 从**导航 App 自己的引导卡片**上读引导信息。
 *
 * 为什么走这条路：
 *   车机导航（com.xiaopeng.montecarlo）的引导卡片是标准 Android View（不是自绘 Surface），
 *   在 dumpsys activity top 里能看到完整结构：
 *     NaviGuidePanel
 *      └ #navi_guide_panel_layout
 *         └ guide_navi_info
 *            ├ im_navi_info_turn                      ← 转向箭头（ImageView，靠 contentDescription）
 *            ├ tv_navi_info_turn_distance             ← 当前引导距离
 *            ├ tv_navi_info_turn_distance_unit        ← 单位
 *            ├ tv_navi_info_turn_road_name            ← 路名
 *            ├ tv_navi_info_next_turn_distance_normal ← 随后距离
 *            └ im_navi_info_next_turn_normal          ← 随后箭头
 *   这些 TextView 上的文字就是用户**眼睛看到的那一个**，比日志（60 s 广播 / 3 s 实时行）
 *   和语音播报都更权威、更实时。距离和路名直接照抄，不用再猜。
 *
 * 数据落在静态字段里，由 SrNative.getNavUI() 同步读给前端；本 Service 不回传任何东西。
 *
 * 授权：不需要用户去设置里点。车机侧 adb 已授权，App 启动时用
 *   settings put secure enabled_accessibility_services <已有列表>:<本服务>
 * 追加即可（见 SrNative.ensureA11y）。追加而不是覆盖，避免把语音助手那一项挤掉。
 */
public class SrA11yService extends AccessibilityService {

    private static final String TAG = "SrA11y";
    /** 导航 App 包名 */
    public static final String NAV_PKG = "com.xiaopeng.montecarlo";

    /* ---- 供 SrNative 读取的快照（volatile：写在本 Service，读在别的线程） ---- */
    /** 当前引导距离（米）。-1 = 没读到 */
    public static volatile int turnDist = -1;
    /** 引导距离的原始文字，例如 "132" 或 "1.2" */
    public static volatile String turnDistText = "";
    public static volatile String turnUnit = "";
    /** 转入的道路（引导卡上"进入 XX 路"那一行） */
    public static volatile String roadName = "";
    /** **当前所在道路**（guide_curroad_name）。引导卡左上那行大字，更新比转入道路频繁 */
    public static volatile String curRoad = "";
    /** 随后距离 */
    public static volatile int nextDist = -1;
    public static volatile String nextDistText = "";
    /** 转向箭头：ImageView 的 contentDescription（有就是最准的转向文字） */
    public static volatile String turnDesc = "";
    public static volatile String nextTurnDesc = "";
    /** 最后一次更新的时刻（uptime，配合 SystemClock.uptimeMillis 判新鲜度） */
    public static volatile long at = 0;
    /** 收到过多少次事件，诊断用 */
    public static volatile long events = 0;
    /** 服务是否连着（用户在系统里关掉无障碍就会变 false） */
    public static volatile boolean connected = false;
    /** 诊断日志节流：3 秒最多打一行，方便用 adb logcat 直接看读到了什么 */
    private static volatile long lastLogAt = 0;

    public static void clear() {
        turnDist = -1; turnDistText = ""; turnUnit = "";
        roadName = ""; curRoad = ""; nextDist = -1; nextDistText = "";
        turnDesc = ""; nextTurnDesc = "";
        at = 0;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        connected = true;
        Log.i(TAG, "无障碍服务已连接");
    }

    @Override
    public void onDestroy() {
        connected = false;
        clear();
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
        // 不处理：中断后事件恢复即可继续
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent ev) {
        if (ev == null) return;
        CharSequence pkg = ev.getPackageName();
        // 只看导航 App。系统 UI、我们自己的界面一律忽略。
        if (pkg == null || !NAV_PKG.contentEquals(pkg)) return;
        events++;
        AccessibilityNodeInfo src = ev.getSource();
        if (src == null) return;
        try {
            walk(src, 0);
            at = SystemClock.uptimeMillis();
            // 每 3 秒打一行摘要：诊断"箭头为什么没有描述""某个字段是不是读不到"时，
            // 直接 adb logcat -s SrA11y 就能看，不用让用户去念设置页。
            long t0 = SystemClock.uptimeMillis();
            if (t0 - lastLogAt > 3000) {
                lastLogAt = t0;
                Log.i(TAG, "dist=" + turnDist + turnUnit
                        + " cur=" + curRoad
                        + " turn=" + roadName
                        + " next=" + nextDist
                        + " desc=[" + turnDesc + "]");
            }
        } catch (Throwable t) {
            Log.w(TAG, "解析节点异常: " + t);
        } finally {
            try { src.recycle(); } catch (Throwable ignored) { }
        }
    }

    /**
     * 从事件来源往下找关心的节点。
     * 事件来源可能只是某个 TextView，所以要**先上溯到公共父节点**再往下找，
     * 否则只改了一个 TextView 时其余字段读不到、会被当成"没数据"清空。
     */
    private void walk(AccessibilityNodeInfo node, int depth) {
        // 先找到能覆盖整个引导卡的祖先
        AccessibilityNodeInfo root = node;
        for (int i = 0; i < 6 && root.getParent() != null; i++) {
            AccessibilityNodeInfo p = root.getParent();
            if (p == null) break;
            root = p;
        }
        visit(root, 0);
    }

    private void visit(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 24) return;
        String id = n.getViewIdResourceName();
        if (id != null) {
            // resource-id 形如 "com.xiaopeng.montecarlo:id/tv_navi_info_turn_distance"
            int slash = id.lastIndexOf('/');
            String name = slash >= 0 ? id.substring(slash + 1) : id;
            CharSequence txt = n.getText();
            CharSequence desc = n.getContentDescription();
            switch (name) {
                case "tv_navi_info_turn_distance":
                    if (txt != null) {
                        turnDistText = txt.toString().trim();
                        turnDist = parseDist(turnDistText);
                    }
                    break;
                case "tv_navi_info_turn_distance_unit":
                    if (txt != null) turnUnit = txt.toString().trim();
                    break;
                case "tv_navi_info_turn_road_name":
                    if (txt != null) roadName = txt.toString().trim();
                    break;
                case "guide_curroad_name":
                    if (txt != null) curRoad = txt.toString().trim();
                    break;
                case "tv_navi_info_next_turn_distance_normal":
                    if (txt != null) {
                        nextDistText = txt.toString().trim();
                        nextDist = parseDist(nextDistText);
                    }
                    break;
                case "im_navi_info_turn":
                    turnDesc = anySemantic(n, desc);
                    break;
                case "im_navi_info_next_turn_normal":
                    nextTurnDesc = anySemantic(n, desc);
                    break;
                default:
                    break;
            }
        }
        int n2 = n.getChildCount();
        for (int i = 0; i < n2; i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c == null) continue;
            visit(c, depth + 1);
            try { c.recycle(); } catch (Throwable ignored) { }
        }
    }

    /**
     * 箭头 ImageView 上"能表达转向"的所有可能字段都试一遍。
     * 实测高德没给 im_navi_info_turn 设 contentDescription（这就是界面上"箭头=无描述"的原因），
     * 但不同版本可能挂在 hint / tooltip / stateDescription / 子节点的文字上，
     * 所以这里全试，命中哪个用哪个 —— 一旦有，转向就是 100% 准的。
     */
    private static String anySemantic(AccessibilityNodeInfo n, CharSequence desc) {
        if (desc != null) {
            String s = desc.toString().trim();
            if (!s.isEmpty()) return s;
        }
        try {
            CharSequence h = n.getHintText();
            if (h != null && h.length() > 0) return h.toString().trim();
        } catch (Throwable ignored) { }
        try {
            CharSequence t = n.getTooltipText();
            if (t != null && t.length() > 0) return t.toString().trim();
        } catch (Throwable ignored) { }
        try {
            // API 30+ 才有；用反射调，老系统直接跳过
            java.lang.reflect.Method m = AccessibilityNodeInfo.class.getMethod("getStateDescription");
            Object v = m.invoke(n);
            if (v != null) {
                String s = v.toString().trim();
                if (!s.isEmpty()) return s;
            }
        } catch (Throwable ignored) { }
        // 有些实现把文字放在箭头的子节点里
        CharSequence txt = n.getText();
        if (txt != null && txt.length() > 0) return txt.toString().trim();
        return "";
    }

    /**
     * "132" → 132；"1.2" + 单位"公里" → 1200。
     * 单位单独在另一个 TextView 里，这里拿不到，所以按数值大小猜：
     * 小于 20 且带小数点的多半是公里。真实高速上也会有 "800"，那种是按米给的。
     */
    private static int parseDist(String s) {
        if (s == null || s.isEmpty()) return -1;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || c == '.') sb.append(c);
        }
        if (sb.length() == 0) return -1;
        try {
            double v = Double.parseDouble(sb.toString());
            if (v < 0) return -1;
            // 单位在另一个 TextView 里，可能这一条事件还没带过来，所以两条规则都试：
            //   1) 明确读到"公里"就乘 1000；
            //   2) 没读到单位时，带小数点且 < 20 的按公里算（导航显示 "1.2" 那种）。
            boolean km = turnUnit.contains("公里") || turnUnit.toLowerCase().contains("km");
            if (km || (sb.indexOf(".") >= 0 && v < 20)) v *= 1000;
            return (int) Math.round(v);
        } catch (Exception e) {
            return -1;
        }
    }

    /** 判断无障碍通道当前有没有在给我们数据（导航没开时自然是 false） */
    public static boolean fresh(long holdMs) {
        return at > 0 && SystemClock.uptimeMillis() - at < holdMs;
    }

    /** 这个类是否已被系统启用（给界面显示状态用） */
    public static boolean isEnabled(Context c) {
        try {
            String s = android.provider.Settings.Secure.getString(
                    c.getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return s != null && s.contains(c.getPackageName() + "/" + SrA11yService.class.getName());
        } catch (Throwable t) {
            return false;
        }
    }
}
