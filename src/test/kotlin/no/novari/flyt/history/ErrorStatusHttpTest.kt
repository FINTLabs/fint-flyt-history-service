package no.novari.flyt.history

import jakarta.persistence.EntityNotFoundException
import jakarta.servlet.Filter
import no.novari.flyt.history.exceptions.LatestStatusEventNotOfTypeErrorException
import no.novari.flyt.history.exceptions.NoPreviousStatusEventsFoundException
import no.novari.flyt.instance.InstanceRetryController
import no.novari.flyt.instance.InstanceRetryService
import no.novari.flyt.instance.MissingRetryHeadersException
import no.novari.flyt.instance.RetryStatusConflictException
import no.novari.flyt.security.FlytAccess
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.reset
import org.mockito.kotlin.whenever
import org.springdoc.core.configuration.SpringDocConfiguration
import org.springdoc.core.configuration.SpringDocKotlinConfiguration
import org.springdoc.core.configuration.SpringDocPageableConfiguration
import org.springdoc.core.properties.SpringDocConfigProperties
import org.springdoc.webmvc.core.configuration.SpringDocWebMvcConfiguration
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.data.autoconfigure.web.DataWebAutoConfiguration
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** The error matrix through a real Tomcat, including Spring Boot's /error page. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    classes = [ErrorStatusHttpTest.TestApplication::class],
)
@ExtendWith(OutputCaptureExtension::class)
class ErrorStatusHttpTest(
    @param:LocalServerPort private val port: Int,
) {
    private val client = RestClient.builder().baseUrl("http://localhost:$port").build()

    @BeforeEach
    fun setUp() {
        reset(authorizationService, eventService, manualEventCreationService, instanceRetryService)
        whenever(authorizationService.getUserAuthorizedSourceApplicationIds(any())).thenReturn(setOf(1L))
        whenever(authorizationService.getUserAuthorizedSourceApplicationIds()).thenReturn(setOf(1L))
    }

    @ParameterizedTest(name = "{0} {1} gives {3}")
    @CsvSource(
        delimiter = ';',
        value = [
            "GET;  $SUMMARIES?size=10&statuses=SECRETVALUE;                          -;    400",
            "GET;  $SUMMARIES?size=10&time.offset.hours=-1;                          -;    400",
            "GET;  $SUMMARIES?size=10&time.offset.hours=1&time.manual.min=2026-01-01T00:00:00Z; -; 400",
            "GET;  $SUMMARIES?size=10&statuses=IN_PROGRESS&latestStatusEvents=INSTANCE_RECEIVED; -; 400",
            "GET;  $SUMMARIES?size=10&sourceApplicationIntegrationIds=+;             -;    400",
            "GET;  $SUMMARIES;                                                       -;    400",
            "GET;  $SUMMARIES?size=SECRETVALUE;                                      -;    400",
            "POST; $PROCESSED;                                                       {;    400",
            "POST; $PROCESSED;                                                       {};   400",
            "POST; $RETRY/SECRETVALUE/prov-igjen;                                    -;    400",
            "POST; $RETRY/prov-igjen/batch;                                          [;    400",
            "GET;  $BASE/unknown;                                                    -;    404",
            "DELETE; $SUMMARIES;                                                     -;    405",
        ],
    )
    fun `client errors give the right status and a problem detail without the rejected value`(
        method: String,
        path: String,
        body: String,
        expectedStatus: Int,
    ) {
        val response = exchange(HttpMethod.valueOf(method), path, body.takeIf { it != "-" })

        assertThat(response.status).isEqualTo(expectedStatus)
        assertProblemDetail(response)
        assertThat(response.raw).doesNotContain("SECRETVALUE")
    }

    @Test
    fun `wrong method gives Allow`() {
        val response = exchange(HttpMethod.DELETE, SUMMARIES)

        assertThat(response.headers.allow).contains(HttpMethod.GET)
    }

    @Test
    fun `wrong content type gives 415`() {
        val response = exchange(HttpMethod.POST, PROCESSED, "x", MediaType.TEXT_PLAIN)

        assertThat(response.status).isEqualTo(415)
        assertProblemDetail(response)
    }

    @Test
    fun `validation errors are listed per field`() {
        val response = exchange(HttpMethod.POST, PROCESSED, """{"sourceApplicationId":1}""")

        assertThat(response.status).isEqualTo(400)
        val errors =
            response.body
                ?.get("errors")
                ?.toList()
                .orEmpty()
                .map { it.get("field")?.asString() to it.get("message")?.asString() }
        assertThat(errors).containsExactlyInAnyOrder(
            "archiveInstanceId" to "must not be empty",
            "sourceApplicationInstanceId" to "must not be empty",
            "sourceApplicationIntegrationId" to "must not be empty",
        )
    }

    @Test
    fun `a constraint on the whole filter has no field`() {
        val response =
            exchange(HttpMethod.GET, "$SUMMARIES?size=10&statuses=IN_PROGRESS&latestStatusEvents=INSTANCE_RECEIVED")

        val error = response.body?.get("errors")?.single()
        assertThat(error?.has("field")).isFalse()
        assertThat(error?.get("message")?.asString()).isEqualTo("contains both latest status events and status")
    }

    @Test
    fun `binding error names the field without the value`() {
        val response = exchange(HttpMethod.GET, "$SUMMARIES?size=10&statuses=SECRETVALUE")

        val error = response.body?.get("errors")?.single()
        assertThat(error?.get("field")?.asString()).isEqualTo("statuses")
        assertThat(error?.get("message")?.asString()).isEqualTo("has an invalid value")
    }

    @Test
    fun `latest event that is not an error gives 409`() {
        whenever(manualEventCreationService.addManuallyProcessedEvent(any()))
            .thenThrow(LatestStatusEventNotOfTypeErrorException())

        val response = exchange(HttpMethod.POST, PROCESSED, VALID_PROCESSED)

        assertThat(response.status).isEqualTo(409)
        assertProblemDetail(response)
    }

    @Test
    fun `no previous event gives 404`() {
        whenever(manualEventCreationService.addManuallyProcessedEvent(any()))
            .thenThrow(NoPreviousStatusEventsFoundException())

        val response = exchange(HttpMethod.POST, PROCESSED, VALID_PROCESSED)

        assertThat(response.status).isEqualTo(404)
        assertProblemDetail(response)
    }

    @Test
    fun `denied source application gives 403 with detail`() {
        whenever(authorizationService.validateUserIsAuthorizedForSourceApplication(1L))
            .thenThrow(ResponseStatusException(HttpStatus.FORBIDDEN, "No access"))

        val response = exchange(HttpMethod.POST, PROCESSED, VALID_PROCESSED)

        assertThat(response.status).isEqualTo(403)
        assertThat(response.body?.get("detail")?.asString()).isEqualTo("No access")
    }

    @Test
    fun `unexpected error gives 500 without the message and is logged`(output: CapturedOutput) {
        whenever(manualEventCreationService.addManuallyProcessedEvent(any()))
            .thenThrow(IllegalStateException("SECRETVALUE"))

        val response = exchange(HttpMethod.POST, PROCESSED, VALID_PROCESSED)

        assertThat(response.status).isEqualTo(500)
        assertProblemDetail(response)
        assertThat(response.raw).doesNotContain("SECRETVALUE")
        assertThat(output.out).contains("SECRETVALUE")
    }

    @Test
    fun `retry of an unknown instance gives 404 problem detail`() {
        doThrow(EntityNotFoundException()).whenever(instanceRetryService).retry(123L)

        val response = exchange(HttpMethod.POST, "$RETRY/123/prov-igjen")

        assertThat(response.status).isEqualTo(404)
        assertProblemDetail(response)
    }

    @Test
    fun `retry denial does not name the instance's source application`() {
        val flytAccess: FlytAccess = mock()
        doAnswer { AuthorizationService(flytAccess).validateUserIsAuthorizedForSourceApplication(4242L) }
            .whenever(instanceRetryService)
            .retry(123L)

        val response = exchange(HttpMethod.POST, "$RETRY/123/prov-igjen")

        assertThat(response.status).isEqualTo(403)
        assertProblemDetail(response)
        assertThat(response.raw).doesNotContain("4242")
    }

    @Test
    fun `every documented error response is a problem detail`() {
        val operations =
            exchange(HttpMethod.GET, "/v3/api-docs").body?.get("paths")?.properties().orEmpty().flatMap { path ->
                path.value.properties().map { "${it.key.uppercase()} ${path.key}" to it.value }
            }
        val errorResponses =
            operations.flatMap { (operation, node) ->
                node.get("responses").properties().filter { it.key.toInt() >= 400 }.map {
                    "$operation ${it.key}" to
                        it.value
                }
            }

        assertThat(errorResponses).isNotEmpty
        assertThat(errorResponses.filter { (_, response) -> !response.isProblemDetail() }.map { it.first }).isEmpty()
        assertThat(errorResponses.map { it.first }).contains("POST $RETRY/prov-igjen/batch 400")
    }

    private fun JsonNode.isProblemDetail(): Boolean =
        get("content")
            ?.properties()
            ?.singleOrNull()
            ?.let {
                it.key == MediaType.APPLICATION_PROBLEM_JSON_VALUE &&
                    it.value.toString().contains(
                        "ProblemDetail",
                    )
            }
            ?: false

    @Test
    fun `retry conflict gives 409 problem detail`() {
        doThrow(RetryStatusConflictException(123L)).whenever(instanceRetryService).retry(123L)

        val response = exchange(HttpMethod.POST, "$RETRY/123/prov-igjen")

        assertThat(response.status).isEqualTo(409)
        assertProblemDetail(response)
    }

    @Test
    fun `retry without headers gives 500 without the message and is logged`(output: CapturedOutput) {
        doThrow(MissingRetryHeadersException(123L)).whenever(instanceRetryService).retry(123L)

        val response = exchange(HttpMethod.POST, "$RETRY/123/prov-igjen")

        assertThat(response.status).isEqualTo(500)
        assertProblemDetail(response)
        assertThat(response.raw).doesNotContain("instance flow headers")
        assertThat(output.out).contains("Could not find instance flow headers for registered instance with id=123")
    }

    @Test
    fun `error outside Spring MVC does not show the message`() {
        val response = exchange(HttpMethod.GET, "/filter-failure")

        assertThat(response.status).isEqualTo(500)
        assertThat(response.raw).doesNotContain("SECRETVALUE")
    }

    private fun assertProblemDetail(response: Response) {
        assertThat(response.headers.contentType?.isCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)).isTrue()
        assertThat(response.body?.get("status")?.asInt()).isEqualTo(response.status)
        assertThat(response.body?.get("detail")?.asString()).isNotBlank()
    }

    private fun exchange(
        method: HttpMethod,
        path: String,
        body: String? = null,
        contentType: MediaType = MediaType.APPLICATION_JSON,
    ): Response =
        client
            .method(method)
            .uri(path)
            .apply { if (body != null) contentType(contentType).body(body) }
            .exchange { _, response ->
                val raw = response.body.readAllBytes().decodeToString()
                Response(
                    response.statusCode.value(),
                    response.headers,
                    raw,
                    raw.takeIf { it.isNotBlank() }?.let { runCatching { jsonMapper.readTree(it) }.getOrNull() },
                )
            }

    data class Response(
        val status: Int,
        val headers: HttpHeaders,
        val raw: String,
        val body: JsonNode?,
    )

    // Not a @SpringBootConfiguration, which the other Spring tests would find. Component scanning skips it, as
    // it is nested in a test class.
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(
        TomcatServletWebServerAutoConfiguration::class,
        DispatcherServletAutoConfiguration::class,
        WebMvcAutoConfiguration::class,
        ErrorMvcAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        JacksonAutoConfiguration::class,
        ValidationAutoConfiguration::class,
        DataWebAutoConfiguration::class,
        SpringDocConfiguration::class,
        SpringDocConfigProperties::class,
        SpringDocWebMvcConfiguration::class,
        SpringDocPageableConfiguration::class,
        SpringDocKotlinConfiguration::class,
    )
    @Import(
        HistoryController::class,
        InstanceRetryController::class,
        GlobalExceptionHandler::class,
    )
    class TestApplication {
        @Bean
        fun authorizationService() = ErrorStatusHttpTest.authorizationService

        @Bean
        fun eventService() = ErrorStatusHttpTest.eventService

        @Bean
        fun manualEventCreationService() = ErrorStatusHttpTest.manualEventCreationService

        @Bean
        fun instanceRetryService() = ErrorStatusHttpTest.instanceRetryService

        @Bean
        fun failingFilter() =
            FilterRegistrationBean(
                Filter { _, _, _ -> throw IllegalStateException("SECRETVALUE") },
            ).apply { addUrlPatterns("/filter-failure") }
    }

    companion object {
        private const val BASE = "/api/intern"
        private const val SUMMARIES = "$BASE/instance-flow-tracking/summaries"
        private const val PROCESSED = "$BASE/instance-flow-tracking/events/instance-manually-processed"
        private const val RETRY = "$BASE/handlinger/instanser"
        private const val VALID_PROCESSED =
            """{"sourceApplicationId":1,"sourceApplicationIntegrationId":"i","sourceApplicationInstanceId":"s",""" +
                """"archiveInstanceId":"a"}"""

        val authorizationService: AuthorizationService = mock()
        val eventService: EventService = mock()
        val manualEventCreationService: ManualEventCreationService = mock()
        val instanceRetryService: InstanceRetryService = mock()
        val jsonMapper = JsonMapper()
    }
}
