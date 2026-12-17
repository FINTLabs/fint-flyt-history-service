package no.novari.flyt.history

import io.github.oshai.kotlinlogging.KotlinLogging
import no.novari.flyt.history.exceptions.LatestStatusEventNotOfTypeErrorException
import no.novari.flyt.history.exceptions.NoPreviousStatusEventsFoundException
import org.springframework.beans.TypeMismatchException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.AuthenticationException
import org.springframework.validation.FieldError
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.WebRequest
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler

/**
 * Spring MVC's own exceptions get their status from the base class, such as 400, 404, 405 with `Allow` and 415.
 * Every response is a ProblemDetail, and the message of an unexpected exception is never sent to the client.
 */
@RestControllerAdvice
class GlobalExceptionHandler : ResponseEntityExceptionHandler() {
    private val log = KotlinLogging.logger {}

    override fun handleExceptionInternal(
        ex: Exception,
        body: Any?,
        headers: HttpHeaders,
        statusCode: HttpStatusCode,
        request: WebRequest,
    ): ResponseEntity<Any>? {
        // The base class answers some failures in the service itself with 5xx without logging them.
        if (statusCode.is5xxServerError) {
            log.error(ex) { "Request failed with status=$statusCode" }
        }
        return super.handleExceptionInternal(ex, body, headers, statusCode, request)
    }

    // Binding and bean validation errors, one entry per field. The rejected value is never sent back.
    override fun handleMethodArgumentNotValid(
        ex: MethodArgumentNotValidException,
        headers: HttpHeaders,
        status: HttpStatusCode,
        request: WebRequest,
    ): ResponseEntity<Any>? {
        val errors =
            ex.bindingResult.allErrors.map { error ->
                val field = error as? FieldError
                val bindingFailure = field?.isBindingFailure == true
                val message = if (bindingFailure) "has an invalid value" else error.defaultMessage ?: "is invalid"
                // No field for a constraint on the whole object.
                listOfNotNull(field?.let { "field" to it.field }, "message" to message).toMap()
            }
        ex.body.setProperty("errors", errors)
        return handleExceptionInternal(ex, ex.body, headers, status, request)
    }

    // The base class puts the rejected value in the detail.
    override fun handleTypeMismatch(
        ex: TypeMismatchException,
        headers: HttpHeaders,
        status: HttpStatusCode,
        request: WebRequest,
    ): ResponseEntity<Any>? {
        val body =
            ProblemDetail.forStatusAndDetail(
                status,
                ex.propertyName?.let { "Invalid value for '$it'" } ?: "Invalid value",
            )
        return handleExceptionInternal(ex, body, headers, status, request)
    }

    @ExceptionHandler(NoPreviousStatusEventsFoundException::class)
    fun handleNoPreviousStatusEventsFound(): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "No previous event found")

    @ExceptionHandler(LatestStatusEventNotOfTypeErrorException::class)
    fun handleLatestStatusEventNotOfTypeError(): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "Previous event status is not of type ERROR")

    // Let Spring Security answer, e.g. 403 when method security denies access.
    @ExceptionHandler(AccessDeniedException::class, AuthenticationException::class)
    fun rethrowSecurityException(ex: RuntimeException): Nothing = throw ex

    @ExceptionHandler(Exception::class)
    fun handleUnexpected(ex: Exception): ProblemDetail {
        log.error(ex) { "Unhandled exception" }
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred")
    }
}
