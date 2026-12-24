package pt.isep.sidis.flightops;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.SSLConnectionSocketFactory;
import org.apache.hc.core5.ssl.SSLContextBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import pt.isep.sidis.flightops.common.http.HttpClientFactory;
import pt.isep.sidis.flightops.common.security.ServiceTokens;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Mutual TLS (Assignment 3, WP4) on a real HTTPS port, with a CA and certificates made for this run: /internal/** needs
 * the certificate of this service besides the token; the paths users call need none.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("tls")
class MutualTlsTest {

    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final Path DIR = certificates("flightops", "aircraft");

    @LocalServerPort int port;
    @Autowired ServiceTokens tokens;
    @Autowired HttpClientFactory httpClients;

    @DynamicPropertySource
    static void certificates(DynamicPropertyRegistry registry) {
        registry.add("SSL_KEYSTORE", () -> DIR.resolve("flightops.p12").toUri().toString());
        registry.add("SSL_TRUSTSTORE", () -> DIR.resolve("truststore.p12").toUri().toString());
        registry.add("SSL_PASSWORD", () -> PASSWORD);
    }

    @Test
    void theClientOfThisServicePresentsItsCertificate() throws Exception {
        var request = httpClients.create(Duration.ofSeconds(10)).createRequest(uri("/internal/flights/active"),
                org.springframework.http.HttpMethod.GET);
        request.getHeaders().add("Authorization", tokens.bearer());
        try (ClientHttpResponse response = request.execute()) {
            assertThat(response.getStatusCode().value()).isEqualTo(200);
        }
    }

    @Test
    void aServiceTokenAloneIsNotEnough() throws Exception {
        assertThat(get("/internal/flights/active", null)).isEqualTo(403);
    }

    @Test
    void theCertificateOfAnotherServiceIsNotEnough() throws Exception {
        assertThat(get("/internal/flights/active", "aircraft")).isEqualTo(403);
    }

    @Test
    void usersNeedNoCertificate() throws Exception {
        assertThat(get("/actuator/health", null)).isEqualTo(200);
        assertThat(get("/api/aircraft-utilization", null)).as("refused by the role, not by TLS").isEqualTo(403);
    }

    private URI uri(String path) {
        return URI.create("https://localhost:" + port + path);
    }

    /** GET with a service token and, if given, the certificate of that service. */
    private int get(String path, String certificate) throws Exception {
        SSLContextBuilder tls = SSLContextBuilder.create().loadTrustMaterial(DIR.resolve("truststore.p12"), PASSWORD.toCharArray());
        if (certificate != null) {
            tls.loadKeyMaterial(DIR.resolve(certificate + ".p12"), PASSWORD.toCharArray(), PASSWORD.toCharArray());
        }
        try (CloseableHttpClient client = HttpClients.custom().setConnectionManager(PoolingHttpClientConnectionManagerBuilder
                .create().setSSLSocketFactory(new SSLConnectionSocketFactory(tls.build())).build()).build()) {
            HttpGet request = new HttpGet(uri(path));
            request.addHeader("Authorization", tokens.bearer());
            return client.execute(request, response -> response.getCode());
        }
    }

    // ---------- certificates, as scripts/generate-dev-certs.sh makes them ----------

    private static Path certificates(String... services) {
        try {
            Path dir = Files.createTempDirectory("flightops-certs");
            keytool(dir, "-genkeypair", "-alias", "ca", "-dname", "CN=Test CA", "-ext", "bc:c", "-keyalg", "EC",
                    "-keystore", "ca.p12");
            keytool(dir, "-exportcert", "-alias", "ca", "-keystore", "ca.p12", "-rfc", "-file", "ca.crt");
            keytool(dir, "-importcert", "-noprompt", "-alias", "ca", "-file", "ca.crt", "-keystore", "truststore.p12");
            for (String service : services) {
                String store = service + ".p12";
                keytool(dir, "-genkeypair", "-alias", service, "-dname", "CN=" + service + ", O=Test", "-keyalg", "EC",
                        "-keystore", store);
                keytool(dir, "-certreq", "-alias", service, "-keystore", store, "-file", service + ".csr");
                keytool(dir, "-gencert", "-alias", "ca", "-keystore", "ca.p12", "-rfc", "-infile", service + ".csr",
                        "-outfile", service + ".crt", "-ext", "SAN=dns:localhost", "-ext", "EKU=serverAuth,clientAuth");
                keytool(dir, "-importcert", "-noprompt", "-alias", "ca", "-file", "ca.crt", "-keystore", store);
                keytool(dir, "-importcert", "-noprompt", "-alias", service, "-file", service + ".crt", "-keystore", store);
            }
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void keytool(Path dir, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString()));
        command.addAll(List.of(arguments));
        command.addAll(List.of("-storetype", "PKCS12", "-storepass", PASSWORD));
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        try {
            if (process.waitFor() != 0) {
                throw new IOException("keytool " + arguments[0] + ": " + output);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }
}
