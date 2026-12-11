package com.mohit.phoneagent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder

/** In-phone agent ko foreground mein chalata hai taaki doosre apps mein jaane par bhi na ruke. */
class AgentService : Service() {

    companion object {
        const val ACTION_STOP = "stop"
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AgentRunner.cancel = true
            return START_NOT_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("agent_run", "PhoneAgent task", NotificationManager.IMPORTANCE_LOW)
        )
        val stopPi = PendingIntent.getService(
            this, 0,
            Intent(this, AgentService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, "agent_run")
            .setContentTitle("PhoneAgent kaam kar raha hai")
            .setContentText("Rokne ke liye STOP dabao")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_delete), "STOP", stopPi
                ).build()
            )
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(2, n)
        }

        if (AgentRunner.running) return START_NOT_STICKY
        val provider = intent?.getStringExtra("provider") ?: "gemini"
        val key = intent?.getStringExtra("key") ?: ""
        val model = intent?.getStringExtra("model") ?: "claude-sonnet-5-5"
        val task = intent?.getStringExtra("task") ?: ""
        Thread {
            AgentRunner.run(applicationContext, provider, key, model, task)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }.start()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
