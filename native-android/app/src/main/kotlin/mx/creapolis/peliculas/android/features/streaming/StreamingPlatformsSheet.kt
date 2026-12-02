package mx.creapolis.peliculas.android.features.streaming

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import mx.creapolis.peliculas.android.R
import mx.creapolis.peliculas.android.core.prefs.StreamingCatalog
import mx.creapolis.peliculas.android.core.prefs.StreamingPlatform
import mx.creapolis.peliculas.android.core.prefs.StreamingPrefsStore

/**
 * Hoja modal reutilizable para elegir las plataformas de streaming del usuario.
 * Accesible desde Inicio y desde Cuenta.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun StreamingPlatformsSheet(
  store: StreamingPrefsStore,
  onDismiss: () -> Unit,
) {
  val selected by store.selected.collectAsState()
  val haptics = LocalHapticFeedback.current

  ModalBottomSheet(
    onDismissRequest = onDismiss,
  ) {
    Column(
      Modifier
        .fillMaxWidth()
        .navigationBarsPadding()
        .padding(horizontal = 20.dp)
        .padding(bottom = 24.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
          Text(
            stringResource(R.string.streaming_sheet_title),
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
          )
          Text(
            stringResource(R.string.streaming_sheet_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        if (selected.isNotEmpty()) {
          TextButton(onClick = { store.setAll(emptySet()) }) {
            Text(stringResource(R.string.streaming_clear))
          }
        }
      }

      FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        StreamingCatalog.ALL.forEach { platform ->
          PlatformChip(
            platform = platform,
            active = platform.id in selected,
            onClick = {
              haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
              store.toggle(platform.id)
            },
          )
        }
      }

      Spacer(Modifier.height(4.dp))
      Button(
        onClick = onDismiss,
        modifier = Modifier
          .fillMaxWidth()
          .height(48.dp),
        shape = RoundedCornerShape(14.dp),
      ) {
        Text(
          stringResource(R.string.done),
          style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
        )
      }
    }
  }
}

@Composable
private fun PlatformChip(
  platform: StreamingPlatform,
  active: Boolean,
  onClick: () -> Unit,
) {
  val accent = Color(platform.accentColor)
  val bg = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
  else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
  val borderColor = if (active) MaterialTheme.colorScheme.primary
  else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)

  Row(
    modifier = Modifier
      .clip(RoundedCornerShape(14.dp))
      .background(bg)
      .border(1.dp, borderColor, RoundedCornerShape(14.dp))
      .clickable(onClick = onClick)
      .padding(horizontal = 14.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      Modifier
        .size(10.dp)
        .clip(CircleShape)
        .background(accent),
    )
    Spacer(Modifier.width(8.dp))
    Text(
      platform.name,
      style = MaterialTheme.typography.bodyMedium.copy(
        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
      ),
      color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
    )
    if (active) {
      Spacer(Modifier.width(6.dp))
      Icon(
        Icons.Filled.Check,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(16.dp),
      )
    }
  }
}
