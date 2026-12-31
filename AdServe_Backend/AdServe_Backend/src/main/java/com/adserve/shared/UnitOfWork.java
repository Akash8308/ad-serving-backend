package com.adserve.shared;

import java.util.function.Supplier;

/**
 * Transaction boundary port. Application services that write more than one aggregate (campaign + budget account, or
 * campaign + limits) run the whole command inside one unit of work. The production implementation is a database
 * transaction; {@link #direct()} runs the work as is (in-memory adapters and unit tests).
 */
public interface UnitOfWork {
    <T> T inTransaction(Supplier<T> work);

    static UnitOfWork direct() {
        return new UnitOfWork() {
            @Override
            public <T> T inTransaction(Supplier<T> work) {
                return work.get();
            }
        };
    }
}
