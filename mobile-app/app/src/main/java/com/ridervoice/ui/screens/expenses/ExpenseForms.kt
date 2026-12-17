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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ridervoice.R
import com.ridervoice.expenses.*
import com.ridervoice.ui.theme.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.input.KeyboardType
import com.ridervoice.ui.components.RvTextField
import kotlin.math.abs

@Composable
internal fun RosterForm(
    trip: Trip?, displayName: String, suggestions: List<String>, saving: Boolean,
    rideName: String?, friends: Map<String, String> = emptyMap(), save: (Trip) -> Unit
) {
    var name by rememberSaveable { mutableStateOf(trip?.name ?: rideName.orEmpty().take(60)) }
    var me by rememberSaveable { mutableStateOf(trip?.riders?.first() ?: displayName.take(40)) }
    var editedMe by rememberSaveable { mutableStateOf(false) }
    var others by rememberSaveable { mutableStateOf(trip?.riders?.drop(1).orEmpty()) }
    var links by rememberSaveable { mutableStateOf(trip?.memberIds?.drop(1)?.takeIf { it.isNotEmpty() }
        ?: List(others.size) { "" }) }
    var linking by rememberSaveable { mutableIntStateOf(-1) }
    var draft by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(displayName) {
        if (trip == null && !editedMe && displayName.startsWith("@")) me = displayName.take(40)
    }
    val pending = draft.trim()
    val roster = listOf(me.trim()) + others + listOfNotNull(pending.takeIf { it.isNotEmpty() })
    val unique = roster.distinctBy { it.lowercase() }.size == roster.size
    fun add(value: String, uid: String = "") {
        if (linking >= 0 && uid.isNotEmpty()) {
            others = others.mapIndexed { i, old -> if (i == linking) value else old }
            links = links.mapIndexed { i, old -> if (i == linking) uid else old }
        } else {
            others = others + value
            links = links + uid
        }
        linking = -1
        draft = ""
    }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Field(name, stringResource(R.string.split_group)) { name = it.take(60) }
        Field(me, stringResource(R.string.split_your_name)) {
            editedMe = true
            me = it.take(40)
        }
        Heading(stringResource(R.string.split_riders))
        Hint(stringResource(R.string.split_share_hint))
        others.forEachIndexed { index, rider ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(rider, Modifier.weight(1f))
                if (links[index].isNotBlank()) {
                    TextButton(onClick = {
                        links = links.mapIndexed { i, id -> if (i == index) "" else id }
                        linking = -1
                    }) { Text(stringResource(R.string.split_unlink)) }
                } else if (friends.isNotEmpty()) {
                    TextButton(onClick = { linking = if (linking == index) -1 else index }) {
                        Text(stringResource(if (linking == index) R.string.action_cancel else R.string.split_link))
                    }
                }
                if (index + 1 >= (trip?.riders?.size ?: 1)) {
                    IconButton(onClick = {
                        others = others.filterIndexed { i, _ -> i != index }
                        links = links.filterIndexed { i, _ -> i != index }
                        linking = -1
                    }) {
                        Icon(RvIcons.Close, stringResource(R.string.split_remove, rider))
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Field(draft, stringResource(R.string.split_rider), Modifier.weight(1f)) { draft = it.take(40) }
            IconButton(onClick = { add(pending) }, enabled = unique && pending.isNotEmpty()) {
                Icon(RvIcons.Add, stringResource(R.string.split_add))
            }
        }
        if (!unique) Text(stringResource(R.string.split_unique), color = Brick)
        if (linking >= 0) Heading(stringResource(R.string.split_choose, others[linking]))
        if (suggestions.isNotEmpty()) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                suggestions.map { it.trim().take(40) }.distinct().filter { candidate ->
                    candidate.isNotBlank() && candidate.contains(pending, ignoreCase = true) &&
                        friends[candidate] !in links && !candidate.equals(me.trim(), true) &&
                        others.withIndex().none { (i, name) -> i != linking && name.equals(candidate, true) }
                }.forEach { candidate ->
                    OutlinedButton(onClick = { add(candidate, friends[candidate].orEmpty()) }) { Text(candidate) }
                }
            }
        }
        Action(if (trip == null) R.string.split_create else R.string.action_save,
            !saving && linking < 0 && unique && me.isNotBlank() && name.isNotBlank() && roster.size in 2..100) {
            val ids = if (links.any { it.isNotBlank() }) List(roster.size) { links.getOrNull(it - 1).orEmpty() } else emptyList()
            save(trip?.copy(name = name.trim(), riders = roster, memberIds = ids)
                ?: Trip(name.trim(), roster, memberIds = ids))
        }
    }
}

@Composable
internal fun BillForm(trip: Trip, index: Int, saving: Boolean, save: (Trip) -> Unit) {
    val old = trip.entries.getOrNull(index) as? Expense
    var title by rememberSaveable { mutableStateOf(old?.title.orEmpty()) }
    var bill by rememberSaveable {
        mutableStateOf(old?.let { amountField(it.amount - it.extras.values.sum()) }.orEmpty())
    }
    var payer by rememberSaveable { mutableIntStateOf(old?.payer ?: 0) }
    var mode by rememberSaveable { mutableStateOf(old?.mode ?: SplitMode.EQUAL) }
    var selected by rememberSaveable {
        mutableStateOf(BooleanArray(trip.riders.size) { old == null || it in old.shares })
    }
    var custom by rememberSaveable {
        mutableStateOf(Array(trip.riders.size) { old?.shares?.get(it)?.let(::amountField).orEmpty() })
    }
    var extras by rememberSaveable {
        mutableStateOf(Array(trip.riders.size) { old?.extras?.get(it)?.let(::amountField).orEmpty() })
    }
    val input = parsePaise(bill)
    val ids = trip.riders.indices.filter { selected[it] }
    val fields = if (mode == SplitMode.EXTRAS) extras else custom
    fun invalid(i: Int) = mode != SplitMode.EQUAL && fields[i].isNotBlank() &&
        parsePaise(fields[i], allowZero = mode == SplitMode.EXTRAS) == null
    val amounts = ids.associateWith { parsePaise(fields[it]) ?: 0L }
    val preview = input?.let { allocate(mode, it, ids, amounts) }
    val error = when {
        ids.isEmpty() -> stringResource(R.string.split_select)
        ids.any(::invalid) -> stringResource(R.string.split_invalid)
        input == null -> null
        preview == null -> stringResource(R.string.split_small)
        preview.remaining != 0L -> stringResource(
            if (preview.remaining > 0) R.string.split_left else R.string.split_over, rupees(abs(preview.remaining)))
        preview.shares.values.any { it == 0L } -> stringResource(R.string.split_small)
        else -> null
    }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Field(title, stringResource(R.string.split_description)) { title = it.take(80) }
        Field(bill, stringResource(if (mode == SplitMode.EXTRAS) R.string.split_common else R.string.split_bill),
            money = true, invalid = bill.isNotBlank() && input == null) { bill = it }
        Heading(stringResource(R.string.split_payer))
        var picking by remember { mutableStateOf(false) }
        Box {
            Panel {
                Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { picking = true }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(trip.riders[payer], Modifier.weight(1f))
                    Icon(RvIcons.ExpandMore, null)
                }
            }
            DropdownMenu(expanded = picking, onDismissRequest = { picking = false }) {
                trip.riders.forEachIndexed { id, rider ->
                    DropdownMenuItem(text = { Text(rider) }, onClick = { payer = id; picking = false })
                }
            }
        }
        Heading(stringResource(R.string.split_between))
        Row(Modifier.fillMaxWidth().background(PaperSunken, RoundedCornerShape(18.dp)).padding(4.dp)) {
            SplitMode.values().forEach { option ->
                val label = when (option) {
                    SplitMode.EQUAL -> R.string.split_equal
                    SplitMode.EXACT -> R.string.split_exact
                    SplitMode.EXTRAS -> R.string.split_extras
                }
                TextButton(onClick = {
                    if (mode == SplitMode.EXTRAS && option != mode && preview != null) {
                        bill = amountField(preview.total)
                    } else if (option == SplitMode.EXTRAS && option != mode && input != null) {
                        val personal = ids.sumOf { parsePaise(extras[it]) ?: 0L }
                        if (personal in 1 until input) bill = amountField(input - personal)
                    }
                    mode = option
                },
                    colors = ButtonDefaults.textButtonColors(
                        containerColor = if (option == mode) Pop else PaperSunken,
                        contentColor = if (option == mode) PaperOnPop else Ink
                    ), modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    contentPadding = PaddingValues(4.dp)) { Text(stringResource(label)) }
            }
        }
        if (mode != SplitMode.EQUAL) {
            Hint(stringResource(if (mode == SplitMode.EXTRAS) R.string.split_extras_hint else R.string.split_exact_hint))
        }
        Panel {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                trip.riders.forEachIndexed { id, rider ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .toggleable(selected[id], role = Role.Checkbox) { checked ->
                            selected = selected.copyOf().apply { this[id] = checked }
                        }, verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Checkbox(checked = selected[id], onCheckedChange = null)
                        Text(rider, Modifier.weight(1f))
                        preview?.shares?.get(id)?.let { Text(rupees(it), fontWeight = FontWeight.Bold) }
                    }
                    if (selected[id] && mode != SplitMode.EQUAL) {
                        val label = if (mode == SplitMode.EXTRAS) R.string.split_extra else R.string.split_share
                        Field(fields[id], stringResource(label, rider), money = true, invalid = invalid(id)) { value ->
                            val updated = fields.copyOf().apply { this[id] = value }
                            if (mode == SplitMode.EXTRAS) extras = updated else custom = updated
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        }
        if (preview != null) Heading(stringResource(R.string.split_preview, rupees(preview.total)))
        if (error != null) Text(error, color = Brick)
        Action(R.string.action_save, !saving && title.isNotBlank() && preview != null && error == null) {
            if (preview != null) {
                val expense = Expense(title.trim(), payer, preview.total, preview.shares, mode,
                    if (mode == SplitMode.EXTRAS) amounts.filterValues { it > 0 } else emptyMap(),
                    old?.time ?: System.currentTimeMillis())
                val entries = trip.entries.toMutableList()
                if (old == null) entries.add(expense) else entries[index] = expense
                save(trip.copy(entries = entries))
            }
        }
    }
}

@Composable
internal fun Field(
    value: String, label: String, modifier: Modifier = Modifier,
    money: Boolean = false, invalid: Boolean = false, change: (String) -> Unit
) {
    RvTextField(value = value, onValueChange = { change(it.replace("\n", " ").replace("\r", " ")) },
        label = { Text(label) }, modifier = modifier.fillMaxWidth(), singleLine = true,
        errorText = if (invalid) stringResource(R.string.split_invalid) else null,
        keyboardOptions = KeyboardOptions(keyboardType = if (money) KeyboardType.Decimal else KeyboardType.Text))
}
