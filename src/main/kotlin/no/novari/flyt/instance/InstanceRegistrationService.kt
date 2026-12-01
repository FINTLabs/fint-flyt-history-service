package no.novari.flyt.instance

import io.github.oshai.kotlinlogging.KotlinLogging
import no.novari.flyt.history.InstanceErrorEventService
import no.novari.flyt.history.model.event.EventCategory
import no.novari.flyt.instance.config.ConditionalOnInstanceFunctionality
import no.novari.flyt.instance.kafka.InstanceRegisteredEventProducerService
import no.novari.flyt.instance.model.dtos.InstanceObjectDto
import no.novari.flyt.kafka.instanceflow.headers.CouldNotReadInstanceFlowHeadersException
import no.novari.flyt.kafka.instanceflow.headers.InstanceFlowHeaders
import no.novari.flyt.kafka.instanceflow.headers.NoInstanceFlowHeadersException
import no.novari.flyt.kafka.instanceflow.headers.instanceFlowHeaders
import no.novari.flyt.kafka.model.Error
import no.novari.flyt.kafka.model.ErrorCollection
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.common.TopicPartition
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.DatabindException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

@Service
@ConditionalOnInstanceFunctionality
class InstanceRegistrationService(
    private val instanceService: InstanceService,
    private val instanceErrorEventService: InstanceErrorEventService,
    private val instanceRegisteredEventProducerService: InstanceRegisteredEventProducerService,
    private val instanceReceivedOffsetRepository: InstanceReceivedOffsetRepository,
    private val positions: InstanceReceivedPositions,
    private val jsonMapper: JsonMapper,
    private val clock: Clock,
    @param:Value($$"${fint.application-id}")
    private val applicationId: String,
    transactionManager: PlatformTransactionManager,
) {
    private val logger = KotlinLogging.logger {}
    private val transaction = TransactionTemplate(transactionManager)

    // A retry of the same record reuses what earlier attempts completed, so a failed send does not save a new instance.
    private val inProgress = ConcurrentHashMap<TopicPartition, InProgress>()

    /**
     * Registers the record if it is the next one for its partition. The position is written last, after the instance
     * is saved and instance-registered is acknowledged, so it never gets ahead of processing. Technical failures are
     * thrown and retried by the error handler.
     */
    fun register(record: ConsumerRecord<String, String>) {
        if (!positions.isNext(record)) return
        val headers =
            try {
                record.headers().instanceFlowHeaders().also(InstanceInputValidator::validateHeaders)
            } catch (failure: Exception) {
                if (failure !is NoInstanceFlowHeadersException &&
                    failure !is CouldNotReadInstanceFlowHeadersException &&
                    failure !is IllegalArgumentException
                ) {
                    throw failure
                }
                // No usable headers means no history can be stored for the record.
                logger.error {
                    "Instance-received record skipped without history, unusable headers: ${describe(
                        record,
                    )}"
                }
                markProcessed(record)
                return
            }
        // A tombstone has no value at runtime, although the type says otherwise.
        val value: String? = record.value()
        // Unreadable JSON is thrown and retried, as a deserialization error was before. JSON that is readable but does not
        // fit, such as a null where text is expected, is an input error, as it was when validation caught it.
        val payload =
            try {
                Result.success(value?.let { jsonMapper.readValue<InstanceObjectDto>(it) })
            } catch (failure: DatabindException) {
                Result.failure(failure)
            }
        val instance: InstanceObjectDto? = payload.getOrNull()
        val inputError =
            when {
                // Only the exception type: its message can repeat field values from the payload.
                payload.isFailure -> {
                    "INVALID_PAYLOAD (${payload.exceptionOrNull()?.javaClass?.simpleName})"
                }

                instance == null -> {
                    "missing payload"
                }

                else -> {
                    // Validation only reads the payload, so any failure, such as a JSON null where text is expected,
                    // is an input error and not a technical one.
                    runCatching { InstanceInputValidator.validate(instance) }.exceptionOrNull()?.let { failure ->
                        (failure as? InstanceInputException)?.code?.name
                            ?: "INVALID_PAYLOAD (${failure.javaClass.simpleName})"
                    }
                }
            }
        if (inputError != null) {
            reject(record, headers, inputError)
        } else {
            register(record, headers, checkNotNull(instance))
        }
    }

    private fun register(
        record: ConsumerRecord<String, String>,
        headers: InstanceFlowHeaders,
        instance: InstanceObjectDto,
    ) {
        val partition = TopicPartition(record.topic(), record.partition())
        val progress =
            inProgress[partition]?.takeIf { it.offset == record.offset() }
                ?: InProgress(record.offset(), instanceService.save(instance)).also { inProgress[partition] = it }
        if (!progress.published) {
            val instanceId = checkNotNull(progress.instance.id) { "Persisted instance must have an id" }
            instanceRegisteredEventProducerService.publish(
                headers.copy(instanceId = instanceId),
                progress.instance,
            )
            progress.published = true
        }
        markProcessed(record)
        inProgress.remove(partition)
    }

    private fun reject(
        record: ConsumerRecord<String, String>,
        headers: InstanceFlowHeaders,
        reason: String,
    ) {
        logger.warn { "Instance-received record rejected: ${describe(record)}, reason=$reason" }
        transaction.executeWithoutResult {
            instanceErrorEventService.registerError(
                instanceFlowHeaders = headers,
                eventCategory = EventCategory.INSTANCE_REGISTRATION_ERROR,
                errorCollection = ErrorCollection(listOf(Error(errorCode = ErrorCode.GENERAL_SYSTEM_ERROR.getCode()))),
                timestamp = Instant.now(clock),
                applicationId = applicationId,
            )
            instanceReceivedOffsetRepository.markProcessed(record.topic(), record.partition(), record.offset())
        }
        positions.advanced(record)
    }

    private fun markProcessed(record: ConsumerRecord<*, *>) {
        instanceReceivedOffsetRepository.markProcessed(record.topic(), record.partition(), record.offset())
        positions.advanced(record)
    }

    private fun describe(record: ConsumerRecord<*, *>) =
        "topic=${record.topic()}, partition=${record.partition()}, offset=${record.offset()}"

    private class InProgress(
        val offset: Long,
        val instance: InstanceObjectDto,
        var published: Boolean = false,
    )
}
