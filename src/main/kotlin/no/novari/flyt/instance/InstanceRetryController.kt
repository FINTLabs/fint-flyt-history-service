package no.novari.flyt.instance

import io.github.oshai.kotlinlogging.KotlinLogging
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.persistence.EntityNotFoundException
import no.novari.flyt.instance.config.ConditionalOnInstanceFunctionality
import no.novari.flyt.security.UrlPaths.INTERNAL_API
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping(INTERNAL_API)
@ConditionalOnInstanceFunctionality
@Tag(name = "Instance retries", description = "Retry processing for Flyt instances.")
class InstanceRetryController(
    private val instanceRetryService: InstanceRetryService,
) {
    private val logger = KotlinLogging.logger {}

    @PostMapping("handlinger/instanser/{instanceId}/prov-igjen")
    @Operation(summary = "Retry an instance", operationId = "retryInstance")
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description = "Retry request accepted for publication",
                content = [Content()],
            ),
            ApiResponse(
                responseCode = "400",
                description = "Invalid instance ID",
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                        schema = Schema(implementation = ProblemDetail::class),
                    ),
                ],
            ),
            ApiResponse(
                responseCode = "403",
                description = "The user does not have the instance's source application",
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                        schema = Schema(implementation = ProblemDetail::class),
                    ),
                ],
            ),
            ApiResponse(
                responseCode = "404",
                description = "Instance not found",
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                        schema = Schema(implementation = ProblemDetail::class),
                    ),
                ],
            ),
            ApiResponse(
                responseCode = "409",
                description = "Latest status event is missing or is not an error for this instance",
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                        schema = Schema(implementation = ProblemDetail::class),
                    ),
                ],
            ),
            ApiResponse(
                responseCode = "500",
                description = "Retry request failed",
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                        schema = Schema(implementation = ProblemDetail::class),
                    ),
                ],
            ),
        ],
    )
    fun retry(
        @PathVariable instanceId: Long,
    ): ResponseEntity<ProblemDetail> {
        try {
            instanceRetryService.retry(instanceId)
        } catch (_: EntityNotFoundException) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "Could not find instance with id='$instanceId'")
        } catch (failure: RetryStatusConflictException) {
            return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, requireNotNull(failure.message)))
        }
        return ResponseEntity.ok().build()
    }

    @PostMapping("handlinger/instanser/prov-igjen/batch")
    @Operation(summary = "Retry multiple instances", operationId = "retryInstances")
    @ApiResponses(
        value = [
            ApiResponse(
                responseCode = "200",
                description =
                    "Batch retry request processed. Instances that cannot be retried, also those from a source " +
                        "application the user does not have, are skipped",
            ),
            ApiResponse(
                responseCode = "400",
                description = "Malformed request body",
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                        schema = Schema(implementation = ProblemDetail::class),
                    ),
                ],
            ),
            ApiResponse(
                responseCode = "500",
                description = "Batch retry interrupted",
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                        schema = Schema(implementation = ProblemDetail::class),
                    ),
                ],
            ),
            ApiResponse(
                responseCode = "503",
                description = "User access could not be checked; the batch stopped",
                content = [
                    Content(
                        mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                        schema = Schema(implementation = ProblemDetail::class),
                    ),
                ],
            ),
        ],
    )
    fun retry(
        @RequestBody instanceIds: List<Long>,
    ): ResponseEntity<Void> {
        instanceIds.distinct().forEach { instanceId ->
            try {
                instanceRetryService.retry(instanceId)
            } catch (failure: Exception) {
                // authorization-service is unavailable, so no retry can be authorized: stop instead of answering 200.
                if (failure is ResponseStatusException && failure.statusCode == HttpStatus.SERVICE_UNAVAILABLE) {
                    throw failure
                }
                if (failure is RetryStatusConflictException || failure is ResponseStatusException) {
                    logger.info { failure.message }
                } else {
                    logger.error(failure) { "Retry request failed for instanceId=$instanceId" }
                }
                if (failure is InterruptedException || Thread.currentThread().isInterrupted) {
                    Thread.currentThread().interrupt()
                    throw ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Batch retry interrupted")
                }
            }
        }
        return ResponseEntity.ok().build()
    }
}
