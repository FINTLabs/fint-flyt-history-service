package no.novari.flyt.history.repository.projections

import java.time.OffsetDateTime

interface LastIntegrationTransferProjection {
    fun getSourceApplicationId(): Long

    fun getIntegrationId(): Long?

    fun getTimestamp(): OffsetDateTime
}
