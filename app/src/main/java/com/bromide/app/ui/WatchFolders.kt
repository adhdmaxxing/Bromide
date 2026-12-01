package com.bromide.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bromide.app.PhotoWatcher
import com.bromide.app.R
import com.bromide.app.Settings

/**
 * Opens Android's folder picker (at DCIM) so you can show Bromide where your camera app
 * saves photos. Bromide keeps read access to that folder only. [onDone] gets whether a
 * folder was added.
 */
@Composable
fun rememberFolderPicker(settings: Settings, onDone: (Boolean) -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        onDone(uri != null && PhotoWatcher.addFolder(context, settings, uri))
    }
    return { runCatching { launcher.launch(PhotoWatcher.pickerStart) } }
}

/** The picked folders, each with a Remove button. */
@Composable
fun WatchFolderList(folders: List<Uri>, onRemove: (Uri) -> Unit) {
    folders.forEach { f ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(PhotoWatcher.label(f), style = MaterialTheme.typography.bodyLarge, maxLines = 1,
                 overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(vertical = 4.dp))
            TextButton(onClick = { onRemove(f) }) { Text(stringResource(R.string.remove), color = FB.Muted) }
        }
    }
}
