package com.ridervoice.expenses

import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

// Paise throughout. Never round a user's input or use floating point for money.
private const val MAX_PAISE = 99_999_999_999L
private val moneyInput = Regex("""(?:[0-9]{1,9}(?:\.[0-9]{0,2})?|\.[0-9]{1,2})""")
private val india = Locale("en", "IN")
internal val inrSymbol = Currency.getInstance("INR").getSymbol(india)

internal fun parsePaise(input: String, allowZero: Boolean = false): Long? {
    val value = input.trim()
    if (!moneyInput.matches(value)) return null
    val min = if (allowZero) 0L else 1L
    return value.toBigDecimal().movePointRight(2).longValueExact().takeIf { it in min..MAX_PAISE }
}

internal fun amountField(paise: Long): String = BigDecimal.valueOf(paise, 2).toPlainString()

internal fun rupees(paise: Long): String {
    val format = NumberFormat.getCurrencyInstance(india)
    if (paise % 100 == 0L) format.minimumFractionDigits = 0
    return format.format(BigDecimal.valueOf(paise, 2))
}

internal fun equalShares(total: Long, riders: List<Int>): Map<Int, Long> {
    if (riders.isEmpty() || total < riders.size) return emptyMap()
    val each = total / riders.size
    val extra = total % riders.size
    return riders.mapIndexed { i, rider -> rider to each + (if (i < extra) 1 else 0) }.toMap()
}

internal enum class SplitMode { EQUAL, EXACT, EXTRAS }

internal data class Allocation(val shares: Map<Int, Long>, val total: Long, val remaining: Long)

// In EXTRAS mode the input is the common cost. Personal items are added on top.
internal fun allocate(
    mode: SplitMode,
    input: Long,
    riders: List<Int>,
    amounts: Map<Int, Long>
): Allocation? {
    if (input !in 1..MAX_PAISE || riders.isEmpty() || amounts.values.any { it !in 0..MAX_PAISE }) return null
    val shares = when (mode) {
        SplitMode.EXACT -> riders.associateWith { amounts[it] ?: 0L }
        SplitMode.EQUAL -> equalShares(input, riders)
        SplitMode.EXTRAS -> equalShares(input, riders).mapValues { (id, share) ->
            share + (amounts[id] ?: 0L)
        }
    }
    if (shares.isEmpty()) return null
    val sum = shares.values.sum()
    val total = if (mode == SplitMode.EXTRAS) sum else input
    if (total > MAX_PAISE) return null
    return Allocation(shares, total, total - sum)
}

internal sealed interface Entry {
    val time: Long
    val amount: Long
}

internal data class Expense(
    val title: String,
    val payer: Int,
    override val amount: Long,
    val shares: Map<Int, Long>,
    val mode: SplitMode,
    val extras: Map<Int, Long> = emptyMap(),
    override val time: Long = System.currentTimeMillis()
) : Entry {
    init {
        require(extras.all { (id, value) -> mode == SplitMode.EXTRAS && value in 1..(shares[id] ?: 0L) })
        require(title.isNotBlank() && amount in 1..MAX_PAISE)
        require(shares.values.all { it in 1..amount } && shares.values.sum() == amount)
    }
}

internal data class Repayment(
    val from: Int,
    val to: Int,
    override val amount: Long,
    override val time: Long = System.currentTimeMillis()
) : Entry {
    init { require(from != to && amount > 0) }
}

internal data class Transfer(val from: Int, val to: Int, val amount: Long)

// Rider indices are stable. New riders append to the roster and never inherit past shares.
internal data class Trip(
    val name: String,
    val riders: List<String>,
    val entries: List<Entry> = emptyList(),
    val id: String = UUID.randomUUID().toString(),
    val rideId: String? = null,
    val memberIds: List<String> = emptyList(),
    val viewer: Int = 0,
    val sender: String? = null
) {
    init {
        require(viewer in riders.indices)
        require(memberIds.isEmpty() || (memberIds.size == riders.size && memberIds.first().isEmpty()))
        require(name.isNotBlank() && riders.size >= 2 && riders.none { it.isBlank() })
        require(riders.distinctBy { it.trim().lowercase() }.size == riders.size)
    }

    val sharedWithMe get() = viewer > 0
    val live get() = memberIds.any(String::isNotBlank)
    val total = entries.sumOf { if (it is Expense) it.amount else 0L }
    val balances = LongArray(riders.size).apply {
        for (entry in entries) {
            when (entry) {
                is Expense -> {
                    this[entry.payer] += entry.amount
                    entry.shares.forEach { (rider, share) -> this[rider] -= share }
                }
                is Repayment -> {
                    this[entry.from] += entry.amount
                    this[entry.to] -= entry.amount
                }
            }
        }
    }.toList()

    // Net across all expenses first. Each step clears at least one rider's balance.
    val transfers = buildList {
        val remaining = balances.toMutableList()
        val owed = riders.indices.filter { remaining[it] > 0 }.sortedByDescending { remaining[it] }
        val owes = riders.indices.filter { remaining[it] < 0 }.sortedBy { remaining[it] }
        var index = 0
        for (from in owes) {
            while (remaining[from] < 0) {
                val to = owed[index]
                val amount = minOf(abs(remaining[from]), remaining[to])
                add(Transfer(from, to, amount))
                remaining[from] += amount
                remaining[to] -= amount
                if (remaining[to] == 0L) index++
            }
        }
    }

    fun repay(transfer: Transfer, amount: Long): Trip {
        require(transfer in transfers && amount in 1..transfer.amount)
        return copy(entries = entries + Repayment(transfer.from, transfer.to, amount))
    }
}
