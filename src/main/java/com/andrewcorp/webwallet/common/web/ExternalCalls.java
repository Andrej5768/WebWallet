package com.andrewcorp.webwallet.common.web;

import com.andrewcorp.webwallet.common.error.ApiException;
import com.andrewcorp.webwallet.common.error.ErrorCode;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/** Calls of external services (banks, Zen Money) with the user's token. */
public final class ExternalCalls {

    private static final Logger log = LoggerFactory.getLogger(ExternalCalls.class);
    /** Enough for the error message of a service; a longer answer is cut. */
    private static final int MAX_LOGGED_ANSWER = 300;

    private ExternalCalls() {}

    /** The service found the request itself wrong (it answered 400): asked again, it answers the same. */
    public static final class Refused extends ApiException {

        public Refused() {
            super(ErrorCode.EXTERNAL_SERVICE_UNAVAILABLE);
        }
    }

    /**
     * Runs a request of a service with the key of the server rather than a token of the user, e.g. market data: any
     * failure is {@link ErrorCode#EXTERNAL_SERVICE_UNAVAILABLE}, never the token error that asks the user for a new one.
     */
    public static <T> T callWithServerKey(Supplier<T> request) {
        try {
            return request.get();
        } catch (RestClientException e) {
            throw new ApiException(ErrorCode.EXTERNAL_SERVICE_UNAVAILABLE);
        }
    }

    /**
     * Runs the request; a rejected token becomes {@link ErrorCode#INVALID_EXTERNAL_TOKEN}, any other failure
     * {@link ErrorCode#EXTERNAL_SERVICE_UNAVAILABLE}, as {@link Refused} when the service found the request wrong.
     * What the service answered goes to the log: the error code alone does not tell a request limit from a refused
     * request or a network failure.
     */
    public static <T> T call(Supplier<T> request) {
        try {
            return request.get();
        } catch (RestClientResponseException e) {
            log.warn("External service answered {}: {}", e.getStatusCode().value(), brief(e.getResponseBodyAsString()));
            if (e.getStatusCode() == HttpStatus.UNAUTHORIZED || e.getStatusCode() == HttpStatus.FORBIDDEN) {
                throw new ApiException(ErrorCode.INVALID_EXTERNAL_TOKEN);
            }
            if (e.getStatusCode() == HttpStatus.BAD_REQUEST) {
                throw new Refused();
            }
            throw new ApiException(ErrorCode.EXTERNAL_SERVICE_UNAVAILABLE);
        } catch (RestClientException e) {
            // The cause, not the message of the exception: that one carries the address of the request
            log.warn("External service gave no usable answer: {}", brief(String.valueOf(e.getMostSpecificCause())));
            throw new ApiException(ErrorCode.EXTERNAL_SERVICE_UNAVAILABLE);
        }
    }

    private static String brief(String answer) {
        String line = answer.strip().replaceAll("\\s+", " ");
        return line.length() <= MAX_LOGGED_ANSWER ? line : line.substring(0, MAX_LOGGED_ANSWER) + "…";
    }
}
