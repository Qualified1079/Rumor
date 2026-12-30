package com.rumor.mesh.ui.contacts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import com.rumor.mesh.core.model.OnlineStatus
import com.rumor.mesh.ui.blocks.AddBlockDialog
import com.rumor.mesh.ui.blocks.STILL_BLOCKED
import com.rumor.mesh.ui.theme.AwayGrey
import com.rumor.mesh.ui.theme.OnlineGreen
import com.rumor.mesh.ui.theme.RecentlyAmber

@Composable
fun ContactsScreen(
    onOpenThread: (peerId: String) -> Unit = {},
    viewModel: ContactsViewModel = koinViewModel(),
) {
    val contacts by viewModel.contacts.collectAsState()
    val isScanning by viewModel.isScanning.collectAsState()
    var blocking by remember { mutableStateOf<Pair<String, String>?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    blocking?.let { peer ->
        AddBlockDialog(
            peer = peer,
            onConfirm = { id, minutes, reason -> viewModel.block(id, minutes, reason); blocking = null },
            onDismiss = { blocking = null },
        )
    }

    Column(Modifier.fillMaxSize()) {
        SnackbarHost(snackbarHostState)
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Contacts", style = MaterialTheme.typography.titleLarge)
            IconButton(onClick = viewModel::scanForPeers, enabled = !isScanning) {
                if (isScanning) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Default.WifiFind, contentDescription = "Scan for peers")
                }
            }
        }

        if (contacts.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "No contacts yet — tap scan and stay near a peer running Rumor.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                    modifier = Modifier.padding(32.dp),
                )
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(vertical = 8.dp)) {
                items(contacts, key = { it.contact.userId }) { cws ->
                    ContactRow(
                        cws = cws,
                        onOpenThread = { onOpenThread(cws.contact.userId) },
                        onSetFriended = { viewModel.setFriended(cws.contact.userId, it) },
                        onSetAutoRelay = { viewModel.setAutoRelay(cws.contact.userId, it) },
                        onSetAlwaysSave = { viewModel.setAlwaysSave(cws.contact.userId, it) },
                        onRename = { viewModel.setDisplayName(cws.contact.userId, it) },
                        onToggleBlock = {
                            val id = cws.contact.userId
                            if (cws.isBlocked) {
                                viewModel.unblock(id) { scope.launch { snackbarHostState.showSnackbar(STILL_BLOCKED) } }
                            } else {
                                blocking = id to (cws.contact.displayName ?: truncatedId(id))
                            }
                        },
                    )
                    HorizontalDivider(modifier = Modifier.padding(start = 72.dp))
                }
            }
        }
    }
}

@Composable
private fun ContactRow(
    cws: ContactWithStatus,
    onOpenThread: () -> Unit,
    onSetFriended: (Boolean) -> Unit,
    onSetAutoRelay: (Boolean) -> Unit,
    onSetAlwaysSave: (Boolean) -> Unit,
    onRename: (String) -> Unit,
    onToggleBlock: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var renameOpen by remember { mutableStateOf(false) }
    val statusColor = presenceColor(cws.presence?.status)

    if (renameOpen) {
        RenameDialog(
            currentName = cws.contact.displayName ?: "",
            onDismiss = { renameOpen = false },
            onConfirm = { renameOpen = false; onRename(it) },
        )
    }

    ListItem(
        headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = cws.contact.displayName ?: truncatedId(cws.contact.userId),
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (cws.contact.isVerified) {
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        Icons.Default.VerifiedUser,
                        contentDescription = "Verified key",
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        supportingContent = {
            Text(
                text = truncatedId(cws.contact.userId),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            )
        },
        leadingContent = {
            ContactAvatar(
                initial = (cws.contact.displayName?.firstOrNull() ?: '#').uppercaseChar(),
                statusColor = statusColor,
            )
        },
        trailingContent = {
            Column(horizontalAlignment = Alignment.End) {
                if (cws.isBlocked) {
                    Text("Blocked", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                } else {
                    StatusLabel(status = cws.presence?.status)
                }
                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(Icons.Default.MoreVert, contentDescription = "Options", modifier = Modifier.size(18.dp))
                    }
                    ContactMenu(
                        expanded = menuExpanded,
                        onDismiss = { menuExpanded = false },
                        friended = cws.contact.friended,
                        autoRelay = cws.contact.autoRelay,
                        alwaysSave = cws.contact.alwaysSave,
                        onMessage = { menuExpanded = false; onOpenThread() },
                        onRename = { menuExpanded = false; renameOpen = true },
                        onSetFriended = onSetFriended,
                        onSetAutoRelay = onSetAutoRelay,
                        onSetAlwaysSave = onSetAlwaysSave,
                        blocked = cws.isBlocked,
                        onToggleBlock = { menuExpanded = false; onToggleBlock() },
                    )
                }
            }
        },
    )
}

@Composable
private fun ContactAvatar(initial: Char, statusColor: Color) {
    Box(contentAlignment = Alignment.BottomEnd) {
        Surface(
            modifier = Modifier.size(44.dp).clip(CircleShape),
            color = MaterialTheme.colorScheme.primaryContainer,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = initial.toString(),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
        Box(
            modifier = Modifier
                .size(12.dp)
                .clip(CircleShape)
                .background(statusColor),
        )
    }
}

@Composable
private fun StatusLabel(status: OnlineStatus?) {
    val (label, color) = when (status) {
        OnlineStatus.ONLINE   -> "Online"   to OnlineGreen
        OnlineStatus.RECENTLY -> "Recently" to RecentlyAmber
        else                  -> return
    }
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = color,
    )
}

@Composable
private fun RenameDialog(
    currentName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember { mutableStateOf(currentName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename contact") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text("Nickname") },
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name.trim()) },
                enabled = name.isNotBlank(),
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun ContactMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    friended: Boolean,
    autoRelay: Boolean,
    alwaysSave: Boolean,
    onMessage: () -> Unit,
    onRename: () -> Unit,
    onSetFriended: (Boolean) -> Unit,
    onSetAutoRelay: (Boolean) -> Unit,
    onSetAlwaysSave: (Boolean) -> Unit,
    blocked: Boolean,
    onToggleBlock: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("Message") },
            onClick = onMessage,
        )
        DropdownMenuItem(
            text = { Text("Rename") },
            onClick = onRename,
        )
        HorizontalDivider()
        // O136 — the explicit friend gesture; the trust signal the "known peers
        // only" inbox filter (O135) keys on.
        DropdownMenuItem(
            text = {
                Column(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Friend")
                        Switch(checked = friended, onCheckedChange = null, modifier = Modifier.height(24.dp))
                    }
                    Text(
                        "Trusted contact — the only senders who reach you when “Known peers only” is on.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    )
                }
            },
            onClick = { onSetFriended(!friended) },
        )
        DropdownMenuItem(
            text = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto-relay")
                    Switch(checked = autoRelay, onCheckedChange = null, modifier = Modifier.height(24.dp))
                }
            },
            onClick = { onSetAutoRelay(!autoRelay) },
        )
        DropdownMenuItem(
            text = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Always save")
                    Switch(checked = alwaysSave, onCheckedChange = null, modifier = Modifier.height(24.dp))
                }
            },
            onClick = { onSetAlwaysSave(!alwaysSave) },
        )
        HorizontalDivider()
        DropdownMenuItem(
            text = { Text(if (blocked) "Unblock" else "Block") },
            onClick = onToggleBlock,
        )
    }
}

private fun presenceColor(status: OnlineStatus?): Color = when (status) {
    OnlineStatus.ONLINE   -> OnlineGreen
    OnlineStatus.RECENTLY -> RecentlyAmber
    else                  -> AwayGrey
}

private fun truncatedId(userId: String): String =
    if (userId.length > 20) userId.take(16) + "…" else userId
