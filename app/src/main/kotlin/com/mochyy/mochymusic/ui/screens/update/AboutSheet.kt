package com.mochyy.mochymusic.ui.screens.update

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mochyy.mochymusic.BuildConfig
import com.mochyy.mochymusic.ui.component.PopupSheetState

/** Minimal app information sheet. */
fun PopupSheetState.showAboutSheet(onOpenDevSpace: (Int) -> Unit = {}) {
    show {
        AboutSheetContent()
    }
}

@Composable
private fun AboutSheetContent() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
    ) {
        Text(
            text = "Mochy Music",
            fontSize = 28.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Version ${BuildConfig.VERSION_NAME}",
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(Modifier.height(18.dp))
        Text(
            text = "Licensed under the GNU General Public License v3.0. See LICENSE for the full text.",
            fontSize = 14.sp,
            lineHeight = 19.sp,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "Upstream copyright notices and attributions are listed in NOTICE.",
            fontSize = 14.sp,
            lineHeight = 19.sp,
        )
    }
}
