package upbrella.be.config.interceptor

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.http.HttpHeaders
import org.springframework.mock.web.MockServletContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext
import org.springframework.web.servlet.config.annotation.EnableWebMvc
import upbrella.be.config.AuthConfig
import upbrella.be.config.ProductionCorsConfig
import upbrella.be.rent.controller.RentController
import upbrella.be.rent.service.ConditionReportService
import upbrella.be.rent.service.ImprovementReportService
import upbrella.be.rent.service.LockerService
import upbrella.be.rent.service.RentService
import upbrella.be.slack.SlackAlarmService
import upbrella.be.user.dto.response.SessionUser
import upbrella.be.user.entity.User
import upbrella.be.user.repository.UserReader
import upbrella.be.user.repository.UserRepository
import java.util.Optional

/**
 * 인터셉터와 CORS 설정은 따로 보면 맞아도 함께 올리면 사전 요청이 막힐 수 있어, 운영 설정을 그대로 조립해 확인한다.
 */
class CorsPreflightTest {

    private val users = mock<UserRepository>()
    private val rentService = mock<RentService>()

    private val context = AnnotationConfigWebApplicationContext().apply {
        servletContext = MockServletContext()
        environment.setActiveProfiles("prod")
        addBeanFactoryPostProcessor(BeanFactoryPostProcessor { factory ->
            factory.registerSingleton("userRepository", users)
            factory.registerSingleton("rentService", rentService)
            factory.registerSingleton("conditionReportService", mock<ConditionReportService>())
            factory.registerSingleton("improvementReportService", mock<ImprovementReportService>())
            factory.registerSingleton("lockerService", mock<LockerService>())
            factory.registerSingleton("slackAlarmService", mock<SlackAlarmService>())
        })
        register(
            WebMvcTestConfig::class.java,
            ProductionCorsConfig::class.java,
            AuthConfig::class.java,
            LoginInterceptor::class.java,
            AdminInterceptor::class.java,
            UserReader::class.java,
            RentController::class.java,
        )
        refresh()
    }
    private val mockMvc: MockMvc = MockMvcBuilders.webAppContextSetup(context).build()

    @AfterEach
    fun closeContext() = context.close()

    @ParameterizedTest
    @CsvSource(
        "/admin/rent/histories/refund/1, PATCH",
        "/admin/rent/histories/payment/1, PATCH",
        "/admin/rent/histories/1/account, DELETE",
        "/rent, POST",
        "/rent, PATCH",
    )
    fun `preflight without session passes with CORS headers`(path: String, method: String) {
        mockMvc.perform(
            options(path)
                .header(HttpHeaders.ORIGIN, FRONT_ORIGIN)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, method)
        )
            .andExpect(status().isOk)
            .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, FRONT_ORIGIN))
            .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true"))

        verifyNoInteractions(rentService)
    }

    @Test
    fun `actual request without session is still rejected`() {
        mockMvc.perform(patch(REFUND_PATH).header(HttpHeaders.ORIGIN, FRONT_ORIGIN))
            .andExpect(status().isUnauthorized)

        verifyNoInteractions(rentService)
    }

    @Test
    fun `actual request from non administrator is still rejected`() {
        whenever(users.existsById(1)).thenReturn(true)
        whenever(users.findById(1)).thenReturn(Optional.of(User(1, "회원", email = "", adminStatus = false, id = 1)))

        mockMvc.perform(
            patch(REFUND_PATH).header(HttpHeaders.ORIGIN, FRONT_ORIGIN).sessionAttr("user", SessionUser(1))
        )
            .andExpect(status().isForbidden)

        verifyNoInteractions(rentService)
    }

    @Test
    fun `administrator can toggle refund from the front origin`() {
        whenever(users.existsById(1)).thenReturn(true)
        whenever(users.findById(1)).thenReturn(Optional.of(User(1, "운영진", email = "", adminStatus = true, id = 1)))

        mockMvc.perform(
            patch(REFUND_PATH).header(HttpHeaders.ORIGIN, FRONT_ORIGIN)
                .sessionAttr("user", SessionUser(1, adminStatus = true))
        )
            .andExpect(status().isOk)
            .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, FRONT_ORIGIN))

        verify(rentService).checkRefund(7, 1)
    }

    @EnableWebMvc
    class WebMvcTestConfig

    companion object {
        private const val FRONT_ORIGIN = "https://upbrella.co.kr"
        private const val REFUND_PATH = "/admin/rent/histories/refund/7"
    }
}
