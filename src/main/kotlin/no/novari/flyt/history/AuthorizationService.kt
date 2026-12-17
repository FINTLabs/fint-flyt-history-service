package no.novari.flyt.history

import no.novari.flyt.security.FlytAccess
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

/** The user's access to source applications, through [FlytAccess] (one call to authorization-service per request). */
@Service
class AuthorizationService(
    private val flytAccess: FlytAccess,
) {
    fun userHasSourceApplication(sourceApplicationId: Long): Boolean =
        flytAccess.hasSourceApplication(sourceApplicationId)

    fun validateUserIsAuthorizedForSourceApplication(sourceApplicationId: Long) {
        if (!userHasSourceApplication(sourceApplicationId)) {
            // No ID: for a retry it comes from the stored instance, not from the caller.
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "You do not have access to this source application")
        }
    }

    fun getUserAuthorizedSourceApplicationIds(sourceApplicationIds: Set<Long>? = null): Set<Long> {
        val authorizedSourceApplicationIds = flytAccess.sourceApplicationIds()
        val matchingSourceApplicationIds = sourceApplicationIds?.intersect(authorizedSourceApplicationIds)
        return (matchingSourceApplicationIds ?: authorizedSourceApplicationIds).toSortedSet()
    }
}
