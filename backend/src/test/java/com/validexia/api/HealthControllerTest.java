package com.validexia.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.validexia.platform.health.ReadinessService;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * M3.36 probe contract at the controller boundary: liveness stays UP while readiness is DOWN,
 * readiness failure is 503, responses are never cacheable and carry no version detail.
 */
class HealthControllerTest {

  @Test
  void livenessIsUpEvenWhenReadinessIsDown() {
    ReadinessService readinessService = mock(ReadinessService.class);
    when(readinessService.check())
        .thenReturn(
            new ReadinessService.Readiness(
                false,
                Map.of(
                    "database", "DOWN",
                    "migrations", "DOWN",
                    "auth", "UP",
                    "storage", "DISABLED")));
    HealthController controller = new HealthController(readinessService);

    var liveness = controller.liveness();
    assertEquals(HttpStatus.OK, liveness.getStatusCode());
    assertEquals(Map.of("status", "UP"), liveness.getBody());
    assertFalse(liveness.getBody().containsKey("version"));
    assertEquals("no-store", liveness.getHeaders().getCacheControl());

    var readiness = controller.readiness();
    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, readiness.getStatusCode());
    assertEquals("DOWN", readiness.getBody().get("status"));
    assertEquals("no-store", readiness.getHeaders().getCacheControl());
  }

  @Test
  void readinessIs200WhenReady() {
    ReadinessService readinessService = mock(ReadinessService.class);
    when(readinessService.check())
        .thenReturn(
            new ReadinessService.Readiness(
                true,
                Map.of(
                    "database", "UP",
                    "migrations", "UNKNOWN",
                    "auth", "UP",
                    "storage", "DISABLED")));
    HealthController controller = new HealthController(readinessService);

    var readiness = controller.readiness();
    assertEquals(HttpStatus.OK, readiness.getStatusCode());
    assertEquals("UP", readiness.getBody().get("status"));
  }
}
