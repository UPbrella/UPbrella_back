package upbrella.be.campaign

import org.springframework.context.event.EventListener
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import org.springframework.http.HttpStatus
import upbrella.be.rent.entity.History
import upbrella.be.rent.repository.RentRepository
import upbrella.be.user.repository.UserRepository
import java.time.Clock
import java.time.LocalDateTime

@Service
class CampaignService(
    private val settingsRepository: CampaignSettingsRepository,
    private val ledgerRepository: StampLedgerRepository,
    private val surveyRepository: CampaignSurveyRepository,
    private val userRepository: UserRepository,
    private val rentRepository: RentRepository,
    private val clock: Clock
) {
    private companion object {
        const val STAMP_LIMIT = 20
        const val REWARD_THRESHOLD = 10
    }

    @EventListener(ApplicationReadyEvent::class)
    @Transactional
    fun initialize() {
        if (!settingsRepository.existsById(1)) settingsRepository.save(CampaignSettings())
    }

    fun settings(): CampaignSettings = settingsRepository.findById(1).orElseGet { CampaignSettings() }

    @Transactional
    fun updateSettings(request: SettingsRequest): CampaignSettings {
        val settings = settings()
        settings.title = request.title
        settings.enabled = request.enabled
        settings.returnDeadlineDays = request.returnDeadlineDays
        return settingsRepository.save(settings)
    }

    @Transactional
    fun rentalCompleted(history: History) {
        val userId = history.user.id!!
        lockUser(userId)
        val settings = settings()
        if (settings.enabled && rentRepository.countByUserId(userId) == 1L) {
            award(userId, settings.campaignKey, "FIRST_RENT", history.id)
        }
    }

    @Transactional
    fun returnCompleted(history: History) {
        val returnedAt = history.returnedAt ?: return
        val userId = history.user.id!!
        lockUser(userId)
        val settings = settings()
        if (settings.enabled && !returnedAt.isAfter(history.rentedAt.plusDays(settings.returnDeadlineDays.toLong()))) {
            award(userId, settings.campaignKey, "ON_TIME_RETURN", requireNotNull(history.id))
        }
    }

    @Transactional
    fun submitSurvey(userId: Long, request: SurveyRequest): Map<String, Any> {
        lockUser(userId)
        val settings = settings()
        if (!settings.enabled) throw ResponseStatusException(HttpStatus.CONFLICT, "진행 중인 스탬프 투어가 없습니다.")
        if (!surveyRepository.existsByUserIdAndCampaignKey(userId, settings.campaignKey)) {
            surveyRepository.save(CampaignSurvey(userId, settings.campaignKey, request.easeOfUse,
                request.satisfaction, request.feedback.trim(), LocalDateTime.now(clock)))
            award(userId, settings.campaignKey, "SURVEY", null)
        }
        return dashboard(userId)
    }

    @Transactional(readOnly = true)
    fun dashboard(userId: Long): Map<String, Any> {
        val settings = settings()
        val ledger = ledgerRepository.findAllByUserIdAndCampaignKeyOrderByAwardedAtDesc(userId, settings.campaignKey)
        val balance = ledger.sumOf { it.amount }
        val returnCount = ledger.count { it.mission == "ON_TIME_RETURN" }
        val surveyCompleted = surveyRepository.existsByUserIdAndCampaignKey(userId, settings.campaignKey)
        return mapOf(
            "settings" to settings, "balance" to balance, "ledger" to ledger,
            "stampLimit" to STAMP_LIMIT, "rewardThreshold" to REWARD_THRESHOLD,
            "rewardEligible" to (balance >= REWARD_THRESHOLD),
            "missions" to listOf(
                mapOf("code" to "FIRST_RENT", "title" to "첫 대여 완료", "description" to "처음 우산을 대여하면 스탬프 1개", "completed" to ledger.any { it.mission == "FIRST_RENT" }),
                mapOf("code" to "SURVEY", "title" to "1분 설문", "description" to "서비스 이용 설문을 제출하면 스탬프 1개", "completed" to surveyCompleted),
                mapOf("code" to "ON_TIME_RETURN", "title" to "기한 내 반납",
                    "description" to "${settings.returnDeadlineDays}일 이내 반납할 때마다 스탬프 1개 · 전체 미션 합산 최대 ${STAMP_LIMIT}개",
                    "awardCount" to returnCount, "completed" to (balance >= STAMP_LIMIT))
            ))
    }

    fun allAwards(): List<StampLedger> = ledgerRepository.findAllByCampaignKeyOrderByAwardedAtDesc(settings().campaignKey)

    private fun lockUser(userId: Long) {
        userRepository.findLockedById(userId).orElseThrow { ResponseStatusException(HttpStatus.UNAUTHORIZED) }
    }

    private fun award(userId: Long, campaignKey: String, mission: String, historyId: Long?) {
        val ledger = ledgerRepository.findAllByUserIdAndCampaignKeyOrderByAwardedAtDesc(userId, campaignKey)
        if (ledger.sumOf { it.amount } >= STAMP_LIMIT) return
        val repeatable = mission == "ON_TIME_RETURN"
        // Earlier return awards have the original key but already record their rental history ID.
        if (ledger.any { it.mission == mission && (!repeatable || it.historyId == historyId) }) return
        val key = if (repeatable) "$campaignKey:$mission:$userId:$historyId" else "$campaignKey:$mission:$userId"
        ledgerRepository.save(StampLedger(userId, campaignKey, mission, key, historyId, awardedAt = LocalDateTime.now(clock)))
    }
}
