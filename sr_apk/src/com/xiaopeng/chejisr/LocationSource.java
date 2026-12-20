package com.xiaopeng.chejisr;

import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.util.Log;

/**
 * 车机定位源：给天气模块提供经纬度（不是海拔仪那条 IcLink 推送链路）。
 *
 * 与《定位实现方式.md》共用同一个坑：本车 targetSdk=28、后台定位默认被 appops 掐掉，
 * 所以初始化时用本地 adb（shell 身份）自授权 FINE/COARSE/BACKGROUND，
 * 再用 LocationManager 直接注册 GPS + Network 双源监听，1s/0m。
 *
 * 取不到定位（无权限 / 无卫星 / adb 未连）时，json() 返回 ok=0，
 * 前端 weather 会退回 IP 定位或默认广州，不影响其他功能。
 */
public final class LocationSource {

    private static final String TAG = "SrLoc";
    private static final long MAX_AGE = 60000L;   // 60s 内算有效

    private static volatile Context app;
    private static volatile LocationManager lm;
    private static volatile Location last;
    private static volatile long lastAt = 0;
    private static volatile String state = "未初始化";
    private static volatile boolean registered = false;
    private static volatile long nextRetry = 0;
    /** 车头朝向（度，正北=0 顺时针）。车机固定安装，GPS bearing 即车头方向；-1 表示未知。 */
    private static volatile float heading = -1f;
    /** 位移航向锚点（经纬度 + 时刻）：位置差分算行进方向，比车机 GPS bearing 稳（bAcc ±35°） */
    private static double ancLa = Double.NaN, ancLo = Double.NaN;
    private static long ancAt = 0L;
    private static volatile long headingAt = 0;
    private static volatile SensorManager sm;
    private static volatile float[] gA = new float[3], gM = new float[3];
    private static final float[] Rm = new float[9], Ri = new float[9], Ori = new float[3];

    private LocationSource() {}

    /** 角度低通：跨 0/360 要走最短弧，不能算术平均（359 与 1 的均值应是 0 不是 180） */
    private static float smoothAngle(float prev, float next, float k) {
        float d = next - prev;
        while (d > 180f) d -= 360f;
        while (d < -180f) d += 360f;
        float r = prev + d * k;
        if (r < 0) r += 360f;
        else if (r >= 360) r -= 360f;
        return r;
    }

    /** 在 MainActivity.onCreate 调一次。不阻塞 UI（注册监听很轻）。 */
    public static void init(Context c) {
        if (app != null) return;
        app = c.getApplicationContext();
        try {
            lm = (LocationManager) app.getSystemService(Context.LOCATION_SERVICE);
        } catch (Throwable t) {
            state = "无 LocationManager";
            return;
        }
        grant();          // adb 自授权，异步执行
        register();
        registerCompass();  // 磁力计指南针：静止时也能拿到车头朝向
        state = "已注册";
    }

    /** 加速度计 + 磁力计求方位角（静止时 GPS bearing 无效，靠它兜底） */
    private static void registerCompass() {
        try {
            sm = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
            Sensor acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            Sensor mag = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
            if (acc == null || mag == null) return;
            SensorEventListener l = new SensorEventListener() {
                @Override public void onSensorChanged(SensorEvent e) {
                    if (e.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
                        gA = e.values.clone();
                    } else if (e.sensor.getType() == Sensor.TYPE_MAGNETIC_FIELD) {
                        gM = e.values.clone();
                    }
                    if (gA == null || gM == null) return;
                    // 车机屏幕多为横装：Remap 坐标系把「车头」当作设备前方
                    if (!SensorManager.getRotationMatrix(Rm, Ri, gA, gM)) return;
                    SensorManager.getOrientation(Rm, Ori);
                    float az = (float) Math.toDegrees(Ori[0]);   // 正北=0 顺时针
                    if (az < 0) az += 360f;
                    // GPS bearing 更新更权威，近期有更新就不被磁力计覆盖
                    if (System.currentTimeMillis() - headingAt > 2000) {
                        heading = (heading < 0f) ? az : smoothAngle(heading, az, 0.12f);
                    }
                }
                @Override public void onAccuracyChanged(Sensor s, int a) {}
            };
            sm.registerListener(l, acc, SensorManager.SENSOR_DELAY_UI);
            sm.registerListener(l, mag, SensorManager.SENSOR_DELAY_UI);
        } catch (Throwable t) {
            // 车机没有磁力计就只用 GPS bearing，不影响定位
        }
    }

    /** 按文档第 5 节：appops + pm grant，shell 身份执行（供 init 自动调用） */
    private static void grant() {
        grantAsync(null);
    }

    /**
     * 手动授权定位权限：走本地 adb（shell 身份）执行 appops + pm grant。
     * done 非空时把结果回传给 UI（诊断区「授权定位权限」按钮）。
     */
    public static void grantAsync(final Runnable done) {
        if (app == null) return;
        new Thread(new Runnable() {
            @Override public void run() {
                final String pkg = app.getPackageName();
                String[] cmds = {
                    "appops set " + pkg + " COARSE_LOCATION allow",
                    "appops set " + pkg + " FINE_LOCATION allow",
                    "pm grant " + pkg + " android.permission.ACCESS_FINE_LOCATION",
                    "pm grant " + pkg + " android.permission.ACCESS_COARSE_LOCATION",
                    "pm grant " + pkg + " android.permission.ACCESS_BACKGROUND_LOCATION"
                };
                int okN = 0;
                for (String cmd : cmds) {
                    try { if (AdbShell.exec(app, cmd, 5000) != null) okN++; } catch (Throwable ignored) {}
                }
                // 权限可能刚被授上，重新注册一次
                register();
                if (done != null) done.run();
                Log.i(TAG, "定位权限自授权完成 " + okN + "/" + cmds.length + "，adb=" + AdbShell.state());
            }
        }, "sr-loc-grant").start();
    }

    /** 诊断：FINE 权限是否已授予（缓存 10s：checkSelfPermission 走 Binder，每次问会偶尔卡 JS） */
    private static volatile long permAt = 0;
    private static volatile boolean permVal = false;
    private static boolean permOk() {
        long now = System.currentTimeMillis();
        if (now - permAt < 10000) return permVal;
        try {
            if (app != null) {
                permVal = app.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                        == PackageManager.PERMISSION_GRANTED;
                permAt = now;
            }
            return permVal;
        } catch (Throwable t) { return false; }
    }

    /** 诊断：本地 adb 是否已连接（自授权靠它） */
    private static boolean adbOk() {
        try { return AdbShell.connected(); } catch (Throwable t) { return false; }
    }

    /** 两经纬度间距离（米） */
    private static double distMeters(double la1, double lo1, double la2, double lo2) {
        double R = 6371000, dLa = Math.toRadians(la2 - la1), dLo = Math.toRadians(lo2 - lo1);
        double a = Math.sin(dLa / 2) * Math.sin(dLa / 2)
                + Math.cos(Math.toRadians(la1)) * Math.cos(Math.toRadians(la2)) * Math.sin(dLo / 2) * Math.sin(dLo / 2);
        return 2 * R * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }
    /** 起点→终点方位角（度，正北=0 顺时针） */
    private static double bearingDeg(double la1, double lo1, double la2, double lo2) {
        double p1 = Math.toRadians(la1), p2 = Math.toRadians(la2), dl = Math.toRadians(lo2 - lo1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        double b = Math.toDegrees(Math.atan2(y, x));
        return (b + 360) % 360;
    }

    private static final LocationListener listener = new LocationListener() {
        @Override public void onLocationChanged(Location loc) {
            if (loc == null) return;
            double rawLa = loc.getLatitude(), rawLo = loc.getLongitude();
            if (Math.abs(rawLa) > 90 || Math.abs(rawLo) > 180) return;
            long nowMs = System.currentTimeMillis();
            // 航向用「位置位移方向」的【原始坐标】：`last` 那份 0.25 低通（时间常数~4 采样）滞后大，
            // 拿它算方向会延迟好几秒。原始点位移 2m 就够更新，静止不动则不更新。
            boolean movedHd = false;
            if (Double.isNaN(ancLa)) { ancLa = rawLa; ancLo = rawLo; ancAt = nowMs; }
            else {
                double dist = distMeters(ancLa, ancLo, rawLa, rawLo);
                long dt = nowMs - ancAt;
                if ((dist >= 2.0 && dt >= 350) || (dist >= 1.0 && dt >= 1500) || dist >= 12) {
                    double brg = bearingDeg(ancLa, ancLo, rawLa, rawLo);
                    float al = dist >= 12 ? 0.85f : (dist >= 4 ? 0.65f : 0.5f);
                    heading = (heading < 0f) ? (float) brg : smoothAngle(heading, (float) brg, al);
                    headingAt = nowMs;
                    ancLa = rawLa; ancLo = rawLo; ancAt = nowMs;
                    movedHd = true;
                }
            }
            // 兜底：位移航向还没出来、且确实在较快移动（>2.5m/s）时，才信 GPS bearing 一次
            if (!movedHd && loc.hasBearing() && loc.getSpeed() > 2.5f && nowMs - headingAt > 3000) {
                float b = loc.getBearing();
                if (b >= 0f && b < 360f) {
                    heading = (heading < 0f) ? b : smoothAngle(heading, b, 0.4f);
                    headingAt = nowMs;
                }
            }
            // 天气用的经纬度仍走 0.25 低通（和海拔仪一致）
            double la = rawLa, lo = rawLo;
            if (last != null && lastAt > 0) {
                la = last.getLatitude() + (rawLa - last.getLatitude()) * 0.25;
                lo = last.getLongitude() + (rawLo - last.getLongitude()) * 0.25;
            }
            Location n = new Location(loc);
            n.setLatitude(la); n.setLongitude(lo);
            last = n; lastAt = nowMs;
            state = "GPS 有效";
        }
        @Override public void onStatusChanged(String p, int s, Bundle e) {}
        @Override public void onProviderEnabled(String p) {}
        @Override public void onProviderDisabled(String p) {}
    };

    private static synchronized void register() {
        if (lm == null || app == null) return;
        if (registered && System.currentTimeMillis() - lastAt < 15000) return;
        try {
            boolean fine = app.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            boolean coarse = app.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            if (!fine && !coarse) { state = "无定位权限"; return; }
            try {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, listener, Looper.getMainLooper());
            } catch (Throwable ignored) {}
            try {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000, 0, listener, Looper.getMainLooper());
            } catch (Throwable ignored) {}
            Location g = fine ? lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) : null;
            Location n = (coarse || fine) ? lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) : null;
            if (g != null && (n == null || g.getTime() >= n.getTime())) { last = g; lastAt = g.getTime(); }
            else if (n != null) { last = n; lastAt = n.getTime(); }
            registered = true;
        } catch (Throwable t) {
            state = "注册失败：" + t.getMessage();
        }
    }

    /** 15s 无更新重注册（照文档第 2 节自愈） */
    public static void keepAlive() {
        long now = System.currentTimeMillis();
        if (now - nextRetry < 15000) return;
        nextRetry = now;
        if (lastAt == 0 || now - lastAt > 15000) {
            registered = false;
            register();
        }
    }

    /** JS 桥返回：ok=1 时带 lat/lon/acc/provider/ageMs */
    public static String json() {
        keepAlive();
        String diag = ",\"perm\":" + (permOk() ? 1 : 0)
                + ",\"adb\":" + (adbOk() ? 1 : 0);
        if (last == null || lastAt <= 0) {
            // 没定位也可能有磁力计航向，仍回带给前端转天空
            return "{\"ok\":0,\"heading\":" + String.format(java.util.Locale.US, "%.1f", heading)
                    + diag + ",\"state\":\"" + esc(state) + "\"}";
        }
        long age = System.currentTimeMillis() - lastAt;
        if (age > MAX_AGE) {
            return "{\"ok\":0,\"state\":\"定位过期\",\"ageMs\":" + age + "}";
        }
        Location l = last;
        return "{\"ok\":1"
                + ",\"lat\":" + String.format(java.util.Locale.US, "%.6f", l.getLatitude())
                + ",\"lon\":" + String.format(java.util.Locale.US, "%.6f", l.getLongitude())
                + ",\"acc\":" + String.format(java.util.Locale.US, "%.1f", l.getAccuracy())
                + ",\"heading\":" + String.format(java.util.Locale.US, "%.1f", heading)
                + ",\"headingAge\":" + (heading < 0f ? -1 : (System.currentTimeMillis() - headingAt))
                + ",\"provider\":\"" + esc(String.valueOf(l.getProvider())) + "\""
                + ",\"ageMs\":" + age + diag
                + ",\"state\":\"" + esc(state) + "\"}";
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }
}
