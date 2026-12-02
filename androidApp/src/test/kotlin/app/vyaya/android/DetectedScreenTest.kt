package app.vyaya.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.vyaya.ui.DetectedScreen
import app.vyaya.ui.Setup
import app.vyaya.ui.SetupCard
import app.vyaya.core.data.DetectedItem
import app.vyaya.core.data.DetectedKind
import app.vyaya.core.model.CapturedAt
import app.vyaya.core.model.EntityId
import app.vyaya.core.model.Entry
import app.vyaya.core.model.EntrySource
import app.vyaya.core.model.EntryType
import app.vyaya.core.model.Money
import kotlinx.datetime.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Instant

/** The Detected screen and the setup card (Compose UI tests). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DetectedScreenTest {

    @get:Rule val compose = createComposeRule()

    private val t = Instant.parse("2026-11-04T10:00:00Z")
    private fun item(id: String, kind: DetectedKind, paise: Long, payee: String?, type: EntryType = EntryType.EXPENSE, reason: String? = null, dup: String? = null) =
        DetectedItem(id, kind, Entry(EntityId.random(), type, Money(paise), CapturedAt(t, TimeZone.of("Asia/Kolkata")), null, null, null,
            payee, "", emptyList(), EntrySource.NOTIFICATION, null, emptyList(), null, t, t, false), reason, dup)

    @Test
    fun nothing_detected_says_so() {
        compose.setContent { DetectedScreen(emptyList(), {}, {}, {}) }
        compose.onNodeWithText("Nothing detected yet").assertIsDisplayed()
    }

    @Test
    fun an_added_payment_shows_its_amount_and_payee_and_can_be_undone() {
        val undone = mutableListOf<String>()
        compose.setContent { DetectedScreen(listOf(item("a", DetectedKind.ADDED, 120_50, "Swiggy")), { undone += it }, {}, {}) }
        compose.onNodeWithText("₹120.50").assertIsDisplayed()
        compose.onNodeWithText("Swiggy").assertIsDisplayed()
        compose.onNodeWithText("Undo").performClick()
        assertEquals(listOf("a"), undone)
    }

    @Test
    fun a_review_item_says_why_and_can_be_added_or_dismissed() {
        val added = mutableListOf<String>(); val dismissed = mutableListOf<String>()
        compose.setContent {
            DetectedScreen(listOf(item("r", DetectedKind.REVIEW, 500_000, null, EntryType.INCOME, reason = "SAVED_CONTACT", dup = "x")),
                {}, { added += it }, { dismissed += it })
        }
        compose.onNodeWithText("+₹5,000").assertIsDisplayed()
        compose.onNodeWithText("From a saved contact, not a bank").assertIsDisplayed()
        compose.onNodeWithText("May be a payment you already have").assertIsDisplayed()
        compose.onNodeWithText("Add", useUnmergedTree = true).performClick()
        compose.onNodeWithText("Not mine").performClick()
        assertEquals(listOf("r"), added)
        assertEquals(listOf("r"), dismissed)
    }

    @Test
    fun a_card_bill_asks_which_card_it_paid() {
        val paid = mutableListOf<Pair<String, EntityId?>>(); val spending = mutableListOf<String>()
        val icici = app.vyaya.core.model.Account(EntityId.random(), "ICICI card", app.vyaya.core.model.AccountKind.CARD, "7710", t, false)
        compose.setContent {
            DetectedScreen(listOf(item("c", DetectedKind.CARD_BILL, 4_821_035, "CRED Club", EntryType.TRANSFER)), {}, {}, {},
                cards = listOf(icici), onCardBillPaid = { id, card -> paid += id to card }, onCardBillSpending = { spending += it })
        }
        compose.onNodeWithText("Credit card bill: which card did it pay?").assertIsDisplayed()
        compose.onNodeWithText("ICICI card").performClick()
        compose.onNodeWithText("A card not in Vyaya").performClick()
        compose.onNodeWithText("It was spending").performClick()
        assertEquals(listOf("c" to icici.id, "c" to null), paid)
        assertEquals(listOf("c"), spending)
    }

    @Test
    fun an_added_card_bill_names_its_card_and_can_be_changed_or_called_spending() {
        // Card-bill FLAW-002: a bill whose card was remembered says which card, and can still be corrected.
        val paid = mutableListOf<Pair<String, EntityId?>>(); val spending = mutableListOf<String>()
        val icici = app.vyaya.core.model.Account(EntityId.random(), "ICICI card", app.vyaya.core.model.AccountKind.CARD, "7710", t, false)
        val federal = app.vyaya.core.model.Account(EntityId.random(), "Federal card", app.vyaya.core.model.AccountKind.CARD, "4880", t, false)
        val bill = item("t", DetectedKind.ADDED, 4_821_035, "CRED Club", EntryType.TRANSFER).let { it.copy(entry = it.entry.copy(toAccountId = icici.id)) }
        compose.setContent {
            DetectedScreen(listOf(bill), {}, {}, {}, cards = listOf(federal, icici),
                onCardBillPaid = { id, card -> paid += id to card }, onCardBillSpending = { spending += it })
        }
        compose.onNodeWithText("Credit card bill paid to ICICI card: not spending").assertIsDisplayed()
        compose.onNodeWithText("Federal card").performClick()
        compose.onNodeWithText("It was spending").performClick()
        assertEquals(listOf("t" to federal.id), paid)
        assertEquals(listOf("t"), spending)
    }

    @Test
    fun the_cards_own_payment_sms_says_it_isnt_income() {
        val icici = app.vyaya.core.model.Account(EntityId.random(), "ICICI card", app.vyaya.core.model.AccountKind.CARD, "7710", t, false)
        val pay = item("p", DetectedKind.ADDED, 4_821_035, app.vyaya.core.dedup.CardBill.CARD_PAYMENT, EntryType.TRANSFER)
            .let { it.copy(entry = it.entry.copy(toAccountId = icici.id)) }
        compose.setContent { DetectedScreen(listOf(pay), {}, {}, {}, cards = listOf(icici)) }
        compose.onNodeWithText("Paid into ICICI card: not income").assertIsDisplayed()
    }

    @Test
    fun a_bills_money_back_says_it_isnt_income() {
        val back = item("b", DetectedKind.ADDED, 4_821_035, "CRED Club", EntryType.TRANSFER).let { it.copy(entry = it.entry.copy(linkedEntryId = EntityId.random())) }
        compose.setContent { DetectedScreen(listOf(back), {}, {}, {}) }
        compose.onNodeWithText("A card bill's money back: not income").assertIsDisplayed()
    }

    @Test
    fun setup_asks_for_notification_access_first() {
        var opened = 0
        compose.setContent { SetupCard(Setup(notificationAccess = false, smsAvailable = false, smsGranted = false), { opened++ }, {}, {}) }
        compose.onNodeWithText("Allow notification access").performClick()
        assertEquals(1, opened)
    }

    @Test
    fun the_full_build_asks_for_sms_then_offers_the_import() {
        var asked = 0; var imported = 0
        val setup = mutableStateOf(Setup(notificationAccess = true, smsAvailable = true, smsGranted = false))
        compose.setContent { SetupCard(setup.value, {}, { asked++ }, { imported++ }) }
        compose.onNodeWithText("Allow SMS").performClick()
        assertEquals(1, asked)
        setup.value = setup.value.copy(smsGranted = true)
        compose.onNodeWithText("Import last 30 days").performClick()
        assertEquals(1, imported)
    }

    @Test
    fun review_flaw_003_a_bill_question_asks_yes_or_no() {
        val yes = mutableListOf<String>(); val no = mutableListOf<String>()
        val bill = item("b", DetectedKind.BILL, 15_000_00, null, dup = "payment-id").let { it.copy(entry = it.entry.copy(note = "Rent")) }
        compose.setContent { DetectedScreen(listOf(bill), {}, {}, {}, onYesBill = { yes += it }, onNoBill = { no += it }) }
        compose.onNodeWithText("Is this your Rent?").assertExists()
        compose.onNodeWithText("Yes, it's Rent").performClick()
        compose.onNodeWithText("No, a different payment").performClick()
        assertEquals(listOf("b") to listOf("b"), yes.toList() to no.toList())
    }

    @Test
    fun split_data_002_a_friend_paying_back_is_asked_about() {
        val yes = mutableListOf<String>(); val no = mutableListOf<String>()
        val repay = item("r", DetectedKind.REPAY, 400_00, "Rahul Sharma", EntryType.INCOME, reason = "Rahul", dup = "person-id")
        compose.setContent { DetectedScreen(listOf(repay), {}, {}, {}, onYesRepay = { yes += it }, onNoRepay = { no += it }) }
        compose.onNodeWithText("Rahul paid you back ₹400?").assertExists()
        compose.onNodeWithText("Yes, Rahul paid me back").performClick()
        compose.onNodeWithText("No, it's income").performClick()
        assertEquals(listOf("r") to listOf("r"), yes.toList() to no.toList())
    }

    @Test
    fun launch_sec_001_before_asking_it_says_what_is_read_what_isnt_and_that_nothing_leaves() {
        compose.setContent { SetupCard(Setup(notificationAccess = false, smsAvailable = false, smsGranted = false), {}, {}, {}) }
        listOf(
            "the amount, payee and time",
            "Notifications from other apps are dropped without being read",
            "message text isn't kept",
            "Vyaya has no internet access",
        ).forEach { compose.onNodeWithText(it, substring = true).assertExists() }
        compose.onNodeWithText("Allow notification access").assertExists()
    }
}
