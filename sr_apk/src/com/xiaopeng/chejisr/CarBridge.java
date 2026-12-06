package com.xiaopeng.chejisr;

import android.os.IBinder;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * 车机侧车辆信号读取（只读，不改任何车辆状态）。
 *
 * 路径与原厂 worker / P7仪表助手一致，全程反射，不需要额外依赖：
 *   ServiceManager.getService("car_service")
 *     → android.car.ICar.getCarService("property")
 *     → ICarProperty.getProperty(propId, area=0)
 *     → CarPropertyValue.getValue()
 *
 * 注意必须走 "property" 子服务，不是 "xp_vehicle"：IXpVehicle 上没有
 * getProperty(int,int)，调错会抛 NoSuchMethodException，表现就是永远读不到。
 *
 * 盲区（BSD）两个属性来自 SCU（车身控制器），P7 上是 0x21402623/0x21402624。
 * 这两个值在车机上可能因为 "getProperty 冻结"（读到 1 之后服务端再变 0 收不到）
 * 而卡住 —— 所以上层还留了 adb dumpsys 作为二次源，见 BsdSource。
 */
public final class CarBridge {

    private static final String TAG = "SrCar";

    /** SCU_BSD_LEFT_WARNING（左盲区，0/1） */
    public static final int PROP_BSD_LEFT = 0x21402624;
    /** SCU_BSD_RIGHT_WARNING（右盲区，0/1） */
    public static final int PROP_BSD_RIGHT = 0x21402623;

    /* ---- 辅助驾驶状态（用于把自车车道线染蓝）----
       ID 来自车机 `dumpsys car_service` 的属性表，实测可读：
         SCU_LCC_SW    (0x2140260e)  LCC 开关
         SCU_ACC_ST    (0x21402634)  ACC 状态
         SCU_XPILOT_ST (0x21402628)  XPILOT 总状态
       值域尚未标定（待实车开 LCC 对照），先原样透传给前端。 */
    public static final int PROP_LCC_SW = 0x2140260E;
    public static final int PROP_ACC_ST = 0x21402634;
    public static final int PROP_XPILOT_ST = 0x21402628;

    private static Object propApi;
    private static ClassLoader carLoader;
    private static String desc;
    private static String lastErr = "未初始化";

    private CarBridge() {
    }

    public static String lastError() {
        return lastErr;
    }

    private static ClassLoader car() {
        if (carLoader == null) {
            try {
                carLoader = new dalvik.system.PathClassLoader(
                        "/system/framework/android.car.jar", CarBridge.class.getClassLoader());
                carLoader.loadClass("android.car.ICar");   // 探一下，失败就退回系统 loader
            } catch (Throwable t) {
                carLoader = CarBridge.class.getClassLoader();
            }
        }
        return carLoader;
    }

    /** 反射拿到 ICarProperty 代理，失败返回 null（只试一次，之后靠 lastError 提示） */
    private static synchronized Object api() {
        if (propApi != null) return propApi;
        try {
            ClassLoader cl = car();
            IBinder carSvc = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "car_service");
            if (carSvc == null) {
                lastErr = "car_service 不存在";
                return null;
            }
            Object iCar = cl.loadClass("android.car.ICar$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, carSvc);
            Object prop = cl.loadClass("android.car.ICar")
                    .getMethod("getCarService", String.class).invoke(iCar, "property");
            if (prop == null) {
                lastErr = "property 服务不存在";
                return null;
            }
            desc = ((IBinder) prop).getInterfaceDescriptor();
            Object stub = cl.loadClass(desc + "$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, prop);
            propApi = stub;
            lastErr = null;
            Log.i(TAG, "ICarProperty 就绪: " + desc);
            return propApi;
        } catch (Throwable t) {
            lastErr = shortErr(t);
            Log.w(TAG, "拿 ICarProperty 失败: " + lastErr);
            return null;
        }
    }

    private static Object raw(int id) {
        Object api = api();
        if (api == null) return null;
        try {
            ClassLoader cl = car();
            Object v = cl.loadClass(desc).getMethod("getProperty", int.class, int.class)
                    .invoke(api, id, 0);
            return cl.loadClass("android.car.hardware.CarPropertyValue")
                    .getMethod("getValue").invoke(v);
        } catch (Throwable t) {
            lastErr = shortErr(t.getCause() != null ? t.getCause() : t);
            return null;
        }
    }

    /** 左盲区；null = 读不到（调用方保持上一状态，不要当成"没有车"） */
    public static Boolean readBsdLeft() {
        Object v = raw(PROP_BSD_LEFT);
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        return null;
    }

    /** 右盲区；null = 读不到 */
    public static Boolean readBsdRight() {
        Object v = raw(PROP_BSD_RIGHT);
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        return null;
    }

    public static boolean available() {
        return api() != null;
    }

    /** 通用 int 属性读取；读不到返回 Integer.MIN_VALUE（调用方据此保持上一状态） */
    public static int readInt(int id) {
        Object v = raw(id);
        return (v instanceof Number) ? ((Number) v).intValue() : Integer.MIN_VALUE;
    }

    private static String shortErr(Throwable t) {
        String s = t.getClass().getSimpleName();
        if (t.getMessage() != null) s += ": " + t.getMessage();
        if (s.length() > 90) s = s.substring(0, 90);
        return s;
    }
}
