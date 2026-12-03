package org.example.rest.resilience;

import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

import javax.net.ssl.SSLException;
import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.UnresolvedAddressException;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/** Классификация ошибок одного безопасного GET: по типам в цепочке причин, а не по тексту. */
public final class HttpFailures {

    private static final Set<Integer> RETRYABLE = Set.of(429, 502, 503, 504);

    private HttpFailures() {
    }

    /** Временная ошибка: разрешена одна повторная попытка. */
    public static boolean isTransient(Throwable error) {
        RestClientResponseException response = find(error, RestClientResponseException.class);
        if (response != null) {
            return RETRYABLE.contains(response.getStatusCode().value());
        }
        return isNetworkFailure(error);
    }

    /** Отказ зависимости: учитывается выключателем и может дать частичный ответ. */
    public static boolean isDependencyFailure(Throwable error) {
        if (error instanceof BudgetExhaustedException) {
            return true;
        }
        RestClientResponseException response = find(error, RestClientResponseException.class);
        if (response != null) {
            return response.getStatusCode().value() == 429 || response.getStatusCode().is5xxServerError();
        }
        return isNetworkFailure(error);
    }

    public static boolean isTimeout(Throwable error) {
        RestClientResponseException response = find(error, RestClientResponseException.class);
        if (response != null) {
            return response.getStatusCode().value() == 504;
        }
        // Spring 6.1 оборачивает тайм-аут JDK-клиента в java.util.concurrent.TimeoutException
        return find(error, HttpTimeoutException.class) != null
                || find(error, SocketTimeoutException.class) != null
                || find(error, TimeoutException.class) != null;
    }

    private static boolean isNetworkFailure(Throwable error) {
        // Ошибки TLS и DNS временными не считаем: это поломка конфигурации, её нужно видеть
        if (find(error, SSLException.class) != null
                || find(error, UnknownHostException.class) != null
                || find(error, UnresolvedAddressException.class) != null) {
            return false;
        }
        return isTimeout(error)
                || find(error, SocketException.class) != null
                || find(error, EOFException.class) != null
                || find(error, ClosedChannelException.class) != null
                || isPlainIoFailure(error);
    }

    /** В Windows обрыв приходит как обычный IOException без подкласса. Ошибки JSON сюда не попадают. */
    private static boolean isPlainIoFailure(Throwable error) {
        if (find(error, ResourceAccessException.class) == null) {
            return false;
        }
        Throwable root = error;
        for (int depth = 0; root.getCause() != null && depth < 20; depth++) {
            root = root.getCause();
        }
        return root.getClass() == IOException.class;
    }

    static <T extends Throwable> T find(Throwable error, Class<T> type) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 20; depth++, current = current.getCause()) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
        }
        return null;
    }
}
