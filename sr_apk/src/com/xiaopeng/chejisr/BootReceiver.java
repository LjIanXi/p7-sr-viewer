package com.xiaopeng.chejisr;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 开机自启：车机重启后把接收服务拉起来，仪表侧 srstream.sh 一开机就能连上 7000。
 *
 * 不做界面——只在后台起服务。用户点开 App 时页面会从服务取到缓存的最近一帧。
 */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        String a = intent == null ? "" : String.valueOf(intent.getAction());
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a)
                && !"android.intent.action.LOCKED_BOOT_COMPLETED".equals(a)) {
            return;
        }
        Log.i("SrBoot", "开机自启，拉起接收服务");
        SrReceiverService.ensureStarted(ctx);
        // 仪表端不再装任何自启：由车机开机后通过 30510 执行 /data/sr/srboot.sh
        SrAutoStart.schedule(ctx);
    }
}
