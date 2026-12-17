package com.ridervoice.ui.screens.expenses

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ridervoice.R
import com.ridervoice.data.local.entities.RideSessionEntity
import com.ridervoice.expenses.*
import com.ridervoice.ui.theme.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.style.TextOverflow
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.platform.LocalLifecycleOwner
import kotlinx.coroutines.delay

@Composable
internal fun ExpensesCard(onClick: () -> Unit) {
    Surface(
        color = PaperRaised, border = BorderStroke(1.dp, InkHairline),
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(44.dp).background(PopContainer, CircleShape), Alignment.Center) {
                Text(inrSymbol, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = Pop)
            }
            Column(Modifier.weight(1f)) {
                Heading(stringResource(R.string.split_title))
                Hint(stringResource(R.string.split_subtitle))
            }
            Icon(RvIcons.Forward, null, tint = Ink)
        }
    }
}

@Composable
internal fun ExpensesScreen(onBack: () -> Unit, onReplay: (String) -> Unit, model: ExpensesViewModel = hiltViewModel()) {
    Surface(color = Paper, contentColor = Ink, modifier = Modifier.fillMaxSize()) {
        val trips = model.trips
        if (trips == null) {
            Column(Modifier.rvTopSafeArea().padding(20.dp)) {
                IconButton(onClick = onBack) { Icon(RvIcons.Back, stringResource(R.string.cd_back)) }
                if (model.loadingFailed) {
                    Text(stringResource(R.string.split_error))
                    TextButton(onClick = model::load) { Text(stringResource(R.string.action_retry)) }
                } else CircularProgressIndicator()
            }
        } else {
            val lifecycle = LocalLifecycleOwner.current.lifecycle
            LaunchedEffect(lifecycle, model) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    while (true) {
                        model.catchUp()
                        delay(30_000L)
                    }
                }
            }
            ExpensesContent(trips, model.displayName, model.friends.keys.toList(), model.saving || model.syncing, onBack,
                model.ride, onReplay, model.syncing, model.syncMessage, model::sync,
                model.shared, model.friends, model.sharedFailed, model::refreshShared, model.pending, model::syncPending, model::save)
        }
        if (model.saveFailed) {
            AlertDialog(onDismissRequest = model::dismissError,
                text = { Text(stringResource(R.string.split_save_error)) },
                confirmButton = {
                    TextButton(onClick = model::dismissError) { Text(stringResource(R.string.action_close)) }
                })
        }
    }
}

private enum class Page { GROUPS, GROUP, ROSTER, BILL }

@Composable
internal fun ExpensesContent(
    trips: List<Trip>,
    displayName: String,
    suggestions: List<String>,
    saving: Boolean,
    onBack: () -> Unit,
    ride: RideSessionEntity? = null,
    onReplay: (String) -> Unit = {},
    syncing: Boolean = false,
    syncMessage: Int = R.string.split_local,
    sync: () -> Unit = {},
    shared: List<Trip> = emptyList(),
    friends: Map<String, String> = emptyMap(),
    sharedFailed: Boolean = false,
    refreshShared: () -> Unit = {},
    pending: Set<String> = emptySet(),
    retry: () -> Unit = {},
    save: (List<Trip>, () -> Unit) -> Unit
) {
    val linked = ride?.let { session -> trips.firstOrNull { it.rideId == session.id } }
    var active by rememberSaveable { mutableStateOf(linked?.id) }
    var page by rememberSaveable { mutableStateOf(when {
        linked != null -> Page.GROUP
        ride != null -> Page.ROSTER
        else -> Page.GROUPS
    }) }
    var creatingForRide by rememberSaveable { mutableStateOf(ride != null && linked == null) }
    var edit by rememberSaveable { mutableIntStateOf(-1) }
    val trip = (shared + trips).find { it.id == active }
    LaunchedEffect(trip, page) {
        if (page == Page.GROUP && trip == null) {
            active = null
            page = Page.GROUPS
        }
    }
    fun open(next: Trip?) {
        active = next?.id
        creatingForRide = false
        page = if (next == null) Page.GROUPS else Page.GROUP
        edit = -1
    }
    fun persist(next: Trip?) {
        val others = trips.filterNot { it.id == active }
        val saved = if (creatingForRide) next?.copy(rideId = ride?.id) else next
        save(listOfNotNull(saved) + others) { open(saved) }
    }
    fun back() {
        if (saving && !syncing) return
        when (page) {
            Page.GROUPS -> onBack()
            Page.GROUP -> open(null)
            else -> open(trip)
        }
    }
    BackHandler { back() }
    val title = when (page) {
        Page.GROUPS -> stringResource(R.string.split_title)
        Page.GROUP -> trip?.name.orEmpty()
        Page.ROSTER -> stringResource(if (trip == null) R.string.split_new else R.string.split_riders)
        Page.BILL -> stringResource(if (edit < 0) R.string.split_expense else R.string.split_edit)
    }
    Column(Modifier.fillMaxSize().rvTopSafeArea().rvBottomSafeArea().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::back) { Icon(RvIcons.Back, stringResource(R.string.cd_back)) }
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (page == Page.GROUP && trip != null && !trip.sharedWithMe) {
                IconButton(onClick = { page = Page.ROSTER }, enabled = !saving) {
                    Icon(RvIcons.Group, stringResource(R.string.split_riders))
                }
                ShareButton(trip)
            }
        }
        if (saving || syncing) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (page == Page.GROUP && trip?.id in pending && !saving && !syncing) {
            TextButton(onClick = retry, modifier = Modifier.padding(horizontal = 12.dp)) {
                Text(stringResource(when (syncMessage) {
                    R.string.split_relink, R.string.split_check_group -> syncMessage
                    else -> R.string.split_retry
                }), color = Brick)
            }
        }
        if (sharedFailed && (page == Page.GROUPS || trip?.sharedWithMe == true)) {
            TextButton(onClick = refreshShared, enabled = !syncing) { Text(stringResource(R.string.split_unavailable), color = Brick) }
        }
        when {
            page == Page.ROSTER -> RosterForm(trip, displayName, suggestions, saving,
                if (creatingForRide) ride?.roomName else null, friends, ::persist)
            page == Page.BILL && trip != null -> BillForm(trip, edit, saving, ::persist)
            page == Page.GROUP && trip != null -> TripDetails(trip, saving, trip.id in pending, ::persist, { id ->
                if (id == ride?.id) onBack() else onReplay(id)
            }) { index ->
                edit = index
                page = Page.BILL
            }
            else -> LazyColumn(contentPadding = PaddingValues(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                item {
                    Surface(shape = RoundedCornerShape(26.dp), color = PaperSunken,
                        border = BorderStroke(1.dp, InkHairline)) {
                        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Box(Modifier.size(44.dp).background(PopContainer, CircleShape), Alignment.Center) {
                                    Icon(RvIcons.Groups, null, tint = Pop)
                                }
                                Column(Modifier.weight(1f)) {
                                    Heading(stringResource(R.string.split_groups))
                                    Hint(stringResource(R.string.split_subtitle))
                                }
                            }
                            Action(R.string.split_new, !syncing) { page = Page.ROSTER }
                            Divider(color = InkHairline)
                            Hint(stringResource(syncMessage))
                            OutlinedButton(onClick = sync, enabled = !syncing, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                                Icon(RvIcons.Refresh, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.split_sync))
                            }
                        }
                    }
                }
                items(shared + trips, key = { it.id }) { group ->
                    Panel {
                        Row(Modifier.fillMaxWidth().clickable(enabled = !syncing, role = Role.Button) { open(group) }
                            .padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(42.dp).background(PaperSunken, CircleShape), Alignment.Center) {
                                if (group.rideId != null) Icon(RvIcons.Route, null, tint = Pop)
                                else Heading(group.name.take(1).uppercase())
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Heading(group.name)
                                if (group.sharedWithMe) Hint(stringResource(R.string.split_from, group.sender.orEmpty()))
                                else if (group.live) Hint(stringResource(if (group.id in pending) R.string.split_pending else R.string.split_live))
                                Hint(pluralStringResource(R.plurals.split_details, group.riders.size,
                                    group.riders.size, rupees(group.total)))
                                if (group.entries.isNotEmpty()) MyBalance(group)
                            }
                            Icon(RvIcons.ChevronRight, null, tint = InkSecondary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Panel(content: @Composable () -> Unit) {
    Surface(color = PaperRaised, contentColor = Ink, border = BorderStroke(1.dp, InkHairline),
        shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth(), content = content)
}

@Composable
internal fun Heading(value: String) {
    Text(value, color = Ink, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
}

@Composable
internal fun Hint(value: String) {
    Text(value, color = InkSecondary, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun Action(label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Pop, contentColor = PaperOnPop)) {
        Text(stringResource(label), fontWeight = FontWeight.Bold)
    }
}
