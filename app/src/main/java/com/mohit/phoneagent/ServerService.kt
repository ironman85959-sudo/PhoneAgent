package com.mohit.phoneagent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

class ServerService : Service() {

    companion object {
        const val PORT = 8765
        @Volatile
        var running = false

        fun token(ctx: Context): String {
            val sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
            var t = sp.getString("token", null)
            if (t == null) {
                t = java.util.UUID.randomUUID().toString().replace("-", "").take(20)
                sp.edit().putString("token", t).apply()
            }
            return t
        }
    }

    private var server: ApiServer? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("agent", "PhoneAgent", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "agent")
            .setContentTitle("PhoneAgent chal raha hai")
            .setContentText("PC agent is phone ko control kar sakta hai (port $PORT)")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, n)
        }
        if (server == null) {
            server = ApiServer(this, token(this), PORT).also { it.start() }
            running = true
        }
        return START_STICKY
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        running = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
