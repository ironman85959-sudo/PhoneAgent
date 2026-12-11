package com.mohit.phoneagent

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

class NotifListener : NotificationListenerService() {

    companion object {
        private val recent = ArrayDeque<JSONObject>()

        @Synchronized
        fun add(o: JSONObject) {
            recent.addFirst(o)
            while (recent.size > 50) recent.removeLast()
        }

        @Synchronized
        fun snapshot(): JSONArray {
            val a = JSONArray()
            recent.forEach { a.put(it) }
            return a
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val e = sbn.notification.extras
        add(
            JSONObject()
                .put("package", sbn.packageName)
                .put("title", e.getCharSequence("android.title")?.toString())
                .put("text", e.getCharSequence("android.text")?.toString())
                .put("time", sbn.postTime)
        )
    }
}
