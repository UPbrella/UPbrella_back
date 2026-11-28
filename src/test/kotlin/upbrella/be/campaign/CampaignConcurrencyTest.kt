package upbrella.be.campaign

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import upbrella.be.rent.entity.History
import upbrella.be.store.entity.StoreMeta
import upbrella.be.umbrella.dto.request.UmbrellaCreateRequest
import upbrella.be.umbrella.entity.Umbrella
import upbrella.be.user.entity.User
import upbrella.be.user.repository.UserRepository
import java.time.LocalDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest(properties = ["spring.datasource.url=jdbc:h2:mem:stamp_cap;DB_CLOSE_DELAY=-1"])
class CampaignConcurrencyTest {
    @Autowired private lateinit var service: CampaignService
    @Autowired private lateinit var users: UserRepository
    @Autowired private lateinit var ledger: StampLedgerRepository

    @Test
    fun `simultaneous return and survey at nineteen grant just one more stamp`() {
        service.updateSettings(SettingsRequest("테스트", true, 14))
        val user = users.saveAndFlush(User(socialId = -72, name = "테스트", email = ""))
        val userId = requireNotNull(user.id)
        val now = LocalDateTime.now()
        ledger.saveAll((1L..19L).map { id ->
            StampLedger(userId, "26-2", "ON_TIME_RETURN", "26-2:ON_TIME_RETURN:$userId:$id", id, awardedAt = now)
        })

        val store = StoreMeta(name = "테스트", activated = true, category = "테스트")
        val umbrella = Umbrella.ofCreated(UmbrellaCreateRequest(storeMetaId = 1, uuid = 77, rentable = true, etc = null), store)
        val returned = History(umbrella, user, rentStoreMeta = store, rentedAt = now.minusDays(1), returnedAt = now, id = 20)
        val pool = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        try {
            val actions: List<() -> Unit> = listOf(
                { service.returnCompleted(returned) },
                { service.submitSurvey(userId, SurveyRequest(5, 5)) }
            )
            val jobs = actions.map { action ->
                pool.submit {
                    ready.countDown()
                    check(start.await(10, TimeUnit.SECONDS))
                    action()
                }
            }
            check(ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            jobs.forEach { it.get(15, TimeUnit.SECONDS) }
            assertThat(service.dashboard(userId)).containsEntry("balance", 20)
        } finally {
            pool.shutdownNow()
        }
    }
}
