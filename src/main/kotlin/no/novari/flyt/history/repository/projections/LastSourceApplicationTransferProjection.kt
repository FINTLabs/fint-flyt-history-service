package no.novari.flyt.history.repository.projections

import java.time.OffsetDateTime

interface LastSourceApplicationTransferProjection {
    fun getSourceApplicationId(): Long

    fun getTimestamp(): OffsetDateTime
}
