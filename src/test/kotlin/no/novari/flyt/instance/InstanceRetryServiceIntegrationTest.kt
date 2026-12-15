package no.novari.flyt.instance

import no.novari.flyt.audit.actor.Actor
import no.novari.flyt.audit.actor.ActorContext
import no.novari.flyt.history.Application
import no.novari.flyt.history.AuthorizationService
import no.novari.flyt.history.EventService
import no.novari.flyt.history.InstanceErrorEventService
import no.novari.flyt.history.InstanceInfoEventService
import no.novari.flyt.history.JpaAuditingTestConfig
import no.novari.flyt.history.mapping.EventMappingService
import no.novari.flyt.history.mapping.InstanceFlowHeadersMappingService
import no.novari.flyt.history.mapping.InstanceFlowSummariesFilterMappingService
import no.novari.flyt.history.mapping.InstanceFlowSummaryMappingService
import no.novari.flyt.history.mapping.IntegrationStatisticsFilterMappingService
import no.novari.flyt.history.model.event.EventCategorizationService
import no.novari.flyt.history.model.event.EventCategory
import no.novari.flyt.history.model.event.EventType
import no.novari.flyt.history.repository.EventRepository
import no.novari.flyt.history.repository.entities.EventEntity
import no.novari.flyt.instance.config.InstanceDatabaseConfiguration
import no.novari.flyt.instance.config.InstanceJpaConfiguration
import no.novari.flyt.instance.kafka.InstanceRequestedForRetryEventProducerService
import no.novari.flyt.instance.model.InstanceMappingService
import no.novari.flyt.instance.model.dtos.InstanceObjectDto
import no.novari.flyt.kafka.instanceflow.headers.InstanceFlowHeaders
import no.novari.kafka.starter.topic.EventTopicName
import org.apache.kafka.clients.producer.ProducerRecord
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.domain.AuditorAware
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.KafkaException
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture

@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest(
    showSql = false,
    properties = [
        "novari.flyt.instance-functionality.enabled=true",
        "fint.application-id=retry-history-app",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.properties.hibernate.enable_lazy_load_no_trans=false",
        "spring.jpa.open-in-view=false",
    ],
)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = [Application::class])
@Import(
    JpaAuditingTestConfig::class,
    InstanceDatabaseConfiguration::class,
    InstanceJpaConfiguration::class,
    InstanceRetryService::class,
    InstanceService::class,
    InstanceMappingService::class,
    EventService::class,
    InstanceInfoEventService::class,
    InstanceErrorEventService::class,
    InstanceFlowHeadersMappingService::class,
    EventCategorizationService::class,
    InstanceRetryServiceIntegrationTest.FixedClock::class,
)
@MockitoBean(
    types = [
        EventMappingService::class,
        InstanceFlowSummariesFilterMappingService::class,
        InstanceFlowSummaryMappingService::class,
        IntegrationStatisticsFilterMappingService::class,
    ],
)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class InstanceRetryServiceIntegrationTest {
    @Autowired lateinit var retry: InstanceRetryService

    @Autowired lateinit var instances: InstanceService

    @Autowired lateinit var events: EventRepository

    @Autowired lateinit var info: InstanceInfoEventService

    @Autowired lateinit var headersMapper: InstanceFlowHeadersMappingService

    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @MockitoBean lateinit var producer: InstanceRequestedForRetryEventProducerService

    @MockitoSpyBean lateinit var errors: InstanceErrorEventService

    @MockitoBean lateinit var authorizationService: AuthorizationService

    @BeforeEach
    fun grantAccess() {
        whenever(authorizationService.userHasSourceApplication(any())).thenReturn(true)
    }

    @AfterEach
    fun cleanUp() {
        events.deleteAll()
        jdbc.execute("TRUNCATE mapping_test_instance.instance_object CASCADE")
    }

    @Test
    fun `retry fully materializes graph and latest headers before sending without a transaction`() {
        val (saved, headers) = registered()
        val instanceId = requireNotNull(saved.id)
        val older =
            headers
                .copy(fileIds = emptyList(), configurationId = 9L)
        info.registerEvent(older, EventCategory.INSTANCE_REGISTERED, NOW.minusSeconds(3), "old-app")
        doAnswer {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
            assertThat(it.getArgument<InstanceObjectDto>(1)).usingRecursiveComparison().isEqualTo(saved)
            assertThat(it.getArgument<InstanceFlowHeaders>(0).fileIds).containsExactlyElementsOf(headers.fileIds)
            null
        }.whenever(producer).publish(any(), any())

        retry.retry(instanceId)
        retry.retry(instanceId)

        val sent = argumentCaptor<InstanceFlowHeaders>()
        verify(producer, times(2)).publish(sent.capture(), any())
        assertThat(
            sent.allValues.map { it.correlationId },
        ).doesNotHaveDuplicates().doesNotContain(headers.correlationId)
        sent.allValues.forEach {
            assertThat(it.copy(correlationId = headers.correlationId)).isEqualTo(headers)
        }
        assertThat(instances.getById(instanceId)).usingRecursiveComparison().isEqualTo(saved)
        assertThat(events.count()).isEqualTo(3)
        assertThat(
            jdbc.queryForObject("SELECT count(*) FROM retry_test_history.instance_received_offset", Long::class.java)!!,
        ).isZero()
    }

    @Test
    fun `a failed publication records a local error and allows another retry`() {
        val (saved, headers) = registered()
        val instanceId = requireNotNull(saved.id)
        val failure = KafkaException("send failed synchronously")
        val actor = Actor.User(UUID.randomUUID())
        doThrow(failure).doNothing().whenever(producer).publish(any(), any())

        assertThatThrownBy { ActorContext.withActor(actor) { retry.retry(instanceId) } }.isSameAs(failure)
        retry.retry(instanceId)

        val sent = argumentCaptor<InstanceFlowHeaders>()
        verify(producer, times(2)).publish(sent.capture(), any())
        TransactionTemplate(transactionManager).executeWithoutResult {
            val error = events.findAll().single { it.name == EventCategory.INSTANCE_RETRY_REQUEST_ERROR.eventName }
            assertThat(error.type).isEqualTo(EventType.ERROR)
            assertThat(error.timestamp!!.toInstant()).isEqualTo(NOW)
            assertThat(error.applicationId).isEqualTo("retry-history-app")
            assertThat(error.createdBy).isEqualTo(actor)
            assertThat(headersMapper.toInstanceFlowHeaders(error.instanceFlowHeaders!!)).isEqualTo(sent.firstValue)
            assertThat(error.errors.single().errorCode).isEqualTo(ErrorCode.GENERAL_SYSTEM_ERROR.getCode())
            assertThat(error.errors.single().args).isNullOrEmpty()
        }
        assertThat(instances.getById(instanceId)).usingRecursiveComparison().isEqualTo(saved)
        assertThat(sent.firstValue.correlationId).isNotEqualTo(headers.correlationId)
        assertThat(events.count()).isEqualTo(3)
    }

    @Test
    @Timeout(10)
    fun `asynchronous delivery failure does not create a local retry error`() {
        val (saved, _) = registered()
        val future = CompletableFuture<SendResult<String, InstanceObjectDto>>()
        val template: KafkaTemplate<String, InstanceObjectDto> = mock()
        whenever(template.send(any<ProducerRecord<String, InstanceObjectDto>>())).thenReturn(future)
        val topic: EventTopicName = mock { on { name } doReturn "test-org.flyt.event.instance-requested-for-retry" }
        val libraryProducer =
            InstanceRequestedForRetryEventProducerService(template, topic, AuditorAware { Optional.of(Actor.System) })
        doAnswer {
            libraryProducer.publish(it.getArgument(0), it.getArgument(1))
            null
        }.whenever(producer).publish(any(), any())

        retry.retry(saved.id!!)
        assertThat(future.isDone).isFalse()
        future.completeExceptionally(KafkaException("Asynchronous delivery failure"))

        verifyNoInteractions(errors)
        assertThat(events.count()).isEqualTo(2)
    }

    @Test
    fun `failed history write does not replace original publication failure`() {
        val (saved, _) = registered()
        val failure = IllegalStateException("publication failed")
        val historyFailure = IllegalStateException("history failed")
        doThrow(failure).whenever(producer).publish(any(), any())
        doThrow(historyFailure).whenever(errors).registerError(any(), any<EventCategory>(), any(), any(), any())
        assertThatThrownBy { retry.retry(saved.id!!) }.isSameAs(failure)
        assertThat(failure.suppressed).containsExactly(historyFailure)
    }

    @Test
    fun `missing instance and missing headers produce no publication or fabricated history`() {
        assertThatThrownBy {
            retry.retry(
                Long.MAX_VALUE,
            )
        }.isInstanceOf(jakarta.persistence.EntityNotFoundException::class.java)
        val saved = instances.save(InstanceObjectDto(valuePerKey = mutableMapOf("value" to "root")))
        assertThatThrownBy { retry.retry(saved.id!!) }.isInstanceOf(MissingRetryHeadersException::class.java)
        verifyNoInteractions(producer, errors)
        assertThat(events.count()).isZero()
    }

    @Test
    fun `a user without the stored instance's source application gets not found and nothing is sent or stored`() {
        val (saved, headers) = registered()
        whenever(authorizationService.userHasSourceApplication(headers.sourceApplicationId)).thenReturn(false)
        val eventsBefore = events.count()

        // The same exception as an unknown instance, which the controller answers with the same 404.
        assertThatThrownBy {
            retry.retry(
                saved.id!!,
            )
        }.isInstanceOf(jakarta.persistence.EntityNotFoundException::class.java)
        verifyNoInteractions(producer)
        verify(errors, never()).registerError(any(), any<EventCategory>(), any(), any(), any())
        assertThat(events.count()).isEqualTo(eventsBefore)
    }

    @Test
    fun `a more recent manual status overrides an earlier error`() {
        val (saved, headers) = registered()
        info.registerEvent(
            headers.copy(instanceId = null),
            EventCategory.INSTANCE_MANUALLY_PROCESSED,
            NOW.plusSeconds(1),
            "history-app",
        )

        assertThatThrownBy { retry.retry(saved.id!!) }.isInstanceOf(RetryStatusConflictException::class.java)
        verifyNoInteractions(producer, errors)
    }

    @Test
    fun `registration without a status event cannot be retried`() {
        val (saved, _) = registered(withError = false)

        assertThatThrownBy { retry.retry(saved.id!!) }.isInstanceOf(RetryStatusConflictException::class.java)
        verifyNoInteractions(producer, errors)
    }

    @Test
    fun `a newer failed instance does not allow retrying an older instance for the same case`() {
        val (older, _) = registered(registeredAt = NOW.minusSeconds(4))
        val (latest, _) = registered()

        assertThatThrownBy { retry.retry(older.id!!) }.isInstanceOf(RetryStatusConflictException::class.java)
        verifyNoInteractions(producer, errors)

        retry.retry(latest.id!!)
        val sent = argumentCaptor<InstanceFlowHeaders>()
        verify(producer).publish(sent.capture(), any())
        assertThat(sent.firstValue.instanceId).isEqualTo(latest.id)
    }

    private fun registered(
        withError: Boolean = true,
        registeredAt: Instant = NOW.minusSeconds(2),
    ): Pair<InstanceObjectDto, InstanceFlowHeaders> {
        val graph =
            retryInstance().copy(
                id = null,
                objectCollectionPerKey =
                    mutableMapOf(
                        "children" to listOf(InstanceObjectDto(valuePerKey = mutableMapOf("child" to "value"))),
                        "empty" to emptyList(),
                    ),
            )
        val saved = instances.save(graph)
        val headers = retryHeaders(requireNotNull(saved.id))
        info.registerEvent(headers, EventCategory.INSTANCE_REGISTERED, registeredAt, "registration-app")
        if (withError) {
            events.save(
                EventEntity(
                    instanceFlowHeaders = headersMapper.toEmbeddable(headers),
                    name = EventCategory.INSTANCE_MAPPING_ERROR.eventName,
                    type = EventType.ERROR,
                    timestamp = registeredAt.plusSeconds(1).atOffset(ZoneOffset.UTC),
                ),
            )
        }
        return saved to headers
    }

    @TestConfiguration(proxyBeanMethods = false)
    class FixedClock {
        @Bean fun clock(): Clock = Clock.fixed(NOW, ZoneOffset.UTC)
    }

    companion object {
        private val NOW = Instant.parse("2026-11-02T10:20:30Z")

        @JvmField @Container
        val postgres = PostgreSQLContainer("postgres:17").withInitScript("db/instance-fixture/init.sql")

        @JvmStatic @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("fint.database.url", postgres::getJdbcUrl)
            registry.add("fint.database.username", postgres::getUsername)
            registry.add("fint.database.password", postgres::getPassword)
            registry.add("spring.datasource.hikari.schema") { "retry_test_history" }
            registry.add("novari.flyt.instance.database.schema") { "mapping_test_instance" }
        }
    }
}
