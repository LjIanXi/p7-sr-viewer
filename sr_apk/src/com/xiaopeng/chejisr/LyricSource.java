package com.xiaopeng.chejisr;

import android.content.ComponentName;
import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 车机侧歌词来源（只读，不依赖仪表端）。
 *
 * 车机音乐 App 把歌词塞在 MediaSession 的自定义元数据里：
 *   MediaSessionManager.getActiveSessions(通知监听组件)
 *     → MediaController.getMetadata().getString("lyricInfo")   // JSON
 *     → JSON 里的 "lyricContent"                                // LRC 文本
 *     → 按播放进度挑出「当前行 / 下一行」
 *
 * 需要用户在系统里给本应用「通知使用权」（Settings → 通知使用权），
 * 这个授权同时是 getActiveSessions 的凭证 —— 见 LyricListenerService。
 */
public final class LyricSource {

    private static final String TAG = "SrLyric";
    private static final Pattern P_LRC =
            Pattern.compile("\\[(\\d{1,2}):(\\d{1,2})(?:[.:](\\d{1,3}))?\\]");

    private static final class Line {
        final long ms;
        final String text;

        Line(long ms, String text) {
            this.ms = ms;
            this.text = text;
        }
    }

    private static String cacheRaw;
    private static List<Line> cacheLines = new ArrayList<Line>();

    public static volatile String title = "";
    public static volatile String artist = "";
    public static volatile String cur = "";
    public static volatile String prev = "";    // 上一句（界面三行歌词的第一行）
    public static volatile String next = "";
    public static volatile boolean playing = false;
    public static volatile double progress = -1;
    public static volatile long at = 0;
    private static long lastWarn = 0;

    /** 当前选中的播放器控制器（poll 里缓存）。前端点歌词控制按钮时用它下发 transport 命令。 */
    private static volatile MediaController controller = null;
    private static Thread poller;

    private LyricSource() {
    }

    /** 起一个 250 ms 的常驻轮询线程（只起一次）。取数开销很小，别放到主线程上。
     *  原来 1 s 采样 + 前端 500 ms 拉取，最坏叠加 1.5 s，歌词比唱的慢一拍。 */
    public static synchronized void startPolling(final Context ctx) {
        if (poller != null) return;
        final Context app = ctx.getApplicationContext();
        poller = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        poll(app);
                    } catch (Throwable ignored) {
                    }
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "sr-lyric");
        poller.setDaemon(true);
        poller.start();
    }

    /** 一行歌词的 JSON（给 WebView 用）；字段全是字符串/数字，手工拼装 */
    public static String json() {
        boolean ok = fresh();
        return "{\"ok\":" + ok
                + ",\"cur\":\"" + esc(cur) + "\""
                + ",\"prev\":\"" + esc(prev) + "\""
                + ",\"next\":\"" + esc(next) + "\""
                + ",\"title\":\"" + esc(title) + "\""
                + ",\"artist\":\"" + esc(artist) + "\""
                + ",\"playing\":" + playing
                + ",\"prog\":" + (progress < 0 ? -1 : Math.round(progress * 1000) / 1000.0)
                + ",\"granted\":" + LyricListenerService.connected()
                + "}";
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (ch < 0x20) b.append(' ');
                    else b.append(ch);
            }
        }
        return b.toString();
    }

    public static boolean fresh() {
        long a = at;
        return a > 0 && System.currentTimeMillis() - a < 15000 && !cur.isEmpty();
    }

    public static void clear() {
        prev = "";
        cur = "";
        next = "";
        progress = -1;
        at = 0;
        playing = false;
    }

    /** 读一次当前播放状态与歌词。调用方按 1 s 节奏轮询即可（开销很小）。 */
    public static void poll(Context ctx) {
        try {
            MediaSessionManager msm =
                    (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return;
            ComponentName listener = new ComponentName(ctx, LyricListenerService.class);
            List<MediaController> list;
            try {
                list = msm.getActiveSessions(listener);
            } catch (SecurityException se) {
                // 没给通知使用权：10 秒提示一次，别刷屏
                if (System.currentTimeMillis() - lastWarn > 10000) {
                    lastWarn = System.currentTimeMillis();
                    Log.w(TAG, "缺少通知使用权，歌词不可用");
                }
                return;
            }
            if (list == null || list.isEmpty()) return;

            MediaController pick = null;
            for (MediaController c : list) {
                PlaybackState st = c.getPlaybackState();
                if (st != null && st.getState() == PlaybackState.STATE_PLAYING) {
                    pick = c;
                    break;
                }
            }
            if (pick == null) {
                for (MediaController c : list) {
                    if (c.getPlaybackState() != null) {
                        pick = c;
                        break;
                    }
                }
            }
            if (pick == null) return;
            controller = pick;   // 缓存给控制按钮用（切歌/暂停）

            PlaybackState st = pick.getPlaybackState();
            MediaMetadata md = pick.getMetadata();
            if (md == null) return;

            String t = md.getString(MediaMetadata.METADATA_KEY_TITLE);
            String a = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
            // 空串不能覆盖：部分播放器在切歌/暂停瞬间会给出 ""，直接覆盖会让歌名一闪就没
            if (t != null && !t.trim().isEmpty()) title = t;
            if (a != null && !a.trim().isEmpty()) artist = a;
            playing = st != null && st.getState() == PlaybackState.STATE_PLAYING;

            long posMs = 0;
            if (st != null) {
                posMs = st.getPosition();
                if (playing && st.getLastPositionUpdateTime() > 0) {
                    long delta = SystemClock.elapsedRealtime() - st.getLastPositionUpdateTime();
                    posMs += (long) (delta * st.getPlaybackSpeed());
                }
            }
            if (posMs < 0) posMs = 0;
            long dur = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
            progress = dur > 0 ? Math.min(1.0, (double) posMs / dur) : -1;

            String lrc = extractLrc(md);
            if (lrc == null || lrc.isEmpty()) {
                at = System.currentTimeMillis();
                return;
            }
            List<Line> lines = parse(lrc);
            if (lines.isEmpty()) {
                at = System.currentTimeMillis();
                return;
            }
            pickLine(lines, posMs);
            at = System.currentTimeMillis();
        } catch (Throwable e) {
            if (System.currentTimeMillis() - lastWarn > 10000) {
                lastWarn = System.currentTimeMillis();
                Log.w(TAG, "取歌词失败: " + e);
            }
        }
    }

    /** 从 metadata 里掏歌词文本：lyricInfo 是 JSON，里面是 lyricContent */
    private static String extractLrc(MediaMetadata md) {
        String info = null;
        try {
            info = md.getString("lyricInfo");
        } catch (Throwable ignored) {
        }
        if (info != null && !info.isEmpty()) {
            try {
                JSONObject o = new JSONObject(info);
                String c = o.optString("lyricContent", "");
                if (!c.isEmpty()) return c;
            } catch (Throwable ignored) {
            }
            if (info.indexOf('[') >= 0) return info;   // 有些版本直接放 LRC
        }
        try {
            String c = md.getString("lyricContent");
            if (c != null && !c.isEmpty()) return c;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 解析 LRC：[mm:ss.xx]歌词，一行可能带多个时间戳 */
    private static List<Line> parse(String raw) {
        if (raw.equals(cacheRaw)) return cacheLines;
        List<Line> out = new ArrayList<Line>();
        for (String rawLine : raw.split("\\r?\\n")) {
            String s = rawLine.trim();
            if (s.isEmpty()) continue;
            Matcher m = P_LRC.matcher(s);
            List<Long> stamps = new ArrayList<Long>();
            int lastEnd = 0;
            while (m.find()) {
                int mm = Integer.parseInt(m.group(1));
                int ss = Integer.parseInt(m.group(2));
                String frac = m.group(3);
                int msPart = 0;
                if (frac != null) {
                    if (frac.length() == 1) msPart = Integer.parseInt(frac) * 100;
                    else if (frac.length() == 2) msPart = Integer.parseInt(frac) * 10;
                    else msPart = Integer.parseInt(frac);
                }
                stamps.add((mm * 60L + ss) * 1000 + msPart);
                lastEnd = m.end();
            }
            String text = s.substring(lastEnd).trim();
            if (stamps.isEmpty() || text.isEmpty()) continue;   // 跳过 [ti:] 之类
            for (Long ms : stamps) out.add(new Line(ms, text));
        }
        Collections.sort(out, new Comparator<Line>() {
            @Override
            public int compare(Line x, Line y) {
                return Long.compare(x.ms, y.ms);
            }
        });
        cacheRaw = raw;
        cacheLines = out;
        return out;
    }

    /**
     * 按播放位置选当前行与下一行。
     * 提前量要覆盖「媒体位置上报 + 本类轮询 + WebView 拉取」三段延迟。
     * 实测：800 ms 慢一拍，1400 ms 抢跑；1150 仍略快，按用户要求定为 1000 ms。
     * 采样频率保持 250 ms 不变，只调这个提前量。
     */
    private static final long LEAD_MS = 1000;

    private static void pickLine(List<Line> lines, long posMs) {
        int idx = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).ms <= posMs + LEAD_MS) idx = i;
            else break;
        }
        if (idx < 0) {
            prev = "";
            cur = lines.get(0).text;
            next = lines.size() > 1 ? lines.get(1).text : "";
            return;
        }
        prev = idx > 0 ? lines.get(idx - 1).text : "";
        cur = lines.get(idx).text;
        next = idx + 1 < lines.size() ? lines.get(idx + 1).text : "";
    }

    /** 上一首 / 下一首 / 播放暂停。返回 false 表示还没拿到播放器控制器。 */
    public static boolean control(String what) {
        MediaController c = controller;
        if (c == null) return false;
        try {
            MediaController.TransportControls t = c.getTransportControls();
            if ("prev".equals(what)) t.skipToPrevious();
            else if ("next".equals(what)) t.skipToNext();
            else if ("toggle".equals(what)) {
                PlaybackState st = c.getPlaybackState();
                if (st != null && st.getState() == PlaybackState.STATE_PLAYING) t.pause();
                else t.play();
            } else return false;
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "control " + what + " 失败: " + e);
            return false;
        }
    }

    public static boolean hasController() { return controller != null; }
}
