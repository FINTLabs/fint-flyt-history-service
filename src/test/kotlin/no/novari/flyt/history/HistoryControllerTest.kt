package no.novari.flyt.history

import jakarta.validation.Validator
import jakarta.validation.ValidatorFactory
import no.novari.flyt.history.model.instance.InstanceFlowSummariesFilter
import no.novari.flyt.history.model.statistics.IntegrationStatisticsFilter
import no.novari.flyt.history.repository.projections.InstanceStatisticsProjection
import no.novari.flyt.history.repository.projections.IntegrationStatisticsProjection
import no.novari.flyt.history.validation.ValidationErrorsFormattingService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Slice
import org.springframework.data.domain.SliceImpl

class HistoryControllerTest {
    private lateinit var authorizationService: AuthorizationService
    private lateinit var eventService: EventService
    private lateinit var validatorFactory: ValidatorFactory
    private lateinit var validator: Validator
    private lateinit var controller: HistoryController

    @BeforeEach
    fun setup() {
        authorizationService = mock()
        eventService = mock()
        validatorFactory = mock()
        validator = mock()
        whenever(validatorFactory.validator).thenReturn(validator)
        controller =
            HistoryController(
                authorizationService,
                eventService,
                mock(),
                validatorFactory,
                mock<ValidationErrorsFormattingService>(),
            )
    }

    @Test
    fun `total statistics uses the user permissions without looking up source applications in history`() {
        val authorizedSourceApplicationIds = setOf(1L, 3L)
        val expected = mock<InstanceStatisticsProjection>()
        whenever(authorizationService.getUserAuthorizedSourceApplicationIds())
            .thenReturn(authorizedSourceApplicationIds)
        whenever(eventService.getStatistics(authorizedSourceApplicationIds)).thenReturn(expected)

        assertThat(controller.getOverallStatistics()).isSameAs(expected)
        verify(eventService, never()).findDistinctSourceApplicationIds()
    }

    @Test
    fun `integration statistics uses the user permissions without looking up source applications in history`() {
        val authorizedSourceApplicationIds = setOf(1L, 3L)
        val filter = IntegrationStatisticsFilter.builder().build()
        val pageable = PageRequest.of(0, 10)
        val expected: Slice<IntegrationStatisticsProjection> =
            SliceImpl(
                listOf(mock()),
                pageable,
                false,
            )

        whenever(authorizationService.getUserAuthorizedSourceApplicationIds())
            .thenReturn(authorizedSourceApplicationIds)
        whenever(
            eventService.getIntegrationStatistics(
                filter.copy(sourceApplicationIds = authorizedSourceApplicationIds),
                pageable,
            ),
        ).thenReturn(expected)

        val response = controller.getIntegrationStatistics(filter, pageable)

        assertThat(response.content).isEqualTo(expected.content)
        verify(eventService, never()).findDistinctSourceApplicationIds()
        verify(eventService).getIntegrationStatistics(
            filter.copy(sourceApplicationIds = authorizedSourceApplicationIds),
            pageable,
        )
    }

    @Test
    fun `summaries total count authorizes database candidates before loading data`() {
        val candidateSourceApplicationIds = setOf(1L, 2L, 3L)
        val authorizedSourceApplicationIds = setOf(1L, 3L)
        val filter = InstanceFlowSummariesFilter.builder().build()

        whenever(eventService.findDistinctSourceApplicationIds()).thenReturn(candidateSourceApplicationIds)
        whenever(
            authorizationService.getUserAuthorizedSourceApplicationIds(
                candidateSourceApplicationIds,
            ),
        ).thenReturn(authorizedSourceApplicationIds)
        whenever(
            eventService.getInstanceFlowSummariesTotalCount(
                filter.copy(sourceApplicationIds = authorizedSourceApplicationIds),
            ),
        ).thenReturn(7L)

        val totalCount = controller.getInstanceFlowSummariesTotalCount(filter)

        assertThat(totalCount).isEqualTo(7L)
        verify(eventService).getInstanceFlowSummariesTotalCount(
            filter.copy(sourceApplicationIds = authorizedSourceApplicationIds),
        )
    }

    @Test
    fun `summaries total count is zero when user is authorized for no source applications`() {
        val filter = InstanceFlowSummariesFilter.builder().build()

        whenever(eventService.findDistinctSourceApplicationIds()).thenReturn(setOf(1L, 2L))
        whenever(
            authorizationService.getUserAuthorizedSourceApplicationIds(
                setOf(1L, 2L),
            ),
        ).thenReturn(emptySet())

        val totalCount = controller.getInstanceFlowSummariesTotalCount(filter)

        assertThat(totalCount).isEqualTo(0L)
        verify(eventService, never()).getInstanceFlowSummariesTotalCount(any())
    }
}
