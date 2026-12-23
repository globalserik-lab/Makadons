package com.example.core.ui.components

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.ui.theme.MakadonThemeExtras
import kotlin.math.abs

private val AvatarPalette = listOf(
    Color(0xFF0A5960),
    Color(0xFF1F6F8B),
    Color(0xFF2D6A4F),
    Color(0xFF6B4E71),
    Color(0xFF8C5A3C),
    Color(0xFF3A5A78),
    Color(0xFF0F766E),
)

@Composable
fun MakadonAvatar(
    name: String,
    photoUrl: String = "",
    avatarThumbBase64: String = "",
    isGroup: Boolean = false,
    size: Dp = 48.dp,
    online: Boolean? = null,
    modifier: Modifier = Modifier,
) {
    val initials = remember(name) {
        val parts = name.trim().split("\\s+".toRegex()).filter { it.isNotBlank() }
        when {
            parts.size >= 2 -> "${parts[0].first()}${parts[1].first()}".uppercase()
            parts.isNotEmpty() -> parts[0].take(2).uppercase()
            else -> "MK"
        }
    }
    val bgColor = remember(name, isGroup) {
        if (isGroup && name.isBlank()) AvatarPalette[0]
        else AvatarPalette[abs(name.hashCode()) % AvatarPalette.size]
    }
    val thumbBitmap = remember(avatarThumbBase64) {
        if (avatarThumbBase64.isBlank()) {
            null
        } else {
            runCatching {
                val bytes = Base64.decode(avatarThumbBase64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }.getOrNull()
        }
    }
    val indicatorSize = (size * 0.27f).coerceIn(10.dp, 15.dp)

    Box(modifier = modifier.size(size)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(CircleShape)
                .background(bgColor),
            contentAlignment = Alignment.Center,
        ) {
            if (isGroup && name.isBlank()) {
                Icon(
                    imageVector = Icons.Outlined.Group,
                    contentDescription = "Group avatar",
                    tint = Color.White,
                    modifier = Modifier.size(size * 0.52f),
                )
            } else {
                Text(
                    text = initials,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = (size.value * 0.36f).sp,
                )
            }

            if (thumbBitmap != null) {
                Image(
                    bitmap = thumbBitmap,
                    contentDescription = "$name avatar",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(CircleShape),
                )
            } else if (photoUrl.isNotBlank()) {
                AsyncImage(
                    model = photoUrl,
                    contentDescription = "$name avatar",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(CircleShape),
                )
            }
        }

        if (isGroup) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 1.dp, y = 1.dp)
                    .size((size * 0.34f).coerceIn(14.dp, 20.dp))
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
                    .border(1.5.dp, MaterialTheme.colorScheme.surface, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Group,
                    contentDescription = "Group",
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size((size * 0.20f).coerceIn(9.dp, 12.dp)),
                )
            }
        } else if (online == true) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 1.dp, y = 1.dp)
                    .size(indicatorSize)
                    .clip(CircleShape)
                    .background(MakadonThemeExtras.colors.onlineIndicator)
                    .border(2.dp, MaterialTheme.colorScheme.surface, CircleShape),
            )
        }
    }
}
