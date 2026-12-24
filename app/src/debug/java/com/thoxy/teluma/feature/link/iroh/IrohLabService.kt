package com.thoxy.teluma.feature.link.iroh

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Debug builds only: the bench's commands without taking the screen, and its process kept running (Android freezes a
 * cached app a few seconds after it leaves the screen, its sockets with it):
 *
 *     adb shell am start-foreground-service -n com.thoxy.teluma.lab/com.thoxy.teluma.feature.link.iroh.IrohLabService --es cmd "'link state'"
 *
 * `--es cmd "'stop'"` ends the service (the endpoint is not touched).
 */
class IrohLabService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("lab", "iroh lab", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "lab").setContentTitle("iroh lab").setSmallIcon(android.R.drawable.stat_sys_upload).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(1, n)
        val cmd = intent?.getStringExtra("cmd")
        if (cmd == "stop") { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() } else if (cmd != null) Lab.run(this, cmd)
        return START_NOT_STICKY
    }
}
