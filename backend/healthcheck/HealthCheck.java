import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Docker HEALTHCHECK probe (M3.37). The eclipse-temurin JRE runtime image ships no curl/wget, and
 * adding packages just for a probe would widen the image; this single-file program is compiled in
 * the Dockerfile build stage and run with the runtime's own java. It checks liveness only ({@code
 * GET /api/v1/health/live}, M3.36) — readiness (DB/migrations/auth) is the platform load
 * balancer's probe, not a container-restart trigger. Exit 0 only on HTTP 200.
 *
 * <p>Port resolution mirrors application.yaml: SERVER_PORT (explicit operator override) &gt; PORT
 * (platform-injected) &gt; 8080.
 */
public final class HealthCheck {

  private HealthCheck() {}

  public static void main(String[] args) {
    String port = firstNonBlank(System.getenv("SERVER_PORT"), System.getenv("PORT"), "8080");
    try {
      HttpClient client =
          HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
      HttpRequest request =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/health/live"))
              .timeout(Duration.ofSeconds(4))
              .GET()
              .build();
      int status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
      System.exit(status == 200 ? 0 : 1);
    } catch (Exception e) {
      System.exit(1);
    }
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) {
        return value.trim();
      }
    }
    return "8080";
  }
}
