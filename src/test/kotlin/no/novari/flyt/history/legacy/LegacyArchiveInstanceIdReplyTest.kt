package no.novari.flyt.history.legacy

import no.novari.flyt.history.EventService
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.kafka.core.DefaultKafkaConsumerFactory
import org.springframework.kafka.core.DefaultKafkaProducerFactory
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer
import org.springframework.kafka.listener.ContainerProperties
import org.springframework.kafka.requestreply.ReplyingKafkaTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.utility.DockerImageName
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * A request as digisak-gateway and vigo-gateway send it through fint-kafka: JSON on the request topic, with the reply
 * topic and correlation ID set by `ReplyingKafkaTemplate`. The reply must be the JSON they read.
 */
@Testcontainers(disabledWithoutDocker = true)
class LegacyArchiveInstanceIdReplyTest {
    private val eventService =
        mock<EventService> {
            on { findLatestArchiveInstanceId(5L, null, "known") } doReturn "2026/1"
        }

    @Test
    fun `replies with the archive case ID, and null when there is none`() {
        ApplicationContextRunner()
            // NovariKafkaAutoConfiguration is internal, so it is loaded by name.
            .withConfiguration(
                AutoConfigurations.of(
                    JacksonAutoConfiguration::class.java,
                    KafkaAutoConfiguration::class.java,
                    Class.forName("no.novari.kafka.starter.autoconfigure.NovariKafkaAutoConfiguration"),
                ),
            ).withUserConfiguration(
                LegacyArchiveInstanceIdRequestTopicConfiguration::class.java,
                LegacyArchiveInstanceIdReplier::class.java,
            ).withBean(EventService::class.java, { eventService })
            .withPropertyValues(
                "spring.kafka.bootstrap-servers=${kafka.bootstrapServers}",
                "spring.kafka.consumer.group-id=fint-flyt-history-service",
                "spring.kafka.consumer.auto-offset-reset=earliest",
                // Set by kafka-starter's EnvironmentPostProcessor, which an ApplicationContextRunner does not run.
                "spring.kafka.producer.value-serializer=org.springframework.kafka.support.serializer.JacksonJsonSerializer",
                "novari.kafka.topic.org-id=$ORG",
                "novari.kafka.topic.domain-context=flyt",
                "novari.kafka.topic.default-replicas=1",
            ).run { context ->
                assertThat(context).hasNotFailed()
                requester().run {
                    start()
                    assertThat(request("""{"sourceApplicationId":5,"sourceApplicationInstanceId":"known"}"""))
                        .isEqualTo("\"2026/1\"")
                    assertThat(request("""{"sourceApplicationId":5,"sourceApplicationInstanceId":"unknown"}"""))
                        .isNull()
                    stop()
                }
            }
    }

    private fun ReplyingKafkaTemplate<String, String, String>.request(json: String): String? =
        sendAndReceive(ProducerRecord(REQUEST_TOPIC, json)).get(30, TimeUnit.SECONDS).value()

    private fun requester(): ReplyingKafkaTemplate<String, String, String> =
        ReplyingKafkaTemplate(
            DefaultKafkaProducerFactory(
                mapOf<String, Any>(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers),
                StringSerializer(),
                StringSerializer(),
            ),
            ConcurrentMessageListenerContainer(
                DefaultKafkaConsumerFactory(
                    mapOf<String, Any>(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to kafka.bootstrapServers,
                        ConsumerConfig.GROUP_ID_CONFIG to "test-gateway",
                        ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
                    ),
                    StringDeserializer(),
                    StringDeserializer(),
                ),
                ContainerProperties(REPLY_TOPIC),
            ),
        ).apply { setDefaultReplyTimeout(Duration.ofSeconds(30)) }

    companion object {
        private const val ORG = "legacy-test"
        private const val REQUEST_TOPIC = "$ORG.flyt.request.archive-instance-id.by.source-application-instance-id"
        private const val REPLY_TOPIC = "$ORG.flyt.reply.test-gateway.archive-instance-id"

        @JvmField @Container
        val kafka = KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"))
    }
}
