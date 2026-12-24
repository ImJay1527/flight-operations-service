package pt.isep.sidis.flightops;

import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * The secrets the application needs, random in every test run: none is in the repository, not even one for the tests.
 * JUnit calls it before the first test (META-INF/services), also from an IDE.
 */
public class TestSecrets implements LauncherSessionListener {

    private static final SecureRandom RANDOM = new SecureRandom();

    @Override
    public void launcherSessionOpened(LauncherSession session) {
        setIfMissing("JWT_SECRET", HexFormat.of().formatHex(bytes(32)));
        setIfMissing("DATA_ENCRYPTION_KEY", Base64.getEncoder().encodeToString(bytes(32)));
        setIfMissing("DEMO_USER_PASSWORD", HexFormat.of().formatHex(bytes(8)));
        // the tests with a broker give its real credentials themselves
        setIfMissing("RABBITMQ_USER", "none");
        setIfMissing("RABBITMQ_PASSWORD", "none");
    }

    public static String demoUserPassword() {
        return System.getProperty("DEMO_USER_PASSWORD");
    }

    public static String dataEncryptionKey() {
        return System.getProperty("DATA_ENCRYPTION_KEY");
    }

    private static void setIfMissing(String name, String value) {
        if (System.getProperty(name) == null) {
            System.setProperty(name, value);
        }
    }

    private static byte[] bytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }
}
