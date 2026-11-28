package upbrella.be.campaign

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.BeforeEach
import org.mockito.kotlin.*
import org.assertj.core.api.Assertions.assertThat
import upbrella.be.user.entity.User
import upbrella.be.user.repository.UserRepository
import upbrella.be.rent.repository.RentRepository
import upbrella.be.rent.entity.History
import upbrella.be.store.entity.StoreMeta
import upbrella.be.umbrella.entity.Umbrella
import upbrella.be.umbrella.dto.request.UmbrellaCreateRequest
import java.time.*
import java.util.Optional

class CampaignServiceTest {
    private val settings = mock<CampaignSettingsRepository>()
    private val ledger = mock<StampLedgerRepository>()
    private val surveys = mock<CampaignSurveyRepository>()
    private val users = mock<UserRepository>()
    private val rents = mock<RentRepository>()
    private val clock = Clock.fixed(Instant.parse("2026-10-11T00:00:00Z"), ZoneId.of("Asia/Seoul"))
    private val service = CampaignService(settings, ledger, surveys, users, rents, clock)
    private val user = User(socialId = -1, name = "테스트", email = "", id = 1)
    private val store = StoreMeta(name = "테스트", activated = true, category = "테스트", id = 1)
    private val umbrella = Umbrella.ofCreated(UmbrellaCreateRequest(storeMetaId = 1, uuid = 77, rentable = true, etc = null), store)
    private val awards = mutableListOf<StampLedger>()

    @BeforeEach fun prepare() {
        whenever(settings.findById(1)).thenReturn(Optional.of(CampaignSettings(enabled = true)))
        whenever(users.findLockedById(1)).thenReturn(Optional.of(user))
        whenever(ledger.findAllByUserIdAndCampaignKeyOrderByAwardedAtDesc(1, "26-2")).thenAnswer { awards.toList() }
        whenever(ledger.save(any<StampLedger>())).thenAnswer {
            it.getArgument<StampLedger>(0).also(awards::add)
        }
    }
    private fun history(id: Long = 1) = History(umbrella = umbrella, user = user, rentStoreMeta = store,
        rentedAt = LocalDateTime.of(2026, 9, 27, 9, 0), id = id)
    @Test fun `first actual rental earns a single stamp`() {
        whenever(rents.countByUserId(1)).thenReturn(1)
        service.rentalCompleted(history()); service.rentalCompleted(history())
        val captor = argumentCaptor<StampLedger>(); verify(ledger, times(1)).save(captor.capture())
        assertThat(captor.firstValue.mission).isEqualTo("FIRST_RENT")
    }
    @Test fun `second rental does not earn first rental stamp`() {
        whenever(rents.countByUserId(1)).thenReturn(2)
        service.rentalCompleted(history()); verify(ledger, never()).save(any())
    }
    @Test fun `return exactly at deadline earns a stamp but one second late does not`() {
        val h = history(); h.returnedAt = h.rentedAt.plusDays(14)
        service.returnCompleted(h)
        verify(ledger).save(check { assertThat(it.mission).isEqualTo("ON_TIME_RETURN") })
        clearInvocations(ledger)
        h.returnedAt = h.rentedAt.plusDays(14).plusSeconds(1)
        service.returnCompleted(h); verify(ledger, never()).save(any())
    }
    private fun returnOnTime(id: Long) {
        val rental = history(id)
        rental.returnedAt = rental.rentedAt.plusDays(1)
        service.returnCompleted(rental)
    }

    @Test fun `existing return remains valid and each new rental can earn only once`() {
        awards.add(StampLedger(1, "26-2", "ON_TIME_RETURN", "26-2:ON_TIME_RETURN:1", 1,
            awardedAt = LocalDateTime.now(clock)))
        returnOnTime(1)
        returnOnTime(2)
        returnOnTime(2)
        assertThat(awards.map { it.historyId }).containsExactly(1L, 2L)
        assertThat(awards.map { it.awardKey }).doesNotHaveDuplicates()
    }

    @Test fun `all missions share the cap and the coupon qualifies once from ten onwards`() {
        whenever(rents.countByUserId(1)).thenReturn(1)
        service.rentalCompleted(history())
        (1L..8L).forEach(::returnOnTime)
        assertThat(service.dashboard(1)).containsEntry("balance", 9).containsEntry("rewardEligible", false)
        returnOnTime(9)
        assertThat(service.dashboard(1)).containsEntry("balance", 10).containsEntry("rewardEligible", true)
        (10L..21L).forEach(::returnOnTime)
        whenever(surveys.existsByUserIdAndCampaignKey(1, "26-2")).thenReturn(false, true)
        val dashboard = service.submitSurvey(1, SurveyRequest(5, 5))
        assertThat(dashboard).containsEntry("balance", 20).containsEntry("rewardEligible", true)
        val missions = dashboard["missions"] as List<*>
        val entries = missions.filterIsInstance<Map<*, *>>()
        assertThat(entries.map { it["code"] }).containsExactly("FIRST_RENT", "SURVEY", "ON_TIME_RETURN")
        assertThat(entries[1]["completed"]).isEqualTo(true)
        assertThat(entries[2]["awardCount"]).isEqualTo(19)
        verify(surveys).save(any())
    }

    @Test fun `inactive campaign does not award`() {
        whenever(settings.findById(1)).thenReturn(Optional.of(CampaignSettings(enabled = false)))
        val h = history(); h.returnedAt = h.rentedAt.plusDays(1)
        service.rentalCompleted(h); service.returnCompleted(h)
        verifyNoInteractions(ledger)
    }
    @Test fun `survey resubmission does not award twice`() {
        whenever(surveys.existsByUserIdAndCampaignKey(1, "26-2")).thenReturn(false, true)
        service.submitSurvey(1, SurveyRequest(5, 4, "편했어요")); service.submitSurvey(1, SurveyRequest(1, 1, "다시 제출"))
        verify(surveys, times(1)).save(any()); verify(ledger, times(1)).save(any())
    }
}
