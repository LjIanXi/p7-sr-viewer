package com.xiaopeng.chejisr;

/**
 * 启动入口（launcher activity），本体逻辑仍在 {@link MainActivity}。
 *
 * 为什么单独包一层：车机 stm（Screen Task Manager）的 ScreenAreaController 用
 * 「包名/类名」作为 key 把解析后的区域配置（task.areas 等 meta-data）缓存到
 * system_server 内存（sConfigurations）里，且升级安装不一定触发缓存失效。
 * 结果就是改了 manifest 的 task.areas 也不生效（实测：把声明改成含 logical，
 * 日志里 calculateAppLunchExtras 的 list 仍是老的 [immersion, primary]）。
 *
 * 换一个组件名 = 换一个缓存 key，系统会重新调用 resolveConfiguration 读 meta-data。
 * 这个类只做入口，所有窗口/分屏逻辑不变。
 */
public class SrActivity extends MainActivity {
}
