package no.novari.flyt.history.legacy

import no.novari.flyt.history.EventService
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.ProducerRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.springframework.kafka.KafkaException
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.kafka.support.SendResult
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

/** A reply Kafka rejects must fail the listener, so the request is not acknowledged and the error handler runs. */
class LegacyArchiveInstanceIdReplySendFailureTest {
    @Test
    fun `a reply Kafka rejects fails the listener`() {
        val kafkaTemplate =
            mock<KafkaTemplate<String, Any>> {
                on { send(any<ProducerRecord<String, Any>>()) } doReturn
                    CompletableFuture.failedFuture<SendResult<String, Any>>(KafkaException("broker unavailable"))
            }
        val request =
            ConsumerRecord(
                "request-topic",
                0,
                0L,
                "key",
                """{"sourceApplicationId":5,"sourceApplicationInstanceId":"known"}""",
            ).apply {
                headers().add(KafkaHeaders.REPLY_TOPIC, "reply-topic".toByteArray())
                headers().add(KafkaHeaders.CORRELATION_ID, byteArrayOf(1))
            }

        assertThrows<ExecutionException> {
            LegacyArchiveInstanceIdReplier(mock<EventService>(), kafkaTemplate, JsonMapper()).reply(request)
        }
    }
}
