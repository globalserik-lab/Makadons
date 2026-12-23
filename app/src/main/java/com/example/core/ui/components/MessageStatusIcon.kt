package com.example.core.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccessTime
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.domain.model.MessageStatus
import com.example.ui.theme.MakadonThemeExtras

@Composable
fun MessageStatusIcon(
    status: MessageStatus,
    size: Dp = 15.dp,
    modifier: Modifier = Modifier,
) {
    val extended = MakadonThemeExtras.colors
    when (status) {
        MessageStatus.PENDING -> Icon(
            imageVector = Icons.Outlined.AccessTime,
            contentDescription = "Pending send",
            tint = extended.warningBanner,
            modifier = modifier.size(size),
        )

        MessageStatus.SENDING -> Icon(
            imageVector = Icons.Outlined.AccessTime,
            contentDescription = "Sending",
            tint = extended.subtleMeta,
            modifier = modifier.size(size),
        )

        MessageStatus.SENT -> Icon(
            imageVector = Icons.Outlined.Check,
            contentDescription = "Sent",
            tint = extended.subtleMeta,
            modifier = modifier.size(size),
        )

        MessageStatus.DELIVERED -> Icon(
            imageVector = Icons.Outlined.DoneAll,
            contentDescription = "Delivered",
            tint = extended.subtleMeta,
            modifier = modifier.size(size),
        )

        MessageStatus.READ -> Icon(
            imageVector = Icons.Outlined.DoneAll,
            contentDescription = "Read",
            tint = extended.readReceipt,
            modifier = modifier.size(size),
        )

        MessageStatus.FAILED -> Icon(
            imageVector = Icons.Outlined.ErrorOutline,
            contentDescription = "Failed to send",
            tint = MaterialTheme.colorScheme.error,
            modifier = modifier.size(size),
        )
    }
}
