package com.validexia.api;

import com.validexia.platform.health.ReadinessService;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Public health probes (M3.36, following the M3.33 health inspection).
 *
 * <p>Liveness ({@code GET /api/v1/health/live}, with {@code GET /api/v1/health} kept as its
 * historical alias) reports only that the process is up and the web server is accepting requests.
 * It performs no dependency checks, so a database or identity-provider outage never triggers a
 * restart loop. The pre-M3.36 static {@code version} field is gone: probe responses carry status
 * only, no fingerprinting detail.
 *
 * <p>Readiness ({@code GET /api/v1/health/ready}) reports whether this instance can actually serve
 * requests — see {@link ReadinessService}. Failure returns 503 so a load balancer stops routing
 * without restarting the instance; liveness stays 200 throughout.
 *
 * <p>Both probes are unauthenticated (exact paths only, see the auth filter), return minimal
 * status/component detail with no values, and are never cacheable.
 */
@RestController
@RequestMapping("/api/v1")
public class HealthController {

  private final ReadinessService readinessService;

  public HealthController(ReadinessService readinessService) {
    this.readinessService = readinessService;
  }

  @GetMapping({"/health", "/health/live"})
  public ResponseEntity<Map<String, String>> liveness() {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("status", "UP"));
  }

  @GetMapping("/health/ready")
  public ResponseEntity<Map<String, Object>> readiness() {
    ReadinessService.Readiness readiness = readinessService.check();
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("status", readiness.ready() ? "UP" : "DOWN");
    body.put("components", readiness.components());
    return ResponseEntity.status(readiness.ready() ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
        .cacheControl(CacheControl.noStore())
        .body(body);
  }
}
