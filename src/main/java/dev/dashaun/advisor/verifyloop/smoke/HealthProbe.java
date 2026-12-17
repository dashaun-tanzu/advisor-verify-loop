package dev.dashaun.advisor.verifyloop.smoke;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;

/**
 * Polls the deployed application's actuator health endpoint until it reports UP.
 *
 * <p>
 * Status is read from the body, not from the HTTP code. Actuator answers 503 for a health
 * group that is DOWN, but a repository that has customised {@code management.endpoint
 * .health.status.http-mapping} can answer 200 for anything, so the {@code status} field
 * is the honest signal.
 */
@Component
public class HealthProbe {

	private static final Logger log = LoggerFactory.getLogger(HealthProbe.class);

	private final SmokeProperties smoke;

	private final ObjectMapper mapper = new JsonMapper();

	public HealthProbe(SmokeProperties smoke) {
		this.smoke = smoke;
	}

	public record Outcome(boolean healthy, String detail) {
	}

	public Outcome awaitHealthy(String baseUrl) {
		URI uri = URI.create(baseUrl + smoke.healthPath());
		HttpClient client = client();
		Instant deadline = Instant.now().plus(smoke.readinessTimeout());
		String last = "no response";
		while (Instant.now().isBefore(deadline)) {
			last = probeOnce(client, uri);
			if ("UP".equals(last)) {
				return new Outcome(true, "GET " + uri + " reported UP");
			}
			try {
				Thread.sleep(smoke.pollInterval().toMillis());
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return new Outcome(false, "interrupted while waiting for " + uri);
			}
		}
		return new Outcome(false,
				"GET " + uri + " never reported UP within " + smoke.readinessTimeout() + "; last: " + last);
	}

	/**
	 * @return the reported health status, or a short description of why there is none
	 */
	private String probeOnce(HttpClient client, URI uri) {
		try {
			HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build();
			HttpResponse<String> res = client.send(req, HttpResponse.BodyHandlers.ofString());
			JsonNode body = mapper.readTree(res.body());
			JsonNode status = body.get("status");
			if (status == null) {
				return "HTTP " + res.statusCode() + " with no status field";
			}
			return status.asString();
		}
		catch (JacksonException | IOException e) {
			return e.getClass().getSimpleName() + ": " + e.getMessage();
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return "interrupted";
		}
		catch (RuntimeException e) {
			return "unreadable response: " + e.getMessage();
		}
	}

	private HttpClient client() {
		HttpClient.Builder b = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(10))
			.followRedirects(HttpClient.Redirect.NORMAL);
		if (smoke.skipSslValidation()) {
			b.sslContext(trustAll());
		}
		return b.build();
	}

	/**
	 * Development foundations serve self-signed certificates, and this client only ever
	 * talks to the route that was just pushed. Turning validation off is the same
	 * decision {@code cf login --skip-ssl-validation} makes, and it is config, not a
	 * default.
	 */
	private static SSLContext trustAll() {
		try {
			SSLContext ctx = SSLContext.getInstance("TLS");
			ctx.init(null, new TrustManager[] { new X509TrustManager() {
				@Override
				public void checkClientTrusted(X509Certificate[] chain, String authType) {
				}

				@Override
				public void checkServerTrusted(X509Certificate[] chain, String authType) {
				}

				@Override
				public X509Certificate[] getAcceptedIssuers() {
					return new X509Certificate[0];
				}
			} }, new SecureRandom());
			return ctx;
		}
		catch (Exception e) {
			log.warn("could not build a permissive SSL context: {}", e.getMessage());
			throw new IllegalStateException(e);
		}
	}

}
