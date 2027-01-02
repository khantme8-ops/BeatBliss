package com.music.bitchord.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.Announcements
import java.text.DateFormat
import java.util.Date

/**
 * The announcements bell in Home's top bar, beside the Settings gear. The
 * badge counts announcements that arrived since the sheet was last opened.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TopBarAnnouncementsButton(
    unread: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    IconButton(onClick = onClick, modifier = modifier) {
        BadgedBox(
            badge = {
                if (unread > 0) {
                    Badge {
                        Text(if (unread > 99) "99+" else unread.toString())
                    }
                }
            },
        ) {
            Icon(
                Icons.Rounded.Notifications,
                contentDescription = if (unread > 0) {
                    stringResource(R.string.announcements_unread, unread)
                } else {
                    stringResource(R.string.announcements_title)
                },
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/**
 * The developer's announcements, newest first. Opening the sheet is what
 * marks them read, so the bell's badge clears once they have been seen —
 * including a list that only lands from the network while the sheet is up.
 * Offline, the last list fetched is shown; with nothing cached, a plain
 * "couldn't load" line stands in rather than an empty sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AnnouncementsSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val items by Announcements.items.collectAsStateWithLifecycle()
    val loading by Announcements.loading.collectAsStateWithLifecycle()
    val unavailable by Announcements.unavailable.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { Announcements.refresh(context) }
    LaunchedEffect(items) {
        if (items.isNotEmpty()) Announcements.markAllRead(context)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
        ) {
            Text(
                text = stringResource(R.string.announcements_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(16.dp))
            when {
                items.isNotEmpty() -> LazyColumn(
                    modifier = Modifier.heightIn(max = 520.dp),
                ) {
                    items(items, key = { it.id }) { announcement ->
                        Column(Modifier.padding(vertical = 12.dp)) {
                            if (announcement.title.isNotBlank()) {
                                Text(
                                    text = announcement.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            val date = announcementDateLabel(announcement)
                            if (date != null) {
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = date,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (announcement.body.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = announcement.body,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
                loading -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
                else -> Text(
                    text = stringResource(
                        if (unavailable) {
                            R.string.announcements_unavailable
                        } else {
                            R.string.announcements_empty
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            }
        }
    }
}

/** A readable date for [announcement], or its raw text when unparseable. */
private fun announcementDateLabel(announcement: Announcements.Announcement): String? {
    val millis = announcement.dateMillis
    if (millis != null) {
        return DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(millis))
    }
    return announcement.dateText?.takeIf { it.isNotBlank() }
}
