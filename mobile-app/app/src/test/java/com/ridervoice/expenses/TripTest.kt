package com.ridervoice.expenses

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.random.Random

class TripTest {
    private val riders = listOf("Maya", "Sam", "Ravi")
    private val ids = riders.indices.toList()

    @Test fun parsesMoneyWithoutRoundingOrOverflow() {
        assertEquals(0L, parsePaise("0.00", allowZero = true))
        assertEquals(12345L, parsePaise("123.45"))
        assertEquals(1L, parsePaise(".01"))
        assertEquals(100L, parsePaise("1."))
        assertEquals(99_999_999_999L, parsePaise("999999999.99"))
        listOf("0", "-1", "1000000000", "1e2", "1.123", "", ".", "NaN").forEach {
            assertNull(it, parsePaise(it))
        }
    }

    @Test fun saveReplacesPreviousHistoryAndFailedWriteKeepsLastGoodCopy() {
        val dir = Files.createTempDirectory("trip-store").toFile()
        try {
            val store = TripStore(dir, "a")
            val trip = Trip("Trip", riders)
            store.write(listOf(trip))
            val updated = trip.copy(name = "New name")
            store.write(listOf(updated))
            val file = dir.listFiles()!!.single()
            val blocked = File(dir, file.name + ".pending")
            assertTrue(blocked.mkdir())
            assertThrows(IOException::class.java) { store.write(emptyList()) }
            assertEquals(listOf(updated), TripStore(dir, "a").read())
            store.write(emptyList())
            assertTrue(TripStore(dir, "a").read().isEmpty())
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }

    @Test fun equalSplitIsExactAndStable() {
        val split = allocate(SplitMode.EQUAL, 10000, ids, emptyMap())!!
        assertEquals(mapOf(0 to 3334L, 1 to 3333L, 2 to 3333L), split.shares)
        assertNull(allocate(SplitMode.EQUAL, 2, ids, emptyMap()))
        assertNull(allocate(SplitMode.EQUAL, 100, emptyList(), emptyMap()))
    }

    @Test fun extraCostsOnlyApplyToSelectedRiders() {
        val split = allocate(SplitMode.EXTRAS, 90000, ids, mapOf(2 to 12000L))!!
        assertEquals(102000L, split.total)
        assertEquals(listOf(30000L, 30000L, 42000L), split.shares.values.toList())
        val subset = allocate(SplitMode.EXTRAS, 101, listOf(0, 2), mapOf(1 to 500L, 2 to 25L))!!
        assertEquals(mapOf(0 to 51L, 2 to 75L), subset.shares)
        assertNull(allocate(SplitMode.EXTRAS, 99_999_999_999, ids, mapOf(0 to 1L)))
    }

    @Test fun customAmountsMustMatchTotal() {
        val amounts = mapOf(0 to 500L, 1 to 1234L, 2 to 100L)
        assertEquals(166L, allocate(SplitMode.EXACT, 2000, ids, amounts)!!.remaining)
        assertEquals(-34L, allocate(SplitMode.EXACT, 1800, ids, amounts)!!.remaining)
        assertEquals(0L, allocate(SplitMode.EXACT, 1834, ids, amounts)!!.remaining)
        assertThrows(IllegalArgumentException::class.java) {
            Expense("Fuel", 1, 2000, amounts, SplitMode.EXACT)
        }
        assertThrows(IllegalArgumentException::class.java) {
            Expense("Fuel", 1, 500, mapOf(0 to 0L, 1 to 500L), SplitMode.EXACT)
        }
    }

    @Test fun payerCanCoverOnlyOthersAndRepaymentsDoNotInflateSpending() {
        val bill = Expense("Lunch", 0, 5000, mapOf(1 to 2000L, 2 to 3000L), SplitMode.EXACT)
        val trip = Trip("Hill ride", riders, listOf(bill))
        assertEquals(listOf(5000L, -2000L, -3000L), trip.balances)
        assertEquals(listOf(Transfer(2, 0, 3000), Transfer(1, 0, 2000)), trip.transfers)
        val partial = trip.repay(trip.transfers.first(), 1200)
        assertEquals(listOf(3800L, -2000L, -1800L), partial.balances)
        assertEquals(5000L, partial.total)
        assertThrows(IllegalArgumentException::class.java) { trip.repay(trip.transfers.first(), 3001) }
        assertThrows(IllegalArgumentException::class.java) { partial.repay(trip.transfers.first(), 3000) }
        assertEquals(trip, partial.copy(entries = partial.entries.dropLast(1)))
        assertEquals(trip.balances + 0L, trip.copy(riders = riders + "Adi").balances)
    }

    @Test fun nettingClearsChainsWithOnePayment() {
        val trip = Trip("Day ride", riders, listOf(
            Expense("Fuel", 0, 500, mapOf(1 to 500L), SplitMode.EXACT),
            Expense("Tea", 1, 500, mapOf(2 to 500L), SplitMode.EXACT)
        ))
        assertEquals(listOf(Transfer(2, 0, 500)), trip.transfers)
        assertTrue(trip.repay(trip.transfers.single(), 500).transfers.isEmpty())
    }

    @Test fun randomLedgersConserveMoneyAndSettleInAtMostRidersMinusOnePayments() {
        val random = Random(139)
        repeat(200) {
            val names = List(random.nextInt(2, 20)) { "Rider $it" }
            val bills = List(20) {
                val amount = random.nextLong(100, 500000)
                val involved = names.indices.shuffled(random).take(random.nextInt(1, names.size + 1))
                Expense("Meal", names.indices.random(random), amount, equalShares(amount, involved), SplitMode.EQUAL)
            }
            val trip = Trip("Trip", names, bills)
            assertEquals(0L, trip.balances.sum())
            assertTrue(trip.transfers.size < names.size)
            val payments = trip.transfers.map { Repayment(it.from, it.to, it.amount) }
            assertTrue(trip.copy(entries = bills + payments).balances.all { it == 0L })
        }
    }

    @Test fun persistedTripsKeepIdsSharesExtrasDatesAndRepayments() {
        val trip = Trip("Trip ₹", riders, listOf(
            Expense("Lunch", 2, 510, mapOf(0 to 260L, 1 to 250L), SplitMode.EXTRAS, mapOf(0 to 10L)),
            Repayment(1, 2, 50)
        ))
        val trips = listOf(trip, Trip("Second", riders))
        assertEquals(trips, decodeTrips(encodeTrips(trips)))
        assertThrows(Exception::class.java) { decodeTrips("invalid") }
    }
}
