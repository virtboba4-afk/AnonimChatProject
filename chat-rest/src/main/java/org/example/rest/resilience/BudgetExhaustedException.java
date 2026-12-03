package org.example.rest.resilience;

/** Повтор был допустим, но на него не хватило бюджета времени. */
public class BudgetExhaustedException extends RuntimeException {

    public BudgetExhaustedException(Throwable cause) {
        super("Retry budget exhausted", cause);
    }
}
