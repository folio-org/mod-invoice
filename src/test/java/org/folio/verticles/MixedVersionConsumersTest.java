package org.folio.verticles;

import static org.awaitility.Awaitility.await;
import static org.folio.DataImportEventTypes.DI_INCOMING_EDIFACT_RECORD_PARSED;
import static org.folio.DataImportEventTypes.DI_JOB_CANCELLED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.GroupListing;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.folio.ApiTestSuite;
import org.folio.DataImportEventTypes;
import org.folio.dataimport.cache.CancelledJobsIdsCache;
import org.folio.kafka.AsyncRecordHandler;
import org.folio.kafka.KafkaConfig;
import org.folio.kafka.filtering.TenantEntitlementFilterProperties;
import org.folio.kafka.services.ModuleIdResolver;
import org.folio.okapi.common.XOkapiHeaders;
import org.folio.processing.events.EventManager;
import org.folio.rest.impl.ApiTestBase;
import org.folio.rest.impl.InitAPIs;
import org.folio.rest.jaxrs.model.Event;
import org.folio.rest.tools.utils.ModuleName;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.context.support.AbstractApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Verticle;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.junit5.VertxExtension;

@ExtendWith(VertxExtension.class)
public class MixedVersionConsumersTest extends ApiTestBase {

  private static final Duration TIMEOUT = Duration.ofSeconds(60);
  private static final Duration SKIPPED_EVENTS_DELAY = Duration.ofSeconds(2);
  private static final String UUID_REGEX = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
  private static final int MAX_DISTRIBUTION_NUMBER = 100;
  private static final String VERSION_2 = "2.0.0";
  private static final String VERSION_3 = "3.0.0";
  private static final String TENANT_2 = "tenant2";
  private static final String TENANT_3 = "tenant3";

  private Vertx consumersVertx;
  private HttpServer sidecar;
  private KafkaConfig kafkaConfig;

  @BeforeEach
  void startSidecar() throws Exception {
    consumersVertx = Vertx.vertx();
    kafkaConfig = buildKafkaConfig("env-" + UUID.randomUUID());
    var tenantByModuleId = Map.of("mod-invoice-" + VERSION_2, TENANT_2, "mod-invoice-" + VERSION_3, TENANT_3);
    sidecar = get(consumersVertx.createHttpServer()
      .requestHandler(request -> {
        var moduleId = request.path().replace("/entitlements/modules/", "");
        request.response().end(JsonArray.of(tenantByModuleId.get(moduleId)).encode());
      })
      .listen(0));
  }

  @AfterEach
  void stopConsumers() throws Exception {
    ((Map<?, ?>) ReflectionTestUtils.getField(
      Class.forName("org.folio.kafka.filtering.TenantEntitlementFilterProvider"), "FILTERS_BY_MODULE_ID")).clear();
    get(consumersVertx.close());
  }

  @AfterAll
  static void restoreEventPublisher() {
    EventManager.registerKafkaEventPublisher(buildKafkaConfig(ApiTestSuite.KAFKA_ENV_VALUE), ApiTestSuite.vertx,
      MAX_DISTRIBUTION_NUMBER);
  }

  @Test
  void moduleShouldNotStartWhenTenantFilterIsEnabledWithoutModuleVersion() {
    var original = (Properties) System.getProperties().clone();
    System.setProperty(TenantEntitlementFilterProperties.ENABLED, "true");
    System.clearProperty(ModuleIdResolver.MODULE_VERSION);
    try {
      Promise<Boolean> started = Promise.promise();
      new InitAPIs().init(consumersVertx, consumersVertx.getOrCreateContext(), started::handle);

      var failure = assertThrows(ExecutionException.class, () -> get(started.future()));
      assertInstanceOf(IllegalStateException.class, failure.getCause());
    } finally {
      System.setProperties(original);
    }
  }

  @Test
  void consumersOfStartedModuleShouldUseVersionFromPomWhenModuleVersionIsNotSet() {
    var moduleId = "mod-invoice-" + ModuleName.getModuleVersion();

    await().atMost(TIMEOUT).untilAsserted(() -> {
      assertEquals(List.of(DI_INCOMING_EDIFACT_RECORD_PARSED.value() + "." + moduleId),
        consumerGroups(DI_INCOMING_EDIFACT_RECORD_PARSED, ModuleName.getModuleVersion()));
      var groups = consumerGroups(DI_JOB_CANCELLED, ModuleName.getModuleVersion());
      assertEquals(1, groups.size());
      assertTrue(groups.getFirst().substring((DI_JOB_CANCELLED.value() + "." + moduleId + "-").length())
        .matches(UUID_REGEX), groups.getFirst());
    });
  }

  @Test
  void dataImportConsumersShouldProcessOnlyEventsOfTenantsEntitledToModuleVersion() throws Exception {
    var processedByVersion2 = new ConcurrentSkipListSet<String>();
    var processedByVersion3 = new ConcurrentSkipListSet<String>();
    deploy(dataImportVerticle(processedByVersion2), VERSION_2);
    deploy(dataImportVerticle(processedByVersion3), VERSION_3);

    send(DI_INCOMING_EDIFACT_RECORD_PARSED, TENANT_3, "event1");
    send(DI_INCOMING_EDIFACT_RECORD_PARSED, TENANT_2, "event2");
    send(DI_INCOMING_EDIFACT_RECORD_PARSED, TENANT_3, "event3");

    await().atMost(TIMEOUT).until(() -> processedByVersion2.contains("event2")
      && processedByVersion3.containsAll(List.of("event1", "event3")));
    await().during(SKIPPED_EVENTS_DELAY).atMost(TIMEOUT).untilAsserted(() -> {
      assertEquals(Set.of("event2"), processedByVersion2);
      assertEquals(Set.of("event1", "event3"), processedByVersion3);
    });
    assertEquals(List.of("DI_INCOMING_EDIFACT_RECORD_PARSED.mod-invoice-2.0.0"),
      consumerGroups(DI_INCOMING_EDIFACT_RECORD_PARSED, VERSION_2));
    assertEquals(List.of("DI_INCOMING_EDIFACT_RECORD_PARSED.mod-invoice-3.0.0"),
      consumerGroups(DI_INCOMING_EDIFACT_RECORD_PARSED, VERSION_3));
  }

  @Test
  void everyInstanceShouldReceiveCancelledJobsOfTenantsEntitledToItsVersion() throws Exception {
    var version2Instance1 = new CancelledJobsIdsCache(5);
    var version2Instance2 = new CancelledJobsIdsCache(5);
    var version3 = new CancelledJobsIdsCache(5);
    deploy(cancelledJobsVerticle(version2Instance1), VERSION_2);
    deploy(cancelledJobsVerticle(version2Instance2), VERSION_2);
    deploy(cancelledJobsVerticle(version3), VERSION_3);

    send(DI_JOB_CANCELLED, TENANT_2, Json.encode(new Event().withEventPayload("job2")));
    send(DI_JOB_CANCELLED, TENANT_3, Json.encode(new Event().withEventPayload("job3")));

    await().atMost(TIMEOUT).until(() -> version2Instance1.contains("job2") && version2Instance2.contains("job2")
      && version3.contains("job3"));
    await().during(SKIPPED_EVENTS_DELAY).atMost(TIMEOUT).untilAsserted(() -> {
      assertFalse(version2Instance1.contains("job3"));
      assertFalse(version2Instance2.contains("job3"));
      assertFalse(version3.contains("job2"));
    });
    var groups = consumerGroups(DI_JOB_CANCELLED, VERSION_2);
    assertEquals(2, groups.size());
    groups.forEach(group ->
      assertTrue(group.matches("DI_JOB_CANCELLED\\.mod-invoice-2\\.0\\.0-" + UUID_REGEX), group));
  }

  private DataImportConsumerVerticle dataImportVerticle(Set<String> processedEvents) {
    AsyncRecordHandler<String, String> handler = kafkaRecord -> {
      processedEvents.add(kafkaRecord.value());
      return Future.succeededFuture(kafkaRecord.key());
    };
    var verticle = new DataImportConsumerVerticle(kafkaConfig, handler, mock(AbstractApplicationContext.class));
    ReflectionTestUtils.setField(verticle, "loadLimit", 5);
    ReflectionTestUtils.setField(verticle, "maxDistributionNumber", MAX_DISTRIBUTION_NUMBER);
    return verticle;
  }

  private CancelledJobConsumerVerticle cancelledJobsVerticle(CancelledJobsIdsCache cache) {
    return new CancelledJobConsumerVerticle(cache, kafkaConfig, 1000);
  }

  private void deploy(Verticle verticle, String moduleVersion) throws Exception {
    var original = (Properties) System.getProperties().clone();
    System.setProperty(TenantEntitlementFilterProperties.ENABLED, "true");
    System.setProperty(TenantEntitlementFilterProperties.OKAPI_URL, "http://localhost:" + sidecar.actualPort());
    System.setProperty(ModuleIdResolver.MODULE_VERSION, moduleVersion);
    try {
      get(consumersVertx.deployVerticle(verticle));
    } finally {
      System.setProperties(original);
    }
  }

  private void send(DataImportEventTypes eventType, String tenant, String value) {
    var topic = String.join(".", kafkaConfig.getEnvId(), "Default", "ALL", eventType.value());
    var producerRecord = new ProducerRecord<>(topic, "key", value);
    producerRecord.headers().add(XOkapiHeaders.TENANT, tenant.getBytes(StandardCharsets.UTF_8));
    ApiTestSuite.sendToTopic(producerRecord);
  }

  private static KafkaConfig buildKafkaConfig(String envId) {
    return KafkaConfig.builder()
      .envId(envId)
      .kafkaHost(System.getProperty("KAFKA_HOST"))
      .kafkaPort(System.getProperty("KAFKA_PORT"))
      .okapiUrl(System.getProperty("OKAPI_URL"))
      .replicationFactor(1)
      .maxRequestSize(4000000)
      .build();
  }

  private static List<String> consumerGroups(DataImportEventTypes eventType, String moduleVersion) throws Exception {
    var bootstrapServers = System.getProperty("KAFKA_HOST") + ":" + System.getProperty("KAFKA_PORT");
    try (var admin = Admin.create(Map.<String, Object>of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers))) {
      return admin.listGroups().all().get(30, TimeUnit.SECONDS).stream()
        .map(GroupListing::groupId)
        .filter(group -> group.startsWith(eventType.value() + ".mod-invoice-" + moduleVersion))
        .toList();
    }
  }

  private static <T> T get(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
  }

}
