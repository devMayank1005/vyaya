package app.vyaya.core.simulation

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.vyaya.core.data.AppOpen
import app.vyaya.core.data.CaptureStore
import app.vyaya.core.data.CatalogResult
import app.vyaya.core.data.CatalogStore
import app.vyaya.core.data.DetectedInbox
import app.vyaya.core.data.DetectedKind
import app.vyaya.core.data.EntryStore
import app.vyaya.core.data.VyayaDatabase
import app.vyaya.core.dedup.CardBill
import app.vyaya.core.model.AccountKind
import app.vyaya.core.model.CapturedAt
import app.vyaya.core.model.EntityId
import app.vyaya.core.model.EntryType
import app.vyaya.core.parser.RawMessage
import app.vyaya.core.parser.Source
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Card bills at scale (card-bill report SIM-001). Users with one or two credit cards, of which 0, 1 or 2 are in Vyaya,
 * for three months:
 * - each card's spends arrive as the card's SMS, and the user also spends from the bank;
 * - each month, each card's bill is paid from the bank to CRED Club;
 * - the card's own SMS that the bill reached it comes before or after the bank's SMS, with or without the reference, or
 *   not at all;
 * - some bills fail: the money comes back from CRED Club the next day and the bill is paid again two days later.
 *
 * The user answers every "which card did it pay?" with the right card, or "a card not in Vyaya". The reference is a
 * ledger written here. Checked:
 * - each month's spending and income;
 * - every bill paid is one transfer to its card;
 * - no bill is doubled or missed;
 * - no bill's money is income.
 * Size: -Psim.engine.users=N
 */
class CardBillSimulationRunTest {

    private val home = TimeZone.of("Asia/Kolkata")
    private val first = LocalDate(2026, 9, 1)
    private val days = 91

    private data class Card(val name: String, val mask: String, val sender: String, val bank: String, val id: EntityId?)

    private class Totals {
        var bills = 0; var failed = 0; var asked = 0; var creditFirst = 0; var creditAfter = 0; var noCredit = 0
        var spentOff = 0; var incomeOff = 0; var doubled = 0; var missed = 0; var wrongCard = 0; var billIncome = 0
    }

    /** One user's three months, and the ledger of what they did. */
    private inner class User(private val db: VyayaDatabase, private val random: Random, private val totals: Totals) {
        val spent = HashMap<Int, Long>()
        val income = HashMap<Int, Long>()
        /** Each bill paid (not failed): amount → its card's id (null: a card not in Vyaya). */
        val paidBills = HashMap<Long, EntityId?>()
        /** Every bill sent, failed ones too: amount → card, so the user can answer the question. */
        val billCard = HashMap<Long, EntityId?>()
        val retries = mutableListOf<Triple<LocalDate, Card, Long>>()
        private val used = HashSet<Long>()

        fun at(day: LocalDate, hour: Int, minute: Int = 0) = day.atTime(LocalTime(hour, minute)).toInstant(home)
        fun amount(lo: Long, hi: Long): Long { while (true) { val r = random.nextLong(lo, hi) * 100 + random.nextLong(0, 100); if (used.add(r)) return r } }
        fun ref() = random.nextLong(100_000_000_000, 999_999_999_999).toString()
        fun rs(p: Long) = "%,d.%02d".format(p / 100, p % 100)
        fun plain(p: Long) = "%d.%02d".format(p / 100, p % 100)
        fun ddMmm(d: LocalDate) = "%02d%s%02d".format(d.day, d.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }, d.year % 100)

        suspend fun capture(sender: String, text: String, t: Instant) {
            CaptureStore(db).process(RawMessage(Source.SMS, sender, text, CapturedAt(t, home)), t)
            // The user answers every card question straight away.
            val inbox = DetectedInbox(db)
            inbox.items().filter { it.kind == DetectedKind.CARD_BILL }.forEach { q ->
                totals.asked++
                inbox.cardBillPaid(q.id, billCard[q.entry.amount.paise], t)
            }
        }

        fun billText(p: Long, r: String, d: LocalDate) =
            "Dear UPI user A/C X5783 debited by ${plain(p)} on date ${ddMmm(d)} trf to CRED Club Refno $r If not u? call-1800111109 for other services-18001234-SBI"

        fun cardCreditText(card: Card, p: Long, r: String?) =
            "Dear Customer, payment of INR ${rs(p)} has been credited to your ${card.bank} Credit Card XX${card.mask} on today." + (r?.let { " UPI Ref $it." } ?: "")

        /** A bill that goes through, with the card's own SMS before, after, or not at all. */
        suspend fun pay(card: Card, p: Long, day: LocalDate, t: Instant) {
            billCard[p] = card.id; paidBills[p] = card.id
            val r = ref()
            val creditRef = if (random.nextBoolean()) r else null
            when (random.nextInt(3)) {
                0 -> { totals.creditFirst++; capture(card.sender, cardCreditText(card, p, creditRef), t - 3.minutes); capture("JD-SBIUPI-S", billText(p, r, day), t) }
                1 -> { totals.creditAfter++; capture("JD-SBIUPI-S", billText(p, r, day), t); capture(card.sender, cardCreditText(card, p, creditRef), t + random.nextInt(1, 30).hours) }
                else -> { totals.noCredit++; capture("JD-SBIUPI-S", billText(p, r, day), t) }
            }
        }

        suspend fun live(cards: List<Card>) {
            for (d in 0 until days) {
                val day = first.plus(d, DateTimeUnit.DAY)
                val m = day.month.ordinal
                AppOpen(db).run(at(day, 8))
                if (day.day == 1) {
                    val p = amount(40_000, 60_000); income[m] = (income[m] ?: 0) + p
                    capture("JD-SBIUPI-S", "Dear SBI UPI User, ur A/cX5783 credited by Rs${plain(p)} on ${ddMmm(day)} by (Ref no ${ref()})", at(day, 9))
                }
                // Spends: on a card (the card's SMS) or from the bank.
                repeat(random.nextInt(0, 3)) { n ->
                    val p = amount(50, 4_000); val t = at(day, 11 + n * 3, random.nextInt(0, 50))
                    spent[m] = (spent[m] ?: 0) + p
                    val card = cards.random(random)
                    when {
                        random.nextInt(3) == 0 ->
                            capture("JD-SBIUPI-S", "Dear UPI user A/C X5783 debited by ${plain(p)} on date ${ddMmm(day)} trf to ZOMATO Refno ${ref()} If not u? call-1800111109", t)
                        card.mask == "7710" -> capture(card.sender,
                            "ICICI Bank Credit Card XX7710 debited for INR ${rs(p)} on 21-Oct-26 for UPI-${ref()}-THE GARDEN. To dispute call 18001080/SMS BLOCK 7710 to 9215676766", t)
                        else -> capture(card.sender, "INR ${rs(p)} spent on your credit card ending with 4880 at Amazon pay india priva on 23-10-2026. Available limit", t)
                    }
                }
                // Bills on the 10th; a failed one comes back on the 11th and is paid again on the 13th.
                cards.forEachIndexed { i, card ->
                    if (day.day == 10) {
                        val p = amount(5_000, 70_000); val t = at(day, 18, i * 10)
                        if (random.nextInt(7) == 0) {
                            totals.failed++
                            billCard[p] = card.id
                            capture("JD-SBIUPI-S", billText(p, ref(), day), t)
                            val back = day.plus(1, DateTimeUnit.DAY)
                            capture("JD-SBIUPI-S", "Dear SBI UPI User, ur A/cX5783 credited by Rs${plain(p)} on ${ddMmm(back)} by CRED Club (Ref no ${ref()})", at(back, 10, i))
                            retries += Triple(day.plus(3, DateTimeUnit.DAY), card, p)
                        } else pay(card, p, day, t)
                    }
                }
                retries.filter { it.first == day }.forEach { (_, card, p) -> pay(card, p, day, at(day, 12, cards.indexOf(card))) }
            }
        }

        suspend fun check() {
            val all = EntryStore(db).all().filter { !it.deleted }
            for (mo in (spent.keys + income.keys).toSet()) {
                val s = all.filter { it.type == EntryType.EXPENSE && it.occurredAt.localDate.month.ordinal == mo }.sumOf { it.amount.paise }
                val n = all.filter { it.type == EntryType.INCOME && it.occurredAt.localDate.month.ordinal == mo }.sumOf { it.amount.paise }
                if (s != (spent[mo] ?: 0)) totals.spentOff++
                if (n != (income[mo] ?: 0)) totals.incomeOff++
            }
            val givenBack = all.mapNotNull { it.linkedEntryId }.toSet()
            val billTransfers = all.filter { CardBill.isCardBill(it) && it.id !in givenBack }
            for ((p, card) in paidBills) {
                val mine = billTransfers.filter { it.amount.paise == p }
                when {
                    mine.isEmpty() -> totals.missed++
                    mine.size > 1 -> totals.doubled++
                    mine.single().toAccountId != card -> totals.wrongCard++
                }
            }
            totals.billIncome += all.count { it.type == EntryType.INCOME && it.amount.paise in billCard.keys }
            totals.bills += paidBills.size
        }
    }

    @Test
    fun run_card_bill_simulation(): Unit = runBlocking {
        val users = System.getProperty("sim.engine.users")?.toIntOrNull() ?: 100
        val random = Random(91)
        val totals = Totals()
        val started = System.nanoTime()
        repeat(users) {
            val db: VyayaDatabase = Room.inMemoryDatabaseBuilder<VyayaDatabase>().setDriver(BundledSQLiteDriver()).build()
            val user = User(db, random, totals)
            val start = user.at(first, 8)
            AppOpen(db).run(start)
            val catalog = CatalogStore(db)
            catalog.addAccount("SBI", AccountKind.BANK, "5783", start)
            val mine = listOf(Card("ICICI card", "7710", "AX-ICICIB-S", "ICICI Bank", null), Card("Federal card", "4880", "AD-FEDBNK-S", "Federal Bank", null))
                .take(random.nextInt(1, 3))
            val inVyaya = random.nextInt(0, mine.size + 1)
            val cards = mine.mapIndexed { i, c ->
                if (i < inVyaya) c.copy(id = (catalog.addAccount(c.name, AccountKind.CARD, c.mask, start) as CatalogResult.Saved).item.id) else c
            }
            user.live(cards)
            user.check()
            db.close()
        }
        val secs = (System.nanoTime() - started) / 1e9
        with(totals) {
            println("Card bill simulation: $users users, 3 months each (%.1f s)".format(secs))
            println("bills $bills (failed and paid again $failed); the card's SMS first $creditFirst, after $creditAfter, none $noCredit; questions answered $asked")
            println("month spending off $spentOff; income off $incomeOff; bills doubled $doubled; missed $missed; wrong card $wrongCard; bill money as income $billIncome (all must be 0)")
            assertEquals(listOf(0, 0, 0, 0, 0, 0), listOf(spentOff, incomeOff, doubled, missed, wrongCard, billIncome))
        }
    }
}
