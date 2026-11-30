package com.example.divide.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.example.divide.data.Expense
import com.example.divide.data.LocalRepository
import com.example.divide.sync.nearby.rememberNearbyPermissionsLauncher
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Screen used to add/edit individual expenses within a specific trip.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddExpenseScreen(
    tripId: String,
    syncViewModel: SyncViewModel,
    onBack: () -> Unit
) {
    // Observe the list of trips (with details) and current profile
    val trips by LocalRepository.trips.collectAsState()
    val profile by LocalRepository.profile.collectAsState()
    
    // Find the specific trip we are currently viewing
    val tripDetails = trips.find { it.group.id == tripId }
    if (tripDetails == null) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Trip not found") },
                    navigationIcon = { TextButton(onClick = onBack) { Text("Back") } }
                )
            }
        ) { padding ->
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Text("This trip is unavailable. Go back and open it again.")
            }
        }
        return
    }
    val group = tripDetails.group
    
    // UI State for form fields
    var expenseName by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    
    // Adjust local player's name and upiId based on current profile, filtering out simulated test users
    val displayUsers = remember(tripDetails.users, profile) {
        tripDetails.users
            .filterNot { it.id.startsWith("simulated_") || it.name.contains("Test Device") }
            .map { if (it.isLocalPlayer) it.copy(name = profile.name, upiId = profile.upiId) else it }
    }

    var paidBy by remember(displayUsers) { mutableStateOf(displayUsers.firstOrNull()) }
    var sharedBy by remember(displayUsers) { mutableStateOf(displayUsers) }
    val selectedPayer = paidBy
    
    var editingExpenseId by remember { mutableStateOf<String?>(null) }
    var expenseToDelete by remember { mutableStateOf<Expense?>(null) }
    
    val focusManager = LocalFocusManager.current
    var paidByExpanded by remember { mutableStateOf(false) }
    var sharedByExpanded by remember { mutableStateOf(false) }
    
    val dateFormatter = remember { SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()) }

    val syncState by syncViewModel.syncState.collectAsState()
    val discoveredUsers by syncViewModel.discoveredUsers.collectAsState()
    val connectedParticipant by syncViewModel.connectedParticipant.collectAsState()
    val syncError by syncViewModel.syncError.collectAsState()
    val pendingConnection by syncViewModel.pendingConnection.collectAsState()
    val webRtcRoomId by syncViewModel.webRtcRoomId.collectAsState()
    var showSyncDialog by remember { mutableStateOf(false) }
    var joinRoomIdInput by remember { mutableStateOf("") }
    
    val clipboardManager = androidx.compose.ui.platform.LocalClipboardManager.current

    val permissionLauncher = rememberNearbyPermissionsLauncher(
        onPermissionsGranted = { 
            // Removed automatic startSearchingForFriends for pure WebRTC flow
            showSyncDialog = true 
        }
    )

    pendingConnection?.let { pending ->
        AuthPinDialog(
            pendingConnection = pending,
            onAccept = { syncViewModel.acceptPendingConnection() },
            onReject = { syncViewModel.rejectPendingConnection() }
        )
    }

    LaunchedEffect(connectedParticipant) {
        connectedParticipant?.let { user ->
            LocalRepository.addUserToTrip(user)
        }
    }

    if (showSyncDialog) {
        AlertDialog(
            onDismissRequest = { 
                if (syncState != SyncState.CONNECTED) {
                    syncViewModel.stopSync()
                }
                showSyncDialog = false 
            },
            title = { Text("Add People to ${group.name}") },
            text = {
                Column {
                    Text(
                        "Share this trip using the Room ID below, or join an existing room.",
                        style = MaterialTheme.typography.bodyMedium
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    syncError?.let { err ->
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        ) {
                            Text(
                                text = err,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                    }

                    when (syncState) {
                        SyncState.ADVERTISING -> {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text("Waiting for guest...", style = MaterialTheme.typography.bodyMedium)
                                }
                                Spacer(modifier = Modifier.height(16.dp))
                                webRtcRoomId?.let { roomId ->
                                    Card(
                                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                                        modifier = Modifier.fillMaxWidth().padding(8.dp)
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(16.dp).fillMaxWidth(),
                                            horizontalAlignment = Alignment.CenterHorizontally
                                        ) {
                                            Text("Room ID", style = MaterialTheme.typography.labelSmall)
                                            Text(
                                                text = roomId,
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(vertical = 8.dp)
                                            )
                                            OutlinedButton(onClick = {
                                                clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(roomId))
                                            }) {
                                                Text("Copy ID")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        SyncState.CONNECTING -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(modifier = Modifier.width(10.dp))
                                Text("Connecting to room...", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        SyncState.CONNECTED -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Default.CheckCircle,
                                    contentDescription = "Connected",
                                    tint = Color.Green,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    "Connected securely via WebRTC!",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                        SyncState.IDLE, SyncState.ERROR, SyncState.DISCONNECTED -> {
                            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                Button(
                                    onClick = { syncViewModel.startHosting(tripId) },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Create Room (Host)")
                                }
                                HorizontalDivider()
                                Column {
                                    OutlinedTextField(
                                        value = joinRoomIdInput,
                                        onValueChange = { joinRoomIdInput = it },
                                        label = { Text("Enter Room ID") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    OutlinedButton(
                                        onClick = { 
                                            if (joinRoomIdInput.isNotBlank()) {
                                                syncViewModel.joinWebRtcRoom(tripId, joinRoomIdInput.trim())
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = joinRoomIdInput.isNotBlank()
                                    ) {
                                        Text("Join Room")
                                    }
                                }
                            }
                        }
                        else -> {}
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = {
                    if (syncState != SyncState.CONNECTED) {
                        syncViewModel.stopSync()
                    }
                    showSyncDialog = false
                }) {
                    Text(if (syncState == SyncState.CONNECTED) "Done" else "Close")
                }
            }
        )
    }

    if (syncState == SyncState.DISCONNECTED) {
        ConnectionLostDialog(
            onReconnect = {
                syncViewModel.dismissDisconnectedState()
                permissionLauncher()
            },
            onDismiss = {
                syncViewModel.dismissDisconnectedState()
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("${group.name} Expenses") },
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("Back") }
                },
                actions = {
                    val indicatorColor = when (syncState) {
                        SyncState.CONNECTED -> Color.Green
                        SyncState.DISCONNECTED -> Color(0xFFFFA000)
                        SyncState.ERROR -> Color.Red
                        else -> Color.Gray
                    }
                    val labelText = when (syncState) {
                        SyncState.IDLE -> "Sync"
                        SyncState.ADVERTISING -> "Hosting"
                        SyncState.DISCOVERING -> "Searching"
                        SyncState.CONNECTING -> "Connecting"
                        SyncState.CONNECTED -> "Connected"
                        SyncState.DISCONNECTED -> "Connection lost"
                        SyncState.ERROR -> "Sync error"
                    }
                    TextButton(onClick = {
                        if (syncState == SyncState.IDLE || syncState == SyncState.DISCONNECTED) {
                            permissionLauncher()
                        } else {
                            syncViewModel.stopSync()
                        }
                    }) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(color = indicatorColor, shape = CircleShape)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            imageVector = if (syncState == SyncState.IDLE || syncState == SyncState.DISCONNECTED) Icons.Default.Sync else Icons.Default.Close,
                            contentDescription = "Sync",
                            tint = if (syncState == SyncState.CONNECTED) Color.Green else LocalContentColor.current,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = labelText,
                            color = if (syncState == SyncState.CONNECTED) Color.Green else LocalContentColor.current
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp)
        ) {
            // Participants header with direct Add People action
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Trip Participants (${displayUsers.size})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = displayUsers.joinToString(", ") { it.name },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Button(
                        onClick = { permissionLauncher() },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.Default.PersonAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Add People", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            // Expense input field
            Text(if (editingExpenseId == null) "Expense Name" else "Editing Expense (Name cannot be changed)")
            TextField(
                value = expenseName,
                onValueChange = { expenseName = it },
                placeholder = { Text("e.g. Lunch at hotel") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                readOnly = editingExpenseId != null,
                enabled = editingExpenseId == null,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Amount input field
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Enter Amount", modifier = Modifier.weight(1f))
                TextField(
                    value = amount,
                    onValueChange = { amount = it },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                    modifier = Modifier.width(150.dp),
                    singleLine = true
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            if (displayUsers.isEmpty()) {
                Text(
                    "Add a participant before recording an expense.",
                    color = MaterialTheme.colorScheme.error
                )
            } else {
            // Dropdowns for Payer and Participants
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Box {
                    OutlinedButton(onClick = { paidByExpanded = true }) {
                        Text("Paid by: ${selectedPayer?.name ?: "Select payer"}")
                    }
                    DropdownMenu(expanded = paidByExpanded, onDismissRequest = { paidByExpanded = false }) {
                        displayUsers.forEach { user ->
                            DropdownMenuItem(
                                text = { Text(user.name) },
                                onClick = {
                                    paidBy = user
                                    paidByExpanded = false
                                }
                            )
                        }
                    }
                }

                Box {
                    OutlinedButton(onClick = { sharedByExpanded = true }) {
                        Text("To be shared by: ${if (sharedBy.size == displayUsers.size) "All" else "${sharedBy.size} users"}")
                    }
                    DropdownMenu(expanded = sharedByExpanded, onDismissRequest = { sharedByExpanded = false }) {
                        displayUsers.forEach { user ->
                            val isSelected = sharedBy.any { it.id == user.id }
                            DropdownMenuItem(
                                text = { 
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = isSelected, onCheckedChange = null)
                                        Text(user.name)
                                    }
                                },
                                onClick = {
                                    sharedBy = if (isSelected) sharedBy.filterNot { it.id == user.id } else sharedBy + user
                                }
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            }

            // Action: Save Expense (Adds data to DB and logs SyncEvent)
            Button(
                onClick = {
                    val amountDouble = amount.toDoubleOrNull() ?: 0.0
                    if (selectedPayer != null && expenseName.isNotBlank() && amountDouble > 0 && sharedBy.isNotEmpty()) {
                        if (editingExpenseId != null) {
                            val originalExpense = tripDetails.expenses.find { it.id == editingExpenseId }
                            originalExpense?.let {
                                val updatedExpense = it.copy(
                                    amount = amountDouble,
                                    payerId = selectedPayer.id,
                                    participantIds = sharedBy.map { u -> u.id }
                                )
                                LocalRepository.updateExpense(updatedExpense)
                            }
                        } else {
                            val newExpense = Expense(
                                groupId = tripId,
                                name = expenseName,
                                amount = amountDouble,
                                payerId = selectedPayer.id,
                                participantIds = sharedBy.map { it.id }
                            )
                            LocalRepository.addExpense(newExpense)
                        }
                        
                        expenseName = ""
                        amount = ""
                        editingExpenseId = null
                        focusManager.clearFocus()
                    }
                },
                enabled = displayUsers.isNotEmpty(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (editingExpenseId == null) "Save Expense" else "Update Expense")
            }

            if (editingExpenseId != null) {
                TextButton(
                    onClick = {
                        editingExpenseId = null
                        expenseName = ""
                        amount = ""
                    },
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) {
                    Text("Cancel Edit")
                }
            }

            Spacer(modifier = Modifier.height(32.dp))

            Text(
                text = "expenses",
                fontWeight = FontWeight.Bold,
                textDecoration = TextDecoration.Underline,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            // List of added expenses (Active only) with Edit/Delete options
            val activeExpenses = remember(tripDetails.expenses) {
                tripDetails.expenses.filter { !it.isDeleted }
            }
            
            var expandedExpenseId by remember { mutableStateOf<String?>(null) }

            LazyColumn(modifier = Modifier.weight(1f)) {
                items(activeExpenses) { expense ->
                    val isExpanded = expandedExpenseId == expense.id

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clickable {
                                expandedExpenseId = if (isExpanded) null else expense.id
                            },
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = expense.name, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    text = dateFormatter.format(Date(expense.timestamp)),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(text = "₹${"%.2f".format(expense.amount)}", fontWeight = FontWeight.Bold)

                                if (isExpanded) {
                                    val payerName = displayUsers.find { it.id == expense.payerId }?.name ?: "Unknown"
                                    val sharedNames = displayUsers
                                        .filter { expense.participantIds.contains(it.id) }
                                        .joinToString(", ") { it.name }
                                        .ifEmpty { "None" }

                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "paid by: $payerName",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = "shared by: $sharedNames",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            IconButton(onClick = {
                                editingExpenseId = expense.id
                                expenseName = expense.name
                                amount = expense.amount.toString()
                                paidBy = displayUsers.find { it.id == expense.payerId } ?: displayUsers.firstOrNull()
                                sharedBy = displayUsers.filter { expense.participantIds.contains(it.id) }
                            }) {
                                Icon(Icons.Default.Edit, contentDescription = "Edit Expense")
                            }

                            IconButton(onClick = { expenseToDelete = expense }) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete Expense", tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }
    }

    // Deletion confirmation dialog
    expenseToDelete?.let { expense ->
        AlertDialog(
            onDismissRequest = { expenseToDelete = null },
            title = { Text("Delete Expense") },
            text = { Text("You are about to delete this expense (${expense.name}), are you sure?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        LocalRepository.deleteExpense(expense)
                        expenseToDelete = null
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { expenseToDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}
