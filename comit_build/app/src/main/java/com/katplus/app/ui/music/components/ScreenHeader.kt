package com.katplus.app.ui.music.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.katplus.app.ui.theme.White
import com.vkontakte.music.R

/**
 * Title row used on every tab screen. The EMO mark sits inline right after
 * the title text — present but quiet.
 *
 * `trailing` is laid out at the row end (e.g. cache action button).
 */
@Composable
fun ScreenHeader(
    title: String,
    /**
     * When non-null the EMO mark becomes tappable. Library uses it to toggle
     * the slide-out live search; screens that pass null keep a static logo.
     */
    onLogoClick: (() -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 24.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = White
        )
        Spacer(modifier = Modifier.width(12.dp))
        Image(
            painter = painterResource(R.drawable.emo_logo),
            contentDescription = if (onLogoClick != null) "Поиск" else null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(34.dp)
                .alpha(if (onLogoClick != null) 0.9f else 0.65f)
                .then(
                    if (onLogoClick != null) Modifier.clickable(onClick = onLogoClick)
                    else Modifier
                )
        )
        Spacer(modifier = Modifier.weight(1f))
        trailing()
    }
}
