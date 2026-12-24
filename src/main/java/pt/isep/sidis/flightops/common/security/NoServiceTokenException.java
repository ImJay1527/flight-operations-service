package pt.isep.sidis.flightops.common.security;

import org.springframework.web.client.RestClientException;

/**
 * Keycloak gave no token for a call to another service or instance: the call was not made. It is a RestClientException
 * so that callers handle it like an instance that cannot be reached, but it says nothing about that instance.
 */
public class NoServiceTokenException extends RestClientException {

    NoServiceTokenException(String message, Throwable cause) {
        super(message, cause);
    }
}
