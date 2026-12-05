package com.joker.fake.location.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.fuck.e.R
import com.joker.fake.location.ui.main.MainActivity

/**
 * 前台服务的常驻通知（从 [MockLocationService] 拆出）。
 *
 * 渠道只建一次（建重复无副作用），点击回到首页；小图标必须是纯 alpha 的 drawable。
 *
 * @author Joker
 * @since 2025-07-12
 */
object MockNotification {

    /** 通知渠道 id，与历史版本保持一致，避免升级后出现两个渠道 */
    const val CHANNEL_ID = "ForegroundService"

    /**
     * 构建常驻通知
     */
    @JvmStatic
    fun create(context: Context): Notification {
        ensureChannel(context)

        val intent = Intent(context, MainActivity::class.java)
        // 服务在后台时启动 Activity 必须有 NEW_TASK；从通知点开则用系统的默认行为
        val activity = PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.notif_title))
            .setContentText(context.getString(R.string.notif_text))
            .setContentIntent(activity)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            // 通知栏小图标必须是纯 alpha 的 drawable，
            // 用 mipmap 里的 adaptive icon(ic_launcher_round) 会显示成空白方块
            .setSmallIcon(R.drawable.ic_stat_location)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    /**
     * 建渠道：低优先级、不震动、不亮灯、不显示角标
     */
    private fun ensureChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.setShowBadge(false)
        channel.enableVibration(false)
        channel.enableLights(false)

        val manager = context.getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }
}
