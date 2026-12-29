package com.validexia.identity.api;

import com.validexia.identity.application.SvixSignatureVerifier;
import com.validexia.identity.application.WebhookEventService;
import com.validexia.platform.config.ClerkProperties;
import com.validexia.platform.errors.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Clerk webhook receiver (M02-1 v2.6 §2). Unauthenticated by design (it is not behind the token
 * filter); authenticity comes from the Svix signature over the RAW request body.
 */
@RestController
@RequestMapping("/api/v1/webhooks")
public class ClerkWebhookController {

  private static final Logger log = LoggerFactory.getLogger(ClerkWebhookController.class);

  /** Clerk event payloads are small; cap before signature work or JSON parsing. */
  static final int MAX_BODY_BYTES = 1024 * 1024;

  private final ClerkProperties properties;
  private final SvixSignatureVerifier verifier;
  private final WebhookEventService service;
  private final ObjectMapper mapper;

  public ClerkWebhookController(
      ClerkProperties properties,
      SvixSignatureVerifier verifier,
      WebhookEventService service,
      ObjectMapper mapper) {
    this.properties = properties;
    this.verifier = verifier;
    this.service = service;
    this.mapper = mapper;
  }

  @PostMapping("/clerk")
  public ResponseEntity<Void> receive(HttpServletRequest request) throws IOException {
    if (!properties.hasWebhookSecret()) {
      return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    }
    byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
    if (body.length > MAX_BODY_BYTES) {
      log.warn(
          "Oversized webhook body refused ({} bytes read, cap {})", body.length, MAX_BODY_BYTES);
      throw new ApiException(
          HttpStatus.PAYLOAD_TOO_LARGE, "WEBHOOK_BODY_TOO_LARGE", "Webhook body too large");
    }
    String svixId = request.getHeader("svix-id");
    String svixTimestamp = request.getHeader("svix-timestamp");
    boolean verified =
        verifier.verify(
            properties.webhookSigningSecret(),
            svixId,
            svixTimestamp,
            request.getHeader("svix-signature"),
            body);
    if (!verified || svixId == null) {
      // Signature verification always precedes any dedup-store write, so a
      // forged delivery can never squat a legitimate event id.
      log.warn("Webhook signature verification failed; delivery refused");
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "WEBHOOK_SIGNATURE_INVALID", "Webhook signature invalid");
    }
    JsonNode event;
    try {
      event = mapper.readTree(body);
    } catch (Exception e) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "WEBHOOK_SIGNATURE_INVALID", "Webhook body is not valid JSON");
    }
    String payloadSha256;
    try {
      payloadSha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
    } catch (Exception e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
    Instant timestamp = Instant.ofEpochSecond(Long.parseLong(svixTimestamp.trim()));
    var outcome = service.process(svixId, payloadSha256, timestamp, event);
    if (outcome == WebhookEventService.Outcome.CONFLICT) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "WEBHOOK_EVENT_CONFLICT",
          "Webhook event id was already used with a different payload");
    }
    // First delivery and byte-identical duplicates both acknowledge 200:
    // duplicates are never reprocessed.
    return ResponseEntity.ok().build();
  }
}
