package com.ridervoice.ui.screens.expenses

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ridervoice.R
import com.ridervoice.expenses.*
import com.ridervoice.ui.theme.*
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import com.ridervoice.ui.components.LocalRvFeedback
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.platform.LocalContext
import kotlin.math.abs

@Composable
internal fun MyBalance(trip: Trip) {
    val net = trip.balances[trip.viewer]
    val status = when {
        trip.transfers.isEmpty() -> stringResource(R.string.split_settled)
        net == 0L -> stringResource(R.string.split_clear)
        net > 0 -> stringResource(R.string.split_get, rupees(net))
        else -> stringResource(R.string.split_owe, rupees(abs(net)))
    }
    Text(status, color = if (net < 0) Pop else Moss, fontWeight = FontWeight.Bold)
}

@Composable
internal fun TripDetails(
    trip: Trip, saving: Boolean, pending: Boolean, save: (Trip?) -> Unit, onReplay: (String) -> Unit, edit: (Int) -> Unit
) {
    val locale = rememberAppLocale()
    var payment by remember { mutableStateOf<Transfer?>(null) }
    var deleteIndex by rememberSaveable { mutableStateOf<Int?>(null) }
    LazyColumn(contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(Modifier.fillMaxWidth().background(PaperRaised, RoundedCornerShape(26.dp)).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Hint(stringResource(R.string.split_total))
                Text(rupees(trip.total), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                if (trip.entries.isEmpty()) Hint(stringResource(R.string.split_empty)) else MyBalance(trip)
                if (trip.sharedWithMe) Hint(stringResource(R.string.split_from, trip.sender.orEmpty()))
                else {
                    if (trip.live) Hint(stringResource(if (pending) R.string.split_pending else R.string.split_live))
                    Action(R.string.split_expense, !saving) { edit(-1) }
                }
                Hint(trip.riders.joinToString(" · "))
                trip.rideId?.let { id ->
                    TextButton(onClick = { onReplay(id) }, enabled = !saving) {
                        Icon(RvIcons.Route, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.split_open_ride))
                    }
                }
            }
        }
        if (trip.transfers.isNotEmpty()) {
            item { Heading(stringResource(R.string.split_balances)) }
            items(trip.transfers, key = { "transfer-${it.from}-${it.to}" }) { transfer ->
                Panel {
                    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp)) {
                        Text(stringResource(R.string.split_transfer, trip.riders[transfer.from], trip.riders[transfer.to]),
                            fontWeight = FontWeight.SemiBold)
                        if (payment == transfer) {
                            PaymentEditor(transfer, saving, onCancel = { payment = null }) { amount ->
                                save(trip.repay(transfer, amount))
                                payment = null
                            }
                        } else {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(rupees(transfer.amount), Modifier.weight(1f), color = Pop,
                                    fontWeight = FontWeight.Bold)
                                if (!trip.sharedWithMe) TextButton(onClick = { payment = transfer }, enabled = !saving) {
                                    Text(stringResource(R.string.split_record))
                                }
                            }
                        }
                    }
                }
            }
        }
        if (trip.entries.isNotEmpty()) item { Heading(stringResource(R.string.split_history)) }
        items(trip.entries.size, key = { offset ->
            val index = trip.entries.lastIndex - offset
            "entry-$index-${trip.entries[index].time}"
        }) { offset ->
            val index = trip.entries.lastIndex - offset
            val entry = trip.entries[index]
            Panel {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (entry is Expense) entry.title else stringResource(R.string.split_repaid),
                            Modifier.weight(1f), fontWeight = FontWeight.Bold)
                        Text(rupees(entry.amount), fontWeight = FontWeight.Bold)
                    }
                    when (entry) {
                        is Repayment -> Hint(stringResource(R.string.split_transfer,
                            trip.riders[entry.from], trip.riders[entry.to]))
                        is Expense -> {
                            Hint(stringResource(R.string.split_paid, trip.riders[entry.payer]))
                            entry.shares.toSortedMap().forEach { (id, share) ->
                                Row {
                                    Text(trip.riders[id], Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                    Hint(shareBreakdown(share, entry.extras[id]))
                                }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            Hint(RvDateFormat.formatShortDateTime(entry.time, locale))
                        }
                        if (!trip.sharedWithMe && entry is Expense) {
                            IconButton(onClick = { edit(index) }, enabled = !saving) {
                                Icon(RvIcons.Edit, stringResource(R.string.split_edit))
                            }
                        }
                        if (!trip.sharedWithMe) IconButton(onClick = { deleteIndex = index }, enabled = !saving) {
                            Icon(RvIcons.DeleteOutline, stringResource(R.string.split_delete), tint = Brick)
                        }
                    }
                }
            }
        }
        if (!trip.sharedWithMe) item {
            TextButton(onClick = { deleteIndex = -1 }, enabled = !saving) {
                Text(stringResource(R.string.split_delete), color = Brick)
            }
        }
    }
    deleteIndex?.let { index ->
        AlertDialog(
            onDismissRequest = { deleteIndex = null },
            text = {
                Text(stringResource(if (index == -1) R.string.split_delete_group else R.string.split_delete_entry))
            },
            confirmButton = {
                TextButton(enabled = !saving, onClick = {
                    save(if (index == -1) null else trip.copy(entries = trip.entries.filterIndexed { i, _ -> i != index }))
                    deleteIndex = null
                }) { Text(stringResource(R.string.split_delete), color = Brick) }
            },
            dismissButton = {
                TextButton(onClick = { deleteIndex = null }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }
}

@Composable
private fun PaymentEditor(
    transfer: Transfer, saving: Boolean, onCancel: () -> Unit, confirm: (Long) -> Unit
) {
    var value by rememberSaveable(transfer) { mutableStateOf(amountField(transfer.amount)) }
    val amount = parsePaise(value)
    Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Hint(stringResource(R.string.split_manual, rupees(transfer.amount)))
        Field(value, stringResource(R.string.split_payment), money = true,
            invalid = value.isNotEmpty() && amount == null) { value = it }
        Action(R.string.split_record, !saving && amount != null && amount <= transfer.amount) {
            if (amount != null) confirm(amount)
        }
        TextButton(onClick = onCancel, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text(stringResource(R.string.action_cancel))
        }
    }
}

@Composable
internal fun ShareButton(trip: Trip) {
    val context = LocalContext.current
    val feedback = LocalRvFeedback.current
    IconButton(onClick = {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, summary(context, trip))
        }
        try {
            context.startActivity(Intent.createChooser(send, context.getString(R.string.action_share)))
        } catch (_: ActivityNotFoundException) {
            feedback.showError(context.getString(R.string.split_share_error))
        }
    }, enabled = trip.entries.isNotEmpty()) {
        Icon(RvIcons.Share, stringResource(R.string.action_share))
    }
}

private fun shareBreakdown(share: Long, extra: Long?): String =
    if (extra == null) rupees(share)
    else "${rupees(share - extra)} + ${rupees(extra)} = ${rupees(share)}"

internal fun summary(context: Context, trip: Trip) = buildString {
    appendLine(trip.name)
    appendLine(context.resources.getQuantityString(R.plurals.split_details, trip.riders.size,
        trip.riders.size, rupees(trip.total)))
    appendLine()
    if (trip.transfers.isEmpty()) appendLine(context.getString(R.string.split_settled))
    else {
        appendLine(context.getString(R.string.split_balances))
        for (transfer in trip.transfers) {
            append(context.getString(R.string.split_transfer, trip.riders[transfer.from], trip.riders[transfer.to]))
            appendLine("  " + rupees(transfer.amount))
        }
    }
    appendLine()
    appendLine(context.getString(R.string.split_history))
    for (entry in trip.entries) {
        when (entry) {
            is Expense -> {
                appendLine(entry.title + " · " + rupees(entry.amount))
                appendLine(context.getString(R.string.split_paid, trip.riders[entry.payer]))
                entry.shares.toSortedMap().forEach { (id, amount) ->
                    appendLine("  " + trip.riders[id] + "  " + shareBreakdown(amount, entry.extras[id]))
                }
            }
            is Repayment -> {
                append(context.getString(R.string.split_repaid) + " · ")
                append(context.getString(R.string.split_transfer, trip.riders[entry.from], trip.riders[entry.to]))
                appendLine("  " + rupees(entry.amount))
            }
        }
    }
}
