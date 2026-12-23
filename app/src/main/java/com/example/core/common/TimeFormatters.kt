package com.example.core.common

import com.google.firebase.Timestamp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object TimeFormatters {

    fun formatConversationTime(timestamp: Timestamp?): String {
        val date = timestamp?.toDate() ?: return ""
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply { time = date }

        return when {
            isSameDay(now, target) -> SimpleDateFormat("HH:mm", Locale.getDefault()).format(date)
            isYesterday(now, target) -> "Yesterday"
            isSameYear(now, target) -> SimpleDateFormat("MMM d", Locale.getDefault()).format(date)
            else -> SimpleDateFormat("yyyy/MM/dd", Locale.getDefault()).format(date)
        }
    }

    fun formatMessageTime(timestamp: Timestamp?): String {
        val date = timestamp?.toDate() ?: return ""
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(date)
    }

    fun formatDateDivider(timestamp: Timestamp?): String {
        val date = timestamp?.toDate() ?: return "Today"
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply { time = date }
        return when {
            isSameDay(now, target) -> "Today"
            isYesterday(now, target) -> "Yesterday"
            isSameYear(now, target) -> SimpleDateFormat("EEEE, MMM d", Locale.getDefault()).format(date)
            else -> SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(date)
        }
    }

    fun formatLastSeen(online: Boolean, lastSeen: Timestamp?): String {
        if (online) return "Online"
        val date = lastSeen?.toDate() ?: return "Offline"
        val now = Calendar.getInstance()
        val target = Calendar.getInstance().apply { time = date }
        return when {
            isSameDay(now, target) -> "Last seen ${SimpleDateFormat("HH:mm", Locale.getDefault()).format(date)}"
            isYesterday(now, target) -> "Last seen yesterday"
            else -> "Last seen ${SimpleDateFormat("MMM d", Locale.getDefault()).format(date)}"
        }
    }

    fun dateKey(timestamp: Timestamp?): String {
        val date = timestamp?.toDate() ?: Date()
        return SimpleDateFormat("yyyyMMdd", Locale.US).format(date)
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        var size = bytes.toDouble()
        var idx = 0
        while (size >= 1024 && idx < units.lastIndex) {
            size /= 1024.0
            idx++
        }
        return if (idx == 0) "$bytes B" else String.format(Locale.US, "%.1f %s", size, units[idx])
    }

    private fun isSameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    private fun isYesterday(now: Calendar, target: Calendar): Boolean {
        val prev = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        return isSameDay(prev, target)
    }

    private fun isSameYear(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
}
