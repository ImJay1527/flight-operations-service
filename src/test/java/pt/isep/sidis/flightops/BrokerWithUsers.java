package pt.isep.sidis.flightops;

import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.images.builder.Transferable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** RabbitMQ with the users of the real system: the same file as in the cluster (k8s/rabbitmq-users.json). */
final class BrokerWithUsers {

    /** The same for every user: only what each one may do matters here. */
    static final String PASSWORD = "test";

    private BrokerWithUsers() {
    }

    static RabbitMQContainer create() {
        String users;
        try {
            users = Files.readString(Path.of("k8s", "rabbitmq-users.json"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new RabbitMQContainer("rabbitmq:3-management")
                .withCopyToContainer(Transferable.of(users.replace("@ADMIN@", "guest")
                        .replace("@ADMIN_PASSWORD@", "guest")
                        .replaceAll("@[A-Z]+_PASSWORD@", PASSWORD)), "/etc/rabbitmq/users.json")
                .withCopyToContainer(Transferable.of("load_definitions = /etc/rabbitmq/users.json\n"),
                        "/etc/rabbitmq/conf.d/30-users.conf");
    }
}
